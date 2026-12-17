package dev.hotbrew.agent;

import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.List;
import java.util.ServiceLoader;
import java.util.Set;

/** Real agent start-up, run once the runtime package is on the boot class path. */
public final class Main {
    private Main() {}

    private static volatile ReloadEngine engine;

    public static void start(String args, Instrumentation inst, boolean late) throws Exception {
        long t0 = System.nanoTime();
        Config cfg = Config.parse(args);
        Log.verbose = cfg.verbose;
        boolean enhanced = switch (cfg.mode) {
            case "enhanced" -> true;
            case "stock" -> false;
            default -> enhancedRedefinitionEnabled();
        };
        ReloadEngine e = new ReloadEngine(inst, cfg, enhanced);
        e.lateAttach = late;
        for (ReloadListener l : ServiceLoader.load(ReloadListener.class, Main.class.getClassLoader())) {
            e.listeners.add(l);
        }
        engine = e;
        if (cfg.dirs.isEmpty()) {
            Log.info("No class directories to watch. Set -Dhotbrew.dirs=<compiler output dir>.");
        } else if (cfg.watch) {
            Watcher w = new Watcher(cfg.dirs, cfg.quietMillis, e::reload);
            Thread t = new Thread(w, "hotbrew-watcher");
            t.setDaemon(true);
            t.start();
        }
        Log.info(String.format("Ready in %.0f ms, %s mode, watching %s", (System.nanoTime() - t0) / 1e6,
                enhanced ? "enhanced (full structural redefinition)" : "stock JVM", cfg.dirs));
    }

    /** Applies changed class files right away. For tests and tools; the watcher does this on its own. */
    public static ReloadEngine.Result reload(List<Path> files) {
        return engine.reload(files);
    }

    static ReloadEngine engine() { return engine; }

    /** JetBrains Runtime (and DCEVM builds) can add/remove members natively when this flag is on. */
    static boolean enhancedRedefinitionEnabled() {
        try {
            Class<?> beanType = Class.forName("com.sun.management.HotSpotDiagnosticMXBean");
            Object bean = ManagementFactory.getPlatformMXBean((Class) beanType);
            Method getVMOption = beanType.getMethod("getVMOption", String.class);
            Object opt = getVMOption.invoke(bean, "AllowEnhancedClassRedefinition");
            Object value = opt.getClass().getMethod("getValue").invoke(opt);
            return "true".equals(value);
        } catch (Throwable t) {
            return false; // option unknown on this JVM
        }
    }

}
