package dev.hotbrew.core;

import java.nio.charset.StandardCharsets;

/**
 * Gives application classes that extend Object directly overridable stubs for toString, hashCode
 * and equals at load time. The stubs just call Object's versions, so behaviour is unchanged, but
 * because the methods now exist the JVM lets a later reload fill them in (adding toString is one
 * of the most common edits, and callers like String.valueOf can't be rewritten).
 *
 * <p>This runs for every application class at start-up, so it patches the class file bytes
 * directly instead of going through a bytecode library: one pass over the constant pool and member
 * tables, then a single copy with the new entries spliced in.
 */
public final class ObjectStubs {
    private ObjectStubs() {}

    private static final String[] NAMES = {"toString", "hashCode", "equals"};
    private static final String[] DESCS = {"()Ljava/lang/String;", "()I", "(Ljava/lang/Object;)Z"};
    private static final byte[][] NAME_BYTES = bytes(NAMES);
    private static final byte[][] DESC_BYTES = bytes(DESCS);
    private static final byte[] OBJECT = "java/lang/Object".getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] SERIALIZABLE = "java/io/Serializable".getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] EXTERNALIZABLE = "java/io/Externalizable".getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] COMPANION_MARK = "$$HB$".getBytes(StandardCharsets.ISO_8859_1);

    private static byte[][] bytes(String[] s) {
        byte[][] out = new byte[s.length][];
        for (int i = 0; i < s.length; i++) out[i] = s[i].getBytes(StandardCharsets.ISO_8859_1);
        return out;
    }

    /** Compares the Utf8 constant at {@code idx} with {@code want}, without decoding it. */
    private static boolean utf8Is(byte[] b, int[] offsets, int idx, byte[] want) {
        int off = offsets[idx];
        int len = u2(b, off + 1);
        if (len != want.length) return false;
        return java.util.Arrays.equals(b, off + 3, off + 3 + len, want, 0, len);
    }

    private static boolean utf8Contains(byte[] b, int[] offsets, int idx, byte[] part) {
        int off = offsets[idx];
        int len = u2(b, off + 1);
        outer:
        for (int i = off + 3; i <= off + 3 + len - part.length; i++) {
            for (int j = 0; j < part.length; j++) if (b[i + j] != part[j]) continue outer;
            return true;
        }
        return false;
    }

    private static int classNameIdx(byte[] b, int[] offsets, int classIdx) { return u2(b, offsets[classIdx] + 1); }

    private static final int ACC_INTERFACE = 0x0200, ACC_ANNOTATION = 0x2000, ACC_ENUM = 0x4000, ACC_MODULE = 0x8000;

    /** Returns transformed bytes, or null when the class needs no stubs or can't take them. */
    public static byte[] add(byte[] b) {
        try {
            return patch(b);
        } catch (RuntimeException e) {
            return null; // malformed or unusual class file: leave it alone
        }
    }

    private static int u2(byte[] b, int i) { return ((b[i] & 0xFF) << 8) | (b[i + 1] & 0xFF); }

    private static int u4(byte[] b, int i) {
        return ((b[i] & 0xFF) << 24) | ((b[i + 1] & 0xFF) << 16) | ((b[i + 2] & 0xFF) << 8) | (b[i + 3] & 0xFF);
    }

    private static byte[] patch(byte[] b) {
        if (u4(b, 0) != 0xCAFEBABE) return null;
        int cpCount = u2(b, 8);
        int[] offsets = new int[cpCount];
        int p = 10;
        for (int i = 1; i < cpCount; i++) {
            offsets[i] = p;
            int tag = b[p] & 0xFF;
            switch (tag) {
                case 1 -> p += 3 + u2(b, p + 1);
                case 3, 4, 9, 10, 11, 12, 17, 18 -> p += 5;
                case 5, 6 -> { p += 9; i++; }
                case 7, 8, 16, 19, 20 -> p += 3;
                case 15 -> p += 4;
                default -> { return null; }
            }
        }
        int cpEnd = p;
        int access = u2(b, p);
        int thisIdx = u2(b, p + 2);
        int superIdx = u2(b, p + 4);
        if ((access & (ACC_INTERFACE | ACC_ANNOTATION | ACC_ENUM | ACC_MODULE)) != 0 || superIdx == 0) return null;
        if (!utf8Is(b, offsets, classNameIdx(b, offsets, superIdx), OBJECT)) return null;
        if (utf8Contains(b, offsets, classNameIdx(b, offsets, thisIdx), COMPANION_MARK)) return null;
        int ifCount = u2(b, p + 6);
        p += 8;
        for (int i = 0; i < ifCount; i++, p += 2) {
            int n = classNameIdx(b, offsets, u2(b, p));
            // stubs would change the default serialVersionUID of classes that don't declare one
            if (utf8Is(b, offsets, n, SERIALIZABLE) || utf8Is(b, offsets, n, EXTERNALIZABLE)) return null;
        }
        p = skipMembers(b, p);
        int methodsCountPos = p;
        int methodCount = u2(b, p);
        p += 2;
        boolean[] present = new boolean[NAMES.length];
        for (int i = 0; i < methodCount; i++) {
            int name = u2(b, p + 2);
            int desc = u2(b, p + 4);
            for (int s = 0; s < NAMES.length; s++) {
                if (utf8Is(b, offsets, name, NAME_BYTES[s]) && utf8Is(b, offsets, desc, DESC_BYTES[s])) present[s] = true;
            }
            p = skipAttributes(b, p + 6);
        }
        int methodsEnd = p;
        int missing = 0;
        for (boolean x : present) if (!x) missing++;
        if (missing == 0) return null;

        // new constant pool entries: "Code", then per stub name, desc, NameAndType, Methodref
        Buf cp = new Buf();
        Buf methods = new Buf();
        int next = cpCount;
        int code = next++;
        utf8Entry(cp, "Code");
        for (int s = 0; s < NAMES.length; s++) {
            if (present[s]) continue;
            int name = next++;
            utf8Entry(cp, NAMES[s]);
            int desc = next++;
            utf8Entry(cp, DESCS[s]);
            int nat = next++;
            cp.u1(12).u2(name).u2(desc);
            int ref = next++;
            cp.u1(10).u2(superIdx).u2(nat);

            boolean eq = s == 2;
            int codeLen = eq ? 6 : 5;
            methods.u2(0x1001).u2(name).u2(desc).u2(1);       // public synthetic, one attribute
            methods.u2(code).u4(12 + codeLen);               // Code attribute
            methods.u2(eq ? 2 : 1).u2(eq ? 2 : 1).u4(codeLen);
            methods.u1(0x2a);                                 // aload_0
            if (eq) methods.u1(0x2b);                         // aload_1
            methods.u1(0xb7).u2(ref);                         // invokespecial Object.<name>
            methods.u1(s == 0 ? 0xb0 : 0xac);                 // areturn / ireturn
            methods.u2(0).u2(0);                              // no exception table, no attributes
        }
        if (next > 0xFFFF) return null;

        byte[] out = new byte[b.length + cp.len + methods.len];
        int o = 0;
        System.arraycopy(b, 0, out, 0, cpEnd);
        out[8] = (byte) (next >>> 8);
        out[9] = (byte) next;
        o = cpEnd;
        System.arraycopy(cp.data, 0, out, o, cp.len);
        o += cp.len;
        System.arraycopy(b, cpEnd, out, o, methodsCountPos - cpEnd);
        o += methodsCountPos - cpEnd;
        int newCount = methodCount + missing;
        out[o++] = (byte) (newCount >>> 8);
        out[o++] = (byte) newCount;
        System.arraycopy(b, methodsCountPos + 2, out, o, methodsEnd - methodsCountPos - 2);
        o += methodsEnd - methodsCountPos - 2;
        System.arraycopy(methods.data, 0, out, o, methods.len);
        o += methods.len;
        System.arraycopy(b, methodsEnd, out, o, b.length - methodsEnd);
        return out;
    }

    private static int skipMembers(byte[] b, int p) {
        int count = u2(b, p);
        p += 2;
        for (int i = 0; i < count; i++) p = skipAttributes(b, p + 6);
        return p;
    }

    private static int skipAttributes(byte[] b, int p) {
        int count = u2(b, p);
        p += 2;
        for (int i = 0; i < count; i++) p += 6 + u4(b, p + 2);
        return p;
    }

    private static void utf8Entry(Buf cp, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.ISO_8859_1);
        cp.u1(1).u2(bytes.length);
        for (byte x : bytes) cp.u1(x);
    }

    private static final class Buf {
        byte[] data = new byte[256];
        int len;

        Buf u1(int v) {
            if (len == data.length) data = java.util.Arrays.copyOf(data, len * 2);
            data[len++] = (byte) v;
            return this;
        }

        Buf u2(int v) { return u1(v >>> 8).u1(v); }

        Buf u4(int v) { return u2(v >>> 16).u2(v); }
    }
}
