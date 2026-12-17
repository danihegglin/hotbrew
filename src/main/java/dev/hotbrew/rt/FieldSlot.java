package dev.hotbrew.rt;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/** Storage for a field that was added to an already loaded class. */
public final class FieldSlot {
    final String name;
    final String desc;
    final boolean isStatic;
    private final WeakIdentityMap values;
    private volatile Object staticValue;
    /** Computes the declared initial value for objects that existed before the field was added. */
    private volatile MethodHandle initializer;
    private static final Object NULL = new Object();

    /** Last object read or written: hot loops over one object skip the map lookup. */
    private static final class Last {
        final java.lang.ref.WeakReference<Object> key;
        final Object value;
        Last(Object key, Object value) { this.key = new java.lang.ref.WeakReference<>(key); this.value = value; }
    }
    private volatile Last last;

    FieldSlot(String name, String desc, boolean isStatic) {
        this.name = name;
        this.desc = desc;
        this.isStatic = isStatic;
        this.values = isStatic ? null : new WeakIdentityMap();
    }

    public Object get(Object instance) throws Throwable {
        if (instance == null) throw new NullPointerException("Cannot read field \"" + name + "\" because value is null");
        Last l = last;
        if (l != null && l.key.get() == instance) return l.value;
        return slowGet(instance);
    }

    private synchronized Object slowGet(Object instance) throws Throwable {
        Object v = values.get(instance);
        if (v == null) {
            MethodHandle init = initializer;
            if (init == null) return null;
            v = init.invoke(instance);
            if (v == null) v = NULL;
            values.put(instance, v);
        }
        Object result = v == NULL ? null : v;
        last = new Last(instance, result);
        return result;
    }

    public void put(Object instance, Object value) {
        if (instance == null) throw new NullPointerException("Cannot assign field \"" + name + "\" because value is null");
        synchronized (this) {
            values.put(instance, value == null ? NULL : value);
            last = new Last(instance, value);
        }
    }

    /** Sets the initializer run lazily for objects created before the field existed: (Owner)Object. */
    public void initializer(MethodHandle h) { initializer = h; }

    public Object getStatic() { return staticValue; }

    public void putStatic(Object value) { staticValue = value; }

    private static final MethodHandle GET, PUT, GET_STATIC, PUT_STATIC, OR_DEFAULT;
    static {
        try {
            MethodHandles.Lookup l = MethodHandles.lookup();
            GET = l.findVirtual(FieldSlot.class, "get", MethodType.methodType(Object.class, Object.class));
            PUT = l.findVirtual(FieldSlot.class, "put", MethodType.methodType(void.class, Object.class, Object.class));
            GET_STATIC = l.findVirtual(FieldSlot.class, "getStatic", MethodType.methodType(Object.class));
            PUT_STATIC = l.findVirtual(FieldSlot.class, "putStatic", MethodType.methodType(void.class, Object.class));
            OR_DEFAULT = l.findStatic(FieldSlot.class, "orDefault", MethodType.methodType(Object.class, Object.class, Object.class));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    static Object orDefault(Object v, Object def) { return v == null ? def : v; }

    private MethodHandle withDefault(MethodHandle getter, Class<?> type) {
        if (!type.isPrimitive()) return getter;
        Object def = defaultValue(type);
        return MethodHandles.filterReturnValue(getter, MethodHandles.insertArguments(OR_DEFAULT, 1, def));
    }

    private static Object defaultValue(Class<?> t) {
        if (t == int.class) return 0;
        if (t == long.class) return 0L;
        if (t == boolean.class) return false;
        if (t == double.class) return 0d;
        if (t == float.class) return 0f;
        if (t == char.class) return (char) 0;
        if (t == short.class) return (short) 0;
        if (t == byte.class) return (byte) 0;
        return null;
    }

    /** Getter adapted to {@code type}: (Owner)T for instance fields, ()T for static ones. */
    MethodHandle getter(MethodType type) {
        MethodHandle h = isStatic ? GET_STATIC.bindTo(this) : GET.bindTo(this);
        return withDefault(h, type.returnType()).asType(type);
    }

    /** Setter adapted to {@code type}: (Owner,T)V or (T)V. */
    MethodHandle setter(MethodType type) {
        MethodHandle h = isStatic ? PUT_STATIC.bindTo(this) : PUT.bindTo(this);
        return h.asType(type);
    }
}
