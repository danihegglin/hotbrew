package dev.hotbrew.agent;

import dev.hotbrew.core.Analysis;
import dev.hotbrew.core.Context;
import dev.hotbrew.core.ObjectStubs;
import dev.hotbrew.core.Rewriter;
import dev.hotbrew.rt.ClassState;
import dev.hotbrew.rt.FieldSlot;
import dev.hotbrew.rt.Registry;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.lang.instrument.UnmodifiableClassException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reloads that change a class's shape on a stock JVM: rewrites the new version into a redefinition
 * the JVM accepts plus a companion class, and keeps the bookkeeping the runtime linker reads.
 */
final class Structural {
    private final ReloadEngine engine;
    private final Map<Class<?>, ClassNode> originals = new ConcurrentHashMap<>();
    private final Map<String, ClassState> statesByName = new ConcurrentHashMap<>();
    private final Map<String, String> pendingCompanions = new HashMap<>();
    private final Map<String, Set<String>> prologues = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Boolean>> pendingCompanionMethods = new HashMap<>();
    final Context context = new StructuralContext();
    /** The newest version of each structurally reloaded class, as compiled. */
    private final Map<Class<?>, ClassNode> latest = new ConcurrentHashMap<>();

    Structural(ReloadEngine engine) {
        this.engine = engine;
    }

    // ------------------------------------------------------------------ structural reload

    Set<Class<?>> redefine(Map<Class<?>, byte[]> targets, List<String> failed) {
        captureOriginals(targets.keySet());

        Map<Class<?>, Analysis> analyses = new LinkedHashMap<>();
        Map<Class<?>, byte[]> nextBytes = new LinkedHashMap<>();
        for (Map.Entry<Class<?>, byte[]> e : targets.entrySet()) {
            analyze(e.getKey(), withStubs(e.getKey(), e.getValue()), analyses, nextBytes, failed);
        }
        Set<Class<?>> extra = planPrologues(analyses);
        extra.removeAll(analyses.keySet());
        if (!extra.isEmpty()) {
            captureOriginals(extra);
            for (Map.Entry<Class<?>, byte[]> e : capture(extra).entrySet()) {
                analyze(e.getKey(), e.getValue(), analyses, nextBytes, failed);
            }
        }
        if (analyses.isEmpty()) return Set.of();

        // announce additions before rewriting so classes in this batch can call each other's new members
        pendingCompanions.clear();
        pendingCompanionMethods.clear();
        Map<Class<?>, String> companionNames = new HashMap<>();
        for (Map.Entry<Class<?>, Analysis> e : analyses.entrySet()) {
            Class<?> c = e.getKey();
            Analysis a = e.getValue();
            ClassState st = state(c, a.original);
            String internal = a.next.name;
            String kname = internal + "$$HB$" + (st.version + 1);
            companionNames.put(c, kname);
            if (a.hasAdditions()) {
                Registry.STRUCTURAL.add(internal);
                Map<String, Boolean> cm = new HashMap<>();
                for (Map.Entry<String, MethodNode> m : a.addedMethods.entrySet()) {
                    Registry.ADDED_METHODS.add(m.getKey());
                    if ((m.getValue().access & Opcodes.ACC_ABSTRACT) == 0) {
                        cm.put(m.getKey(), (m.getValue().access & Opcodes.ACC_STATIC) != 0);
                    }
                }
                for (String f : a.addedFields.keySet()) Registry.ADDED_FIELDS.add(f);
                pendingCompanions.put(internal, kname);
                pendingCompanionMethods.put(internal, cm);
            }
        }

        Map<Class<?>, Rewriter.Output> outputs = new LinkedHashMap<>();
        for (Map.Entry<Class<?>, Analysis> e : analyses.entrySet()) {
            Class<?> c = e.getKey();
            ClassState st = Registry.get(c);
            try {
                outputs.put(c, Rewriter.build(nextBytes.get(c), e.getValue(), companionNames.get(c), context,
                        st.initializedStatics));
            } catch (Throwable t) {
                failed.add(c.getName());
                Log.error("cannot rewrite " + c.getName(), t);
            }
        }

        Map<Class<?>, Class<?>> companions = new HashMap<>();
        for (Map.Entry<Class<?>, Rewriter.Output> e : outputs.entrySet()) {
            if (e.getValue().companion == null) continue;
            try {
                companions.put(e.getKey(), defineCompanion(e.getKey(), e.getValue().companion));
            } catch (Throwable t) {
                failed.add(e.getKey().getName());
                Log.error("cannot define companion for " + e.getKey().getName(), t);
            }
        }

        // The bookkeeping has to be in place before the JVM takes the new code, which links against
        // it from its first call. Should the JVM then refuse a class, that class is put back.
        Map<Class<?>, ClassState.Saved> before = new HashMap<>();
        Map<Class<?>, byte[]> hosts = new LinkedHashMap<>();
        for (Map.Entry<Class<?>, Rewriter.Output> e : outputs.entrySet()) {
            Class<?> c = e.getKey();
            if (failed.contains(c.getName())) continue;
            Rewriter.Output o = e.getValue();
            Analysis a = analyses.get(c);
            ClassState st = Registry.get(c);
            Class<?> k = companions.get(c);
            before.put(c, st.save());
            st.install(k, o.companionMethods, o.currentMethods);
            for (FieldNode f : a.addedFields.values()) {
                boolean isStatic = (f.access & Opcodes.ACC_STATIC) != 0;
                FieldSlot slot = st.slot(f.name, f.desc, isStatic);
                if (!isStatic && k != null && o.fieldInitializers.contains(f.name)) {
                    try {
                        Method init = k.getMethod(Rewriter.FIELD_INIT + f.name, c);
                        slot.initializer(MethodHandles.publicLookup().unreflect(init)
                                .asType(MethodType.methodType(Object.class, Object.class)));
                    } catch (ReflectiveOperationException ex) {
                        Log.debug("no initializer for " + f.name + ": " + ex);
                    }
                }
                String key = f.name + " " + f.desc;
                if (isStatic && f.value != null && st.initializedStatics.add(key)) slot.putStatic(f.value);
            }
            st.version++;
            hosts.put(c, o.host);
            dump(a.next.name, o.host);
            if (o.companion != null) dump(o.companionName, o.companion);
        }
        pendingCompanions.clear();
        pendingCompanionMethods.clear();
        Registry.invalidate();

        Set<Class<?>> done = engine.redefineRaw(hosts, failed);
        boolean undone = false;
        for (Map.Entry<Class<?>, ClassState.Saved> e : before.entrySet()) {
            if (done.contains(e.getKey())) continue;
            Registry.get(e.getKey()).restore(e.getValue());
            undone = true;
        }
        if (undone) Registry.invalidate(); // call sites linked in between point at the refused version
        for (Class<?> c : done) latest.put(c, analyses.get(c).next);

        for (Class<?> c : done) {
            Rewriter.Output o = outputs.get(c);
            if (!o.hasClinit) continue;
            ClassState st = Registry.get(c);
            for (FieldNode f : analyses.get(c).addedFields.values()) {
                if ((f.access & Opcodes.ACC_STATIC) != 0) st.initializedStatics.add(f.name + " " + f.desc);
            }
            try {
                st.companion.getMethod(Rewriter.CLINIT).invoke(null);
            } catch (Throwable t) {
                Log.error("static initializer of new fields in " + c.getName() + " failed", t);
            }
        }
        return done;
    }

    private void analyze(Class<?> c, byte[] bytes, Map<Class<?>, Analysis> analyses, Map<Class<?>, byte[]> nextBytes,
                         List<String> failed) {
        ClassNode orig = originals.get(c);
        if (orig == null) {
            failed.add(c.getName());
            return;
        }
        ClassNode next = new ClassNode();
        new ClassReader(bytes).accept(next, 0);
        Analysis a = Analysis.of(orig, next);
        if (!a.problems.isEmpty()) {
            failed.add(c.getName());
            Log.info("Cannot reload " + c.getName() + " on this JVM: " + String.join("; ", a.problems)
                    + ". Run on JetBrains Runtime with -XX:+AllowEnhancedClassRedefinition for full support.");
            return;
        }
        analyses.put(c, a);
        nextBytes.put(c, bytes);
    }

    /**
     * How the newest version of a class differs from what the JVM loaded, for plugins that expose
     * added members to frameworks. Null when the class never changed shape.
     */
    Analysis shape(Class<?> c) {
        ClassNode orig = originals.get(c);
        ClassNode next = latest.get(c);
        return orig == null || next == null ? null : Analysis.of(orig, next);
    }

    /** Defines a class in the package and loader of {@code host}. */
    Class<?> defineNextTo(Class<?> host, byte[] bytes) throws IllegalAccessException {
        return defineCompanion(host, bytes);
    }

    private ClassState state(Class<?> c, ClassNode orig) {
        ClassState st = Registry.get(c);
        if (st != null) return st;
        Map<String, Integer> methods = new HashMap<>();
        for (MethodNode m : orig.methods) methods.put(m.name + " " + m.desc, m.access);
        Map<String, Integer> fields = new HashMap<>();
        for (FieldNode f : orig.fields) fields.put(f.name + " " + f.desc, f.access);
        st = new ClassState(c, methods, fields);
        Registry.put(st);
        statesByName.put(orig.name, st);
        return st;
    }

    /** Current class file bytes of loaded classes, as last defined (without load-time transforms). */
    private Map<Class<?>, byte[]> capture(Collection<Class<?>> classes) {
        Map<Class<?>, byte[]> out = new HashMap<>();
        if (classes.isEmpty()) return out;
        engine.transformer.captured.clear();
        engine.transformer.captureSet = new HashSet<>(classes);
        try {
            engine.inst.retransformClasses(classes.toArray(new Class<?>[0]));
        } catch (UnmodifiableClassException | RuntimeException | LinkageError e) {
            Log.error("cannot read current definition of " + classes, e);
        } finally {
            engine.transformer.captureSet = null;
        }
        for (Class<?> c : classes) {
            byte[] b = engine.transformer.captured.remove(c);
            if (b == null) continue;
            out.put(c, withStubs(c, b));
        }
        return out;
    }

    private byte[] withStubs(Class<?> c, byte[] b) {
        if (engine.config.objectStubs && !engine.isEnhanced()
                && engine.transformer.wasStubbed(c.getName().replace('.', '/'))) {
            byte[] s = ObjectStubs.add(b);
            if (s != null) return s;
        }
        return b;
    }

    private void captureOriginals(Set<Class<?>> classes) {
        List<Class<?>> need = new ArrayList<>();
        for (Class<?> c : classes) if (!originals.containsKey(c)) need.add(c);
        for (Map.Entry<Class<?>, byte[]> e : capture(need).entrySet()) {
            ClassNode cn = new ClassNode();
            new ClassReader(e.getValue()).accept(cn, ClassReader.SKIP_CODE);
            originals.put(e.getKey(), cn);
        }
    }

    /**
     * Code that wasn't recompiled calls a superclass method directly, so when a reloaded class adds
     * an override of an application superclass method, that method gets a prologue that forwards
     * to the override. Returns the superclasses that need (re)definition for this.
     */
    private Set<Class<?>> planPrologues(Map<Class<?>, Analysis> analyses) {
        Set<Class<?>> extra = new LinkedHashSet<>();
        for (Map.Entry<Class<?>, Analysis> e : analyses.entrySet()) {
            for (Map.Entry<String, MethodNode> m : e.getValue().addedMethods.entrySet()) {
                int acc = m.getValue().access;
                if ((acc & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE | Opcodes.ACC_ABSTRACT)) != 0) continue;
                String key = m.getKey();
                Class<?> x = realDeclarer(e.getKey().getSuperclass(), key);
                if (x == null) continue;
                if (!engine.apps().isApp(x.getProtectionDomain())) {
                    Log.debug("override of " + x.getName() + "." + key + " is only seen by recompiled callers");
                    continue;
                }
                String xn = x.getName().replace('.', '/');
                if (prologues.computeIfAbsent(xn, n -> ConcurrentHashMap.newKeySet()).add(key)) {
                    Registry.PROLOGUED.add(xn + "." + key);
                    extra.add(x);
                }
            }
        }
        return extra;
    }

    private static Class<?> realDeclarer(Class<?> start, String key) {
        int sp = key.indexOf(' ');
        String name = key.substring(0, sp);
        String desc = key.substring(sp + 1);
        for (Class<?> x = start; x != null; x = x.getSuperclass()) {
            ClassState st = Registry.get(x);
            if (st != null) {
                Integer acc = st.originalMethods.get(key);
                if (acc != null && (acc & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0) {
                    return (acc & Opcodes.ACC_ABSTRACT) != 0 ? null : x;
                }
                continue;
            }
            for (Method m : x.getDeclaredMethods()) {
                if (!m.getName().equals(name) || java.lang.reflect.Modifier.isStatic(m.getModifiers())
                        || java.lang.reflect.Modifier.isPrivate(m.getModifiers())) continue;
                if (org.objectweb.asm.Type.getMethodDescriptor(m).equals(desc)) {
                    return java.lang.reflect.Modifier.isAbstract(m.getModifiers()) ? null : x;
                }
            }
        }
        return null;
    }

    private Class<?> defineCompanion(Class<?> host, byte[] bytes) throws IllegalAccessException {
        Module agent = ReloadEngine.class.getModule();
        Module target = host.getModule();
        if (target.isNamed() && !target.isOpen(host.getPackageName(), agent)) {
            engine.inst.redefineModule(target, Set.of(), Map.of(), Map.of(host.getPackageName(), Set.of(agent)), Set.of(), Map.of());
        }
        return MethodHandles.privateLookupIn(host, MethodHandles.lookup()).defineClass(bytes);
    }

    private static void dump(String internalName, byte[] bytes) {
        String dir = System.getProperty("hotbrew.dump");
        if (dir == null) return;
        try {
            Path p = Path.of(dir, internalName + ".class");
            Files.createDirectories(p.getParent());
            Files.write(p, bytes);
        } catch (IOException e) {
            Log.debug("cannot dump " + internalName + ": " + e);
        }
    }

    private final class StructuralContext implements Context {
        @Override public boolean isApp(String internalName) {
            return engine.apps().isApp(internalName) || statesByName.containsKey(internalName);
        }

        @Override public boolean isAddedMethod(String key) { return Registry.ADDED_METHODS.contains(key); }

        @Override public boolean isAddedField(String key) { return Registry.ADDED_FIELDS.contains(key); }

        @Override public boolean isStructural(String internalName) { return Registry.STRUCTURAL.contains(internalName); }

        @Override public Set<String> originalNestMembers(String internalName) {
            ClassState st = statesByName.get(internalName);
            ClassNode cn = st == null ? null : originals.get(st.clazz);
            return cn == null || cn.nestMembers == null ? Set.of() : new HashSet<>(cn.nestMembers);
        }

        @Override public Set<String> prologueKeys(String internalName) {
            return prologues.getOrDefault(internalName, Set.of());
        }

        @Override public String companionOf(String owner, String key) {
            Map<String, Boolean> pending = pendingCompanionMethods.get(owner);
            if (pending != null) return pending.containsKey(key) ? pendingCompanions.get(owner) : null;
            ClassState st = statesByName.get(owner);
            if (st == null || st.companion == null || !st.companionMethods.containsKey(key)) return null;
            return st.companion.getName().replace('.', '/');
        }
    }
}
