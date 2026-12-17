package dev.hotbrew.agent;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Settings, from agent arguments ({@code -javaagent:hotbrew.jar=dirs=out/classes,verbose=true})
 * or system properties ({@code -Dhotbrew.dirs=...}). Agent arguments win.
 */
final class Config {
    final List<Path> dirs;
    final int quietMillis;
    final boolean verbose;
    final boolean objectStubs;
    /** auto, enhanced (JetBrains Runtime / DCEVM) or stock. */
    final String mode;
    final boolean watch;

    private Config(Map<String, String> m) {
        String d = m.getOrDefault("dirs", "");
        List<Path> list = new ArrayList<>();
        String source = d.isEmpty() ? System.getProperty("java.class.path", "") : d;
        for (String s : source.split(d.isEmpty() ? File.pathSeparator : "[" + File.pathSeparator + ";]")) {
            if (s.isBlank()) continue;
            Path p = Paths.get(s.trim()).toAbsolutePath().normalize();
            if (Files.isDirectory(p)) list.add(p);
        }
        this.dirs = List.copyOf(list);
        this.quietMillis = Integer.parseInt(m.getOrDefault("quietMillis", "20"));
        this.verbose = Boolean.parseBoolean(m.getOrDefault("verbose", "false"));
        this.objectStubs = Boolean.parseBoolean(m.getOrDefault("objectStubs", "true"));
        this.mode = m.getOrDefault("mode", "auto");
        this.watch = Boolean.parseBoolean(m.getOrDefault("watch", "true"));
    }

    static Config parse(String agentArgs) {
        Map<String, String> m = new LinkedHashMap<>();
        for (String key : new String[] {"dirs", "quietMillis", "verbose", "objectStubs", "mode", "watch"}) {
            String v = System.getProperty("hotbrew." + key);
            if (v != null) m.put(key, v);
        }
        if (agentArgs != null) {
            for (String part : agentArgs.split(",")) {
                int eq = part.indexOf('=');
                if (eq > 0) m.put(part.substring(0, eq).trim(), part.substring(eq + 1).trim());
            }
        }
        return new Config(m);
    }
}
