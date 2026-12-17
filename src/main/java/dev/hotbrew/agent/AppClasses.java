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

    AppClasses(List<Path> roots) { this.roots = roots; }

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

    boolean isApp(String internalName) {
        return byName.computeIfAbsent(internalName, n -> {
            for (Path root : roots) {
                if (Files.isRegularFile(root.resolve(n + ".class"))) return Boolean.TRUE;
            }
            return Boolean.FALSE;
        });
    }

    boolean isApp(ProtectionDomain pd) {
        if (pd == null) return false;
        CodeSource cs = pd.getCodeSource();
        if (cs == null) return false;
        URL url = cs.getLocation();
        if (url == null || !"file".equals(url.getProtocol())) return false;
        return byLocation.computeIfAbsent(url.toString(), u -> {
            try {
                Path p = Paths.get(url.toURI()).toAbsolutePath().normalize();
                for (Path root : roots) if (p.startsWith(root) || root.startsWith(p) && p.equals(root)) return Boolean.TRUE;
            } catch (Exception ignored) {
                // not a local path
            }
            return Boolean.FALSE;
        });
    }
}
