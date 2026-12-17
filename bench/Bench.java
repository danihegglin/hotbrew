import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * HotBrew benchmarks. Run from the repository root after `mvn package`:
 *
 *   java bench/Bench.java target/hotbrew-agent-0.1.0-SNAPSHOT.jar
 *
 * Measures start-up cost, reload latency (file written to new code running) and the speed of
 * calls into members added by a reload.
 */
public class Bench {
    static Path agent;
    static Path work;
    static final int CLASSES = 2000;

    public static void main(String[] args) throws Exception {
        agent = Path.of(args.length > 0 ? args[0] : "target/hotbrew-agent-0.1.0-SNAPSHOT.jar").toAbsolutePath();
        work = Files.createTempDirectory("hotbrew-bench");
        Path src = work.resolve("src");
        Path out = work.resolve("out");
        generate(src, CLASSES);
        compile(src, out, out);
        System.out.println("HotBrew benchmark: " + CLASSES + " application classes, " + Runtime.version()
                + ", " + Runtime.getRuntime().availableProcessors() + " cores");

        if (!Boolean.getBoolean("skipStartup")) startup(out);
        reloads(src, out);
    }

    // --------------------------------------------------------------------- app generation

    static void generate(Path src, int n) throws Exception {
        Path pkg = src.resolve("app");
        Files.createDirectories(pkg);
        for (int i = 0; i < n; i++) {
            Files.writeString(pkg.resolve("C" + i + ".java"), cls(i, "return " + i + ";", ""));
        }
        Files.writeString(pkg.resolve("Main.java"), """
                package app;
                public class Main {
                    public static void main(String[] a) throws Exception {
                        long t0 = System.nanoTime();
                        long sum = 0;
                        for (int i = 0; i < %d; i++) {
                            Class<?> c = Class.forName("app.C" + i);
                            sum += ((Work) c.getDeclaredConstructor().newInstance()).value();
                        }
                        System.out.println("LOADED " + (System.nanoTime() - t0) / 1000 + " " + sum);
                        if (a.length > 0 && a[0].equals("exit")) return;
                        Work w0 = new C0();
                        java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
                        String line;
                        while ((line = in.readLine()) != null) {
                            if (line.equals("v")) System.out.println("V " + w0.value());
                            else if (line.startsWith("loop ")) {
                                int k = Integer.parseInt(line.substring(5));
                                long best = Long.MAX_VALUE, r = 0;
                                for (int rep = 0; rep < 15; rep++) {
                                    long s = System.nanoTime();
                                    r += w0.loop(k);
                                    best = Math.min(best, System.nanoTime() - s);
                                }
                                System.out.println("LOOP " + best + " " + r);
                            }
                        }
                    }
                }
                """.formatted(n));
        Files.writeString(pkg.resolve("Work.java"), """
                package app;
                public interface Work { int value(); long loop(int n); }
                """);
    }

    static String cls(int i, String valueBody, String extra) {
        return """
                package app;
                public class C%d implements Work {
                    private int a = %d;
                    public int value() { %s }
                    public long loop(int n) { long s = 0; for (int i = 0; i < n; i++) s += step(i); return s; }
                    int step(int i) { return i ^ a; }
                    %s
                }
                """.formatted(i, i, valueBody, extra);
    }

    static void compile(Path src, Path out, Path cp) throws Exception {
        Files.createDirectories(out);
        List<String> files = new ArrayList<>();
        try (var s = Files.walk(src)) {
            s.filter(p -> p.toString().endsWith(".java")).forEach(p -> files.add(p.toString()));
        }
        List<String> args = new ArrayList<>(List.of("-d", out.toString(), "-cp", cp.toString(), "--release", "17"));
        args.addAll(files);
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        if (javac.run(null, null, null, args.toArray(new String[0])) != 0) throw new IllegalStateException("javac failed");
    }

    // --------------------------------------------------------------------- start-up

    static void startup(Path out) throws Exception {
        int runs = 7;
        long[] base = new long[runs], with = new long[runs];
        long[] baseLoad = new long[runs], withLoad = new long[runs];
        for (int r = 0; r < runs; r++) {
            long[] a = launchOnce(out, false);
            long[] b = launchOnce(out, true);
            base[r] = a[0]; baseLoad[r] = a[1];
            with[r] = b[0]; withLoad[r] = b[1];
        }
        System.out.printf("%nStart-up (median of %d)%n", runs);
        System.out.printf("  JVM start to %d classes loaded, no agent:   %6.1f ms (class loading %5.1f ms)%n", CLASSES, median(base) / 1e6, median(baseLoad) / 1e3);
        System.out.printf("  JVM start to %d classes loaded, HotBrew:    %6.1f ms (class loading %5.1f ms)%n", CLASSES, median(with) / 1e6, median(withLoad) / 1e3);
    }

    static long[] launchOnce(Path out, boolean withAgent) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(java()));
        if (withAgent) cmd.add("-javaagent:" + agent + "=dirs=" + out);
        cmd.addAll(List.of("-cp", out.toString(), "app.Main", "exit"));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD);
        clean(pb);
        long t0 = System.nanoTime();
        Process p = pb.start();
        BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
        String line = r.readLine();
        long t = System.nanoTime() - t0;
        p.waitFor();
        return new long[] {t, Long.parseLong(line.split(" ")[1])};
    }

    // --------------------------------------------------------------------- reloads

    static void reloads(Path src, Path out) throws Exception {
        App app = new App(out);
        app.expect("LOADED");
        System.out.println("\nReload latency (class file written until the new code answers; agent time from its log)");

        // warm up the reload path once, as an IDE session would
        timeReload(app, src, out, List.of(0), i -> cls(i, "return -1;", ""), "-1");

        List<Double> body = new ArrayList<>(), bodyAgent = new ArrayList<>();
        for (int v = 1; v <= 5; v++) {
            final int val = 1000 + v;
            double[] t = timeReload(app, src, out, List.of(0), i -> cls(i, "return " + val + ";", ""), String.valueOf(val));
            body.add(t[0]); bodyAgent.add(t[1]);
        }
        report("Method body change, 1 class", body, bodyAgent);

        List<Double> st = new ArrayList<>(), stAgent = new ArrayList<>();
        for (int v = 1; v <= 5; v++) {
            final int val = 2000 + v;
            final String m = "added" + v, f = "bonus" + v;
            String extra = "int " + m + "() { return " + val + " + " + f + "; } int " + f + " = 0;";
            double[] t = timeReload(app, src, out, List.of(0), i -> cls(i, "return " + m + "();", extra), String.valueOf(val));
            st.add(t[0]); stAgent.add(t[1]);
        }
        report("Added method + field, 1 class", st, stAgent);

        List<Integer> hundred = new ArrayList<>();
        for (int i = 0; i < 100; i++) hundred.add(i);
        List<Double> batch = new ArrayList<>(), batchAgent = new ArrayList<>();
        for (int v = 1; v <= 3; v++) {
            final int val = 3000 + v;
            double[] t = timeReload(app, src, out, hundred, i -> cls(i, "return " + (i == 0 ? val : i) + ";", ""), String.valueOf(val));
            batch.add(t[0]); batchAgent.add(t[1]);
        }
        report("Method body change, 100 classes in one compile", batch, batchAgent);

        // call speed: loop over an original method vs. over a method added by a reload
        System.out.println("\nCall speed in reloaded code (best of 15 runs, 50M calls)");
        timeReload(app, src, out, List.of(0), i -> cls(i, "return 7;", ""), "7");
        double orig = loop(app);
        timeReload(app, src, out, List.of(0), i -> cls(i, "return 8;", "int step2(int i) { return i ^ a; }")
                .replace("s += step(i)", "s += step2(i)"), "8");
        double added = loop(app);
        timeReload(app, src, out, List.of(0), i -> cls(i, "return 9;", "int step3(int i) { return i ^ extraField; } int extraField = 5;")
                .replace("s += step(i)", "s += step3(i)"), "9");
        double addedField = loop(app);
        System.out.printf("  original method:                         %.2f ns/call%n", orig);
        System.out.printf("  method added by a reload:                %.2f ns/call%n", added);
        System.out.printf("  added method reading an added field:     %.2f ns/call%n", addedField);
        app.close();
    }

    static double loop(App app) throws Exception {
        int n = 50_000_000;
        app.send("loop " + n);
        String line = app.expect("LOOP");
        return Long.parseLong(line.split(" ")[1]) / (double) n;
    }

    interface Gen { String source(int i); }

    static double[] timeReload(App app, Path src, Path out, List<Integer> which, Gen gen, String expected) throws Exception {
        Path stage = work.resolve("stage");
        Path stageSrc = stage.resolve("src/app");
        Path stageOut = stage.resolve("out");
        Files.createDirectories(stageSrc);
        for (Integer i : which) Files.writeString(stageSrc.resolve("C" + i + ".java"), gen.source(i));
        compile(stage.resolve("src"), stageOut, out);
        app.stderr.clear();
        long t0 = System.nanoTime();
        for (Integer i : which) {
            Files.copy(stageOut.resolve("app/C" + i + ".class"), out.resolve("app/C" + i + ".class"), StandardCopyOption.REPLACE_EXISTING);
        }
        while (true) {
            app.send("v");
            String v = app.expect("V").substring(2);
            if (v.equals(expected)) break;
            if (System.nanoTime() - t0 > TimeUnit.SECONDS.toNanos(10)) throw new IllegalStateException("no reload: " + v);
        }
        double total = (System.nanoTime() - t0) / 1e6;
        double agentMs = Double.NaN;
        String l;
        while ((l = app.stderr.poll(200, TimeUnit.MILLISECONDS)) != null) {
            if (l.contains("Reloaded")) {
                agentMs = Double.parseDouble(l.replaceAll(".* in ([0-9.]+) ms.*", "$1"));
                break;
            }
        }
        for (Integer i : which) Files.deleteIfExists(stageSrc.resolve("C" + i + ".java"));
        return new double[] {total, agentMs};
    }

    static void report(String what, List<Double> total, List<Double> agent) {
        System.out.printf("  %-48s end-to-end %6.1f ms   agent %6.1f ms   (median)%n", what,
                median(total.stream().mapToDouble(d -> d).toArray()), median(agent.stream().mapToDouble(d -> d).toArray()));
    }

    // --------------------------------------------------------------------- plumbing

    static final class App implements AutoCloseable {
        final Process p;
        final Writer in;
        final BlockingQueue<String> stdout = new LinkedBlockingQueue<>();
        final BlockingQueue<String> stderr = new LinkedBlockingQueue<>();

        App(Path out) throws Exception {
            ProcessBuilder pb = new ProcessBuilder(java(), "-javaagent:" + agent + "=dirs=" + out + ",quietMillis=5" + System.getProperty("hb.args", ""),
                    "-cp", out.toString(), "app.Main");
            clean(pb);
            p = pb.start();
            in = new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8);
            pump(p.getInputStream(), stdout);
            pump(p.getErrorStream(), stderr);
        }

        void send(String s) throws Exception { in.write(s + "\n"); in.flush(); }

        String expect(String prefix) throws Exception {
            while (true) {
                String l = stdout.poll(30, TimeUnit.SECONDS);
                if (l == null) throw new IllegalStateException("timeout waiting for " + prefix + "; stderr: " + stderr);
                if (l.startsWith(prefix)) return l;
            }
        }

        static void pump(java.io.InputStream s, BlockingQueue<String> q) {
            Thread t = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(s))) {
                    String l;
                    while ((l = r.readLine()) != null) q.add(l);
                } catch (Exception ignored) { }
            });
            t.setDaemon(true);
            t.start();
        }

        @Override public void close() { p.destroyForcibly(); }
    }

    static String java() { return Path.of(System.getProperty("java.home"), "bin", "java").toString(); }

    static void clean(ProcessBuilder pb) {
        pb.environment().remove("JAVA_TOOL_OPTIONS");
        pb.environment().remove("_JAVA_OPTIONS");
    }

    static double median(long[] v) {
        long[] c = v.clone();
        Arrays.sort(c);
        return c[c.length / 2];
    }

    static double median(double[] v) {
        double[] c = v.clone();
        Arrays.sort(c);
        return c[c.length / 2];
    }
}
