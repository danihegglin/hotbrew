package dev.hotbrew.plugin.hibernate;

import dev.hotbrew.agent.ReloadListener;
import dev.hotbrew.agent.Shapes;
import dev.hotbrew.plugin.Reflect;
import dev.hotbrew.rt.Hooks;

import java.lang.annotation.Annotation;
import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * JPA / Hibernate: a session factory's mapping metadata is fixed when it is built, so when an
 * entity class changes (or a new one appears) the factory is rebuilt. Works for factories managed
 * by Spring ({@code LocalContainerEntityManagerFactoryBean} and friends, which is what Spring Boot
 * sets up): injected {@code EntityManagerFactory} and {@code EntityManager} proxies keep working
 * because they delegate to whatever native factory the bean currently holds. With
 * {@code hibernate.hbm2ddl.auto=update} (or {@code create}) the schema follows.
 */
public final class HibernatePlugin implements ReloadListener {
    private static final Set<String> MAPPED = Set.of(
            "jakarta.persistence.Entity", "jakarta.persistence.Embeddable", "jakarta.persistence.MappedSuperclass",
            "jakarta.persistence.Converter",
            "javax.persistence.Entity", "javax.persistence.Embeddable", "javax.persistence.MappedSuperclass",
            "javax.persistence.Converter");

    @Override
    public void reloaded(Set<Class<?>> reloaded, List<String> newClasses, Instrumentation inst) {
        List<Object> beans = Hooks.objects(Hooks.SPRING_EMF);
        if (beans.isEmpty()) return;
        boolean changed = false;
        for (Class<?> c : reloaded) {
            if (!isMapped(c)) continue;
            changed = true;
            if (!Shapes.addedFields(c).isEmpty()) {
                System.err.println("[HotBrew] Hibernate: fields added to entity " + c.getSimpleName() + " can't be mapped"
                        + " on a stock JVM (reflection doesn't see them). Run on JetBrains Runtime with"
                        + " -XX:+AllowEnhancedClassRedefinition to add persistent fields without a restart.");
            }
        }
        for (Object bean : beans) {
            try {
                List<String> added = newMappedClasses(bean, newClasses);
                if (!changed && added.isEmpty()) continue;
                registerManagedTypes(bean, added);
                long t0 = System.nanoTime();
                // close first: with hbm2ddl create-drop, closing afterwards would drop the new schema
                Object old = Reflect.call(bean, "getNativeEntityManagerFactory");
                if (old != null) {
                    try {
                        Reflect.call(old, "close");
                    } catch (RuntimeException e) {
                        // already closed
                    }
                }
                Reflect.call(bean, "afterPropertiesSet");
                System.err.println("[HotBrew] Hibernate: rebuilt the entity manager factory in "
                        + (System.nanoTime() - t0) / 1_000_000 + " ms" + (added.isEmpty() ? "" : ", new: " + added));
            } catch (Throwable t) {
                System.err.println("[HotBrew] Hibernate: cannot rebuild the entity manager factory: " + t);
            }
        }
    }

    private static boolean isMapped(Class<?> c) {
        try {
            for (Annotation a : c.getAnnotations()) {
                if (MAPPED.contains(a.annotationType().getName())) return true;
            }
        } catch (Throwable ignored) {
            // annotation classes missing: not a JPA class
        }
        return false;
    }

    private static List<String> newMappedClasses(Object bean, List<String> newClasses) {
        List<String> out = new ArrayList<>();
        if (newClasses.isEmpty()) return out;
        ClassLoader cl = (ClassLoader) Reflect.call(bean, "getBeanClassLoader");
        for (String n : newClasses) {
            Class<?> c = Reflect.load(cl, n);
            if (c != null && isMapped(c)) out.add(n);
        }
        return out;
    }

    /** Spring Boot hands the factory a fixed list of managed types; new entities have to be added to it. */
    @SuppressWarnings("unchecked")
    private static void registerManagedTypes(Object bean, List<String> added) {
        if (added.isEmpty()) return;
        Object pum = Reflect.fieldOrNull(bean, "internalPersistenceUnitManager");
        Object types = pum == null ? null : Reflect.fieldOrNull(pum, "managedTypes");
        if (types == null) return; // classpath scanning is in use and will find them
        try {
            List<String> names = (List<String>) Reflect.call(types, "getManagedClassNames");
            for (String n : added) if (!names.contains(n)) names.add(n);
        } catch (RuntimeException e) {
            // immutable list: swap in a mutable copy
            for (String field : new String[] {"managedClassNames"}) {
                Object current = Reflect.fieldOrNull(types, field);
                if (current instanceof List<?> l) {
                    List<String> copy = new ArrayList<>((List<String>) l);
                    for (String n : added) if (!copy.contains(n)) copy.add(n);
                    Reflect.setField(types, field, copy);
                }
            }
        }
    }
}
