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
        compileTo(classes);
    }

    private void compileTo(Path out) throws IOException {
        List<String> args = new ArrayList<>(List.of("-d", out.toString(), "-cp", cp + java.io.File.pathSeparator + classes,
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

    /** The compiler writes class files one by one, so a change set can arrive as more than one reload batch: poll until it has converged. */
    private void awaitGet(String expected, String path) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        String got = get(path);
        while (!expected.equals(got) && System.nanoTime() < deadline) {
            Thread.sleep(50);
            got = get(path);
        }
        assertEquals(expected, got, logText());
    }

    private void awaitLine(String fragment) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline) {
            String l = log.poll(100, TimeUnit.MILLISECONDS);
            if (l != null && l.contains(fragment)) return;
        }
        throw new AssertionError("never saw '" + fragment + "'\n" + String.join("\n", all));
    }

    private void launch(String... appArgs) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString()));
        cmd.addAll(Harness.jvmArgs());
        cmd.addAll(List.of("-javaagent:" + System.getProperty("hotbrew.agent.jar") + "=dirs=" + classes + ",quietMillis=10",
                "-cp", classes + java.io.File.pathSeparator + cp, "demo.App", "--server.port=" + port));
        cmd.addAll(List.of(appArgs));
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
    }

    private String logText() {
        synchronized (all) { return String.join("\n", all); }
    }

    private static final String APP = """
            package demo;
            @org.springframework.boot.autoconfigure.SpringBootApplication
            public class App { public static void main(String[] a) { org.springframework.boot.SpringApplication.run(App.class, a); } }
            """;

    private static final String PERSON = """
            package demo;
            import jakarta.persistence.*;
            @Entity @Table(name = "%s")
            public class Person {
                @Id @GeneratedValue private Long id;
                private String name;
                %s
                protected Person() { }
                public Person(String name) { this.name = name; }
                public String getName() { return name; }
            }
            """;

    private static final String DTO = """
            package demo;
            public class PersonDto {
                private final Person p;
                public PersonDto(Person p) { this.p = p; }
                @com.fasterxml.jackson.annotation.JsonProperty("%s") public String getName() { return p.getName(); }
                %s
            }
            """;

    @Test
    void jacksonHibernateAndOnReload() throws Exception {
        write("App", APP);
        write("Person", PERSON.formatted("person", ""));
        write("PersonDto", DTO.formatted("name", ""));
        write("PersonRepository", """
                package demo;
                public interface PersonRepository extends org.springframework.data.jpa.repository.JpaRepository<Person, Long> { }
                """);
        write("Hits", """
                package demo;
                @org.springframework.stereotype.Component
                public class Hits {
                    private final java.util.List<String> seen = new java.util.ArrayList<>();
                    public synchronized int hit() { seen.add("x"); return seen.size(); }
                    @dev.hotbrew.api.OnReload synchronized void forget() { seen.clear(); }
                }
                """);
        write("PeopleController", """
                package demo;
                import org.springframework.web.bind.annotation.*;
                @RestController
                public class PeopleController {
                    private final PersonRepository repo;
                    private final Hits hits;
                    public PeopleController(PersonRepository repo, Hits hits) { this.repo = repo; this.hits = hits; }
                    @GetMapping("/add") public long add(@RequestParam("name") String name) { repo.save(new Person(name)); return repo.count(); }
                    @GetMapping("/people") public java.util.List<PersonDto> people() { return repo.findAll().stream().map(PersonDto::new).toList(); }
                    @GetMapping("/hits") public int hits() { return hits.hit(); }
                }
                """);
        cp = cp + java.io.File.pathSeparator + System.getProperty("hotbrew.agent.jar"); // for @OnReload at compile time
        compile();
        launch("--spring.jpa.hibernate.ddl-auto=update");
        awaitLine("Started App");
        assertEquals("1", get("/add?name=Ada"));
        assertEquals("[{\"name\":\"Ada\"}]", get("/people"));
        assertEquals("1", get("/hits"));
        assertEquals("2", get("/hits"));

        // Jackson: renamed JSON property. The @OnReload method of the Hits bean runs too.
        write("PersonDto", DTO.formatted("fullName", ""));
        compile();
        awaitLine("Reloaded");
        awaitGet("[{\"fullName\":\"Ada\"}]", "/people");
        awaitGet("1", "/hits");

        // Hibernate: the entity now maps to another table, which hbm2ddl creates on rebuild
        write("Person", PERSON.formatted("person_v2", ""));
        compile();
        awaitLine("Hibernate: rebuilt");
        awaitGet("[]", "/people");
        assertEquals("1", get("/add?name=Grace"));

        if (Harness.enhanced()) {
            // with enhanced redefinition, new persistent fields and JSON properties appear too
            write("Person", PERSON.formatted("person_v2", "private Integer age = 36; public Integer getAge() { return age; }"));
            write("PersonDto", DTO.formatted("fullName", "public Integer getAge() { return p.getAge(); }"));
            compile();
            awaitLine("Hibernate: rebuilt");
            assertEquals("2", get("/add?name=Edsger"), logText());
            String people = get("/people");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!people.contains("\"age\":36") && System.nanoTime() < deadline) {
                Thread.sleep(50); // the DTO may arrive in a later batch than the entity
                people = get("/people");
            }
            org.junit.jupiter.api.Assertions.assertTrue(people.contains("\"age\":36"), people + "\n" + logText());
        }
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
        launch();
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
        awaitGet("Hi world #1", "/api/hello");
        awaitGet("Bye you true #2", "/api/bye/you"); // mappings are registered just after the code is live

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
        awaitGet("noon", "/time");
        awaitGet("Hi world", "/api/hey");
        awaitGet("404", "/api/hello");
        awaitGet("404", "/api/bye/you");
    }

    @Test
    void beanWhoseNewDependencyArrivesInALaterBatchIsInjectedThen() throws Exception {
        write("App", """
                package demo;
                @org.springframework.boot.autoconfigure.SpringBootApplication
                public class App { public static void main(String[] a) { org.springframework.boot.SpringApplication.run(App.class, a); } }
                """);
        write("HelloController", """
                package demo;
                import org.springframework.web.bind.annotation.*;
                @RestController
                public class HelloController { @GetMapping("/hello") public String hello() { return "v1"; } }
                """);
        compile();
        launch();
        awaitLine("Started App");
        assertEquals("v1", get("/hello"));

        write("Clock", """
                package demo;
                @org.springframework.stereotype.Component
                public class Clock { public String now() { return "noon"; } }
                """);
        write("HelloController", """
                package demo;
                import org.springframework.web.bind.annotation.*;
                @RestController
                public class HelloController {
                    @org.springframework.beans.factory.annotation.Autowired private Clock clock;
                    @GetMapping("/hello") public String hello() { return "v2 " + clock.now(); }
                }
                """);
        // a slow compiler: the controller's class file lands well before the class it now depends on
        Path staged = Files.createTempDirectory("hotbrew-staged");
        compileTo(staged);
        Files.copy(staged.resolve("demo/HelloController.class"), classes.resolve("demo/HelloController.class"),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        awaitLine("could not inject");
        Files.copy(staged.resolve("demo/Clock.class"), classes.resolve("demo/Clock.class"));
        awaitGet("v2 noon", "/hello");
    }

    @Test
    void addedMethodsOfProxiedBeansAndConditionalComponents() throws Exception {
        // a class-based proxy made at start-up cannot know methods added later; with enhanced
        // redefinition that is between the JVM and Spring, without HotBrew's linker in the call
        org.junit.jupiter.api.Assumptions.assumeFalse(Harness.enhanced());
        write("App", APP);
        write("Names", """
                package demo;
                @org.springframework.stereotype.Component
                public class Names { public String fix(String n) { return n.trim(); } }
                """);
        write("GreetingService", """
                package demo;
                @org.springframework.stereotype.Service
                public class GreetingService {
                    private final Names names;
                    public GreetingService(Names names) { this.names = names; }
                    @org.springframework.transaction.annotation.Transactional
                    public String greet(String n) { return "Hello " + names.fix(n); }
                }
                """);
        write("HelloController", """
                package demo;
                import org.springframework.web.bind.annotation.*;
                @RestController
                public class HelloController {
                    private final GreetingService service;
                    public HelloController(GreetingService service) { this.service = service; }
                    @GetMapping("/hello") public String hello() { return service.greet(" world ") + " " + service.getClass().getName().contains("$$"); }
                }
                """);
        compile();
        launch();
        awaitLine("Started App");
        assertEquals("Hello world true", get("/hello")); // the service is a proxy

        // A method added to the proxied service, called through the proxy: it has to run on the
        // target, which is the object holding the injected Names. And a handler method added with
        // @Transactional: the advice has to apply although the controller was not a proxy before.
        write("GreetingService", """
                package demo;
                @org.springframework.stereotype.Service
                public class GreetingService {
                    private final Names names;
                    public GreetingService(Names names) { this.names = names; }
                    @org.springframework.transaction.annotation.Transactional
                    public String greet(String n) { return "Hello " + names.fix(n); }
                    public String shout(String n) { return names.fix(n).toUpperCase(); }
                }
                """);
        write("HelloController", """
                package demo;
                import org.springframework.web.bind.annotation.*;
                import org.springframework.transaction.support.TransactionSynchronizationManager;
                @RestController
                public class HelloController {
                    private final GreetingService service;
                    public HelloController(GreetingService service) { this.service = service; }
                    @GetMapping("/hello") public String hello() { return service.shout(" world "); }
                    @org.springframework.transaction.annotation.Transactional
                    @GetMapping("/tx") public String tx() { return "tx " + TransactionSynchronizationManager.isActualTransactionActive(); }
                    @GetMapping("/notx") public String notx() { return "tx " + TransactionSynchronizationManager.isActualTransactionActive(); }
                }
                """);
        // new components: one that a profile excludes, one that it does not
        write("GhostController", """
                package demo;
                import org.springframework.web.bind.annotation.*;
                @RestController @org.springframework.context.annotation.Profile("not-active")
                public class GhostController { @GetMapping("/ghost") public String ghost() { return "boo"; } }
                """);
        write("TimeController", """
                package demo;
                import org.springframework.web.bind.annotation.*;
                @RestController @org.springframework.context.annotation.Profile("default")
                public class TimeController { @GetMapping("/time") public String time() { return "noon"; } }
                """);
        compile();
        awaitLine("Spring: ");
        awaitGet("WORLD", "/hello");
        awaitGet("tx true", "/tx");
        awaitGet("tx false", "/notx");
        awaitGet("noon", "/time");
        assertEquals("404", get("/ghost"), logText());
    }
}
