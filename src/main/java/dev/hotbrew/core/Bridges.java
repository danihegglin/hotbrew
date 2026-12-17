package dev.hotbrew.core;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.List;

/**
 * Real classes that expose methods added by a reload to reflection-driven frameworks. A bridge
 * holds the object it stands for and carries copies of the added methods with their annotations,
 * generic signatures and parameter names; each one forwards to the companion. Frameworks that
 * look methods up reflectively (request mappings, event listeners, scheduled jobs) can register
 * the bridge's methods as if they were the class's own.
 */
public final class Bridges implements Opcodes {
    private Bridges() {}

    public static final String TARGET = "hb$target";

    /**
     * @param host       the reloaded class as last compiled (code not needed)
     * @param methods    added instance methods to expose
     * @param name       internal name for the bridge (same package as the host)
     * @param companion  internal name of the companion holding the methods
     */
    public static byte[] generate(ClassNode host, List<MethodNode> methods, String name, String companion) {
        ClassNode b = new ClassNode();
        b.version = host.version;
        b.access = ACC_PUBLIC | ACC_SUPER | ACC_SYNTHETIC;
        b.name = name;
        b.superName = "java/lang/Object";
        b.sourceFile = host.sourceFile;
        b.visibleAnnotations = host.visibleAnnotations;  // class-level mappings, @RestController and so on
        String hostDesc = "L" + host.name + ";";
        b.fields.add(new FieldNode(ACC_PUBLIC | ACC_FINAL, TARGET, hostDesc, null, null));

        MethodNode init = new MethodNode(ACC_PUBLIC, "<init>", "(" + hostDesc + ")V", null, null);
        InsnList il = init.instructions;
        il.add(new VarInsnNode(ALOAD, 0));
        il.add(new MethodInsnNode(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false));
        il.add(new VarInsnNode(ALOAD, 0));
        il.add(new VarInsnNode(ALOAD, 1));
        il.add(new FieldInsnNode(PUTFIELD, name, TARGET, hostDesc));
        il.add(new InsnNode(RETURN));
        b.methods.add(init);

        for (MethodNode m : methods) {
            String[] ex = m.exceptions == null ? null : m.exceptions.toArray(new String[0]);
            int access = (m.access & (ACC_VARARGS | ACC_STRICT)) | ACC_PUBLIC;
            MethodNode c = new MethodNode(access, m.name, m.desc, m.signature, ex);
            c.visibleAnnotations = m.visibleAnnotations;
            c.visibleParameterAnnotations = m.visibleParameterAnnotations;
            c.visibleAnnotableParameterCount = m.visibleAnnotableParameterCount;
            c.visibleTypeAnnotations = m.visibleTypeAnnotations;
            c.parameters = m.parameters;
            InsnList code = c.instructions;
            code.add(new VarInsnNode(ALOAD, 0));
            code.add(new FieldInsnNode(GETFIELD, name, TARGET, hostDesc));
            int slot = 1;
            for (Type t : Type.getArgumentTypes(m.desc)) {
                code.add(new VarInsnNode(t.getOpcode(ILOAD), slot));
                slot += t.getSize();
            }
            code.add(new MethodInsnNode(INVOKESTATIC, companion, m.name, "(" + hostDesc + m.desc.substring(1), false));
            code.add(new InsnNode(Type.getReturnType(m.desc).getOpcode(IRETURN)));
            b.methods.add(c);
        }
        return Rewriter.write(b);
    }
}
