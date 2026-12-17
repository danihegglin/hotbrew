package dev.hotbrew.plugin.jackson;

import dev.hotbrew.agent.ReloadListener;
import dev.hotbrew.agent.Shapes;
import dev.hotbrew.plugin.Reflect;
import dev.hotbrew.rt.Hooks;

import java.lang.instrument.Instrumentation;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Jackson caches serializers, deserializers and resolved types per class. After a reload those
 * describe the old version of a class, so every live ObjectMapper (Jackson 2 and 3) gets its
 * caches cleared; the next (de)serialization introspects the new version.
 */
public final class JacksonPlugin implements ReloadListener {
    private boolean hinted;

    @Override
    public void reloaded(Set<Class<?>> reloaded, List<String> newClasses, Instrumentation inst) {
        if (reloaded.isEmpty()) return;
        List<Object> mappers = Hooks.objects(Hooks.JACKSON_MAPPER);
        if (mappers.isEmpty()) return;
        for (Object mapper : mappers) {
            try {
                clear(mapper);
            } catch (Throwable t) {
                System.err.println("[HotBrew] Jackson: cannot clear caches of " + mapper.getClass().getName() + ": " + t);
            }
        }
        if (!hinted) {
            for (Class<?> c : reloaded) {
                if (!Shapes.addedFields(c).isEmpty()) {
                    hinted = true;
                    System.err.println("[HotBrew] Jackson: fields added to " + c.getSimpleName() + " work in code, but on a"
                            + " stock JVM reflection can't see them, so they aren't (de)serialized. Run on JetBrains"
                            + " Runtime with -XX:+AllowEnhancedClassRedefinition to get them into JSON.");
                    break;
                }
            }
        }
    }

    private static void clear(Object mapper) {
        try {
            Reflect.call(mapper, "clearCaches"); // Jackson 3, and 2.19+
            return;
        } catch (IllegalArgumentException e) {
            // older Jackson 2: clear piece by piece
        }
        Object provider = Reflect.fieldOrNull(mapper, "_serializerProvider");
        if (provider != null) tryCall(provider, "flushCachedSerializers");
        Object cache = Reflect.fieldOrNull(provider == null ? mapper : provider, "_serializerCache");
        if (cache != null) tryCall(cache, "flush");
        Object deserCtx = Reflect.fieldOrNull(mapper, "_deserializationContext");
        Object deserCache = deserCtx == null ? null : Reflect.fieldOrNull(deserCtx, "_cache");
        if (deserCache != null) tryCall(deserCache, "flushCachedDeserializers");
        Object roots = Reflect.fieldOrNull(mapper, "_rootDeserializers");
        if (roots instanceof Map<?, ?> m) m.clear();
        Object types = Reflect.fieldOrNull(mapper, "_typeFactory");
        if (types != null) tryCall(types, "clearCache");
    }

    private static void tryCall(Object target, String method) {
        try {
            Reflect.call(target, method);
        } catch (IllegalArgumentException ignored) {
            // not in this version
        }
    }
}
