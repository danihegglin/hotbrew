package dev.hotbrew.it;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A Spring Boot app edited while it runs on a stock JVM. */
class SpringReloadTest {
    private Path src;
    private Path classes;
    private String cp;
    private Process process;
    private int port;
    private final BlockingQueue<String> log = new LinkedBlockingQueue<>();
    private final List<String> all = new ArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void setUp() throws Exception {
        Path dir = Files.createTempDirectory("hotbrew-spring");
        src = dir.resolve("src");
        classes = dir.resolve("classes");
        Files.createDirectories(src.resolve("demo"));
        Files.createDirectories(classes);
        cp = Files.readString(Path.of(System.getProperty("hotbrew.it.classpath"))).trim();
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        if (process != null) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
        }
    }

    private void write(String cls, String body) throws IOException {
        Files.writeString(src.resolve("demo/" + cls + ".java"), body);
    }

    private void compile() throws IOException {
        List<String> args = new ArrayList<>(List.of("-d", classes.toString(), "-cp", cp + java.io.File.pathSeparator + classes,
                "-parameters", "--release", "17"));
        try (var files = Files.list(src.resolve("demo"))) {
            files.forEach(f -> args.add(f.toString()));
        }
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        if (javac.run(null, null, null, args.toArray(new String[0])) != 0) throw new AssertionError("compile failed");
    }

    private String get(String path) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(),
                HttpResponse.BodyHandlers.ofString());
        return r.statusCode() == 200 ? r.body() : String.valueOf(r.statusCode());
    }

    private void awaitLine(String fragment) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline) {
            String l = log.poll(100, TimeUnit.MILLISECONDS);
            if (l != null && l.contains(fragment)) return;
        }
        throw new AssertionError("never saw '" + fragment + "'\n" + String.join("\n", all));
    }

    @Test
    void controllersServicesAndEndpointsReload() throws Exception {
        write("App", """
                package demo;
                @org.springframework.boot.autoconfigure.SpringBootApplication
                public class App { public static void main(String[] a) { org.springframework.boot.SpringApplication.run(App.class, a); } }
                """);
        write("GreetingService", """
                package demo;
                @org.springframework.stereotype.Service
                public class GreetingService { public String greet(String n) { return "Hello " + n; } }
                """);
        write("HelloController", """
                package demo;
                import org.springframework.web.bind.annotation.*;
                @RestController @RequestMapping("/api")
                public class HelloController {
                    private final GreetingService service;
                    public HelloController(GreetingService service) { this.service = service; }
                    @GetMapping("/hello") public String hello(@RequestParam(defaultValue = "world") String name) { return service.greet(name); }
                }
                """);
        compile();
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString()));
        cmd.addAll(Harness.jvmArgs());
        cmd.addAll(List.of("-javaagent:" + System.getProperty("hotbrew.agent.jar") + "=dirs=" + classes + ",quietMillis=10",
                "-cp", classes + java.io.File.pathSeparator + cp, "demo.App", "--server.port=" + port));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().remove("JAVA_TOOL_OPTIONS");
        pb.environment().remove("_JAVA_OPTIONS");
        process = pb.start();
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String l;
                while ((l = r.readLine()) != null) {
                    synchronized (all) { all.add(l); }
                    log.add(l);
                }
            } catch (IOException ignored) {
                // process ended
            }
        });
        t.setDaemon(true);
        t.start();
        awaitLine("Started App");
        assertEquals("Hello world", get("/api/hello"));

        // service body change, new component, new injected fields and a new endpoint in an existing controller
        write("GreetingService", """
                package demo;
                @org.springframework.stereotype.Service
                public class GreetingService { public String greet(String n) { return "Hi " + n; } }
                """);
        write("Counter", """
                package demo;
                @org.springframework.stereotype.Component
                public class Counter { private int n; public synchronized int next() { return ++n; } }
                """);
        write("HelloController", """
                package demo;
                import org.springframework.web.bind.annotation.*;
                @RestController @RequestMapping("/api")
                public class HelloController {
                    private final GreetingService service;
                    @org.springframework.beans.factory.annotation.Autowired private Counter counter;
                    @org.springframework.beans.factory.annotation.Value("${server.port}") private int port;
                    public HelloController(GreetingService service) { this.service = service; }
                    @GetMapping("/hello") public String hello(@RequestParam(defaultValue = "world") String name) { return service.greet(name) + " #" + counter.next(); }
                    @GetMapping("/bye/{who}") public String bye(@PathVariable String who) { return "Bye " + who + " " + (port > 0) + " #" + counter.next(); }
                }
                """);
        compile();
        awaitLine("Spring: refreshed");
        assertEquals("Hi world #1", get("/api/hello"), String.join("\n", all));
        assertEquals("Bye you true #2", get("/api/bye/you"));

        // brand-new controller, and a changed mapping
        write("TimeController", """
                package demo;
                import org.springframework.web.bind.annotation.*;
                @RestController
                public class TimeController { @GetMapping("/time") public String time() { return "noon"; } }
                """);
        write("HelloController", """
                package demo;
                import org.springframework.web.bind.annotation.*;
                @RestController @RequestMapping("/api")
                public class HelloController {
                    private final GreetingService service;
                    public HelloController(GreetingService service) { this.service = service; }
                    @GetMapping("/hey") public String hello(@RequestParam(defaultValue = "world") String name) { return service.greet(name); }
                }
                """);
        compile();
        awaitLine("Spring: refreshed");
        assertEquals("noon", get("/time"), String.join("\n", all));
        assertEquals("Hi world", get("/api/hey"));
        assertEquals("404", get("/api/hello"));
        assertEquals("404", get("/api/bye/you"));
    }
}
