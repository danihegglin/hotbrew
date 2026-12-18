package dev.hotbrew.agent;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.DirectoryStream;
import java.nio.file.LinkOption;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/**
 * Watches class output directories and hands over batches of changed files once writes go quiet,
 * so one compile becomes one reload.
 */
final class Watcher implements Runnable {
    private final WatchService ws;
    private final Map<WatchKey, Path> keys = new ConcurrentHashMap<>();
    private final int quietMillis;
    private final BiConsumer<Set<Path>, Set<Path>> sink;
    /** Class files that existed when their directory was first registered: later ones are new classes. */
    private final Set<Path> known = ConcurrentHashMap.newKeySet();
    private static final int MAX_BATCH_WAIT_MS = 1000;
    /** How often to look for a deleted root directory to come back (a "clean" build removes it). */
    private static final int LOST_ROOT_POLL_MS = 250;
    /** The directories asked for, as opposed to the subdirectories found in them. */
    private final Set<Path> roots = ConcurrentHashMap.newKeySet();
    /** Roots that were deleted. Their parents aren't watched, so nothing announces their return. */
    private final Set<Path> lost = new LinkedHashSet<>();
    /** The file system dropped events: what changed is unknown until the roots are read again. */
    private boolean overflowed;

    Watcher(Iterable<Path> roots, int quietMillis, BiConsumer<Set<Path>, Set<Path>> sink) throws IOException {
        this.ws = FileSystems.getDefault().newWatchService();
        // without this the JVM spends ~300 ms at exit waiting on the inotify poller thread
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                ws.close();
            } catch (IOException ignored) {
                // exiting anyway
            }
        }, "hotbrew-watcher-close"));
        this.quietMillis = quietMillis;
        this.sink = sink;
        for (Path r : roots) {
            this.roots.add(r);
            registerTree(r, initial);
        }
        known.addAll(initial);
    }

    /** Class files present when watching began; handed out once, for {@link #modifiedSince}. */
    private Set<Path> initial = new LinkedHashSet<>();

    /**
     * Class files written after the given time but before the watch was in place. The watcher
     * starts in the background, so a compile right after launch would otherwise go unnoticed.
     */
    Set<Path> modifiedSince(long millis) {
        Set<Path> all = initial;
        initial = null;
        Set<Path> out = new LinkedHashSet<>();
        if (all == null) return out;
        for (Path p : all) {
            try {
                if (Files.getLastModifiedTime(p).toMillis() >= millis) out.add(p);
            } catch (IOException e) {
                // gone again
            }
        }
        return out;
    }

    /**
     * Watches a directory tree. Class files are recognised by name, so only other entries cost a
     * stat call: big output directories register quickly.
     */
    private void registerTree(Path dir, Set<Path> found) throws IOException {
        WatchKey k = dir.register(ws, StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_MODIFY);
        keys.put(k, dir);
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            for (Path p : entries) {
                if (p.getFileName().toString().endsWith(".class")) {
                    if (found != null) found.add(p);
                } else if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    registerTree(p, found);
                }
            }
        }
    }

    @Override
    public void run() {
        Set<Path> pending = new LinkedHashSet<>();
        Set<Path> created = new LinkedHashSet<>();
        try {
            while (true) {
                WatchKey key = lost.isEmpty() ? ws.take() : ws.poll(LOST_ROOT_POLL_MS, TimeUnit.MILLISECONDS);
                long first = System.nanoTime();
                if (key != null) drain(key, pending, created);
                // keep collecting until the compiler has been quiet for a moment
                while (key != null) {
                    WatchKey more = ws.poll(quietMillis, TimeUnit.MILLISECONDS);
                    if (more == null) break;
                    drain(more, pending, created);
                    if ((System.nanoTime() - first) / 1_000_000 > MAX_BATCH_WAIT_MS) break;
                }
                restoreLost(pending, created);
                if (overflowed) {
                    overflowed = false;
                    Log.info("The file system dropped change events; checking all watched class files");
                    for (Path root : roots) rescan(root, pending, created);
                }
                if (!pending.isEmpty()) {
                    Set<Path> batch = new LinkedHashSet<>(pending);
                    pending.clear();
                    Set<Path> fresh = new LinkedHashSet<>(created);
                    created.clear();
                    try {
                        sink.accept(batch, fresh);
                    } catch (Throwable t) {
                        Log.error("reload failed", t);
                    }
                }
            }
        } catch (InterruptedException | ClosedWatchServiceException e) {
            // shutting down
        }
    }

    /** Watches deleted roots again once they are back. Their class files count as changed. */
    private void restoreLost(Set<Path> pending, Set<Path> created) {
        for (java.util.Iterator<Path> it = lost.iterator(); it.hasNext(); ) {
            Path root = it.next();
            if (!Files.isDirectory(root)) continue;
            if (rescan(root, pending, created)) {
                it.remove();
                Log.info("Watching " + root + " again");
            }
        }
    }

    /**
     * Registers a tree again and queues every class file in it: unchanged ones are recognised by
     * their content when the batch is applied. False when the tree could not be read.
     */
    private boolean rescan(Path root, Set<Path> pending, Set<Path> created) {
        try {
            Set<Path> found = new LinkedHashSet<>();
            registerTree(root, found);
            for (Path f : found) if (known.add(f)) created.add(f);
            pending.addAll(found);
            return true;
        } catch (IOException e) {
            Log.debug("cannot read " + root + ": " + e);
            return false;
        }
    }

    /** Starts watching another directory tree. Safe to call from any thread. */
    void addRoot(Path root) {
        roots.add(root);
        try {
            Set<Path> found = new LinkedHashSet<>();
            registerTree(root, found);
            known.addAll(found);
        } catch (IOException e) {
            Log.error("cannot watch " + root, e);
        }
    }

    private void drain(WatchKey key, Set<Path> pending, Set<Path> created) {
        Path dir = keys.get(key);
        for (WatchEvent<?> ev : key.pollEvents()) {
            if (ev.kind() == StandardWatchEventKinds.OVERFLOW) {
                overflowed = true;
                continue;
            }
            if (dir == null) continue;
            Path p = dir.resolve((Path) ev.context());
            if (Files.isDirectory(p)) {
                if (ev.kind() == StandardWatchEventKinds.ENTRY_CREATE) {
                    try {
                        Set<Path> found = new LinkedHashSet<>();
                        registerTree(p, found); // files may land before we start watching the new directory
                        for (Path f : found) if (known.add(f)) created.add(f);
                        pending.addAll(found);
                    } catch (IOException e) {
                        Log.debug("cannot watch " + p + ": " + e);
                    }
                }
            } else if (p.getFileName().toString().endsWith(".class")) {
                pending.add(p);
                if (known.add(p)) created.add(p);
            }
        }
        if (!key.reset()) {
            keys.remove(key);
            // a subdirectory is announced by its parent when it returns; a root has to be looked for
            if (dir != null && roots.contains(dir)) lost.add(dir);
        }
    }
}
