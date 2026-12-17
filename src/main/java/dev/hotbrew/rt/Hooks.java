package dev.hotbrew.rt;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;

/**
 * Calls injected into framework classes so plugins can find the framework objects they refresh
 * (application contexts, object mappers, web application class loaders and so on).
 */
public final class Hooks {
    private Hooks() {}

    public static final String SPRING_CONTEXT = "spring.context";
    public static final String SPRING_EMF = "spring.emf";
    public static final String JACKSON_MAPPER = "jackson.mapper";
    public static final String TOMCAT_LOADER = "tomcat.loader";
    public static final String TOMCAT_CONTEXT = "tomcat.context";

    private static final Map<String, List<WeakReference<Object>>> OBJECTS = new ConcurrentHashMap<>();
    private static final List<BiConsumer<String, Object>> LISTENERS = new CopyOnWriteArrayList<>();

    /** Called from instrumented framework code. Must never throw into it. */
    public static void fire(Object o, String kind) {
        try {
            List<WeakReference<Object>> list = OBJECTS.get(kind);
            if (list == null) {
                list = new CopyOnWriteArrayList<>();
                List<WeakReference<Object>> prev = OBJECTS.putIfAbsent(kind, list);
                if (prev != null) list = prev;
            }
            for (WeakReference<Object> r : list) if (r.get() == o) return;
            list.add(new WeakReference<>(o));
            for (BiConsumer<String, Object> l : LISTENERS) l.accept(kind, o);
        } catch (Throwable t) {
            System.err.println("[HotBrew] hook " + kind + " failed: " + t);
        }
    }

    /** Live objects of a kind, oldest first. */
    public static List<Object> objects(String kind) {
        List<Object> out = new ArrayList<>();
        List<WeakReference<Object>> list = OBJECTS.get(kind);
        if (list == null) return out;
        for (WeakReference<Object> r : list) {
            Object o = r.get();
            if (o == null) list.remove(r);
            else out.add(o);
        }
        return out;
    }

    /** Registers a listener called on the framework's thread as objects appear. */
    public static void listen(BiConsumer<String, Object> listener) { LISTENERS.add(listener); }

    public static List<Object> springContexts() { return objects(SPRING_CONTEXT); }
}
