package dev.hotbrew.agent;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/** Knows which classes come from the watched output directories. */
final class AppClasses {
    private final List<Path> roots;
    private final ConcurrentHashMap<String, Boolean> byName = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> byLocation = new ConcurrentHashMap<>();

    AppClasses(List<Path> roots) { this.roots = new java.util.concurrent.CopyOnWriteArrayList<>(roots); }

    /** Adds a directory discovered at run time (a web application's WEB-INF/classes, say). */
    boolean addRoot(Path root) {
        Path p = root.toAbsolutePath().normalize();
        if (roots.contains(p) || !Files.isDirectory(p)) return false;
        roots.add(p);
        byName.clear();
        byLocation.clear();
        return true;
    }

    List<Path> roots() { return roots; }

    /** Internal class name for a class file under one of the roots, or null. */
    String classNameOf(Path file) {
        String fn = file.getFileName().toString();
        if (!fn.endsWith(".class") || fn.equals("module-info.class") || fn.equals("package-info.class")) return null;
        for (Path root : roots) {
            if (file.startsWith(root)) {
                String rel = root.relativize(file).toString().replace('\\', '/');
                String name = rel.substring(0, rel.length() - ".class".length());
                byName.put(name, Boolean.TRUE);
                return name;
            }
        }
        return null;
    }

    /** The class file of a class under one of the roots, or null. */
    Path fileOf(String internalName) {
        for (Path root : roots) {
            Path p = root.resolve(internalName + ".class");
            if (Files.isRegularFile(p)) return p;
        }
        return null;
    }

    boolean isApp(String internalName) {
        Boolean known = byName.get(internalName);
        if (known != null) return known;
        boolean found = false;
        for (Path root : roots) {
            if (Files.isRegularFile(root.resolve(internalName + ".class"))) {
                found = true;
                break;
            }
        }
        byName.put(internalName, found);
        return found;
    }

    boolean isApp(ProtectionDomain pd) {
        if (pd == null) return false;
        CodeSource cs = pd.getCodeSource();
        if (cs == null) return false;
        URL url = cs.getLocation();
        if (url == null || !"file".equals(url.getProtocol())) return false;
        String key = url.toString();
        Boolean known = byLocation.get(key);
        if (known != null) return known;
        boolean found = false;
        try {
            Path p = Paths.get(url.toURI()).toAbsolutePath().normalize();
            for (Path root : roots) {
                if (p.equals(root)) {
                    found = true;
                    break;
                }
            }
        } catch (Exception ignored) {
            // not a local path
        }
        byLocation.put(key, found);
        return found;
    }
}
