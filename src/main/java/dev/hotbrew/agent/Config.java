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
    /** Classes whose static maps and collections are emptied after every reload. */
    final List<String> reset;
    /** Empty the static maps and collections of each class that was just reloaded. */
    final boolean resetStatics;
    /** What a reset leaves behind: false empties the collection, true sets the field to null. */
    final boolean resetToNull;
    /** After every reload, set all lazily filled static maps and collections of the application to null. */
    final boolean resetLazy;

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
        List<String> r = new ArrayList<>();
        for (String c : m.getOrDefault("reset", "").split("[;:]")) if (!c.isBlank()) r.add(c.trim());
        this.reset = List.copyOf(r);
        this.resetStatics = Boolean.parseBoolean(m.getOrDefault("resetStatics", "false"));
        String to = m.getOrDefault("resetTo", "empty");
        if (!to.equals("empty") && !to.equals("null")) {
            throw new IllegalArgumentException("resetTo must be empty or null, not " + to);
        }
        this.resetToNull = to.equals("null");
        this.resetLazy = Boolean.parseBoolean(m.getOrDefault("resetLazy", "false"));
    }

    static Config parse(String agentArgs) {
        Map<String, String> m = new LinkedHashMap<>();
        for (String key : new String[] {"dirs", "quietMillis", "verbose", "objectStubs", "mode", "watch", "reset", "resetStatics", "resetTo", "resetLazy"}) {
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
