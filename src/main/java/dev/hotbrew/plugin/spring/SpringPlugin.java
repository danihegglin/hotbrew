package dev.hotbrew.plugin.spring;

import dev.hotbrew.agent.ReloadListener;
import dev.hotbrew.agent.Shapes;
import dev.hotbrew.plugin.Reflect;
import dev.hotbrew.rt.Hooks;
import dev.hotbrew.rt.Registry;

import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Keeps running Spring application contexts in step with reloaded code: clears Spring's
 * reflection caches, re-injects dependencies into changed beans, registers new
 * {@code @Component} classes and re-detects request mappings of changed controllers.
 * Spring is reached only through reflection, so this works with any Spring 5.x to 7.x on the
 * class path and under any class loader (fat jars, devtools-free IDE runs, app servers).
 */
public final class SpringPlugin implements ReloadListener {
    private static final String[] MVC_MAPPINGS = {
            "org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping",
            "org.springframework.web.reactive.result.method.annotation.RequestMappingHandlerMapping",
    };

    public SpringPlugin() {
        Registry.RECEIVERS.add(SpringPlugin::targetOfProxy);
    }

    /**
     * For a class-based Spring proxy: a handle from the proxy to its target. A method that a reload
     * adds to a bean is not overridden by the proxy class made earlier, and the proxy object itself
     * has no injected fields, so the method has to run on the target. The proxy's advice
     * (transactions, security) does not apply to such a call.
     */
    private static MethodHandle targetOfProxy(Class<?> c) {
        if (!c.getName().contains("$$")) return null;
        Class<?> advised = Reflect.load(c.getClassLoader(), "org.springframework.aop.framework.Advised");
        Class<?> source = Reflect.load(c.getClassLoader(), "org.springframework.aop.TargetSource");
        if (advised == null || source == null || !advised.isAssignableFrom(c)) return null;
        try {
            MethodHandles.Lookup l = MethodHandles.publicLookup();
            MethodHandle getSource = l.findVirtual(advised, "getTargetSource", MethodType.methodType(source));
            MethodHandle getTarget = l.findVirtual(source, "getTarget", MethodType.methodType(Object.class));
            return MethodHandles.filterReturnValue(getSource, getTarget).asType(MethodType.methodType(Object.class, Object.class));
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    @Override
    public void reloaded(Set<Class<?>> reloaded, List<String> newClasses, Instrumentation inst) {
        for (Object ctx : Hooks.springContexts()) {
            try {
                if (!Boolean.TRUE.equals(Reflect.call(ctx, "isActive"))) continue;
                refresh(ctx, reloaded, newClasses);
            } catch (Throwable t) {
                System.err.println("[HotBrew] Spring refresh failed: " + t);
            }
        }
    }

    private final Set<Class<?>> retry = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

    private static String rootMessage(Throwable t) {
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        return String.valueOf(t.getMessage() == null ? t : t.getMessage());
    }

    private void refresh(Object ctx, Set<Class<?>> reloaded, List<String> newClasses) {
        ClassLoader cl = (ClassLoader) Reflect.call(ctx, "getClassLoader");
        if (cl == null) cl = ctx.getClass().getClassLoader();
        Object bf = Reflect.call(ctx, "getBeanFactory");
        clearCaches(cl, bf);

        // new beans first: changed beans may now depend on them
        List<String> added = registerNewComponents(ctx, cl, bf, newClasses);
        Set<String> changed = new LinkedHashSet<>();
        Set<Class<?>> onReload = reloaded.isEmpty() ? Set.of() : Shapes.onReloadClasses();
        // beans whose injection failed earlier get another go: the class they were waiting for
        // may have been compiled a moment later and arrived in this batch
        Set<Class<?>> inject = new LinkedHashSet<>(reloaded);
        synchronized (retry) {
            inject.addAll(retry);
        }
        if (!inject.isEmpty()) {
            for (String name : (String[]) Reflect.call(bf, "getSingletonNames")) {
                Object bean = Reflect.call(bf, "getSingleton", name);
                if (bean == null) continue;
                Object target = unwrap(bean, cl);
                for (Class<?> k = userClass(target.getClass()); k != null && !onReload.isEmpty(); k = k.getSuperclass()) {
                    if (onReload.contains(k)) dev.hotbrew.agent.Resets.callOnReload(k, target, reloaded);
                }
                Class<?> user = userClass(target.getClass());
                if (!inject.contains(user)) continue;
                try {
                    Reflect.call(bf, "autowireBean", target); // picks up new or changed @Autowired / @Value members
                    injectAddedFields(bf, target);
                    synchronized (retry) {
                        retry.remove(user);
                    }
                    changed.add(name);
                } catch (RuntimeException e) {
                    synchronized (retry) {
                        retry.add(user);
                    }
                    System.err.println("[HotBrew] Spring: could not inject " + name + " yet, retrying on the next reload: " + rootMessage(e));
                }
            }
        }
        int mappings = refreshMappings(cl, bf, inject, changed, added);
        if (!changed.isEmpty() || !added.isEmpty() || mappings > 0) {
            StringBuilder sb = new StringBuilder("[HotBrew] Spring: ");
            if (!changed.isEmpty()) sb.append("refreshed ").append(changed);
            if (!added.isEmpty()) sb.append(changed.isEmpty() ? "" : ", ").append("added ").append(added);
            if (mappings > 0) sb.append(", ").append(mappings).append(" request mapping(s) re-registered");
            System.err.println(sb);
        }
    }

    private static void clearCaches(ClassLoader cl, Object bf) {
        String[][] statics = {
                {"org.springframework.util.ReflectionUtils", "clearCache"},
                {"org.springframework.core.annotation.AnnotationUtils", "clearCache"},
                {"org.springframework.core.ResolvableType", "clearCache"},
                {"org.springframework.core.SerializableTypeWrapper", "clearCache"},
        };
        for (String[] s : statics) {
            Class<?> c = Reflect.load(cl, s[0]);
            if (c == null) continue;
            try {
                Reflect.callStatic(c, s[1]);
            } catch (RuntimeException ignored) {
                // not in this Spring version
            }
        }
        Class<?> cir = Reflect.load(cl, "org.springframework.beans.CachedIntrospectionResults");
        if (cir != null) {
            try {
                Reflect.callStatic(cir, "clearClassLoader", cl);
            } catch (RuntimeException ignored) {
                // not in this Spring version
            }
        }
        try {
            Reflect.call(bf, "clearMetadataCache");
        } catch (RuntimeException ignored) {
            // not a ConfigurableListableBeanFactory
        }
        Object bpps = Reflect.call(bf, "getBeanPostProcessors");
        if (bpps instanceof List<?> list) {
            for (Object bpp : list) {
                for (String f : new String[] {"injectionMetadataCache", "candidateConstructorsCache", "lookupMethodsChecked"}) {
                    clearIfCollection(Reflect.fieldOrNull(bpp, f));
                }
            }
        }
    }

    private static void clearIfCollection(Object o) {
        try {
            if (o instanceof Map<?, ?> m) m.clear();
            else if (o instanceof java.util.Collection<?> c) c.clear();
        } catch (UnsupportedOperationException ignored) {
            // immutable: nothing cached
        }
    }

    private static final String AUTOWIRED = "Lorg/springframework/beans/factory/annotation/Autowired;";
    private static final String VALUE = "Lorg/springframework/beans/factory/annotation/Value;";
    private static final String[] INJECT = {AUTOWIRED, "Ljakarta/inject/Inject;", "Ljakarta/annotation/Resource;",
            "Ljavax/inject/Inject;", "Ljavax/annotation/Resource;"};

    /**
     * On a stock JVM, fields a reload added are invisible to reflection, so Spring's own injection
     * skips them; inject them here (by type, and @Value placeholders).
     */
    private static void injectAddedFields(Object bf, Object target) {
        RuntimeException missing = null;
        for (Shapes.AddedField f : Shapes.addedFields(userClass(target.getClass()))) {
            try {
                Object value;
                if (anyOf(f.annotations(), INJECT)) {
                    // a dependency that is not there yet is retried by the caller on the next reload
                    if (f.type() == null) {
                        missing = new IllegalStateException("type of new field " + f.name() + " is not available");
                        continue;
                    }
                    try {
                        value = Reflect.call(bf, "getBean", f.type());
                    } catch (RuntimeException e) {
                        missing = e;
                        continue;
                    }
                } else if (f.annotations().contains(VALUE)) {
                    Object expr = f.attribute(VALUE, "value");
                    Object resolved = Reflect.call(bf, "resolveEmbeddedValue", expr);
                    Object converter = Reflect.call(bf, "getTypeConverter");
                    if (f.type() == null) continue;
                    value = Reflect.call(converter, "convertIfNecessary", resolved, boxed(f.type()));
                } else {
                    continue;
                }
                f.slot().put(target, value);
            } catch (RuntimeException e) {
                System.err.println("[HotBrew] Spring: cannot inject new field " + f.name() + ": " + e);
            }
        }
        if (missing != null) throw missing;
    }

    private static boolean anyOf(List<String> have, String[] want) {
        for (String w : want) if (have.contains(w)) return true;
        return false;
    }

    private static Class<?> boxed(Class<?> c) {
        if (!c.isPrimitive()) return c;
        return java.lang.invoke.MethodType.methodType(c).wrap().returnType();
    }

    private static Object unwrap(Object bean, ClassLoader cl) {
        Class<?> advised = Reflect.load(cl, "org.springframework.aop.framework.Advised");
        if (advised != null && advised.isInstance(bean)) {
            try {
                Object target = Reflect.call(Reflect.call(bean, "getTargetSource"), "getTarget");
                if (target != null) return target;
            } catch (RuntimeException ignored) {
                // fall back to the proxy itself
            }
        }
        return bean;
    }

    static Class<?> userClass(Class<?> c) {
        while (c.getName().contains("$$") && c.getSuperclass() != null && c.getSuperclass() != Object.class) {
            c = c.getSuperclass();
        }
        return c;
    }

    // ---------------------------------------------------------------- new components

    private List<String> registerNewComponents(Object ctx, ClassLoader cl, Object bf, List<String> newClasses) {
        List<String> added = new ArrayList<>();
        if (newClasses.isEmpty()) return added;
        Class<?> component = Reflect.load(cl, "org.springframework.stereotype.Component");
        Class<?> aeu = Reflect.load(cl, "org.springframework.core.annotation.AnnotatedElementUtils");
        Class<?> defType = Reflect.load(cl, "org.springframework.beans.factory.annotation.AnnotatedGenericBeanDefinition");
        Class<?> readerType = Reflect.load(cl, "org.springframework.context.annotation.AnnotatedBeanDefinitionReader");
        Class<?> namer = Reflect.load(cl, "org.springframework.context.annotation.AnnotationBeanNameGenerator");
        if (component == null || aeu == null || defType == null || readerType == null || namer == null) return added;
        Set<String> roots = scanRoots(cl, bf, aeu);
        // Spring's own reader, so that @Profile and @Conditional decide as they would at start-up
        Object reader = Reflect.newInstance(readerType, bf, Reflect.call(ctx, "getEnvironment"));
        List<String> defined = new ArrayList<>();
        for (String cn : newClasses) {
            if (!inRoots(cn, roots)) continue;
            Class<?> c = Reflect.load(cl, cn);
            if (c == null || c.isInterface() || Modifier.isAbstract(c.getModifiers()) || c.isAnonymousClass()
                    || (c.isMemberClass() && !Modifier.isStatic(c.getModifiers()))) continue;
            if (!Boolean.TRUE.equals(Reflect.callStatic(aeu, "hasAnnotation", c, component))) continue;
            Object def = Reflect.newInstance(defType, c);
            String name = (String) Reflect.call(Reflect.staticField(namer, "INSTANCE"), "generateBeanName", def, bf);
            if (Boolean.TRUE.equals(Reflect.call(bf, "containsBeanDefinition", name))) continue;
            Reflect.call(reader, "registerBean", c);
            // not there: a condition or profile on the class excludes it
            if (Boolean.TRUE.equals(Reflect.call(bf, "containsBeanDefinition", name))) defined.add(name);
        }
        // define everything first: new beans may depend on each other
        for (String name : defined) {
            try {
                Reflect.call(bf, "getBean", name);
                added.add(name);
            } catch (RuntimeException e) {
                System.err.println("[HotBrew] Spring: cannot create new bean " + name + ": " + e);
            }
        }
        return added;
    }

    /**
     * Packages component scanning covers: the base packages of @SpringBootApplication /
     * @ComponentScan classes, or the class's own package when it names none. Scan filters are not
     * evaluated.
     */
    private static Set<String> scanRoots(ClassLoader cl, Object bf, Class<?> aeu) {
        Set<String> roots = new LinkedHashSet<>();
        Class<?> scan = Reflect.load(cl, "org.springframework.context.annotation.ComponentScan");
        if (scan == null) return roots;
        for (String name : (String[]) Reflect.call(bf, "getBeanDefinitionNames")) {
            Object t;
            try {
                t = Reflect.call(bf, "getType", name);
            } catch (RuntimeException e) {
                continue;
            }
            if (!(t instanceof Class<?> type)) continue;
            type = userClass(type);
            if (!Boolean.TRUE.equals(Reflect.callStatic(aeu, "hasAnnotation", type, scan))) continue;
            int before = roots.size();
            try {
                // merged, so scanBasePackages of @SpringBootApplication and "value" count too
                Object a = Reflect.callStatic(aeu, "findMergedAnnotation", type, scan);
                if (a != null) {
                    for (String p : (String[]) Reflect.call(a, "basePackages")) if (!p.isBlank()) roots.add(p.trim());
                    for (Class<?> k : (Class<?>[]) Reflect.call(a, "basePackageClasses")) roots.add(k.getPackageName());
                }
            } catch (RuntimeException e) {
                // an unusual Spring version: fall back to the class's package
            }
            if (roots.size() == before) roots.add(type.getPackageName());
        }
        return roots;
    }

    private static boolean inRoots(String cn, Set<String> roots) {
        for (String r : roots) if (r.isEmpty() || cn.startsWith(r + ".")) return true;
        return false;
    }

    // ---------------------------------------------------------------- request mappings

    private static boolean bridgeOf(Class<?> bridge, Set<Class<?>> reloaded) {
        for (Class<?> c : reloaded) if (bridge.getName().startsWith(c.getName() + Shapes.BRIDGE_MARK)) return true;
        return false;
    }

    /** Handler methods a reload added to a controller (stock JVM): registered through a bridge. */
    private static int registerAddedHandlers(ClassLoader cl, Object bf, Object mapping, String beanName) {
        Object bean = Reflect.call(bf, "getSingleton", beanName);
        if (bean == null) return 0;
        Object target = unwrap(bean, cl);
        Class<?> bridge = Shapes.bridge(userClass(target.getClass()));
        if (bridge == null) return 0;
        Object handler = advised(cl, bf, Reflect.newInstance(bridge, target), beanName + ".hotbrew");
        int n = 0;
        for (java.lang.reflect.Method m : bridge.getDeclaredMethods()) {
            if (m.isSynthetic()) continue;
            Object info = Reflect.call(mapping, "getMappingForMethod", m, bridge);
            if (info == null) continue;
            Reflect.call(mapping, "registerMapping", info, handler, m);
            n++;
        }
        return n;
    }

    /**
     * Runs an object through the context's proxy creators, as a bean would be after initialization.
     * The bridge carries the annotations of the methods it stands for, so advice declared on a new
     * handler method (@PreAuthorize, @Transactional, @Validated) applies to calls through it.
     */
    private static Object advised(ClassLoader cl, Object bf, Object handler, String name) {
        Class<?> proxying = Reflect.load(cl, "org.springframework.aop.framework.ProxyProcessorSupport");
        if (proxying == null) return handler;
        Object bpps = Reflect.call(bf, "getBeanPostProcessors");
        if (!(bpps instanceof List<?> list)) return handler;
        for (Object bpp : list) {
            if (!proxying.isInstance(bpp)) continue;
            try {
                Object wrapped = Reflect.call(bpp, "postProcessAfterInitialization", handler, name);
                if (wrapped != null) handler = wrapped;
            } catch (RuntimeException e) {
                System.err.println("[HotBrew] Spring: cannot apply " + bpp.getClass().getSimpleName()
                        + " to new handler methods of " + name + ": " + rootMessage(e));
            }
        }
        return handler;
    }

    @SuppressWarnings("unchecked")
    private int refreshMappings(ClassLoader cl, Object bf, Set<Class<?>> reloaded, Set<String> changed, List<String> added) {
        if (changed.isEmpty() && added.isEmpty()) return 0;
        int count = 0;
        for (String mappingType : MVC_MAPPINGS) {
            Class<?> type = Reflect.load(cl, mappingType);
            if (type == null) continue;
            Map<String, Object> mappings = (Map<String, Object>) Reflect.call(bf, "getBeansOfType", type);
            for (Object mapping : mappings.values()) {
                Map<Object, Object> handlers = (Map<Object, Object>) Reflect.call(mapping, "getHandlerMethods");
                for (Map.Entry<Object, Object> e : handlers.entrySet()) {
                    Object hm = e.getValue();
                    Class<?> beanType = (Class<?>) Reflect.call(hm, "getBeanType");
                    Object bean = Reflect.call(hm, "getBean");
                    if (reloaded.contains(beanType) || (bean instanceof String s && changed.contains(s))
                            || (Shapes.isBridge(beanType) && bridgeOf(beanType, reloaded))) {
                        Reflect.call(mapping, "unregisterMapping", e.getKey());
                    }
                }
                Set<String> names = new LinkedHashSet<>(changed);
                names.addAll(added);
                for (String name : names) {
                    Object t = Reflect.call(bf, "getType", name);
                    if (!(t instanceof Class<?> beanType)) continue;
                    if (!Boolean.TRUE.equals(Reflect.call(mapping, "isHandler", beanType))) continue;
                    int before = ((Map<?, ?>) Reflect.call(mapping, "getHandlerMethods")).size();
                    Reflect.call(mapping, "detectHandlerMethods", name);
                    count += ((Map<?, ?>) Reflect.call(mapping, "getHandlerMethods")).size() - before;
                    count += registerAddedHandlers(cl, bf, mapping, name);
                }
            }
        }
        return count;
    }
}
