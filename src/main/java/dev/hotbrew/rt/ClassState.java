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
