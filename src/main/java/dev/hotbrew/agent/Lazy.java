package dev.hotbrew.agent;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Finds static maps and collections that are filled on first use, and sets them back to null.
 * A field counts when it is not final, the static initializer never assigns it (so it started
 * as null) and code in its class tests it against null: {@code if (cache == null) cache = load();}
 * and the double-checked variants of that.
 */
final class Lazy {
    private Lazy() {}

    /**
     * The fields of a class that could be lazily filled: static, not final, a map or collection.
     * Their values are not read here: that would run the static initializer of a class that is
     * loaded but not in use yet.
     */
    static Map<String, Field> candidates(Class<?> c) {
        Map<String, Field> out = new LinkedHashMap<>();
        Field[] fields;
        try {
            fields = c.getDeclaredFields();
        } catch (Throwable t) {
            return out;
        }
        for (Field f : fields) {
            int mod = f.getModifiers();
            if (!Modifier.isStatic(mod) || Modifier.isFinal(mod)) continue;
            if (!Map.class.isAssignableFrom(f.getType()) && !Collection.class.isAssignableFrom(f.getType())) continue;
            out.put(f.getName(), f);
        }
        return out;
    }

    /** Sets the lazily filled fields among the candidates to null. Returns their names. */
    static List<String> reset(Class<?> c, Map<String, Field> candidates, byte[] classFile) {
        List<String> done = new ArrayList<>();
        for (String name : lazy(classFile, candidates.keySet())) {
            try {
                Field f = candidates.get(name);
                f.setAccessible(true);
                if (f.get(null) == null) continue;
                f.set(null, null);
                done.add(name);
            } catch (Throwable t) {
                Log.debug("cannot reset " + c.getName() + "." + name + ": " + t);
            }
        }
        return done;
    }

    /** Which of the named static fields the class fills on first use. */
    static Set<String> lazy(byte[] classFile, Set<String> names) {
        Set<String> eager = new HashSet<>();
        Set<String> checked = new java.util.LinkedHashSet<>();
        ClassReader cr = new ClassReader(classFile);
        String owner = cr.getClassName();
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] exceptions) {
                boolean initializer = name.equals("<clinit>");
                return new MethodVisitor(Opcodes.ASM9) {
                    /** The field whose value was just read and is on its way to a null test. */
                    private String read;

                    @Override
                    public void visitFieldInsn(int op, String o, String n, String d) {
                        read = null;
                        if (!o.equals(owner) || !names.contains(n)) return;
                        if (op == Opcodes.GETSTATIC) read = n;
                        else if (op == Opcodes.PUTSTATIC && initializer) eager.add(n);
                    }

                    @Override
                    public void visitJumpInsn(int op, Label label) {
                        if (read != null && (op == Opcodes.IFNULL || op == Opcodes.IFNONNULL)) checked.add(read);
                        read = null;
                    }

                    // "local = field; if (local == null)" copies the value before testing it
                    @Override
                    public void visitVarInsn(int op, int index) {
                        if (op != Opcodes.ASTORE && op != Opcodes.ALOAD) read = null;
                    }

                    @Override
                    public void visitInsn(int op) {
                        if (op != Opcodes.DUP) read = null;
                    }

                    @Override public void visitIntInsn(int op, int operand) { read = null; }
                    @Override public void visitTypeInsn(int op, String type) { read = null; }
                    @Override public void visitMethodInsn(int op, String o, String n, String d, boolean itf) { read = null; }
                    @Override public void visitInvokeDynamicInsn(String n, String d, Handle bsm, Object... args) { read = null; }
                    @Override public void visitLdcInsn(Object value) { read = null; }
                    @Override public void visitIincInsn(int index, int increment) { read = null; }
                    @Override public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) { read = null; }
                    @Override public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) { read = null; }
                    @Override public void visitMultiANewArrayInsn(String d, int dims) { read = null; }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        checked.removeAll(eager);
        return checked;
    }
}
