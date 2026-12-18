package dev.hotbrew.agent;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Enumeration;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

/**
 * Agent entry point. Kept free of references to other HotBrew classes: when the runtime package
 * goes on the boot class path it has to get there before anything touches it, so the real start-up
 * happens in {@link Main}, reached reflectively after that.
 */
public final class HotBrewAgent {
    private HotBrewAgent() {}

    private static final String RT = "dev/hotbrew/rt/";

    public static void premain(String args, Instrumentation inst) throws Exception {
        start(args, inst, false);
    }

    public static void agentmain(String args, Instrumentation inst) throws Exception {
        start(args, inst, true);
    }

    private static synchronized void start(String args, Instrumentation inst, boolean late) throws Exception {
        if (System.getProperty("hotbrew.started") != null) return;
        System.setProperty("hotbrew.started", "true");
        // Only for class loaders that don't delegate to the application class loader (OSGi and the
        // like). Off by default because a boot class path append turns off CDS for non-boot classes.
        if (Boolean.parseBoolean(System.getProperty("hotbrew.bootRuntime"))
                || (args != null && args.contains("bootRuntime=true"))) {
            inst.appendToBootstrapClassLoaderSearch(new JarFile(runtimeJar()));
            Class.forName("dev.hotbrew.agent.Main")
                    .getMethod("start", String.class, Instrumentation.class, boolean.class)
                    .invoke(null, args, inst, late);
        } else {
            Main.start(args, inst, late);
        }
    }

    /** Copies the runtime package into its own jar so the boot loader serves exactly those classes. */
    private static File runtimeJar() throws IOException, URISyntaxException {
        Path src = Paths.get(HotBrewAgent.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        // goes on the boot class path: Files.createTempFile makes it readable and writable by the owner only
        File out = Files.createTempFile("hotbrew-rt", ".jar").toFile();
        out.deleteOnExit();
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(out))) {
            if (Files.isDirectory(src)) {
                Path dir = src.resolve(RT);
                try (Stream<Path> files = Files.list(dir)) {
                    for (Path p : (Iterable<Path>) files::iterator) {
                        jos.putNextEntry(new JarEntry(RT + p.getFileName()));
                        jos.write(Files.readAllBytes(p));
                        jos.closeEntry();
                    }
                }
            } else {
                try (JarFile jar = new JarFile(src.toFile())) {
                    Enumeration<JarEntry> en = jar.entries();
                    while (en.hasMoreElements()) {
                        JarEntry e = en.nextElement();
                        if (!e.getName().startsWith(RT) || e.isDirectory()) continue;
                        jos.putNextEntry(new JarEntry(e.getName()));
                        try (InputStream in = jar.getInputStream(e)) {
                            in.transferTo(jos);
                        }
                        jos.closeEntry();
                    }
                }
            }
        }
        return out;
    }
}
