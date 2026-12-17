package dev.hotbrew.agent;

import dev.hotbrew.rt.Hooks;

import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.List;
import java.util.ServiceLoader;
import java.util.Map;
import java.util.Set;

/** Real agent start-up, run once the runtime package is on the boot class path. */
public final class Main {
    private Main() {}

    private static volatile ReloadEngine engine;

    public static void start(String args, Instrumentation inst, boolean late) throws Exception {
        long t0 = System.nanoTime();
        long startMillis = System.currentTimeMillis();
        Config cfg = Config.parse(args);
        Log.verbose = cfg.verbose;
        // Only things needed while classes load happen here; everything else runs in the background
        // so the application starts as if the agent weren't there.
        ReloadEngine e = new ReloadEngine(inst, cfg);
        e.lateAttach = late;
        engine = e;
        // web application class loaders announce their class directories before loading from them
        Hooks.listen(new java.util.function.BiConsumer<String, Object>() {
            @Override
            public void accept(String kind, Object o) {
                if (kind.equals(Hooks.TOMCAT_LOADER)) dev.hotbrew.plugin.tomcat.TomcatPlugin.loaderStarted(o);
            }
        });
        if (!cfg.watch) return;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                for (ReloadListener l : ServiceLoader.load(ReloadListener.class, Main.class.getClassLoader())) {
                    e.listeners.add(l);
                }
                try {
                    Watcher w = new Watcher(cfg.dirs, cfg.quietMillis, e::reload);
                    List<Path> queued;
                    synchronized (PENDING_ROOTS) {
                        watcher = w;
                        queued = new java.util.ArrayList<>(PENDING_ROOTS);
                        PENDING_ROOTS.clear();
                    }
                    for (Path p : queued) w.addRoot(p);
                    if (!cfg.dirs.isEmpty()) Log.info("Watching " + cfg.dirs);
                    else Log.debug("No class directories on the class path; waiting for web applications");
                    if (!late) {
                        // file timestamps can be coarse: allow a second of slack, unchanged files are skipped by hash
                        Set<Path> missed = w.modifiedSince(startMillis - 1000);
                        if (!missed.isEmpty()) e.catchUp(missed);
                    }
                    w.run();
                } catch (Throwable ex) {
                    Log.error("cannot watch " + cfg.dirs, ex);
                }
            }
        }, "hotbrew-watcher");
        t.setDaemon(true);
        t.start();
    }

    private static volatile Watcher watcher;
    private static final List<Path> PENDING_ROOTS = new java.util.ArrayList<>();

    /**
     * Starts watching a class directory found at run time, for example a web application's
     * WEB-INF/classes. Call before classes from it are loaded so they are tracked.
     */
    public static void addRoot(Path dir) {
        ReloadEngine e = engine;
        if (e == null || !e.apps().addRoot(dir)) return;
        Path p = dir.toAbsolutePath().normalize();
        synchronized (PENDING_ROOTS) {
            if (watcher == null) {
                PENDING_ROOTS.add(p);
                p = null;
            }
        }
        if (p != null) watcher.addRoot(p);
        Log.info("Watching " + dir);
    }

    /** Applies changed class files right away. For tests and tools; the watcher does this on its own. */
    public static ReloadEngine.Result reload(List<Path> files) {
        return engine.reload(files);
    }

    static ReloadEngine engine() { return engine; }

    /** JetBrains Runtime (and DCEVM builds) can add/remove members natively when this flag is on. */
    static boolean enhancedRedefinitionEnabled(Instrumentation inst) {
        try {
            // cheap path: the VM's own argument list, without starting JMX
            Module base = Object.class.getModule();
            inst.redefineModule(base, Set.of(), Map.of("jdk.internal.misc", Set.of(Main.class.getModule())),
                    Map.of(), Set.of(), Map.of());
            Class<?> vm = Class.forName("jdk.internal.misc.VM");
            String[] vmArgs = (String[]) vm.getMethod("getRuntimeArguments").invoke(null);
            for (String a : vmArgs) {
                if (a.equals("-XX:+AllowEnhancedClassRedefinition")) return true;
            }
            if (!System.getProperty("java.vm.vendor", "").contains("JetBrains")) return false;
        } catch (Throwable ignored) {
            // fall back to the management API
        }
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
