package dev.hotbrew.rt;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Calls injected into framework classes so plugins can find framework objects. */
public final class Hooks {
    private Hooks() {}

    private static final List<WeakReference<Object>> SPRING_CONTEXTS = new CopyOnWriteArrayList<>();

    /** Called at the end of every Spring application context refresh. */
    public static void springContext(Object ctx) {
        for (WeakReference<Object> r : SPRING_CONTEXTS) if (r.get() == ctx) return;
        SPRING_CONTEXTS.add(new WeakReference<>(ctx));
    }

    public static List<Object> springContexts() {
        List<Object> out = new ArrayList<>();
        for (WeakReference<Object> r : SPRING_CONTEXTS) {
            Object o = r.get();
            if (o == null) SPRING_CONTEXTS.remove(r);
            else out.add(o);
        }
        return out;
    }
}
