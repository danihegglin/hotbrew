package dev.hotbrew.rt;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What HotBrew knows about one reloaded class: its original shape (which the JVM cannot change
 * without enhanced redefinition) and the members its current version added on top.
 */
public final class ClassState {
    public final Class<?> clazz;
    /** Method keys ("name desc") of the class as first loaded, mapped to their access flags. */
    public final Map<String, Integer> originalMethods;
    /** Field keys ("name desc") of the class as first loaded, mapped to their access flags. */
    public final Map<String, Integer> originalFields;

    /** Method keys present in the current version (original or added). */
    public volatile Set<String> currentMethods;
    /** Added method keys that live in the companion, mapped to true when the method is static. */
    public volatile Map<String, Boolean> companionMethods = Map.of();
    public volatile Class<?> companion;
    /**
     * Added methods a later version dropped, with the last companion that had them. Code of the old
     * version can still be running (or about to return into) when the new one is installed.
     */
    public final Map<String, Class<?>> retiredMethods = new ConcurrentHashMap<>();
    public final Map<String, Boolean> retiredStatic = new ConcurrentHashMap<>();

    /** Installs a new companion version, keeping methods it dropped reachable for old code. */
    public void install(Class<?> newCompanion, Map<String, Boolean> methods, Set<String> current) {
        Class<?> old = companion;
        if (old != null) {
            for (Map.Entry<String, Boolean> e : companionMethods.entrySet()) {
                if (!methods.containsKey(e.getKey())) {
                    retiredMethods.put(e.getKey(), old);
                    retiredStatic.put(e.getKey(), e.getValue());
                }
            }
        }
        for (String k : methods.keySet()) {
            retiredMethods.remove(k);
            retiredStatic.remove(k);
        }
        if (newCompanion != null) companion = newCompanion;
        companionMethods = Map.copyOf(methods);
        currentMethods = Set.copyOf(current);
    }
    public volatile int version;
    /** Fields added after load, by key "name desc". Never removed so old code keeps working. */
    public final Map<String, FieldSlot> addedFields = new ConcurrentHashMap<>();
    /** Keys of added static fields whose initializer already ran. */
    public final Set<String> initializedStatics = ConcurrentHashMap.newKeySet();

    public ClassState(Class<?> clazz, Map<String, Integer> originalMethods, Map<String, Integer> originalFields) {
        this.clazz = clazz;
        this.originalMethods = Map.copyOf(originalMethods);
        this.originalFields = Map.copyOf(originalFields);
        this.currentMethods = this.originalMethods.keySet();
    }

    public FieldSlot slot(String name, String desc, boolean isStatic) {
        return addedFields.computeIfAbsent(name + " " + desc, k -> new FieldSlot(name, desc, isStatic));
    }

    public boolean hasAddedField(String name, String desc) {
        return addedFields.containsKey(name + " " + desc);
    }
}
