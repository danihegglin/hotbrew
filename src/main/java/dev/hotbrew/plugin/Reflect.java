package dev.hotbrew.plugin;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * Reflection helpers. Plugins talk to frameworks only through these so the agent has no
 * compile-time dependency on them and works whichever class loader holds the framework.
 */
public final class Reflect {
    private Reflect() {}

    public static Class<?> load(ClassLoader cl, String name) {
        try {
            return Class.forName(name, false, cl);
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        }
    }

    public static Object call(Object target, String name, Object... args) {
        Method m = find(target.getClass(), name, args, false);
        if (m == null) throw new IllegalArgumentException("no method " + name + " on " + target.getClass().getName());
        return invoke(m, target, args);
    }

    public static Object callStatic(Class<?> type, String name, Object... args) {
        Method m = find(type, name, args, true);
        if (m == null) throw new IllegalArgumentException("no static method " + name + " on " + type.getName());
        return invoke(m, null, args);
    }

    public static Object staticField(Class<?> type, String name) {
        try {
            Field f = type.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Field value, or null when the class (or its superclasses) has no such field. */
    public static Object fieldOrNull(Object target, String name) {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException e) {
                // keep looking upwards
            } catch (ReflectiveOperationException | RuntimeException e) {
                return null;
            }
        }
        return null;
    }

    public static void setField(Object target, String name, Object value) {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException e) {
                // keep looking upwards
            } catch (ReflectiveOperationException | RuntimeException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    public static Object newInstance(Class<?> type, Object... args) {
        for (Constructor<?> c : type.getDeclaredConstructors()) {
            if (matches(c.getParameterTypes(), args)) {
                try {
                    c.setAccessible(true);
                    return c.newInstance(args);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
        throw new IllegalArgumentException("no matching constructor on " + type.getName());
    }

    private static Method find(Class<?> type, String name, Object[] args, boolean wantStatic) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            Method m = findIn(c, name, args, wantStatic);
            if (m != null) return m;
            for (Class<?> i : c.getInterfaces()) {
                m = findIn(i, name, args, wantStatic);
                if (m != null) return m;
            }
        }
        return null;
    }

    private static Method findIn(Class<?> c, String name, Object[] args, boolean wantStatic) {
        for (Method m : c.getDeclaredMethods()) {
            if (!m.getName().equals(name) || Modifier.isStatic(m.getModifiers()) != wantStatic) continue;
            if (Modifier.isAbstract(m.getModifiers()) && !wantStatic && !c.isInterface()) continue;
            if (matches(m.getParameterTypes(), args)) return m;
        }
        return null;
    }

    private static boolean matches(Class<?>[] params, Object[] args) {
        if (params.length != args.length) return false;
        for (int i = 0; i < params.length; i++) {
            if (args[i] == null) {
                if (params[i].isPrimitive()) return false;
            } else if (!box(params[i]).isInstance(args[i])) {
                return false;
            }
        }
        return true;
    }

    private static Class<?> box(Class<?> c) {
        if (!c.isPrimitive()) return c;
        if (c == boolean.class) return Boolean.class;
        if (c == int.class) return Integer.class;
        if (c == long.class) return Long.class;
        return Object.class;
    }

    private static Object invoke(Method m, Object target, Object[] args) {
        try {
            m.setAccessible(true);
            return m.invoke(target, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException r) throw r;
            if (cause instanceof Error err) throw err;
            throw new IllegalStateException(cause);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }
}
