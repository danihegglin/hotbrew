package dev.hotbrew.rt;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.SwitchPoint;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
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

    /**
     * Asked for each receiver class that reaches an added method through a superclass: a handle
     * (Object)Object giving the object the method should run on, or null. Generated subclasses
     * (framework proxies) hold no state of their own and cannot have overridden a method that
     * did not exist when they were made, so the method has to run on what they stand for.
     */
    public static final List<Function<Class<?>, MethodHandle>> RECEIVERS = new CopyOnWriteArrayList<>();

    /** Adapts a handle whose first parameter is the receiver, for receivers of class {@code rc}. */
    public static MethodHandle forReceiver(Class<?> rc, MethodHandle target) {
        for (Function<Class<?>, MethodHandle> f : RECEIVERS) {
            try {
                MethodHandle unwrap = f.apply(rc);
                if (unwrap == null) continue;
                Class<?> type = target.type().parameterType(0);
                return MethodHandles.filterArguments(target, 0, unwrap.asType(MethodType.methodType(type, type)));
            } catch (RuntimeException e) {
                // a plugin's mistake must not break the call
            }
        }
        return target;
    }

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
