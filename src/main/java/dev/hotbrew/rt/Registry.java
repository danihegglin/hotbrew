package dev.hotbrew.rt;

import java.lang.invoke.SwitchPoint;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Global state shared by the agent and by rewritten application code. Loaded by the boot loader. */
public final class Registry {
    private Registry() {}

    private static final Map<Class<?>, ClassState> STATES = new ConcurrentHashMap<>();
    /** Keys ("name desc") of every method added to any class since startup. */
    public static final Set<String> ADDED_METHODS = ConcurrentHashMap.newKeySet();
    /** Keys ("name desc") of every field added to any class since startup. */
    public static final Set<String> ADDED_FIELDS = ConcurrentHashMap.newKeySet();
    /** Internal names of classes whose shape changed; their private members need indirect access. */
    public static final Set<String> STRUCTURAL = ConcurrentHashMap.newKeySet();

    /** "internal/Name.key" of methods that got an override prologue. */
    public static final Set<String> PROLOGUED = ConcurrentHashMap.newKeySet();

    private static volatile SwitchPoint switchPoint = new SwitchPoint();

    public static ClassState get(Class<?> c) { return STATES.get(c); }

    public static void put(ClassState s) { STATES.put(s.clazz, s); }

    public static SwitchPoint switchPoint() { return switchPoint; }

    /** Makes every linked call site re-resolve on its next call. */
    public static synchronized void invalidate() {
        SwitchPoint old = switchPoint;
        switchPoint = new SwitchPoint();
        SwitchPoint.invalidateAll(new SwitchPoint[] {old});
    }

    public static boolean anyStructural() { return !STRUCTURAL.isEmpty(); }
}
