package dev.hotbrew.core;

import java.util.Set;

/** What the rewriter needs to know about the rest of the application. */
public interface Context {
    /** True for classes that come from a watched directory (application classes). */
    boolean isApp(String internalName);

    /** True when some reloaded class added a method with this key ("name desc"). */
    boolean isAddedMethod(String key);

    /** True when some reloaded class added a field with this key ("name desc"). */
    boolean isAddedField(String key);

    /** True for reloaded classes whose shape changed. */
    boolean isStructural(String internalName);

    /** Nest members the JVM knows for a structurally changed class (as first loaded). */
    Set<String> originalNestMembers(String internalName);

    /** Method keys of this class that need an override prologue (a reloaded subclass overrides them). */
    Set<String> prologueKeys(String internalName);

    /** Companion class holding method {@code key} added to {@code owner}, or null. */
    String companionOf(String owner, String key);
}
