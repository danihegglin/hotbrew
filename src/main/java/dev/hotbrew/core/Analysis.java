package dev.hotbrew.core;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Difference between the shape of a class as first loaded and a new version of it. */
public final class Analysis {
    public final ClassNode original;
    public final ClassNode next;
    /** Methods of {@link #next} that the original lacks (or whose static-ness changed), by key. */
    public final Map<String, MethodNode> addedMethods = new LinkedHashMap<>();
    /** Fields of {@link #next} that the original lacks, by key. */
    public final Map<String, FieldNode> addedFields = new LinkedHashMap<>();
    /** Reasons this version can't be applied on a stock JVM. Empty when it can. */
    public final List<String> problems = new ArrayList<>();

    private Analysis(ClassNode original, ClassNode next) {
        this.original = original;
        this.next = next;
    }

    public boolean hasAdditions() { return !addedMethods.isEmpty() || !addedFields.isEmpty(); }

    public static Analysis of(ClassNode original, ClassNode next) {
        Analysis a = new Analysis(original, next);
        a.run();
        return a;
    }

    static boolean isStatic(int access) { return (access & Opcodes.ACC_STATIC) != 0; }

    private void run() {
        if (!Objects.equals(original.superName, next.superName)) {
            problems.add("superclass changed from " + original.superName + " to " + next.superName);
        }
        if (!original.interfaces.equals(next.interfaces)) {
            problems.add("implemented interfaces changed");
        }
        int kindMask = Opcodes.ACC_INTERFACE | Opcodes.ACC_ANNOTATION | Opcodes.ACC_ENUM;
        if ((original.access & kindMask) != (next.access & kindMask)) {
            problems.add("class kind changed (class/interface/enum/annotation)");
        }
        if (!sameRecordComponents()) {
            problems.add("record components changed");
        }
        if ((next.version & 0xFFFF) < Opcodes.V1_7) {
            problems.add("class file targets Java 6 or older");
        }

        Map<String, MethodNode> orig = new LinkedHashMap<>();
        for (MethodNode m : original.methods) orig.put(Keys.of(m), m);
        for (MethodNode m : next.methods) {
            String key = Keys.of(m);
            MethodNode o = orig.get(key);
            if (o != null && isStatic(o.access) == isStatic(m.access)) {
                boolean wasAbstract = (o.access & Opcodes.ACC_ABSTRACT) != 0;
                boolean isAbstract = (m.access & Opcodes.ACC_ABSTRACT) != 0;
                if (wasAbstract && !isAbstract) {
                    problems.add("abstract method " + m.name + " became concrete");
                }
                if ((o.access & Opcodes.ACC_NATIVE) != (m.access & Opcodes.ACC_NATIVE)) {
                    problems.add("native modifier of " + m.name + " changed");
                }
                continue;
            }
            if (m.name.equals("<init>")) {
                problems.add("constructor added: " + m.desc);
                continue;
            }
            if (m.name.equals("<clinit>")) continue; // handled separately: never re-run by the JVM
            if ((m.access & Opcodes.ACC_NATIVE) != 0) {
                problems.add("native method added: " + m.name);
                continue;
            }
            addedMethods.put(key, m);
        }

        Map<String, FieldNode> origFields = new LinkedHashMap<>();
        for (FieldNode f : original.fields) origFields.put(Keys.of(f), f);
        for (FieldNode f : next.fields) {
            FieldNode o = origFields.get(Keys.of(f));
            if (o != null && isStatic(o.access) == isStatic(f.access)) continue;
            if ((f.access & Opcodes.ACC_ENUM) != 0) {
                problems.add("enum constant added: " + f.name);
                continue;
            }
            if (o != null) {
                problems.add("static modifier of field " + f.name + " changed");
                continue;
            }
            addedFields.put(Keys.of(f), f);
        }
    }

    private boolean sameRecordComponents() {
        if (original.recordComponents == null || next.recordComponents == null) {
            return original.recordComponents == next.recordComponents
                    || (original.recordComponents == null ? next.recordComponents.isEmpty() : original.recordComponents.isEmpty());
        }
        if (original.recordComponents.size() != next.recordComponents.size()) return false;
        for (int i = 0; i < original.recordComponents.size(); i++) {
            var a = original.recordComponents.get(i);
            var b = next.recordComponents.get(i);
            if (!a.name.equals(b.name) || !a.descriptor.equals(b.descriptor)) return false;
        }
        return true;
    }
}
