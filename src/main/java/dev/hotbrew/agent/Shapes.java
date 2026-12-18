package dev.hotbrew.agent;

import dev.hotbrew.core.Analysis;
import dev.hotbrew.core.Bridges;
import dev.hotbrew.rt.ClassState;
import dev.hotbrew.rt.FieldSlot;
import dev.hotbrew.rt.Registry;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What plugins need to make frameworks see members a reload added on a stock JVM, where
 * reflection only shows the class as first loaded.
 */
public final class Shapes {
    private Shapes() {}

    /** A field added by a reload. */
    public record AddedField(String name, Class<?> type, List<String> annotations, Map<String, Object> values, FieldSlot slot) {
        /** Attribute of an annotation on this field, by annotation descriptor, e.g. "Lorg/x/Value;" and "value". */
        public Object attribute(String annotationDesc, String attr) {
            Object v = values.get(annotationDesc + "#" + attr);
            return v;
        }
    }

    /**
     * Instance fields that reloads added to {@code c} (empty on enhanced JVMs, where they are real).
     * The type is null while its class cannot be loaded yet.
     */
    public static List<AddedField> addedFields(Class<?> c) {
        List<AddedField> out = new ArrayList<>();
        Analysis a = analysis(c);
        ClassState st = Registry.get(c);
        if (a == null || st == null) return out;
        for (FieldNode f : a.addedFields.values()) {
            if ((f.access & Opcodes.ACC_STATIC) != 0) continue;
            FieldSlot slot = st.addedFields.get(f.name + " " + f.desc);
            if (slot == null) continue;
            Class<?> type;
            try {
                type = typeOf(f.desc, c.getClassLoader());
            } catch (ClassNotFoundException e) {
                type = null; // its class file has not been written yet
            }
            List<String> anns = new ArrayList<>();
            Map<String, Object> values = new java.util.HashMap<>();
            if (f.visibleAnnotations != null) {
                for (AnnotationNode an : f.visibleAnnotations) {
                    anns.add(an.desc);
                    if (an.values != null) {
                        for (int i = 0; i + 1 < an.values.size(); i += 2) values.put(an.desc + "#" + an.values.get(i), an.values.get(i + 1));
                    }
                }
            }
            out.add(new AddedField(f.name, type, anns, values, slot));
        }
        return out;
    }

    private static final Map<Class<?>, Object[]> BRIDGES = new ConcurrentHashMap<>();

    /**
     * A class whose public methods mirror the instance methods reloads added to {@code c}, with
     * their annotations, invoking them on the object passed to its constructor. Null when there are
     * none. Cached per class version.
     */
    public static Class<?> bridge(Class<?> c) {
        ClassState st = Registry.get(c);
        Analysis a = analysis(c);
        if (st == null || a == null || st.companion == null) return null;
        Object[] cached = BRIDGES.get(c);
        if (cached != null && (int) cached[0] == st.version) return (Class<?>) cached[1];
        List<MethodNode> methods = new ArrayList<>();
        for (MethodNode m : a.addedMethods.values()) {
            int acc = m.access;
            if ((acc & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) != 0) continue;
            if (!Boolean.FALSE.equals(st.companionMethods.get(m.name + " " + m.desc))) continue;
            methods.add(m);
        }
        Class<?> bridge = null;
        if (!methods.isEmpty()) {
            String name = c.getName().replace('.', '/') + BRIDGE_MARK + st.version;
            try {
                byte[] bytes = Bridges.generate(a.next, methods, name, st.companion.getName().replace('.', '/'));
                bridge = Main.engine().structural().defineNextTo(c, bytes);
            } catch (Throwable t) {
                Log.error("cannot expose new methods of " + c.getName(), t);
            }
        }
        BRIDGES.put(c, new Object[] {st.version, bridge});
        return bridge;
    }

    /** Loaded application classes that have @OnReload methods (for plugins that know their instances). */
    public static Set<Class<?>> onReloadClasses() {
        ReloadEngine e = Main.engine();
        return e == null ? Set.of() : e.onReloadLoaded();
    }

    /**
     * Between the name of a class and the version number in the name of its bridge. A single "$":
     * Spring takes any class with "$$" in its name for a generated proxy and would then proxy the
     * bridge's superclass instead of the bridge.
     */
    public static final String BRIDGE_MARK = "$HBBridge$";

    public static boolean isBridge(Class<?> c) { return c.getName().contains(BRIDGE_MARK); }

    private static Analysis analysis(Class<?> c) {
        ReloadEngine e = Main.engine();
        Structural s = e == null ? null : e.structuralIfStarted();
        return s == null ? null : s.shape(c);
    }

    private static Class<?> typeOf(String desc, ClassLoader cl) throws ClassNotFoundException {
        org.objectweb.asm.Type t = org.objectweb.asm.Type.getType(desc);
        switch (t.getSort()) {
            case org.objectweb.asm.Type.BOOLEAN: return boolean.class;
            case org.objectweb.asm.Type.INT: return int.class;
            case org.objectweb.asm.Type.LONG: return long.class;
            case org.objectweb.asm.Type.DOUBLE: return double.class;
            case org.objectweb.asm.Type.FLOAT: return float.class;
            case org.objectweb.asm.Type.CHAR: return char.class;
            case org.objectweb.asm.Type.SHORT: return short.class;
            case org.objectweb.asm.Type.BYTE: return byte.class;
            case org.objectweb.asm.Type.ARRAY: return Class.forName(desc.replace('/', '.'), false, cl);
            default: return Class.forName(t.getClassName(), false, cl);
        }
    }
}
