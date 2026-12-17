package dev.hotbrew.agent;

import java.lang.instrument.Instrumentation;
import java.util.List;
import java.util.Set;

/** Called after each successful reload batch, on the reload thread. */
public interface ReloadListener {
    /**
     * @param reloaded   classes whose new version is now active
     * @param newClasses binary names of class files that appeared but aren't loaded yet
     */
    void reloaded(Set<Class<?>> reloaded, List<String> newClasses, Instrumentation inst);
}
