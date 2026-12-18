package dev.hotbrew.agent;

import dev.hotbrew.core.ClassFiles;
import dev.hotbrew.core.Context;
import dev.hotbrew.core.ObjectStubs;
import dev.hotbrew.core.Rewriter;
import dev.hotbrew.rt.ClassState;
import dev.hotbrew.rt.FieldSlot;
import dev.hotbrew.rt.Registry;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.CRC32C;

/** Applies batches of changed class files to the running JVM. */
public final class ReloadEngine {
    final Instrumentation inst;
    final Config config;
    private final AppClasses apps;
    private volatile boolean enhanced;
    private volatile boolean modeKnown;
    final Transformer transformer;

    private final Map<String, List<WeakReference<ClassLoader>>> loaders = new ConcurrentHashMap<>();
    private final Map<String, Long> hashes = new ConcurrentHashMap<>();
    final List<ReloadListener> listeners = new CopyOnWriteArrayList<>();
    /** Internal names of loaded application classes that use an @OnReload annotation. */
    final Set<String> onReloadClasses = ConcurrentHashMap.newKeySet();
    /** Created on the first structural reload, so start-up never loads the bytecode library. */
    private volatile Structural structural;

    private long reloadCount;
    /** Attached to a running JVM: classes loaded before the agent weren't recorded. */
    volatile boolean lateAttach;

    ReloadEngine(Instrumentation inst, Config config) {
        this.inst = inst;
        this.config = config;
        this.apps = new AppClasses(config.dirs);
        // stubs are pointless with enhanced redefinition but harmless, and the mode isn't known yet
        this.transformer = new Transformer(this, config.objectStubs && !"enhanced".equals(config.mode));
        inst.addTransformer(transformer, true);
    }

    AppClasses apps() { return apps; }

    Context context() { return structural().context; }

    /** The structural engine, or null when no reload changed a class's shape yet. */
    Structural structuralIfStarted() { return structural; }

    Structural structural() {
        Structural s = structural;
        if (s == null) {
            synchronized (this) {
                s = structural;
                if (s == null) structural = s = new Structural(this);
            }
        }
        return s;
    }

    boolean isEnhanced() { return enhanced; }

    /** Decided on the first reload rather than at start-up, which it would only slow down. */
    private void decideMode() {
        if (modeKnown) return;
        enhanced = switch (config.mode) {
            case "enhanced" -> true;
            case "stock" -> false;
            default -> Main.enhancedRedefinitionEnabled(inst);
        };
        modeKnown = true;
        Log.info(enhanced ? "Enhanced class redefinition available: every kind of change reloads natively"
                : "Stock JVM: structural changes go through HotBrew's companion classes");
    }

    void recordLoaded(String name, ClassLoader loader, byte[] bytes) {
        List<WeakReference<ClassLoader>> l = loaders.get(name);
        if (l == null) {
            l = new CopyOnWriteArrayList<>();
            List<WeakReference<ClassLoader>> prev = loaders.putIfAbsent(name, l);
            if (prev != null) l = prev;
        }
        // web applications that restart leave dead loaders behind
        if (!l.isEmpty()) l.removeIf(r -> r.get() == null);
        l.add(new WeakReference<>(loader));
        hashes.putIfAbsent(name, crc(bytes));
    }

    private static long crc(byte[] b) {
        CRC32C c = new CRC32C();
        c.update(b, 0, b.length);
        return c.getValue() ^ ((long) b.length << 32);
    }

    /** Result of one batch, for logging and tests. */
    public record Result(int reloaded, int added, List<String> failed, double millis, boolean structural) {}

    /** Applies class files that changed before the watcher was up. Only classes that are already loaded matter. */
    void catchUp(Collection<Path> files) {
        List<Path> loaded = new ArrayList<>();
        for (Path f : files) {
            String name = apps.classNameOf(f);
            if (name != null && loaders.containsKey(name)) loaded.add(f);
        }
        if (!loaded.isEmpty()) reload(loaded);
    }

    Result reload(Collection<Path> files) {
        return reload(files, Set.of());
    }

    /**
     * @param created files that did not exist before: their classes are new to listeners even if
     *                the application happened to load them before this batch was processed
     */
    synchronized Result reload(Collection<Path> files, Set<Path> created) {
        forgetDefined();
        try {
            return reloadBatch(files, created);
        } finally {
            forgetDefined();
        }
    }

    private Result reloadBatch(Collection<Path> files, Set<Path> created) {
        decideMode();
        long t0 = System.nanoTime();
        Map<Class<?>, byte[]> targets = new LinkedHashMap<>();
        Map<String, Long> newHashes = new HashMap<>();
        List<String> fresh = new ArrayList<>();
        for (Path file : files) {
            String name = apps.classNameOf(file);
            if (name == null) continue;
            edited.add(name);
            byte[] bytes = readStable(file);
            if (bytes == null) continue;
            long h = crc(bytes);
            Long old = hashes.get(name);
            if (old != null && old == h) {
                if (created.contains(file)) fresh.add(name.replace('/', '.'));
                continue;
            }
            List<Class<?>> loaded = findLoaded(name);
            if (loaded.isEmpty()) {
                fresh.add(name.replace('/', '.'));
                continue;
            }
            for (Class<?> c : loaded) targets.put(c, bytes);
            newHashes.put(name, h);
        }
        if (targets.isEmpty()) {
            if (!fresh.isEmpty()) {
                Log.debug(fresh.size() + " new class file(s), loaded on first use");
                fire(Set.of(), fresh);
            }
            return new Result(0, fresh.size(), List.of(), (System.nanoTime() - t0) / 1e6, false);
        }

        List<String> failed = new ArrayList<>();
        boolean structural = false;
        Set<Class<?>> done;
        if (enhanced) {
            done = redefineRaw(targets, failed);
        } else if (!Registry.anyStructural() && tryRedefine(targets)) {
            done = targets.keySet();
        } else {
            structural = true;
            Set<String> known = addedMembers();
            done = new LinkedHashSet<>(structural().redefine(targets, failed));
            done.addAll(relinkEarlierCallers(known, targets, newHashes, failed));
        }
        for (Class<?> c : done) {
            String n = c.getName().replace('.', '/');
            Long h = newHashes.get(n);
            if (h != null) hashes.put(n, h);
        }
        reloadCount += done.size();
        double ms = (System.nanoTime() - t0) / 1e6;
        if (!done.isEmpty()) {
            Log.info("Reloaded " + done.size() + (done.size() == 1 ? " class" : " classes") + " in "
                    + Math.round(ms * 10) / 10.0 + " ms" + (Log.verbose ? " " + names(done) : ""));
            fire(new LinkedHashSet<>(done), fresh);
        }
        return new Result(done.size(), fresh.size(), failed, ms, structural);
    }

    /** Internal names of the classes whose files changed since start-up: all the code that can be newer than the JVM's. */
    private final Set<String> edited = ConcurrentHashMap.newKeySet();

    private static Set<String> addedMembers() {
        Set<String> all = new HashSet<>(Registry.ADDED_METHODS);
        all.addAll(Registry.ADDED_FIELDS);
        return all;
    }

    /**
     * A compiler's output can arrive in more than one batch. When the caller of a new method or
     * field came in before the class that gains it, the caller was installed with a plain access
     * that the JVM cannot resolve, as the member only exists in HotBrew's bookkeeping. Now that
     * the member is known, such callers are installed again and reach it.
     */
    private Set<Class<?>> relinkEarlierCallers(Set<String> knownBefore, Map<Class<?>, byte[]> batch,
                                               Map<String, Long> newHashes, List<String> failed) {
        Set<String> names = new HashSet<>();
        for (String key : addedMembers()) {
            if (!knownBefore.contains(key)) names.add(key.substring(0, key.indexOf(' ')));
        }
        if (names.isEmpty()) return Set.of();
        Map<Class<?>, byte[]> callers = new LinkedHashMap<>();
        for (String name : edited) {
            List<Class<?>> loaded = new ArrayList<>(findLoaded(name));
            loaded.removeAll(batch.keySet());
            if (loaded.isEmpty()) continue;
            Path file = apps.fileOf(name);
            byte[] bytes = file == null ? null : readStable(file);
            if (bytes == null || !ClassFiles.mentionsAny(bytes, names)) continue;
            for (Class<?> c : loaded) callers.put(c, bytes);
            newHashes.put(name, crc(bytes));
        }
        if (callers.isEmpty()) return Set.of();
        Log.debug("installing again, to reach new members: " + names(callers.keySet()));
        return structural().redefine(callers, failed);
    }

    private static String names(Set<Class<?>> cs) {
        List<String> n = new ArrayList<>();
        for (Class<?> c : cs) n.add(c.getSimpleName().isEmpty() ? c.getName() : c.getSimpleName());
        return n.toString();
    }

    /** Loaded application classes with @OnReload methods. */
    Set<Class<?>> onReloadLoaded() {
        Set<Class<?>> out = new LinkedHashSet<>();
        for (String n : onReloadClasses) out.addAll(findLoaded(n));
        return out;
    }

    private void resetState(Set<Class<?>> done) {
        if (done.isEmpty()) return;
        if (config.resetStatics) {
            for (Class<?> c : done) report(c, Resets.clearStatics(c, config.resetToNull));
        }
        if (!config.reset.isEmpty()) {
            for (Class<?> c : inst.getAllLoadedClasses()) {
                if (config.reset.contains(c.getName())) report(c, Resets.clearStatics(c, config.resetToNull));
            }
        }
        if (config.resetLazy) resetLazy();
        int called = 0;
        for (Class<?> c : onReloadLoaded()) called += Resets.callOnReload(c, null, done);
        if (called > 0) Log.debug("called " + called + " @OnReload method(s)");
    }

    /**
     * Sets every lazily filled static map and collection of the application back to null, so
     * each is loaded again on its next use: all of them, in every loaded application class, not
     * only in the classes just reloaded. Returns how many fields were reset.
     */
    public synchronized int resetLazy() {
        long t0 = System.nanoTime();
        forgetDefined();
        int fields = 0;
        int classes = 0;
        for (Class<?> c : loadedAppClasses()) {
            Map<String, java.lang.reflect.Field> candidates = Lazy.candidates(c);
            if (candidates.isEmpty()) continue;
            byte[] bytes = classFile(c);
            if (bytes == null) continue;
            List<String> done;
            try {
                done = Lazy.reset(c, candidates, bytes);
            } catch (Throwable t) {
                Log.error("cannot look for lazily filled collections in " + c.getName(), t);
                continue;
            }
            if (done.isEmpty()) continue;
            fields += done.size();
            classes++;
            Log.info("Reset " + c.getSimpleName() + " " + done);
        }
        double ms = Math.round((System.nanoTime() - t0) / 1e5) / 10.0;
        if (fields == 0) Log.debug("no lazily filled collections to reset");
        else Log.info("Reset " + fields + (fields == 1 ? " lazily filled collection" : " lazily filled collections")
                + " in " + classes + (classes == 1 ? " class" : " classes") + " to null in " + ms + " ms");
        return fields;
    }

    private Set<Class<?>> loadedAppClasses() {
        Set<Class<?>> out = new LinkedHashSet<>();
        if (lateAttach) {
            // classes loaded before the agent were never recorded
            for (Class<?> c : inst.getAllLoadedClasses()) {
                if (c.isArray() || c.isPrimitive() || c.getClassLoader() == null) continue;
                try {
                    if (apps.isApp(c.getProtectionDomain())) out.add(c);
                } catch (Throwable ignored) {
                    // not ours to ask
                }
            }
        }
        for (String n : loaders.keySet()) out.addAll(findLoaded(n));
        return out;
    }

    /** The class file a loaded class would be read from now. */
    private static byte[] classFile(Class<?> c) {
        ClassLoader l = c.getClassLoader();
        if (l == null) return null;
        try (java.io.InputStream in = l.getResourceAsStream(c.getName().replace('.', '/') + ".class")) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException e) {
            return null;
        }
    }

    private static void report(Class<?> c, List<String> cleared) {
        if (!cleared.isEmpty()) Log.info("Cleared " + c.getSimpleName() + " " + cleared);
    }

    private void fire(Set<Class<?>> done, List<String> fresh) {
        resetState(done);
        for (ReloadListener l : listeners) {
            try {
                l.reloaded(done, fresh, inst);
            } catch (Throwable t) {
                Log.error("reload listener " + l.getClass().getName() + " failed", t);
            }
        }
    }

    // ------------------------------------------------------------------ direct redefinition

    private boolean tryRedefine(Map<Class<?>, byte[]> targets) {
        try {
            inst.redefineClasses(definitions(targets));
            return true;
        } catch (UnsupportedOperationException e) {
            Log.debug("shape changed, switching to structural reload: " + e.getMessage());
            return false;
        } catch (Throwable e) {
            Log.debug("direct redefinition failed (" + e + "), trying structural reload");
            return false;
        }
    }

    Set<Class<?>> redefineRaw(Map<Class<?>, byte[]> targets, List<String> failed) {
        try {
            inst.redefineClasses(definitions(targets));
            return targets.keySet();
        } catch (Throwable e) {
            // find out which class is at fault and apply the rest
            Set<Class<?>> ok = new LinkedHashSet<>();
            for (Map.Entry<Class<?>, byte[]> en : targets.entrySet()) {
                try {
                    inst.redefineClasses(new ClassDefinition(en.getKey(), en.getValue()));
                    ok.add(en.getKey());
                } catch (Throwable e2) {
                    failed.add(en.getKey().getName());
                    Log.error("cannot reload " + en.getKey().getName(), e2);
                }
            }
            return ok;
        }
    }

    private static ClassDefinition[] definitions(Map<Class<?>, byte[]> targets) {
        ClassDefinition[] defs = new ClassDefinition[targets.size()];
        int i = 0;
        for (Map.Entry<Class<?>, byte[]> e : targets.entrySet()) defs[i++] = new ClassDefinition(e.getKey(), e.getValue());
        return defs;
    }

    // ------------------------------------------------------------------ helpers

    private List<Class<?>> findLoaded(String internalName) {
        String binary = internalName.replace('/', '.');
        List<Class<?>> out = new ArrayList<>();
        List<WeakReference<ClassLoader>> refs = loaders.get(internalName);
        if (refs != null) {
            Set<ClassLoader> seen = new HashSet<>();
            for (WeakReference<ClassLoader> r : refs) {
                ClassLoader l = r.get();
                if (l == null || !seen.add(l)) continue;
                Class<?> c = loadedBy(l, binary);
                if (c != null && !out.contains(c)) out.add(c);
            }
            if (!out.isEmpty()) return out;
        }
        if (refs == null && !lateAttach) return out; // never loaded from a watched dir
        // Classes loaded before the agent was attached. Matching by name alone would also hit a
        // library or container class of the same name, so only classes from a watched directory count.
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if (!c.getName().equals(binary) || out.contains(c)) continue;
            try {
                if (apps.isApp(c.getProtectionDomain())) out.add(c);
            } catch (Throwable ignored) {
                // not ours to ask
            }
        }
        return out;
    }

    /** Classes already looked up, per defining loader. A class never changes identity, so this only grows. */
    private final Map<ClassLoader, Map<String, WeakReference<Class<?>>>> resolved = new java.util.WeakHashMap<>();
    /** What each loader has defined, read once per batch: asking the JVM means walking all its classes. */
    private final Map<ClassLoader, Map<String, Class<?>>> defined = new java.util.IdentityHashMap<>();

    /**
     * The class a loader defined under a name, or null. Goes through the instrumentation API:
     * ClassLoader.findLoadedClass would be a direct lookup, but calling it means opening java.lang
     * to every class on the class path.
     */
    private Class<?> loadedBy(ClassLoader loader, String binary) {
        synchronized (resolved) {
            Map<String, WeakReference<Class<?>>> byName = resolved.computeIfAbsent(loader, k -> new HashMap<>());
            WeakReference<Class<?>> known = byName.get(binary);
            Class<?> c = known == null ? null : known.get();
            if (c != null) return c;
            Map<String, Class<?>> all = defined.get(loader);
            if (all == null) {
                all = new HashMap<>();
                for (Class<?> k : inst.getInitiatedClasses(loader)) {
                    if (k.getClassLoader() == loader) all.put(k.getName(), k);
                }
                defined.put(loader, all);
            }
            c = all.get(binary);
            if (c != null) byName.put(binary, new WeakReference<>(c));
            return c;
        }
    }

    /** Forgets the per-batch view of what loaders have defined, so the next batch sees new classes. */
    private void forgetDefined() {
        synchronized (resolved) {
            defined.clear();
        }
    }

    /** Reads a class file, retrying while a compiler is still writing it. */
    private static byte[] readStable(Path file) {
        for (int attempt = 0; attempt < 10; attempt++) {
            try {
                byte[] b = Files.readAllBytes(file);
                if (ClassFiles.complete(b)) return b;
            } catch (NoSuchFileException e) {
                return null;
            } catch (IOException | RuntimeException e) {
                // partially written; retry
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        Log.debug("skipping unreadable class file " + file);
        return null;
    }

}
