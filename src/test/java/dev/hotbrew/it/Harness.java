package dev.hotbrew.it;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.StringWriter;
import java.io.Writer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Runs a small application in a child JVM with the agent attached, recompiles its sources and
 * talks to it over stdin/stdout. The application prints the result of {@code app.Probe#run()} for
 * every line it reads.
 */
final class Harness implements AutoCloseable {
    static final String MAIN = """
            package app;
            public class Main {
                public static void main(String[] args) throws Exception {
                    java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
                    Probe probe = new Probe();
                    System.out.println("READY");
                    String line;
                    while ((line = in.readLine()) != null) {
                        String out;
                        try {
                            out = String.valueOf(probe.run());
                        } catch (Throwable t) {
                            out = "EXCEPTION " + t;
                        }
                        System.out.println("OUT " + out.replace('\\n', '|'));
                    }
                }
            }
            """;

    final Path classes;
    /** Extra compile class path (the application under test never gets it at run time). */
    String extraClassPath;
    private Process process;
    private Writer stdin;
    private final BlockingQueue<String> stdout = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> stderr = new LinkedBlockingQueue<>();
    final List<String> log = new ArrayList<>();

    Harness() throws IOException {
        classes = Files.createTempDirectory("hotbrew-it");
    }

    void compile(Map<String, String> sources) {
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        StandardJavaFileManager fm = javac.getStandardFileManager(null, null, StandardCharsets.UTF_8);
        try {
            fm.setLocation(StandardLocation.CLASS_OUTPUT, List.of(classes.toFile()));
            List<java.io.File> cp = new ArrayList<>(List.of(classes.toFile()));
            if (extraClassPath != null) cp.add(new java.io.File(extraClassPath));
            fm.setLocation(StandardLocation.CLASS_PATH, cp);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        List<JavaFileObject> units = new ArrayList<>();
        for (Map.Entry<String, String> e : sources.entrySet()) {
            units.add(new SimpleJavaFileObject(URI.create("string:///" + e.getKey().replace('.', '/') + ".java"),
                    JavaFileObject.Kind.SOURCE) {
                @Override public CharSequence getCharContent(boolean ignore) { return e.getValue(); }
            });
        }
        StringWriter errors = new StringWriter();
        boolean ok = javac.getTask(errors, fm, null, List.of("-g", "--release", "17"), null, units).call();
        if (!ok) throw new AssertionError("compile failed:\n" + errors);
    }

    void start(String... extraAgentArgs) throws Exception {
        String agent = System.getProperty("hotbrew.agent.jar");
        if (agent == null) throw new IllegalStateException("hotbrew.agent.jar not set");
        String args = "dirs=" + classes + ",quietMillis=10" + (extraAgentArgs.length > 0 ? "," + String.join(",", extraAgentArgs) : "");
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString()));
        cmd.addAll(jvmArgs());
        cmd.addAll(List.of("-javaagent:" + agent + "=" + args, "-cp", classes.toString(), "app.Main"));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().remove("JAVA_TOOL_OPTIONS");
        pb.environment().remove("_JAVA_OPTIONS");
        process = pb.start();
        stdin = new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8);
        pump(new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)), stdout);
        pump(new BufferedReader(new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8)), stderr);
        String ready = stdout.poll(20, TimeUnit.SECONDS);
        if (!"READY".equals(ready)) throw new AssertionError("app did not start: " + ready + "\n" + drainErr());
    }

    private void pump(BufferedReader r, BlockingQueue<String> q) {
        Thread t = new Thread(() -> {
            try {
                String line;
                while ((line = r.readLine()) != null) {
                    synchronized (log) { log.add(line); }
                    q.add(line);
                }
            } catch (IOException ignored) {
                // process ended
            }
        });
        t.setDaemon(true);
        t.start();
    }

    /** Extra JVM flags for the application, e.g. -XX:+AllowEnhancedClassRedefinition on JetBrains Runtime. */
    static List<String> jvmArgs() {
        String a = System.getProperty("hotbrew.it.jvmArgs", "").trim();
        return a.isEmpty() ? List.of() : List.of(a.split("\\s+"));
    }

    static boolean enhanced() { return jvmArgs().contains("-XX:+AllowEnhancedClassRedefinition"); }

    String call() throws Exception {
        stdin.write("go\n");
        stdin.flush();
        String line = stdout.poll(20, TimeUnit.SECONDS);
        if (line == null || !line.startsWith("OUT ")) throw new AssertionError("unexpected output: " + line + "\n" + drainErr());
        return line.substring(4);
    }

    /** Recompiles and waits for the agent to report the reload (or a refusal). */
    String update(Map<String, String> sources) throws Exception {
        stderr.clear();
        compile(sources);
        return awaitReport();
    }

    /** Puts one compiled class file in place, as a slow compiler would, and waits for the agent's report. */
    String deliver(Path from, String file) throws Exception {
        stderr.clear();
        Files.copy(from.resolve(file), classes.resolve(file), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return awaitReport();
    }

    private String awaitReport() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        String result = null;
        while (System.nanoTime() < deadline) {
            // after the first report, wait until the agent has been quiet for a moment: a compile
            // can land in more than one batch
            String line = stderr.poll(result == null ? 100 : 400, TimeUnit.MILLISECONDS);
            if (line == null) {
                if (result != null) return result;
                continue;
            }
            if (line.contains("Reloaded") || line.contains("Cannot reload") || line.contains("ERROR")) {
                if (result == null || !result.contains("Cannot reload")) result = line;
            }
        }
        if (result != null) return result;
        throw new AssertionError("no reload reported\n" + drainErr());
    }

    String drainErr() {
        synchronized (log) { return String.join("\n", log); }
    }

    @Override
    public void close() throws Exception {
        if (process != null) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
        }
    }
}
