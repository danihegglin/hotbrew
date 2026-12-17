package dev.hotbrew.agent;

final class Log {
    private Log() {}
    static volatile boolean verbose;

    static void info(String msg) { System.err.println("[HotBrew] " + msg); }

    static void debug(String msg) { if (verbose) System.err.println("[HotBrew] " + msg); }

    static void error(String msg, Throwable t) {
        System.err.println("[HotBrew] ERROR " + msg + (t == null ? "" : ": " + t));
        if (t != null && verbose) t.printStackTrace();
    }
}
