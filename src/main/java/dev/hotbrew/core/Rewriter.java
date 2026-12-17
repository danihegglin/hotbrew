package dev.hotbrew.core;

import dev.hotbrew.rt.HB;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Turns a new version of a class into (a) bytes the JVM accepts as a redefinition of the class as
 * first loaded and (b) a companion class holding everything the JVM can't add in place.
 */
public final class Rewriter implements Opcodes {
    private Rewriter() {}

    static final Handle BSM = new Handle(H_INVOKESTATIC, "dev/hotbrew/rt/HB", "bsm", HB.BSM_DESC, false);
    static final Handle OVERRIDE_BSM = new Handle(H_INVOKESTATIC, "dev/hotbrew/rt/HB", "overrideBsm", HB.OVERRIDE_DESC, false);
    static final String PROLOGUE = "hb$override";
    public static final String CLINIT = "__hb_clinit";

    enum Mode { HOST, COMPANION, CLINIT, FOREIGN }

    public static final class Output {
        public byte[] host;
        public byte[] companion;
        public String companionName;
        /** Added concrete methods placed in the companion, mapped to true when static. */
        public final Map<String, Boolean> companionMethods = new LinkedHashMap<>();
        public Set<String> currentMethods = new HashSet<>();
        public boolean hasClinit;
        /** Added instance fields whose initializer got extracted into the companion. */
        public final Set<String> fieldInitializers = new HashSet<>();
    }

    public static final String FIELD_INIT = "__hb_init$";

    /** Per-class rewrite state. */
    private static final class Job {
        final Analysis a;
        final String host;
        final String companionName;
        final Context ctx;
        final Set<String> initializedStatics;
        final Map<String, MethodNode> origMethods = new HashMap<>();
        final Set<String> origFields = new HashSet<>();
        final Set<String> needCopies = new HashSet<>();
        final Set<String> companionKeys = new HashSet<>();

        Job(Analysis a, String companionName, Context ctx, Set<String> initializedStatics) {
            this.a = a;
            this.host = a.next.name;
            this.companionName = companionName;
            this.ctx = ctx;
            this.initializedStatics = initializedStatics;
            for (MethodNode m : a.original.methods) origMethods.put(Keys.of(m), m);
            for (FieldNode f : a.original.fields) origFields.add(Keys.of(f));
            for (Map.Entry<String, MethodNode> e : a.addedMethods.entrySet()) {
                if ((e.getValue().access & ACC_ABSTRACT) == 0) companionKeys.add(e.getKey());
            }
        }
    }

    /**
     * @param nextBytes          the new class file
     * @param a                  analysis of {@code nextBytes} against the original
     * @param companionName      internal name for this version's companion
     * @param initializedStatics keys of added static fields already initialized by an earlier version
     */
    public static Output build(byte[] nextBytes, Analysis a, String companionName, Context ctx, Set<String> initializedStatics) {
        Job job = new Job(a, companionName, ctx, initializedStatics);
        Output out = new Output();
        out.companionName = companionName;
        for (MethodNode m : a.next.methods) out.currentMethods.add(Keys.of(m));
        out.host = buildHost(job);

        ClassNode fresh = new ClassNode();
        new ClassReader(nextBytes).accept(fresh, 0);
        ClassNode k = buildCompanion(job, fresh, out);
        if (k != null) out.companion = write(k);
        return out;
    }

    // ------------------------------------------------------------------------------------ host

    private static byte[] buildHost(Job job) {
        ClassNode orig = job.a.original;
        ClassNode next = job.a.next;
        boolean isInterface = (orig.access & ACC_INTERFACE) != 0;
        ClassNode out = new ClassNode();
        out.version = next.version;
        out.access = orig.access;
        out.name = next.name;
        out.signature = next.signature;
        out.superName = orig.superName;
        out.interfaces = orig.interfaces;
        out.sourceFile = next.sourceFile;
        out.sourceDebug = next.sourceDebug;
        out.outerClass = next.outerClass;
        out.outerMethod = next.outerMethod;
        out.outerMethodDesc = next.outerMethodDesc;
        out.visibleAnnotations = next.visibleAnnotations;
        out.invisibleAnnotations = next.invisibleAnnotations;
        out.visibleTypeAnnotations = next.visibleTypeAnnotations;
        out.invisibleTypeAnnotations = next.invisibleTypeAnnotations;
        out.innerClasses = next.innerClasses;
        // the JVM refuses redefinitions that touch these, so keep them as first loaded
        out.nestHostClass = orig.nestHostClass;
        out.nestMembers = orig.nestMembers;
        out.permittedSubclasses = orig.permittedSubclasses;
        out.recordComponents = orig.recordComponents;

        Map<String, FieldNode> nextFields = new HashMap<>();
        for (FieldNode f : next.fields) nextFields.put(Keys.of(f), f);
        for (FieldNode o : orig.fields) {
            FieldNode n = nextFields.get(Keys.of(o));
            FieldNode f = new FieldNode(o.access, o.name, o.desc, n != null ? n.signature : o.signature, o.value);
            if (n != null) {
                f.visibleAnnotations = n.visibleAnnotations;
                f.invisibleAnnotations = n.invisibleAnnotations;
                f.visibleTypeAnnotations = n.visibleTypeAnnotations;
                f.invisibleTypeAnnotations = n.invisibleTypeAnnotations;
            } else {
                f.visibleAnnotations = o.visibleAnnotations;
                f.invisibleAnnotations = o.invisibleAnnotations;
            }
            out.fields.add(f);
        }

        Map<String, MethodNode> nextMethods = new HashMap<>();
        for (MethodNode m : next.methods) nextMethods.put(Keys.of(m), m);
        Set<String> prologues = job.ctx.prologueKeys(next.name);
        for (MethodNode o : orig.methods) {
            String key = Keys.of(o);
            MethodNode n = nextMethods.get(key);
            boolean oAbstract = (o.access & ACC_ABSTRACT) != 0;
            if (n != null && Analysis.isStatic(n.access) == Analysis.isStatic(o.access)
                    && (n.access & ACC_ABSTRACT) == (o.access & ACC_ABSTRACT)) {
                n.access = o.access;
                if (!oAbstract && (o.access & ACC_NATIVE) == 0) {
                    rewriteBody(n, Mode.HOST, job);
                    if (prologues.contains(key)) addPrologue(n, out.name);
                }
                out.methods.add(n);
            } else {
                out.methods.add(stub(o, out.name, orig.superName, isInterface));
            }
        }
        return write(out);
    }

    /**
     * Inserts, at the start of an instance method, a check that sends calls on receivers whose class
     * overrides the method through a companion to that override.
     */
    static void addPrologue(MethodNode m, String owner) {
        AbstractInsnNode first = skipMeta(m.instructions.getFirst());
        if (first instanceof VarInsnNode && first.getNext() instanceof InvokeDynamicInsnNode d && d.name.equals(PROLOGUE)) {
            return; // already there
        }
        InsnList il = new InsnList();
        org.objectweb.asm.tree.LabelNode cont = new org.objectweb.asm.tree.LabelNode();
        il.add(new VarInsnNode(ALOAD, 0));
        il.add(new InvokeDynamicInsnNode(PROLOGUE, "(L" + owner + ";)Ljava/lang/invoke/MethodHandle;", OVERRIDE_BSM,
                Type.getObjectType(owner), m.name, m.desc));
        il.add(new InsnNode(DUP));
        il.add(new org.objectweb.asm.tree.JumpInsnNode(IFNULL, cont));
        il.add(new VarInsnNode(ALOAD, 0));
        int slot = 1;
        java.util.List<Object> locals = new java.util.ArrayList<>();
        locals.add(owner);
        for (Type t : Type.getArgumentTypes(m.desc)) {
            il.add(new VarInsnNode(t.getOpcode(ILOAD), slot));
            slot += t.getSize();
            locals.add(frameType(t));
        }
        il.add(new MethodInsnNode(INVOKEVIRTUAL, "java/lang/invoke/MethodHandle", "invokeExact",
                "(L" + owner + ";" + m.desc.substring(1), false));
        il.add(new InsnNode(Type.getReturnType(m.desc).getOpcode(IRETURN)));
        il.add(cont);
        il.add(new org.objectweb.asm.tree.FrameNode(F_FULL, locals.size(), locals.toArray(), 1,
                new Object[] {"java/lang/invoke/MethodHandle"}));
        il.add(new InsnNode(POP));
        m.instructions.insert(il);
    }

    private static Object frameType(Type t) {
        switch (t.getSort()) {
            case Type.BOOLEAN: case Type.BYTE: case Type.CHAR: case Type.SHORT: case Type.INT: return INTEGER;
            case Type.LONG: return LONG;
            case Type.DOUBLE: return DOUBLE;
            case Type.FLOAT: return FLOAT;
            case Type.ARRAY: return t.getDescriptor();
            default: return t.getInternalName();
        }
    }

    private static MethodNode stub(MethodNode o, String owner, String superName, boolean isInterface) {
        String[] ex = o.exceptions == null ? null : o.exceptions.toArray(new String[0]);
        MethodNode s = new MethodNode(o.access, o.name, o.desc, o.signature, ex);
        if ((o.access & (ACC_ABSTRACT | ACC_NATIVE)) != 0) return s;
        InsnList il = s.instructions;
        boolean isStatic = (o.access & ACC_STATIC) != 0;
        if (o.name.equals("<clinit>")) {
            il.add(new InsnNode(RETURN));
        } else if (!isStatic && !isInterface && !o.name.equals("<init>") && (o.access & ACC_PRIVATE) == 0 && superName != null) {
            // removing an override means inheriting the superclass's version again
            il.add(new VarInsnNode(ALOAD, 0));
            int slot = 1;
            for (Type t : Type.getArgumentTypes(o.desc)) {
                il.add(new VarInsnNode(t.getOpcode(ILOAD), slot));
                slot += t.getSize();
            }
            il.add(new MethodInsnNode(INVOKESPECIAL, superName, o.name, o.desc, false));
            il.add(new InsnNode(Type.getReturnType(o.desc).getOpcode(IRETURN)));
        } else {
            il.add(new TypeInsnNode(NEW, "java/lang/NoSuchMethodError"));
            il.add(new InsnNode(DUP));
            il.add(new LdcInsnNode("HotBrew: " + owner.replace('/', '.') + "." + o.name + o.desc + " was removed"));
            il.add(new MethodInsnNode(INVOKESPECIAL, "java/lang/NoSuchMethodError", "<init>", "(Ljava/lang/String;)V", false));
            il.add(new InsnNode(ATHROW));
        }
        return s;
    }

    // ------------------------------------------------------------------------------- companion

    private static ClassNode buildCompanion(Job job, ClassNode fresh, Output out) {
        Map<String, MethodNode> freshMethods = new HashMap<>();
        for (MethodNode m : fresh.methods) freshMethods.put(Keys.of(m), m);

        ClassNode k = new ClassNode();
        k.version = fresh.version;
        k.access = ACC_PUBLIC | ACC_FINAL | ACC_SUPER | ACC_SYNTHETIC;
        k.name = job.companionName;
        k.superName = "java/lang/Object";
        k.sourceFile = fresh.sourceFile;

        for (String key : job.companionKeys) {
            MethodNode m = freshMethods.get(key);
            boolean wasStatic = Analysis.isStatic(m.access);
            toStatic(m, job.host);
            rewriteBody(m, Mode.COMPANION, job);
            k.methods.add(m);
            out.companionMethods.put(key, wasStatic);
        }

        // private methods referenced by method handles from companion code (lambda bodies, method refs)
        Set<String> copied = new HashSet<>();
        ArrayDeque<String> todo = new ArrayDeque<>(job.needCopies);
        while (!todo.isEmpty()) {
            String key = todo.poll();
            if (!copied.add(key) || job.companionKeys.contains(key)) continue;
            MethodNode m = freshMethods.get(key);
            if (m == null) continue;
            toStatic(m, job.host);
            int before = job.needCopies.size();
            rewriteBody(m, Mode.COMPANION, job);
            k.methods.add(m);
            if (job.needCopies.size() != before) todo.addAll(job.needCopies);
        }

        for (FieldNode f : job.a.addedFields.values()) {
            if (Analysis.isStatic(f.access)) continue;
            MethodNode init = extractInitializer(fresh, job.host, f);
            if (init == null) continue;
            rewriteBody(init, Mode.COMPANION, job);
            k.methods.add(init);
            out.fieldInitializers.add(f.name);
        }

        boolean needsClinit = false;
        for (FieldNode f : job.a.addedFields.values()) {
            if (Analysis.isStatic(f.access) && f.value == null && !job.initializedStatics.contains(Keys.of(f))) {
                needsClinit = true;
            }
        }
        MethodNode clinit = freshMethods.get("<clinit> ()V");
        if (needsClinit && clinit != null) {
            clinit.name = CLINIT;
            clinit.access = ACC_PUBLIC | ACC_STATIC;
            rewriteBody(clinit, Mode.CLINIT, job);
            k.methods.add(clinit);
            out.hasClinit = true;
        }
        return k.methods.isEmpty() ? null : k;
    }

    /**
     * Pulls the initializer expression of an added instance field out of a constructor, so objects
     * created before the field existed can get the declared initial value instead of null or 0.
     * Only straight-line initializers are taken (no branches or locals besides this).
     */
    static MethodNode extractInitializer(ClassNode cn, String host, FieldNode f) {
        for (MethodNode ctor : cn.methods) {
            if (!ctor.name.equals("<init>")) continue;
            AbstractInsnNode p = ctor.instructions.getFirst();
            // skip to the superclass constructor call; this(...) delegation means no initializers here
            boolean found = false;
            for (; p != null; p = p.getNext()) {
                if (p instanceof MethodInsnNode mi && mi.getOpcode() == INVOKESPECIAL && mi.name.equals("<init>")) {
                    if (mi.owner.equals(cn.superName)) { found = true; p = p.getNext(); break; }
                    if (mi.owner.equals(host)) break;
                }
            }
            if (!found) continue;
            while (p != null) {
                p = skipMeta(p);
                if (!(p instanceof VarInsnNode v) || v.getOpcode() != ALOAD || v.var != 0) break;
                AbstractInsnNode start = p.getNext();
                AbstractInsnNode q = start;
                boolean simple = true;
                while (q != null && !(q instanceof FieldInsnNode fi && fi.getOpcode() == PUTFIELD && fi.owner.equals(host))) {
                    int t = q.getType();
                    if (t == AbstractInsnNode.JUMP_INSN || t == AbstractInsnNode.TABLESWITCH_INSN
                            || t == AbstractInsnNode.LOOKUPSWITCH_INSN || t == AbstractInsnNode.FRAME
                            || t == AbstractInsnNode.IINC_INSN
                            || (q instanceof VarInsnNode vi && (vi.var != 0 || vi.getOpcode() != ALOAD))) {
                        simple = false;
                    }
                    q = q.getNext();
                }
                if (q == null) break;
                FieldInsnNode put = (FieldInsnNode) q;
                if (put.name.equals(f.name) && put.desc.equals(f.desc)) {
                    if (!simple) return null;
                    MethodNode m = new MethodNode(ACC_PUBLIC | ACC_STATIC | ACC_SYNTHETIC, FIELD_INIT + f.name,
                            "(L" + host + ";)" + f.desc, null, null);
                    Map<org.objectweb.asm.tree.LabelNode, org.objectweb.asm.tree.LabelNode> labels = new HashMap<>();
                    for (AbstractInsnNode x = start; x != put; x = x.getNext()) {
                        if (x.getType() == AbstractInsnNode.LABEL || x.getType() == AbstractInsnNode.LINE) continue;
                        m.instructions.add(x.clone(labels));
                    }
                    m.instructions.add(new InsnNode(Type.getType(f.desc).getOpcode(IRETURN)));
                    return m;
                }
                if (!simple) break; // can't tell where the next statement starts
                p = put.getNext();
            }
        }
        return null;
    }

    private static AbstractInsnNode skipMeta(AbstractInsnNode p) {
        while (p != null && (p.getType() == AbstractInsnNode.LABEL || p.getType() == AbstractInsnNode.LINE)) p = p.getNext();
        return p;
    }

    private static void toStatic(MethodNode m, String host) {
        if (!Analysis.isStatic(m.access)) m.desc = "(L" + host + ";" + m.desc.substring(1);
        m.access = (m.access & (ACC_VARARGS | ACC_SYNTHETIC | ACC_BRIDGE | ACC_STRICT)) | ACC_PUBLIC | ACC_STATIC;
        m.signature = null;
        m.visibleAnnotations = null;
        m.invisibleAnnotations = null;
        m.visibleTypeAnnotations = null;
        m.invisibleTypeAnnotations = null;
        m.visibleParameterAnnotations = null;
        m.invisibleParameterAnnotations = null;
        m.visibleAnnotableParameterCount = 0;
        m.invisibleAnnotableParameterCount = 0;
        m.parameters = null;
        m.annotationDefault = null;
    }

    // --------------------------------------------------------------------------------- foreign

    /**
     * Rewrites a class loaded after a structural reload so that it can see added members.
     * Returns null when nothing needed changing.
     */
    public static byte[] rewriteForeign(byte[] bytes, Context ctx) {
        ClassNode cn = new ClassNode();
        new ClassReader(bytes).accept(cn, 0);
        String strippedHost = null;
        if (cn.nestHostClass != null && ctx.isStructural(cn.nestHostClass)
                && !ctx.originalNestMembers(cn.nestHostClass).contains(cn.name)) {
            // a nested class added after its host was loaded: the JVM won't accept it as a nestmate
            strippedHost = cn.nestHostClass;
            cn.nestHostClass = null;
            if ((cn.access & ACC_INTERFACE) == 0) {
                for (MethodNode m : cn.methods) m.access &= ~ACC_PRIVATE;
                for (FieldNode f : cn.fields) f.access &= ~ACC_PRIVATE;
            }
        }
        boolean changed = strippedHost != null;
        Foreign f = new Foreign(cn.name, strippedHost, ctx);
        for (MethodNode m : cn.methods) {
            if (m.instructions.size() > 0) changed |= rewriteForeignBody(m, f);
        }
        return changed ? write(cn) : null;
    }

    private record Foreign(String self, String strippedHost, Context ctx) {}

    private static boolean rewriteForeignBody(MethodNode m, Foreign f) {
        boolean changed = false;
        for (AbstractInsnNode insn : m.instructions.toArray()) {
            if (insn instanceof FieldInsnNode fi) {
                if (fi.owner.startsWith("[")) continue;
                boolean indy = fi.owner.equals(f.strippedHost)
                        || (f.ctx.isAddedField(Keys.of(fi.name, fi.desc)) && f.ctx.isApp(fi.owner));
                if (indy) {
                    m.instructions.set(fi, fieldIndy(fi, f.self));
                    changed = true;
                }
            } else if (insn instanceof MethodInsnNode mi) {
                if (mi.owner.startsWith("[") || mi.name.startsWith("<")) continue;
                boolean indy = mi.owner.equals(f.strippedHost)
                        || (f.ctx.isAddedMethod(Keys.of(mi.name, mi.desc)) && f.ctx.isApp(mi.owner));
                if (indy) {
                    m.instructions.set(mi, methodIndy(mi, f.self));
                    changed = true;
                }
            } else if (insn instanceof InvokeDynamicInsnNode di) {
                for (int i = 0; i < di.bsmArgs.length; i++) {
                    if (di.bsmArgs[i] instanceof Handle h && isMethodHandle(h)) {
                        String k = f.ctx.companionOf(h.getOwner(), Keys.of(h.getName(), h.getDesc()));
                        if (k != null) {
                            di.bsmArgs[i] = staticHandle(h, k);
                            changed = true;
                        }
                    }
                }
            }
        }
        return changed;
    }

    // ------------------------------------------------------------------------------ rewriting

    private static void rewriteBody(MethodNode m, Mode mode, Job job) {
        String host = job.host;
        for (AbstractInsnNode insn : m.instructions.toArray()) {
            if (insn instanceof FieldInsnNode fi) {
                if (fi.owner.startsWith("[")) continue;
                String key = Keys.of(fi.name, fi.desc);
                if (mode == Mode.CLINIT && fi.getOpcode() == PUTSTATIC && fi.owner.equals(host)) {
                    if (job.origFields.contains(key) || job.initializedStatics.contains(key)
                            || !job.a.addedFields.containsKey(key)) {
                        int size = Type.getType(fi.desc).getSize();
                        m.instructions.set(fi, new InsnNode(size == 2 ? POP2 : POP));
                        continue;
                    }
                }
                if (needsIndy(mode, job, fi.owner, key, true, fi.getOpcode())) {
                    m.instructions.set(fi, fieldIndy(fi, host));
                }
            } else if (insn instanceof MethodInsnNode mi) {
                if (mi.owner.startsWith("[") || mi.name.startsWith("<")) continue;
                String key = Keys.of(mi.name, mi.desc);
                if (needsIndy(mode, job, mi.owner, key, false, mi.getOpcode())) {
                    m.instructions.set(mi, methodIndy(mi, host));
                }
            } else if (insn instanceof InvokeDynamicInsnNode di) {
                for (int i = 0; i < di.bsmArgs.length; i++) {
                    if (di.bsmArgs[i] instanceof Handle h && isMethodHandle(h)) {
                        di.bsmArgs[i] = fixHandle(h, mode, job);
                    }
                }
            }
        }
    }

    private static boolean needsIndy(Mode mode, Job job, String owner, String key, boolean field, int opcode) {
        Context ctx = job.ctx;
        if (mode == Mode.HOST) {
            if (owner.equals(job.host)) {
                return field ? !job.origFields.contains(key) : !job.origMethods.containsKey(key)
                        || job.a.addedMethods.containsKey(key);
            }
            return ctx.isApp(owner) && (field ? ctx.isAddedField(key) : ctx.isAddedMethod(key));
        }
        // companion code is a different class: anything private, protected or added must be linked
        if (owner.equals(job.host) || opcode == INVOKESPECIAL) return true;
        return ctx.isApp(owner);
    }

    private static Object fixHandle(Handle h, Mode mode, Job job) {
        String key = Keys.of(h.getName(), h.getDesc());
        if (h.getOwner().equals(job.host)) {
            if (job.companionKeys.contains(key)) return staticHandle(h, job.companionName);
            MethodNode o = job.origMethods.get(key);
            if (mode != Mode.HOST && o != null && (o.access & ACC_PRIVATE) != 0) {
                job.needCopies.add(key);
                return staticHandle(h, job.companionName);
            }
            return h;
        }
        String k = job.ctx.companionOf(h.getOwner(), key);
        return k != null ? staticHandle(h, k) : h;
    }

    private static boolean isMethodHandle(Handle h) {
        int t = h.getTag();
        return t == H_INVOKEVIRTUAL || t == H_INVOKESTATIC || t == H_INVOKESPECIAL || t == H_INVOKEINTERFACE;
    }

    private static Handle staticHandle(Handle h, String companion) {
        String desc = h.getTag() == H_INVOKESTATIC ? h.getDesc() : "(L" + h.getOwner() + ";" + h.getDesc().substring(1);
        return new Handle(H_INVOKESTATIC, companion, h.getName(), desc, false);
    }

    private static InvokeDynamicInsnNode fieldIndy(FieldInsnNode fi, String host) {
        int kind;
        String callDesc;
        switch (fi.getOpcode()) {
            case GETFIELD -> { kind = HB.GETFIELD; callDesc = "(L" + fi.owner + ";)" + fi.desc; }
            case PUTFIELD -> { kind = HB.PUTFIELD; callDesc = "(L" + fi.owner + ";" + fi.desc + ")V"; }
            case GETSTATIC -> { kind = HB.GETSTATIC; callDesc = "()" + fi.desc; }
            default -> { kind = HB.PUTSTATIC; callDesc = "(" + fi.desc + ")V"; }
        }
        return new InvokeDynamicInsnNode(fi.name, callDesc, BSM,
                kind, Type.getObjectType(fi.owner), fi.name, fi.desc, Type.getObjectType(host));
    }

    private static InvokeDynamicInsnNode methodIndy(MethodInsnNode mi, String host) {
        int kind;
        String callDesc;
        switch (mi.getOpcode()) {
            case INVOKESTATIC -> { kind = HB.STATIC; callDesc = mi.desc; }
            case INVOKESPECIAL -> { kind = HB.SPECIAL; callDesc = "(L" + mi.owner + ";" + mi.desc.substring(1); }
            default -> { kind = HB.VIRTUAL; callDesc = "(L" + mi.owner + ";" + mi.desc.substring(1); }
        }
        return new InvokeDynamicInsnNode(mi.name, callDesc, BSM,
                kind, Type.getObjectType(mi.owner), mi.name, mi.desc, Type.getObjectType(host));
    }

    static byte[] write(ClassNode cn) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cn.accept(cw);
        return cw.toByteArray();
    }
}
