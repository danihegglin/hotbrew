package dev.hotbrew.rt;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.concurrent.ConcurrentHashMap;

/** Concurrent map with weak, identity-compared keys. Backs fields added to existing classes. */
final class WeakIdentityMap {
    private final ConcurrentHashMap<Object, Object> map = new ConcurrentHashMap<>();
    private final ReferenceQueue<Object> queue = new ReferenceQueue<>();

    private static final class Ref extends WeakReference<Object> {
        final int hash;
        Ref(Object o, ReferenceQueue<Object> q) { super(o, q); hash = System.identityHashCode(o); }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            if (this == other) return true;
            Object me = get();
            if (other instanceof Ref r) return me != null && me == r.get();
            if (other instanceof Probe p) return me != null && me == p.o;
            return false;
        }
    }

    private static final class Probe {
        final Object o;
        Probe(Object o) { this.o = o; }
        @Override public int hashCode() { return System.identityHashCode(o); }
        @Override public boolean equals(Object other) {
            if (other instanceof Ref r) return r.get() == o;
            return other instanceof Probe p && p.o == o;
        }
    }

    Object get(Object key) {
        return map.get(new Probe(key));
    }

    void put(Object key, Object value) {
        expunge();
        if (value == null) map.remove(new Probe(key));
        else map.put(new Ref(key, queue), value);
    }

    private void expunge() {
        Object r;
        while ((r = queue.poll()) != null) map.remove(r);
    }
}
