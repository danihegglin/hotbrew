package dev.hotbrew.agent;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Clearing application state that outlives the code that computed it. */
public final class Resets {
    private Resets() {}

    /** True for methods carrying an annotation named OnReload (HotBrew's or the application's own). */
    public static boolean isOnReload(Method m) {
        for (Annotation a : m.getDeclaredAnnotations()) {
            if (a.annotationType().getSimpleName().equals("OnReload")) return true;
        }
        return false;
    }

    /**
     * Calls the {@code @OnReload} methods of a class: static ones when {@code instance} is null,
     * instance ones on {@code instance} otherwise. Returns how many were called.
     */
    public static int callOnReload(Class<?> c, Object instance, Set<Class<?>> reloaded) {
        int n = 0;
        Method[] methods;
        try {
            methods = c.getDeclaredMethods();
        } catch (Throwable t) {
            return 0;
        }
        for (Method m : methods) {
            if (Modifier.isStatic(m.getModifiers()) != (instance == null) || !isOnReload(m)) continue;
            try {
                m.setAccessible(true);
                if (m.getParameterCount() == 0) m.invoke(instance);
                else if (m.getParameterCount() == 1 && m.getParameterTypes()[0].isAssignableFrom(Set.class)) m.invoke(instance, reloaded);
                else {
                    Log.info("@OnReload method " + c.getName() + "." + m.getName()
                            + " must take no parameters or one Set<Class<?>>");
                    continue;
                }
                n++;
            } catch (Throwable t) {
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                Log.error("@OnReload method " + c.getName() + "." + m.getName() + " failed", cause);
            }
        }
        return n;
    }

    /**
     * Resets the static maps and collections of a class. They are emptied, or with {@code toNull}
     * the fields are set to null, so code that fills them on first use starts over. Final fields
     * cannot be set and are emptied either way. Returns the names of the fields reset, with
     * {@code =null} after those set to null.
     */
    static List<String> clearStatics(Class<?> c, boolean toNull) {
        List<String> cleared = new ArrayList<>();
        Field[] fields;
        try {
            fields = c.getDeclaredFields();
        } catch (Throwable t) {
            return cleared;
        }
        for (Field f : fields) {
            if (!Modifier.isStatic(f.getModifiers())) continue;
            if (!Map.class.isAssignableFrom(f.getType()) && !Collection.class.isAssignableFrom(f.getType())) continue;
            try {
                f.setAccessible(true);
                Object v = f.get(null);
                if (toNull && !Modifier.isFinal(f.getModifiers())) {
                    if (v != null) {
                        f.set(null, null);
                        cleared.add(f.getName() + "=null");
                    }
                    continue;
                }
                if (v instanceof Map<?, ?> m && !m.isEmpty()) {
                    m.clear();
                    cleared.add(f.getName());
                } else if (v instanceof Collection<?> col && !col.isEmpty()) {
                    col.clear();
                    cleared.add(f.getName());
                }
            } catch (UnsupportedOperationException e) {
                // immutable: a constant, not a cache
            } catch (Throwable t) {
                Log.debug("cannot clear " + c.getName() + "." + f.getName() + ": " + t);
            }
        }
        return cleared;
    }
}
