package dev.hotbrew.core;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Load-time hooks into framework classes, so plugins can find the objects they need to refresh. */
public final class FrameworkHooks implements Opcodes {
    private FrameworkHooks() {}

    public static final String SPRING_CONTEXT = "org/springframework/context/support/AbstractApplicationContext";

    /** True for the (few) class names that get a hook. Called for every class, so it's a cheap check. */
    public static boolean wants(String internalName) {
        return internalName.length() == SPRING_CONTEXT.length() && internalName.equals(SPRING_CONTEXT);
    }

    public static byte[] apply(String internalName, byte[] bytes) {
        if (!internalName.equals(SPRING_CONTEXT)) return null;
        ClassReader cr = new ClassReader(bytes);
        ClassWriter cw = new ClassWriter(cr, 0);
        cr.accept(new ClassVisitor(ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                if (!name.equals("finishRefresh") || !desc.equals("()V")) return mv;
                return new MethodVisitor(ASM9, mv) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        super.visitVarInsn(ALOAD, 0);
                        super.visitMethodInsn(INVOKESTATIC, "dev/hotbrew/rt/Hooks", "springContext", "(Ljava/lang/Object;)V", false);
                    }
                };
            }
        }, 0);
        return cw.toByteArray();
    }
}
