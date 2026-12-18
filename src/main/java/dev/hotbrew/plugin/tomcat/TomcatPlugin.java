package dev.hotbrew.plugin.tomcat;

import dev.hotbrew.agent.Main;
import dev.hotbrew.agent.ReloadListener;
import dev.hotbrew.plugin.Reflect;
import dev.hotbrew.rt.Hooks;

import java.lang.annotation.Annotation;
import java.lang.instrument.Instrumentation;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Tomcat, standalone or embedded. Each web application's class directories (WEB-INF/classes of an
 * exploded WAR, or whatever its class loader serves from directories) are watched automatically,
 * so no {@code dirs} setting is needed and the context never restarts. Servlets added with
 * {@code @WebServlet} are registered, and changed URL patterns are re-mapped.
 */
public final class TomcatPlugin implements ReloadListener {
    private static final Map<ClassLoader, List<Path>> ROOTS = new WeakHashMap<>();

    /** Called when a web application class loader has started, before it loads application classes. */
    public static void loaderStarted(Object loader) {
        List<Path> dirs = new ArrayList<>();
        Object urls = Reflect.call(loader, "getURLs");
        for (URL u : (URL[]) urls) {
            if (!"file".equals(u.getProtocol())) continue;
            try {
                Path p = Paths.get(u.toURI());
                if (Files.isDirectory(p)) dirs.add(p.toAbsolutePath().normalize());
            } catch (Exception ignored) {
                // not a local directory
            }
        }
        synchronized (ROOTS) {
            ROOTS.put((ClassLoader) loader, dirs);
        }
        for (Path p : dirs) Main.addRoot(p);
    }

    @Override
    public void reloaded(Set<Class<?>> reloaded, List<String> newClasses, Instrumentation inst) {
        for (Object ctx : Hooks.objects(Hooks.TOMCAT_CONTEXT)) {
            try {
                Object loaderHolder = Reflect.call(ctx, "getLoader");
                if (loaderHolder == null) continue;
                ClassLoader cl = (ClassLoader) Reflect.call(loaderHolder, "getClassLoader");
                if (cl == null) continue;
                Class<? extends Annotation> webServlet = webServlet(cl);
                if (webServlet == null) continue;
                for (Class<?> c : reloaded) {
                    if (c.getClassLoader() == cl) sync(ctx, c, webServlet);
                }
                for (String name : newClasses) {
                    if (!servedBy(cl, name)) continue;
                    Class<?> c = Reflect.load(cl, name);
                    if (c != null && c.getClassLoader() == cl) sync(ctx, c, webServlet);
                }
            } catch (Throwable t) {
                System.err.println("[HotBrew] Tomcat: cannot update servlets: " + t);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Class<? extends Annotation> webServlet(ClassLoader cl) {
        Class<?> c = Reflect.load(cl, "jakarta.servlet.annotation.WebServlet");
        if (c == null) c = Reflect.load(cl, "javax.servlet.annotation.WebServlet");
        return (Class<? extends Annotation>) c;
    }

    private static boolean servedBy(ClassLoader cl, String className) {
        List<Path> dirs;
        synchronized (ROOTS) {
            dirs = ROOTS.get(cl);
        }
        if (dirs == null) return false;
        String rel = className.replace('.', '/') + ".class";
        for (Path d : dirs) if (Files.isRegularFile(d.resolve(rel))) return true;
        return false;
    }

    /**
     * Applies what @WebServlet and @MultipartConfig say besides name and URL patterns, as Tomcat
     * does for the servlets it finds at start-up. Returns loadOnStartup.
     */
    private static int configure(Object wrapper, Class<?> c, Annotation webServlet) {
        for (Object p : (Object[]) Reflect.call(webServlet, "initParams")) {
            Reflect.call(wrapper, "addInitParameter", Reflect.call(p, "name"), Reflect.call(p, "value"));
        }
        Reflect.call(wrapper, "setAsyncSupported", Reflect.call(webServlet, "asyncSupported"));
        int loadOnStartup = (Integer) Reflect.call(webServlet, "loadOnStartup");
        Reflect.call(wrapper, "setLoadOnStartup", loadOnStartup);
        String api = webServlet.annotationType().getName().startsWith("jakarta.") ? "jakarta.servlet." : "javax.servlet.";
        ClassLoader cl = webServlet.annotationType().getClassLoader();
        Class<?> multipart = Reflect.load(cl, api + "annotation.MultipartConfig");
        Class<?> element = Reflect.load(cl, api + "MultipartConfigElement");
        if (multipart != null && element != null) {
            for (Annotation x : c.getAnnotations()) {
                if (x.annotationType() == multipart) {
                    Reflect.call(wrapper, "setMultipartConfigElement", Reflect.newInstance(element, x));
                }
            }
        }
        return loadOnStartup;
    }

    /** Makes the context's servlet registration match the class's @WebServlet annotation. */
    private static void sync(Object ctx, Class<?> c, Class<? extends Annotation> webServlet) {
        Annotation a = c.getAnnotation(webServlet);
        if (a == null) return;
        Set<String> wanted = new LinkedHashSet<>(Arrays.asList((String[]) Reflect.call(a, "urlPatterns")));
        wanted.addAll(Arrays.asList((String[]) Reflect.call(a, "value")));
        String name = (String) Reflect.call(a, "name");
        if (name.isEmpty()) name = c.getName();

        Object wrapper = null;
        for (Object child : (Object[]) Reflect.call(ctx, "findChildren")) {
            if (c.getName().equals(Reflect.call(child, "getServletClass"))) {
                wrapper = child;
                name = (String) Reflect.call(child, "getName");
                break;
            }
        }
        List<String> changes = new ArrayList<>();
        if (wrapper == null) {
            wrapper = Reflect.call(ctx, "createWrapper");
            Reflect.call(wrapper, "setName", name);
            Reflect.call(wrapper, "setServletClass", c.getName());
            int loadOnStartup = configure(wrapper, c, a);
            Reflect.call(ctx, "addChild", wrapper);
            if (loadOnStartup >= 0) {
                try {
                    Reflect.call(wrapper, "load"); // the context is already up, so nothing else would
                } catch (RuntimeException e) {
                    System.err.println("[HotBrew] Tomcat: cannot load " + c.getSimpleName() + " on registration: " + e);
                }
            }
            changes.add("registered " + c.getSimpleName());
        }
        for (String pattern : (String[]) Reflect.call(ctx, "findServletMappings")) {
            if (name.equals(Reflect.call(ctx, "findServletMapping", pattern)) && !wanted.remove(pattern)) {
                Reflect.call(ctx, "removeServletMapping", pattern);
                changes.add("unmapped " + pattern);
            }
        }
        for (String pattern : wanted) {
            Reflect.call(ctx, "addServletMappingDecoded", pattern, name);
            changes.add("mapped " + pattern);
        }
        if (!changes.isEmpty()) System.err.println("[HotBrew] Tomcat: " + String.join(", ", changes));
    }
}
