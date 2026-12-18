package dev.hotbrew.it;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** End-to-end reload scenarios on a stock JVM. Each test edits a running application. */
class ReloadTest {
    private Harness h;

    @BeforeEach
    void setUp() throws Exception { h = new Harness(); }

    @AfterEach
    void tearDown() throws Exception { h.close(); }

    private static Map<String, String> src(String... pairs) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) m.put(pairs[i], pairs[i + 1]);
        return m;
    }

    private String[] agentArgs = {};

    private void boot(String probe, String... more) throws Exception {
        Map<String, String> s = src(more);
        s.put("app.Main", Harness.MAIN);
        s.put("app.Probe", probe);
        h.compile(s);
        h.start(agentArgs);
    }

    private String reload(String probe, String... more) throws Exception {
        Map<String, String> s = src(more);
        s.put("app.Probe", probe);
        return h.update(s);
    }

    private static String probe(String body) {
        return "package app;\nimport java.util.*;\nimport java.util.function.*;\npublic class Probe {\n" + body + "\n}\n";
    }

    @Test
    void methodBody() throws Exception {
        boot(probe("public Object run() { return \"v1\"; }"));
        assertEquals("v1", h.call());
        assertTrue(reload(probe("public Object run() { return \"v2\"; }")).contains("Reloaded"));
        assertEquals("v2", h.call());
    }

    @Test
    void addInstanceAndStaticMethods() throws Exception {
        boot(probe("int n = 41; public Object run() { return n; }"));
        assertEquals("41", h.call());
        reload(probe("""
                int n = 41;
                public Object run() { return twice(inc()) + ":" + label("x"); }
                private int inc() { return n + 1; }
                static int twice(int v) { return v * 2; }
                public String label(String s) { return s + n; }
                """));
        assertEquals("84:x41", h.call(), h.drainErr());
    }

    @Test
    void addFields() throws Exception {
        boot(probe("public Object run() { return \"start\"; }"));
        h.call();
        reload(probe("""
                int counter;
                long big = 7;
                String name = "fresh";
                static int calls = 100;
                static final String CONST = "K";
                public Object run() { counter++; calls++; return counter + "," + big + "," + name + "," + calls + "," + CONST + "," + new Probe().name; }
                """));
        if (Harness.enhanced()) {
            // the JVM adds real fields: existing objects and statics start at default values
            assertEquals("1,0,null,1,K,fresh", h.call(), h.drainErr());
        } else {
            // HotBrew gives existing objects the declared initial values too, computed on first access
            assertEquals("1,7,fresh,101,K,fresh", h.call(), h.drainErr());
            assertEquals("2,7,fresh,102,K,fresh", h.call());
        }
    }

    @Test
    void addLambdasAndMethodRefs() throws Exception {
        boot(probe("public Object run() { return List.of(1, 2, 3); }"));
        h.call();
        reload(probe("""
                public Object run() {
                    int base = 10;
                    Function<Integer, Integer> f = x -> x + base;
                    return List.of(1, 2, 3).stream().map(f).map(this::fmt).toList();
                }
                private String fmt(int v) { return "#" + v; }
                """));
        assertEquals("[#11, #12, #13]", h.call(), h.drainErr());
    }

    @Test
    void addToStringAndRemoveIt() throws Exception {
        boot(probe("public Object run() { return new Probe().toString().startsWith(\"app.Probe@\"); }"));
        assertEquals("true", h.call());
        reload(probe("public Object run() { return new Probe().toString(); } public String toString() { return \"pretty\"; }"));
        assertEquals("pretty", h.call(), h.drainErr());
        reload(probe("public Object run() { return new Probe().toString().startsWith(\"app.Probe@\"); }"));
        assertEquals("true", h.call(), h.drainErr());
    }

    @Test
    void newClassUsesNewMembers() throws Exception {
        boot(probe("public Object run() { return 1; }"));
        h.call();
        reload(probe("""
                private int secret = 5;
                public Object run() { Probe p = new Probe(); return new Helper().use(p) + p.new Inner().peek(); }
                int reveal() { return secret * 2; }
                private class Inner { int peek() { return secret; } }
                """), "app.Helper", """
                package app;
                class Helper { int use(Probe p) { return p.reveal() + 1; } }
                """);
        assertEquals("16", h.call(), h.drainErr());
    }

    @Test
    void virtualDispatchToAddedOverrides() throws Exception {
        String animal = "package app; public class Animal { public String name() { return \"animal\"; } }";
        String dog = "package app; public class Dog extends Animal { }";
        boot(probe("public Object run() { Animal a = new Dog(); return a.name(); }"), "app.Animal", animal, "app.Dog", dog);
        assertEquals("animal", h.call());
        reload(probe("public Object run() { Animal a = new Dog(); Animal b = new Animal(); return a.sound() + \"/\" + b.sound(); }"),
                "app.Animal", "package app; public class Animal { public String name() { return \"animal\"; } public String sound() { return \"...\"; } }",
                "app.Dog", "package app; public class Dog extends Animal { public String sound() { return \"woof+\" + super.sound(); } }");
        assertEquals("woof+.../...", h.call(), h.drainErr());
    }

    @Test
    void interfaceDefaultMethodAdded() throws Exception {
        String shape = "package app; public interface Shape { int sides(); }";
        String sq = "package app; public class Square implements Shape { public int sides() { return 4; } }";
        boot(probe("public Object run() { Shape s = new Square(); return s.sides(); }"), "app.Shape", shape, "app.Square", sq);
        assertEquals("4", h.call());
        reload(probe("public Object run() { Shape s = new Square(); return s.describe(); }"),
                "app.Shape", "package app; public interface Shape { int sides(); default String describe() { return sides() + \" sides\"; } }");
        assertEquals("4 sides", h.call(), h.drainErr());
    }

    @Test
    void manyVersionsInARow() throws Exception {
        boot(probe("public Object run() { return 0; }"));
        h.call();
        for (int v = 1; v <= 5; v++) {
            StringBuilder b = new StringBuilder("public Object run() { return ");
            for (int i = 1; i <= v; i++) b.append(i > 1 ? " + " : "").append("m").append(i).append("()");
            b.append("; }\n");
            for (int i = 1; i <= v; i++) b.append("int m").append(i).append("() { return ").append(i).append("; }\n");
            b.append("int f").append(v).append(" = 1;\n");
            reload(probe(b.toString()));
            assertEquals(String.valueOf(v * (v + 1) / 2), h.call(), h.drainErr());
        }
    }

    @Test
    void unsupportedChangeIsReportedAndAppKeepsRunning() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeFalse(Harness.enhanced(), "enhanced redefinition supports this change");
        boot(probe("public Object run() { return \"ok\"; }"));
        h.call();
        String msg = reload("package app; public class Probe extends java.util.ArrayList<String> { public Object run() { return \"x\"; } }");
        assertTrue(msg.contains("Cannot reload"), msg);
        assertEquals("ok", h.call());
    }

    @Test
    void addedOverrideReachesCallersThatWereNotRecompiled() throws Exception {
        String animal = "package app; public class Animal { public String name() { return \"animal\"; } }";
        String speaker = "package app; public class Speaker { static String speak(Animal a) { return a.name(); } }";
        boot(probe("public Object run() { return Speaker.speak(new Dog()) + \",\" + Speaker.speak(new Animal()); }"),
                "app.Animal", animal, "app.Speaker", speaker, "app.Dog", "package app; public class Dog extends Animal { }");
        assertEquals("animal,animal", h.call());
        Map<String, String> s = src("app.Dog",
                "package app; public class Dog extends Animal { public String name() { return \"dog:\" + super.name(); } }");
        h.update(s);
        assertEquals("dog:animal,animal", h.call(), h.drainErr());
        // and removing it again
        h.update(src("app.Dog", "package app; public class Dog extends Animal { }"));
        assertEquals("animal,animal", h.call(), h.drainErr());
    }

    @Test
    void anonymousAndNestedClassesAdded() throws Exception {
        boot(probe("""
                private final List<String> items = new ArrayList<>(List.of("b", "a"));
                public Object run() { return items; }
                static class Existing { }
                """));
        assertEquals("[b, a]", h.call());
        reload(probe("""
                private final List<String> items = new ArrayList<>(List.of("b", "a"));
                public Object run() {
                    List<String> copy = new ArrayList<>(items);
                    copy.sort(new Comparator<String>() {
                        public int compare(String x, String y) { return x.compareTo(y) * order(); }
                    });
                    return copy + "/" + new Counter().next() + new Counter().next();
                }
                private int order() { return 1; }
                static class Existing { }
                private static class Counter { private int n = 41; int next() { return ++n; } }
                """));
        assertEquals("[a, b]/4242", h.call(), h.drainErr());
    }

    private static final String CACHING_PROBE_V1 = """
            static final Map<String, String> CACHE = new HashMap<>();
            public Object run() { return CACHE.computeIfAbsent("k", k -> "v1") + Lookups.get(); }
            """;
    private static final String CACHING_PROBE_V2 = CACHING_PROBE_V1.replace("\"v1\"", "\"v2\"");
    private static final String LOOKUPS = """
            package app;
            public class Lookups {
                private static final java.util.List<String> SEEN = new java.util.ArrayList<>();
                static String get() { SEEN.add("x"); return "/" + SEEN.size(); }
                %s
            }
            """;

    @Test
    void staleCachesSurviveByDefault() throws Exception {
        boot(probe(CACHING_PROBE_V1), "app.Lookups", LOOKUPS.formatted(""));
        assertEquals("v1/1", h.call());
        reload(probe(CACHING_PROBE_V2));
        assertEquals("v1/2", h.call());
    }

    @Test
    void resetStaticsClearsCollectionsOfReloadedClasses() throws Exception {
        agentArgs = new String[] {"resetStatics=true"};
        boot(probe(CACHING_PROBE_V1), "app.Lookups", LOOKUPS.formatted(""));
        assertEquals("v1/1", h.call());
        reload(probe(CACHING_PROBE_V2));
        assertEquals("v2/2", h.call(), h.drainErr());
    }

    @Test
    void resetListClearsNamedClasses() throws Exception {
        agentArgs = new String[] {"reset=app.Lookups;app.Missing"};
        boot(probe(CACHING_PROBE_V1), "app.Lookups", LOOKUPS.formatted(""));
        assertEquals("v1/1", h.call());
        assertEquals("v1/2", h.call());
        reload(probe(CACHING_PROBE_V2));
        assertEquals("v1/1", h.call(), h.drainErr());
    }

    private static final String LAZY_LOOKUPS = """
            package app;
            public class Lookups {
                private static final java.util.List<String> SEEN = new java.util.ArrayList<>();
                private static java.util.List<String> lazy;
                static String get() {
                    String fresh = lazy == null ? "new" : "";
                    if (lazy == null) lazy = new java.util.ArrayList<>();
                    lazy.add("x");
                    SEEN.add("x");
                    return "/" + lazy.size() + fresh + "/" + SEEN.size();
                }
            }
            """;

    @Test
    void resetToNullSetsFieldsToNullAndEmptiesFinalOnes() throws Exception {
        agentArgs = new String[] {"reset=app.Lookups", "resetTo=null"};
        boot(probe("public Object run() { return \"v1\" + Lookups.get(); }"), "app.Lookups", LAZY_LOOKUPS);
        assertEquals("v1/1new/1", h.call());
        assertEquals("v1/2/2", h.call());
        reload(probe("public Object run() { return \"v2\" + Lookups.get(); }"));
        assertEquals("v2/1new/1", h.call(), h.drainErr());
    }

    @Test
    void resetLeavesFieldsInPlaceByDefault() throws Exception {
        agentArgs = new String[] {"reset=app.Lookups"};
        boot(probe("public Object run() { return \"v1\" + Lookups.get(); }"), "app.Lookups", LAZY_LOOKUPS);
        assertEquals("v1/1new/1", h.call());
        reload(probe("public Object run() { return \"v2\" + Lookups.get(); }"));
        assertEquals("v2/1/1", h.call(), h.drainErr());
    }

    private static final String MIXED_LOOKUPS = """
            package app;
            import java.util.*;
            public class Lookups {
                private static final List<String> FINAL = new ArrayList<>();
                private static List<String> eager = new ArrayList<>();
                private static List<String> assigned;
                private static List<String> lazy;
                private static volatile Map<String, String> doubleChecked;
                static { fill(); }
                private static void fill() { assigned = new ArrayList<>(); }
                private static Map<String, String> map() {
                    Map<String, String> m = doubleChecked;
                    if (m == null) {
                        synchronized (Lookups.class) {
                            m = doubleChecked;
                            if (m == null) doubleChecked = m = new HashMap<>();
                        }
                    }
                    return m;
                }
                static String get() {
                    if (lazy == null) lazy = new ArrayList<>();
                    for (Collection<String> c : List.of(FINAL, eager, assigned, lazy)) c.add("x");
                    map().put("k" + map().size(), "v");
                    return lazy.size() + "," + map().size() + "/" + FINAL.size() + "," + eager.size() + "," + assigned.size();
                }
            }
            """;

    @Test
    void resetLazySetsLazyCollectionsToNull() throws Exception {
        agentArgs = new String[] {"resetLazy=true"};
        boot(probe("public Object run() { return \"v1 \" + Lookups.get(); }"), "app.Lookups", MIXED_LOOKUPS);
        assertEquals("v1 1,1/1,1,1", h.call());
        assertEquals("v1 2,2/2,2,2", h.call());
        // Lookups itself is not reloaded; only its fields that started as null and are tested for it start over
        reload(probe("public Object run() { return \"v2 \" + Lookups.get(); }"));
        assertEquals("v2 1,1/3,3,3", h.call(), h.drainErr());
        assertTrue(h.drainErr().contains("Reset 2 lazily filled collections in 1 class"), h.drainErr());
        reload(probe("public Object run() { return \"v3 \" + Lookups.get(); }"));
        assertEquals("v3 1,1/4,4,4", h.call(), h.drainErr());
    }

    @Test
    void lazyCollectionsSurviveByDefault() throws Exception {
        boot(probe("public Object run() { return \"v1 \" + Lookups.get(); }"), "app.Lookups", MIXED_LOOKUPS);
        assertEquals("v1 1,1/1,1,1", h.call());
        reload(probe("public Object run() { return \"v2 \" + Lookups.get(); }"));
        assertEquals("v2 2,2/2,2,2", h.call(), h.drainErr());
    }

    @Test
    void callerThatArrivesBeforeTheNewMemberItCalls() throws Exception {
        String helper = "package app; public class Helper { static String base() { return \"v1\"; } %s }";
        boot(probe("public Object run() { return Helper.base(); }"), "app.Helper", helper.formatted(""));
        assertEquals("v1", h.call());
        // one compile, delivered as two batches: first the caller, then the class with the new members
        try (Harness staged = new Harness()) {
            Map<String, String> s = src("app.Helper", helper.formatted("static int count = 40; static String extra() { return \"v\" + (count + 2); }"));
            s.put("app.Main", Harness.MAIN);
            s.put("app.Probe", probe("public Object run() { return Helper.extra() + \"/\" + Helper.count; }"));
            staged.compile(s);
            assertTrue(h.deliver(staged.classes, "app/Probe.class").contains("Reloaded"));
            // fails, and the JVM remembers that it could not resolve the call
            if (!Harness.enhanced()) h.call();
            assertTrue(h.deliver(staged.classes, "app/Helper.class").contains("Reloaded"));
        }
        // natively added static fields start at their default value
        assertEquals(Harness.enhanced() ? "v2/0" : "v42/40", h.call(), h.drainErr());
    }

    @Test
    void watchingResumesAfterTheClassDirectoryIsDeleted() throws Exception {
        boot(probe("public Object run() { return \"v0\"; }"));
        // the watcher starts in the background: a first reload shows that it is up
        assertTrue(reload(probe("public Object run() { return \"v1\"; }")).contains("Reloaded"));
        assertEquals("v1", h.call());
        // what a clean build does: the directory goes away and comes back as a new one
        try (var files = Files.walk(h.classes)) {
            for (Path p : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(p);
        }
        Thread.sleep(500);
        Files.createDirectories(h.classes);
        assertTrue(reload(probe("public Object run() { return \"v2\"; }")).contains("Reloaded"));
        assertEquals("v2", h.call(), h.drainErr());
        // and it is watched like before, not only read once
        assertTrue(reload(probe("public Object run() { return \"v3\"; }")).contains("Reloaded"));
        assertEquals("v3", h.call(), h.drainErr());
    }

    @Test
    void onReloadMethodsAreCalled() throws Exception {
        String own = "package app; @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) public @interface OnReload { }";
        String lookups = LOOKUPS.formatted("""
                @OnReload private static void forget() { SEEN.clear(); }
                @dev.hotbrew.api.OnReload static void alsoWithHotBrewsAnnotation(java.util.Set<Class<?>> reloaded) { SEEN.add(reloaded.iterator().next().getSimpleName()); }
                """);
        h.extraClassPath = System.getProperty("hotbrew.agent.jar");
        boot(probe(CACHING_PROBE_V1), "app.OnReload", own, "app.Lookups", lookups);
        assertEquals("v1/1", h.call());
        assertEquals("v1/2", h.call());
        reload(probe(CACHING_PROBE_V2));
        String out = h.call();
        // both hooks ran (in either order): the list was cleared, and one of them saw the reloaded class
        assertTrue(out.equals("v1/2") || out.equals("v1/1"), out + "\n" + h.drainErr());
    }
}
