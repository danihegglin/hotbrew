package dev.hotbrew.core;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Gives application classes that extend Object directly overridable stubs for toString, hashCode
 * and equals at load time. The stubs just call Object's versions, so behaviour is unchanged, but
 * because the methods now exist the JVM lets a later reload fill them in (adding toString is one
 * of the most common edits).
 */
public final class ObjectStubs implements Opcodes {
    private ObjectStubs() {}

    private static final String[][] STUBS = {
            {"toString", "()Ljava/lang/String;"},
            {"hashCode", "()I"},
            {"equals", "(Ljava/lang/Object;)Z"},
    };

    /** Returns transformed bytes, or null when the class needs no stubs. */
    public static byte[] add(byte[] bytes) {
        ClassReader cr = new ClassReader(bytes);
        if ((cr.getAccess() & (ACC_INTERFACE | ACC_ENUM | ACC_MODULE | ACC_ANNOTATION)) != 0) return null;
        if (!"java/lang/Object".equals(cr.getSuperName())) return null;
        for (String i : cr.getInterfaces()) {
            // stubs would change the default serialVersionUID of classes that don't declare one
            if (i.equals("java/io/Serializable") || i.equals("java/io/Externalizable")) return null;
        }
        if (cr.getClassName().contains("$$HB$")) return null;
        boolean[] present = new boolean[STUBS.length];
        ClassWriter cw = new ClassWriter(cr, 0);
        boolean[] added = {false};
        cr.accept(new ClassVisitor(ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                for (int i = 0; i < STUBS.length; i++) {
                    if (STUBS[i][0].equals(name) && STUBS[i][1].equals(desc)) present[i] = true;
                }
                return super.visitMethod(access, name, desc, sig, ex);
            }

            @Override
            public void visitEnd() {
                for (int i = 0; i < STUBS.length; i++) {
                    if (present[i]) continue;
                    added[0] = true;
                    String name = STUBS[i][0], desc = STUBS[i][1];
                    MethodVisitor mv = super.visitMethod(ACC_PUBLIC | ACC_SYNTHETIC, name, desc, null, null);
                    mv.visitCode();
                    mv.visitVarInsn(ALOAD, 0);
                    if (name.equals("equals")) mv.visitVarInsn(ALOAD, 1);
                    mv.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", name, desc, false);
                    mv.visitInsn(name.equals("toString") ? ARETURN : IRETURN);
                    mv.visitMaxs(2, 2);
                    mv.visitEnd();
                }
                super.visitEnd();
            }
        }, 0);
        return added[0] ? cw.toByteArray() : null;
    }
}
