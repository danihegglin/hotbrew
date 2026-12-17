package dev.hotbrew.core;

import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

final class Keys {
    private Keys() {}
    static String of(MethodNode m) { return m.name + " " + m.desc; }
    static String of(FieldNode f) { return f.name + " " + f.desc; }
    static String of(String name, String desc) { return name + " " + desc; }
}
