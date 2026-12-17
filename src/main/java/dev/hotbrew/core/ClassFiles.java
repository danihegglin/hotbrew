package dev.hotbrew.core;

/** Cheap structural checks on class file bytes, without a bytecode library. */
public final class ClassFiles {
    private ClassFiles() {}

    private static int u2(byte[] b, int i) { return ((b[i] & 0xFF) << 8) | (b[i + 1] & 0xFF); }

    private static int u4(byte[] b, int i) {
        return ((b[i] & 0xFF) << 24) | ((b[i + 1] & 0xFF) << 16) | ((b[i + 2] & 0xFF) << 8) | (b[i + 3] & 0xFF);
    }

    /** True when the bytes are a whole class file (a compiler isn't half-way through writing it). */
    public static boolean complete(byte[] b) {
        try {
            if (b.length < 10 || u4(b, 0) != 0xCAFEBABE) return false;
            int n = u2(b, 8);
            int p = 10;
            for (int i = 1; i < n; i++) {
                switch (b[p] & 0xFF) {
                    case 1 -> p += 3 + u2(b, p + 1);
                    case 3, 4, 9, 10, 11, 12, 17, 18 -> p += 5;
                    case 5, 6 -> { p += 9; i++; }
                    case 7, 8, 16, 19, 20 -> p += 3;
                    case 15 -> p += 4;
                    default -> { return false; }
                }
            }
            p += 6;
            p += 2 + 2 * u2(b, p);           // interfaces
            for (int m = 0; m < 2; m++) {    // fields, then methods
                int count = u2(b, p);
                p += 2;
                for (int i = 0; i < count; i++) p = attributes(b, p + 6);
            }
            p = attributes(b, p);
            return p == b.length;
        } catch (ArrayIndexOutOfBoundsException e) {
            return false;
        }
    }

    private static int attributes(byte[] b, int p) {
        int count = u2(b, p);
        p += 2;
        for (int i = 0; i < count; i++) p += 6 + u4(b, p + 2);
        return p;
    }
}
