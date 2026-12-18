package dev.hotbrew.rt;

import java.lang.invoke.CallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodHandles.Lookup;
import java.lang.invoke.MethodType;
import java.lang.invoke.MutableCallSite;
import java.lang.invoke.SwitchPoint;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;

/**
 * invokedynamic bootstrap for rewritten application code. Member accesses that might target
 * something the JVM can't see (a method or field added during a reload, or a private member
 * reached from a companion class) are compiled to call sites linked here. Once linked, a site is
 * a direct method handle guarded by a {@link SwitchPoint}, so the JIT inlines it like a normal
 * call; any later reload invalidates the switch point and the site re-resolves.
 */
public final class HB {
    private HB() {}

    public static final int GETFIELD = 1, PUTFIELD = 2, GETSTATIC = 3, PUTSTATIC = 4,
            VIRTUAL = 5, STATIC = 6, SPECIAL = 7;

    public static final String BSM_DESC = "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;"
            + "Ljava/lang/invoke/MethodType;ILjava/lang/Class;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Class;)"
            + "Ljava/lang/invoke/CallSite;";

    private static final int MAX_POLYMORPHISM = 8;

    public static final String OVERRIDE_DESC = "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;"
            + "Ljava/lang/invoke/MethodType;Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;)"
            + "Ljava/lang/invoke/CallSite;";

    /** Set right before a super call into a method that has an override prologue. */
    private static final ThreadLocal<boolean[]> BYPASS = ThreadLocal.withInitial(() -> new boolean[1]);

    static void setBypass() { BYPASS.get()[0] = true; }

    static boolean consumeBypass() {
        boolean[] b = BYPASS.get();
        boolean v = b[0];
        b[0] = false;
        return v;
    }

    /**
     * Bootstrap for the prologue placed in a method that a reloaded subclass now overrides through
     * its companion. Type (Host)MethodHandle: returns the override for the receiver, or null to run
     * the original body. Code that wasn't recompiled still calls the superclass method directly, so
     * this is how it reaches the new override.
     */
    public static CallSite overrideBsm(Lookup caller, String indyName, MethodType type, Class<?> host,
                                       String member, String desc) {
        return new OverrideSite(caller, type, host, member, desc);
    }

    static final class OverrideSite extends MutableCallSite {
        final Lookup caller;
        final Class<?> host;
        final String key;
        final String member;
        final String desc;
        final MethodHandle base;
        final MethodHandle fastNull;
        private SwitchPoint sp;
        private MethodHandle chain;
        private int depth;

        OverrideSite(Lookup caller, MethodType type, Class<?> host, String member, String desc) {
            super(type);
            this.caller = caller;
            this.host = host;
            this.member = member;
            this.desc = desc;
            this.key = member + " " + desc;
            this.base = RELINK_OVERRIDE.bindTo(this).asType(type);
            this.fastNull = MethodHandles.dropArguments(MethodHandles.constant(MethodHandle.class, null), 0, type.parameterType(0));
            setTarget(withFastPath(base));
        }

        private MethodHandle withFastPath(MethodHandle slow) {
            MethodHandle test = CLASS_IS.bindTo(host).asType(MethodType.methodType(boolean.class, type().parameterType(0)));
            return MethodHandles.guardWithTest(test, fastNull, slow);
        }

        synchronized MethodHandle relink(Object receiver) throws ReflectiveOperationException {
            SwitchPoint current = Registry.switchPoint();
            Class<?> rc = receiver.getClass();
            MethodHandle found = find(rc);
            MethodHandle result = MethodHandles.constant(MethodHandle.class, found);
            result = MethodHandles.guardWithTest(CONSUME_BYPASS, MethodHandles.constant(MethodHandle.class, null), result);
            result = MethodHandles.dropArguments(result, 0, type().parameterType(0));
            if (sp != current) {
                sp = current;
                chain = base;
                depth = 0;
            }
            if (depth < MAX_POLYMORPHISM) {
                depth++;
                MethodHandle test = CLASS_IS.bindTo(rc).asType(MethodType.methodType(boolean.class, type().parameterType(0)));
                chain = MethodHandles.guardWithTest(test, result, chain);
                setTarget(withFastPath(current.guardWithTest(chain, base)));
            }
            return consumeBypass() ? null : found;
        }

        private MethodHandle find(Class<?> rc) throws ReflectiveOperationException {
            MethodType mt = MethodType.fromMethodDescriptorString(desc, host.getClassLoader());
            for (Class<?> x = rc; x != null && x != host; x = x.getSuperclass()) {
                ClassState st = Registry.get(x);
                if (st != null) {
                    if (Boolean.FALSE.equals(st.companionMethods.get(key))) {
                        Class<?> k = st.companion;
                        MethodHandle h = Resolver.lookupIn(k, caller).findStatic(k, member, mt.insertParameterTypes(0, x));
                        return h.asType(mt.insertParameterTypes(0, host));
                    }
                    Integer acc = st.originalMethods.get(key);
                    if (acc != null && !Modifier.isStatic(acc)) return null; // a real override handles it
                } else if (Resolver.declaresConcrete(x, member, mt)) {
                    return null;
                }
            }
            return null;
        }
    }

    public static CallSite bsm(Lookup caller, String indyName, MethodType type, int kind,
                               Class<?> owner, String member, String desc, Class<?> host) {
        return new Site(caller, type, kind, owner, member, desc, host);
    }

    static final class Site extends MutableCallSite {
        final Lookup caller;
        final int kind;
        final Class<?> owner;
        final String member;
        final String desc;
        final Class<?> host;
        final MethodHandle base;
        private SwitchPoint sp;
        private MethodHandle chain;
        private int depth;

        Site(Lookup caller, MethodType type, int kind, Class<?> owner, String member, String desc, Class<?> host) {
            super(type);
            this.caller = caller;
            this.kind = kind;
            this.owner = owner;
            this.member = member;
            this.desc = desc;
            this.host = host;
            this.base = RELINK.bindTo(this).asCollector(Object[].class, type.parameterCount()).asType(type);
            setTarget(base);
        }

        synchronized Object relink(Object[] args) throws Throwable {
            SwitchPoint current = Registry.switchPoint();
            if (kind == VIRTUAL && Registry.ADDED_METHODS.contains(member + " " + desc)) {
                Object receiver = args[0];
                if (receiver == null) {
                    throw new NullPointerException("Cannot invoke \"" + owner.getName() + "." + member + "\" because value is null");
                }
                Class<?> rc = receiver.getClass();
                MethodHandle target = Resolver.method(VIRTUAL, caller, owner, member, desc, host, rc).asType(type());
                if (sp != current) {
                    sp = current;
                    chain = base;
                    depth = 0;
                }
                if (depth < MAX_POLYMORPHISM) {
                    depth++;
                    MethodHandle test = CLASS_IS.bindTo(rc).asType(MethodType.methodType(boolean.class, type().parameterType(0)));
                    test = MethodHandles.dropArguments(test, 1, type().parameterList().subList(1, type().parameterCount()));
                    chain = MethodHandles.guardWithTest(test, target, chain);
                    setTarget(current.guardWithTest(chain, base));
                }
                return target.invokeWithArguments(args);
            }
            MethodHandle target = Resolver.resolve(this).asType(type());
            setTarget(current.guardWithTest(target, base));
            return target.invokeWithArguments(args);
        }
    }

    static boolean classIs(Class<?> c, Object o) { return o.getClass() == c; }

    private static final MethodHandle RELINK, CLASS_IS, RELINK_OVERRIDE, CONSUME_BYPASS, SET_BYPASS;
    static {
        try {
            Lookup l = MethodHandles.lookup();
            RELINK_OVERRIDE = l.findVirtual(OverrideSite.class, "relink", MethodType.methodType(MethodHandle.class, Object.class));
            CONSUME_BYPASS = l.findStatic(HB.class, "consumeBypass", MethodType.methodType(boolean.class));
            SET_BYPASS = l.findStatic(HB.class, "setBypass", MethodType.methodType(void.class));
            RELINK = l.findVirtual(Site.class, "relink", MethodType.methodType(Object.class, Object[].class));
            CLASS_IS = l.findStatic(HB.class, "classIs", MethodType.methodType(boolean.class, Class.class, Object.class));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** Resolution of a member against the current versions of all classes involved. */
    static final class Resolver {
        static MethodHandle resolve(Site s) throws ReflectiveOperationException {
            switch (s.kind) {
                case GETFIELD: case PUTFIELD: case GETSTATIC: case PUTSTATIC:
                    return field(s.kind, s.caller, s.owner, s.member, s.desc, s.type());
                default:
                    return method(s.kind, s.caller, s.owner, s.member, s.desc, s.host, null);
            }
        }

        static Lookup lookupIn(Class<?> c, Lookup caller) {
            try {
                return MethodHandles.privateLookupIn(c, caller);
            } catch (IllegalAccessException | RuntimeException e) {
                return caller;
            }
        }

        // ---------------------------------------------------------------- fields

        static MethodHandle field(int kind, Lookup caller, Class<?> owner, String name, String desc, MethodType type)
                throws ReflectiveOperationException {
            boolean isStatic = kind == GETSTATIC || kind == PUTSTATIC;
            boolean get = kind == GETFIELD || kind == GETSTATIC;
            String key = name + " " + desc;
            for (Class<?> x = owner; x != null; x = x.getSuperclass()) {
                ClassState st = Registry.get(x);
                if (st != null) {
                    Integer acc = st.originalFields.get(key);
                    if (acc != null && Modifier.isStatic(acc) == isStatic) {
                        return realField(kind, caller, x, name, desc, type);
                    }
                    FieldSlot slot = st.addedFields.get(key);
                    if (slot != null && slot.isStatic == isStatic) {
                        return get ? slot.getter(type) : slot.setter(type);
                    }
                } else if (declaresField(x, name, desc, isStatic)) {
                    return realField(kind, caller, x, name, desc, type);
                }
            }
            return realField(kind, caller, owner, name, desc, type);
        }

        private static boolean declaresField(Class<?> x, String name, String desc, boolean isStatic) {
            try {
                Field f = x.getDeclaredField(name);
                return Modifier.isStatic(f.getModifiers()) == isStatic && descriptor(f.getType()).equals(desc);
            } catch (NoSuchFieldException | LinkageError | SecurityException e) {
                return false;
            }
        }

        private static MethodHandle realField(int kind, Lookup caller, Class<?> x, String name, String desc, MethodType type)
                throws ReflectiveOperationException {
            Class<?> ft = (kind == GETFIELD || kind == GETSTATIC) ? type.returnType() : type.parameterType(type.parameterCount() - 1);
            Lookup l = lookupIn(x, caller);
            try {
                switch (kind) {
                    case GETFIELD: return l.findGetter(x, name, ft);
                    case PUTFIELD: return l.findSetter(x, name, ft);
                    case GETSTATIC: return l.findStaticGetter(x, name, ft);
                    default: return l.findStaticSetter(x, name, ft);
                }
            } catch (IllegalAccessException e) {
                Field f = x.getDeclaredField(name);
                f.setAccessible(true);
                return (kind == GETFIELD || kind == GETSTATIC) ? l.unreflectGetter(f) : l.unreflectSetter(f);
            }
        }

        // ---------------------------------------------------------------- methods

        static MethodHandle method(int kind, Lookup caller, Class<?> owner, String name, String desc,
                                   Class<?> host, Class<?> receiver) throws ReflectiveOperationException {
            ClassLoader cl = caller.lookupClass().getClassLoader();
            MethodType mt = MethodType.fromMethodDescriptorString(desc, cl);
            String key = name + " " + desc;
            switch (kind) {
                case STATIC: return staticMethod(caller, owner, name, mt, key);
                case SPECIAL: return specialMethod(caller, owner, name, mt, key, host);
                default: return virtualMethod(caller, owner, name, mt, key, receiver != null ? receiver : owner);
            }
        }

        private static MethodHandle staticMethod(Lookup caller, Class<?> owner, String name, MethodType mt, String key)
                throws ReflectiveOperationException {
            for (Class<?> x = owner; x != null; x = x.getSuperclass()) {
                ClassState st = Registry.get(x);
                if (st != null) {
                    if (Boolean.TRUE.equals(st.companionMethods.get(key))) return companion(caller, st, name, mt, true);
                    Integer acc = st.originalMethods.get(key);
                    if (acc != null && Modifier.isStatic(acc) && st.currentMethods.contains(key)) {
                        return lookupIn(x, caller).findStatic(x, name, mt);
                    }
                } else {
                    try {
                        return lookupIn(x, caller).findStatic(x, name, mt);
                    } catch (NoSuchMethodException ignored) {
                        // keep walking: a reloaded superclass may have added it
                    }
                }
            }
            MethodHandle r = retired(caller, owner, name, mt, key, true);
            return r != null ? r : lookupIn(owner, caller).findStatic(owner, name, mt);
        }

        /** A method that an earlier version added and the current one dropped (old code still running). */
        private static MethodHandle retired(Lookup caller, Class<?> start, String name, MethodType mt, String key,
                                            boolean isStatic) throws ReflectiveOperationException {
            for (Class<?> x = start; x != null; x = x.getSuperclass()) {
                ClassState st = Registry.get(x);
                if (st == null) continue;
                Class<?> k = st.retiredMethods.get(key);
                if (k != null && st.retiredStatic.get(key) == isStatic) {
                    MethodType cmt = isStatic ? mt : mt.insertParameterTypes(0, st.clazz);
                    return lookupIn(k, caller).findStatic(k, name, cmt);
                }
            }
            return null;
        }

        private static MethodHandle virtualMethod(Lookup caller, Class<?> owner, String name, MethodType mt, String key,
                                                  Class<?> start) throws ReflectiveOperationException {
            for (Class<?> x = start; x != null; x = x.getSuperclass()) {
                MethodHandle h = declaredVirtual(caller, x, name, mt, key);
                if (h == null) continue;
                // an added method inherited by a generated subclass runs on the object that stands behind it
                ClassState st = x == start ? null : Registry.get(x);
                boolean added = st != null && Boolean.FALSE.equals(st.companionMethods.get(key));
                return added ? Registry.forReceiver(start, h) : h;
            }
            // default methods added to reloaded interfaces
            Set<Class<?>> seen = new HashSet<>();
            ArrayDeque<Class<?>> queue = new ArrayDeque<>();
            for (Class<?> x = start; x != null; x = x.getSuperclass()) {
                for (Class<?> i : x.getInterfaces()) queue.add(i);
            }
            if (owner.isInterface()) queue.add(owner);
            while (!queue.isEmpty()) {
                Class<?> i = queue.poll();
                if (!seen.add(i)) continue;
                ClassState st = Registry.get(i);
                if (st != null && Boolean.FALSE.equals(st.companionMethods.get(key))) {
                    return companion(caller, st, name, mt, false);
                }
                for (Class<?> j : i.getInterfaces()) queue.add(j);
            }
            try {
                return lookupIn(owner, caller).findVirtual(owner, name, mt);
            } catch (NoSuchMethodException e) {
                MethodHandle r = retired(caller, start, name, mt, key, false);
                if (r == null) throw e;
                return r;
            }
        }

        private static MethodHandle declaredVirtual(Lookup caller, Class<?> x, String name, MethodType mt, String key)
                throws ReflectiveOperationException {
            ClassState st = Registry.get(x);
            if (st != null) {
                if (Boolean.FALSE.equals(st.companionMethods.get(key))) return companion(caller, st, name, mt, false);
                Integer acc = st.originalMethods.get(key);
                if (acc != null && !Modifier.isStatic(acc) && !Modifier.isAbstract(acc) && st.currentMethods.contains(key)) {
                    return lookupIn(x, caller).findVirtual(x, name, mt);
                }
                return null;
            }
            if (declaresConcrete(x, name, mt)) {
                try {
                    return lookupIn(x, caller).findVirtual(x, name, mt);
                } catch (IllegalAccessException e) {
                    return null;
                }
            }
            return null;
        }

        private static MethodHandle specialMethod(Lookup caller, Class<?> owner, String name, MethodType mt, String key,
                                                  Class<?> host) throws ReflectiveOperationException {
            Lookup hl = lookupIn(host, caller);
            if (owner == host) {
                ClassState st = Registry.get(host);
                if (st != null && st.companionMethods.containsKey(key)) return companion(caller, st, name, mt, false);
                try {
                    return hl.findSpecial(host, name, mt, host);
                } catch (NoSuchMethodException e) {
                    MethodHandle r = retired(caller, host, name, mt, key, false);
                    if (r == null) throw e;
                    return r;
                }
            }
            for (Class<?> x = owner; x != null; x = x.getSuperclass()) {
                ClassState st = Registry.get(x);
                if (st != null) {
                    if (Boolean.FALSE.equals(st.companionMethods.get(key))) return companion(caller, st, name, mt, false);
                    Integer acc = st.originalMethods.get(key);
                    if (acc != null && !Modifier.isAbstract(acc) && st.currentMethods.contains(key)) {
                        return bypassing(x, key, hl.findSpecial(x, name, mt, host));
                    }
                } else if (declaresConcrete(x, name, mt)) {
                    return hl.findSpecial(x, name, mt, host);
                }
            }
            try {
                return hl.findSpecial(owner, name, mt, host);
            } catch (NoSuchMethodException e) {
                MethodHandle r = retired(caller, owner, name, mt, key, false);
                if (r == null) throw e;
                return r;
            }
        }

        /** Super calls into a method with an override prologue must run its original body. */
        private static MethodHandle bypassing(Class<?> x, String key, MethodHandle target) {
            if (!Registry.PROLOGUED.contains(x.getName().replace('.', '/') + "." + key)) return target;
            return MethodHandles.foldArguments(target, SET_BYPASS);
        }

        static boolean declaresConcrete(Class<?> x, String name, MethodType mt) {
            try {
                Method m = x.getDeclaredMethod(name, mt.parameterArray());
                int mod = m.getModifiers();
                return m.getReturnType() == mt.returnType() && !Modifier.isStatic(mod) && !Modifier.isAbstract(mod);
            } catch (NoSuchMethodException | LinkageError | SecurityException e) {
                return false;
            }
        }

        private static MethodHandle companion(Lookup caller, ClassState st, String name, MethodType mt, boolean isStatic)
                throws ReflectiveOperationException {
            Class<?> k = st.companion;
            MethodType cmt = isStatic ? mt : mt.insertParameterTypes(0, st.clazz);
            return lookupIn(k, caller).findStatic(k, name, cmt);
        }

        static String descriptor(Class<?> c) {
            return MethodType.methodType(c).toMethodDescriptorString().substring(2);
        }
    }
}
