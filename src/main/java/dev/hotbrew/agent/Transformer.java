package dev.hotbrew.agent;

import dev.hotbrew.core.ClassFiles;
import dev.hotbrew.core.FrameworkHooks;
import dev.hotbrew.core.ObjectStubs;
import dev.hotbrew.core.Rewriter;
import dev.hotbrew.rt.Registry;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Load-time hook. Does almost nothing until the first structural reload: application classes only
 * get the cheap Object-method stubs. After that, newly loaded application classes are rewritten so
 * they can reach members added by reloads.
 */
final class Transformer implements ClassFileTransformer {
    private final ReloadEngine engine;
    private final boolean stubs;
    volatile Set<Class<?>> captureSet;
    final Map<Class<?>, byte[]> captured = new ConcurrentHashMap<>();
    /** Classes that got Object stubs when they loaded; only those keep them in later versions. */
    private final Set<String> stubbed = ConcurrentHashMap.newKeySet();

    boolean wasStubbed(String internalName) { return stubbed.contains(internalName); }

    Transformer(ReloadEngine engine, boolean stubs) {
        this.engine = engine;
        this.stubs = stubs;
    }

    @Override
    public byte[] transform(ClassLoader loader, String name, Class<?> redefining, ProtectionDomain pd, byte[] bytes) {
        try {
            if (redefining != null) {
                Set<Class<?>> cs = captureSet;
                if (cs != null && cs.contains(redefining)) {
                    captured.put(redefining, bytes);
                }
                // keep the load-time stubs in every new version so the class shape stays the same
                if (stubs && !engine.isEnhanced() && stubbed.contains(name)) return ObjectStubs.add(bytes);
                return null;
            }
            if (name == null || loader == null || name.contains("$$HB$")) return null;
            if (FrameworkHooks.wants(name)) return FrameworkHooks.apply(name, bytes);
            if (!engine.apps().isApp(pd)) return null;
            engine.recordLoaded(name, loader, bytes);
            if (ClassFiles.mentionsOnReload(bytes)) engine.onReloadClasses.add(name);
            byte[] out = null;
            byte[] current = bytes;
            if (stubs) {
                byte[] s = ObjectStubs.add(current);
                if (s != null) {
                    out = current = s;
                    stubbed.add(name);
                }
            }
            if (Registry.anyStructural()) {
                byte[] f = Rewriter.rewriteForeign(current, engine.context());
                if (f != null) out = f;
            }
            return out;
        } catch (Throwable t) {
            Log.error("failed to transform " + name, t);
            return null;
        }
    }
}
