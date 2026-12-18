package dev.hotbrew.it;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.BufferedReader;
import java.io.File;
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

/**
 * A plain servlet web application (exploded WAR layout) on Tomcat, with no HotBrew configuration:
 * the agent finds WEB-INF/classes through the web application class loader.
 */
class TomcatReloadTest {
    private Process process;
    private final BlockingQueue<String> log = new LinkedBlockingQueue<>();
    private final List<String> all = new ArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();
    private Path webSrc;
    private Path webClasses;
    private String cp;
    private int port;

    @AfterEach
    void tearDown() throws Exception {
        if (process != null) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
        }
    }

    private void compile(Path src, Path out, String classPath) throws IOException {
        List<String> args = new ArrayList<>(List.of("-d", out.toString(), "-cp", classPath, "--release", "17", "-proc:none"));
        try (var files = Files.walk(src)) {
            files.filter(f -> f.toString().endsWith(".java")).forEach(f -> args.add(f.toString()));
        }
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        if (javac.run(null, null, null, args.toArray(new String[0])) != 0) throw new AssertionError("compile failed");
    }

    private void servlet(String cls, String pattern, String body, String extra) throws IOException {
        Files.createDirectories(webSrc.resolve("shop"));
        Files.writeString(webSrc.resolve("shop/" + cls + ".java"), """
                package shop;
                import jakarta.servlet.annotation.WebServlet;
                import jakarta.servlet.http.*;
                @WebServlet("%s")
                public class %s extends HttpServlet {
                    @Override protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws java.io.IOException {
                        resp.getWriter().print(%s);
                    }
                    %s
                }
                """.formatted(pattern, cls, body, extra));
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
        throw new AssertionError("never saw '" + fragment + "'\n" + logText());
    }

    private String logText() {
        synchronized (all) { return String.join("\n", all); }
    }

    @Test
    void servletsReloadWithoutContextRestart() throws Exception {
        Path dir = Files.createTempDirectory("hotbrew-tomcat");
        Path launcherSrc = Files.createDirectories(dir.resolve("launcher-src"));
        Path launcher = Files.createDirectories(dir.resolve("launcher"));
        Path webapp = dir.resolve("webapp");
        webSrc = Files.createDirectories(dir.resolve("web-src"));
        webClasses = Files.createDirectories(webapp.resolve("WEB-INF/classes"));
        cp = Files.readString(Path.of(System.getProperty("hotbrew.it.classpath"))).trim();
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }

        Files.writeString(launcherSrc.resolve("Launcher.java"), """
                import org.apache.catalina.startup.Tomcat;
                public class Launcher {
                    public static void main(String[] a) throws Exception {
                        Tomcat tomcat = new Tomcat();
                        tomcat.setBaseDir(a[0]);
                        tomcat.setPort(Integer.parseInt(a[1]));
                        tomcat.getConnector();
                        tomcat.addWebapp("", a[2]);
                        tomcat.start();
                        System.out.println("TOMCAT STARTED");
                        tomcat.getServer().await();
                    }
                }
                """);
        compile(launcherSrc, launcher, cp);
        servlet("PriceServlet", "/price", "\"price:\" + 10", "");
        compile(webSrc, webClasses, cp);

        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString()));
        cmd.addAll(Harness.jvmArgs());
        // no dirs= setting: the launcher's class path has no application class directories at all
        cmd.addAll(List.of("-javaagent:" + System.getProperty("hotbrew.agent.jar") + "=quietMillis=10,dirs=" + dir.resolve("none"),
                "-cp", launcher + File.pathSeparator + cp, "Launcher", dir.resolve("base").toString(),
                String.valueOf(port), webapp.toString()));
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
        awaitLine("TOMCAT STARTED");
        assertEquals("price:10", get("/price"), logText());

        // body change plus a new helper method and field
        servlet("PriceServlet", "/price", "\"price:\" + withTax(10)", "private int tax = 2; private int withTax(int p) { return p + tax; }");
        compile(webSrc, webClasses, cp + File.pathSeparator + webClasses);
        awaitLine("Reloaded");
        // The servlet instance already exists. HotBrew's own field support runs the new field's
        // initializer for it; natively added fields (enhanced redefinition) start at their default.
        String price = Harness.enhanced() ? "price:10" : "price:12";
        assertEquals(price, get("/price"), logText());

        // a new servlet, and a changed URL pattern on the existing one
        // registered with everything its annotation says, not only the URL pattern
        Files.writeString(webSrc.resolve("shop/StockServlet.java"), """
                package shop;
                import jakarta.servlet.annotation.*;
                import jakarta.servlet.http.*;
                @WebServlet(urlPatterns = "/stock", loadOnStartup = 1, initParams = @WebInitParam(name = "unit", value = "kg"))
                public class StockServlet extends HttpServlet {
                    private String loaded = "no";
                    @Override public void init() { loaded = "init"; System.out.println("STOCK LOADED"); }
                    @Override protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws java.io.IOException {
                        resp.getWriter().print("stock:" + 5 + getInitParameter("unit") + ":" + loaded);
                    }
                }
                """);
        servlet("PriceServlet", "/prices", "\"price:\" + withTax(10)", "private int tax = 2; private int withTax(int p) { return p + tax; }");
        compile(webSrc, webClasses, cp + File.pathSeparator + webClasses);
        awaitLine("STOCK LOADED"); // loadOnStartup: loaded on registration, before any request
        awaitLine("Tomcat: ");
        Thread.sleep(500);
        assertEquals("stock:5kg:init", get("/stock"), logText());
        assertEquals(price, get("/prices"), logText());
        assertEquals("404", get("/price"), logText());
    }
}
