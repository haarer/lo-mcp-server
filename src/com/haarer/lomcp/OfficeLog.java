package com.haarer.lomcp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Minimal structured log for the in-process component. LibreOffice's JVM routes
 * stderr to the launching terminal (not a user-visible surface in a GUI run),
 * so we also mirror to a file the operator can tail:
 *   {@code ~/.config/com.lo.mcpserver/lo-mcp.log}
 * Overridable via {@code -Dlo.mcp.log=<path>} (used by tests to keep stderr quiet
 * or point at a scratch dir).
 */
public final class OfficeLog {
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
    private static final AtomicReference<Path> FILE = new AtomicReference<>();

    private OfficeLog() {}

    private static Path file() {
        Path p = FILE.get();
        if (p != null) return p;
        String override = System.getProperty("lo.mcp.log");
        if (override != null) { FILE.set(Path.of(override)); return FILE.get(); }
        String home = System.getProperty("user.home", ".");
        Path d = Path.of(home, ".config", "com.lo.mcpserver");
        try { Files.createDirectories(d); } catch (IOException ignored) {}
        Path f = d.resolve("lo-mcp.log");
        FILE.set(f);
        return f;
    }

    private static void write(String level, String msg) {
        String line = "[" + LocalTime.now().format(TS) + "] [" + level + "] " + msg;
        System.err.println("[lo-mcp] " + line);
        System.err.flush();
        try {
            Files.writeString(file(), line + System.lineSeparator(),
                StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {}
    }

    public static void info(String msg)  { write("INFO", msg); }
    public static void warn(String msg)  { write("WARN", msg); }
    public static void error(String msg) { write("ERROR", msg); }

    public static void warn(String msg, Throwable t) {
        write("WARN", msg + "\n" + stackTrace(t));
    }

    private static String stackTrace(Throwable t) {
        java.io.StringWriter sw = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(sw));
        return sw.toString();
    }
}
