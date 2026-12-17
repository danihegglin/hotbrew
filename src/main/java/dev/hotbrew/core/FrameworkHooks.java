package dev.hotbrew.core;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.util.HashMap;
import java.util.Map;

/** Load-time hooks into framework classes, so plugins can find the objects they need to refresh. */
public final class FrameworkHooks {
    private FrameworkHooks() {}

    /** Where to report {@code this}: method name, descriptor (null for any), hook kind. */
    private record Hook(String method, String desc, String kind) {}

    private static final Map<String, Hook> HOOKS = new HashMap<>();
    static {
        HOOKS.put("org/springframework/context/support/AbstractApplicationContext",
                new Hook("finishRefresh", "()V", "spring.context"));
        HOOKS.put("org/springframework/orm/jpa/AbstractEntityManagerFactoryBean",
                new Hook("afterPropertiesSet", "()V", "spring.emf"));
        HOOKS.put("com/fasterxml/jackson/databind/ObjectMapper", new Hook("<init>", null, "jackson.mapper"));
        HOOKS.put("tools/jackson/databind/ObjectMapper", new Hook("<init>", null, "jackson.mapper"));
        HOOKS.put("org/apache/catalina/loader/WebappClassLoaderBase", new Hook("start", "()V", "tomcat.loader"));
        HOOKS.put("org/apache/catalina/core/StandardContext", new Hook("startInternal", "()V", "tomcat.context"));
    }

    /** True for the few class names that get a hook. Called for every loaded class, so it's one map lookup. */
    public static boolean wants(String internalName) { return HOOKS.containsKey(internalName); }

    /** Adds a call reporting {@code this} at every normal return of the hooked method. */
    public static byte[] apply(String internalName, byte[] bytes) {
        Hook hook = HOOKS.get(internalName);
        if (hook == null) return null;
        ClassReader cr = new ClassReader(bytes);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                if (!name.equals(hook.method) || (hook.desc != null && !desc.equals(hook.desc))
                        || (access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) != 0) return mv;
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.RETURN) {
                            super.visitVarInsn(Opcodes.ALOAD, 0);
                            super.visitLdcInsn(hook.kind);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "dev/hotbrew/rt/Hooks", "fire",
                                    "(Ljava/lang/Object;Ljava/lang/String;)V", false);
                        }
                        super.visitInsn(opcode);
                    }
                };
            }
        }, 0);
        return cw.toByteArray();
    }
}
