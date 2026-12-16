package com.haarer.lomcp.handlers;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.haarer.lomcp.OfficeLog;
import com.haarer.lomcp.dispatch.Marshaller;
import com.haarer.lomcp.dispatch.OfficeBusyException;
import com.haarer.lomcp.protocol.McpResourceDefinition;
import com.haarer.lomcp.protocol.McpToolDefinition;

import groovy.lang.GroovyClassLoader;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Discovers {@code @McpTool}/{@code @McpResource} methods from
 * {@code scripts/<family>/*.groovy}, hot-reloaded by the transport's 2s poller.
 *
 * The scripts subdirectory IS a tool's family (the subdir is the truth, per the
 * cameo convention this mirrors), so a tool can never be registered in a family
 * its file does not live in.
 *
 * CRITICAL red/blue rule: every tool body is executed through the injected
 * {@link Marshaller}, so the Groovy script runs ON LibreOffice's office thread and
 * may call UNO freely without ever thinking about threads. The scanner itself never
 * touches UNO — it is unit-testable offline with a pass-through marshaller.
 */
public class GroovyScriptScanner {

    private final String scriptsDirPath;
    private final ObjectMapper mapper;
    private final Marshaller marshaller;
    private final long callTimeoutMillis;
    private final ConcurrentHashMap<String, Long> fileCache = new ConcurrentHashMap<>();

    public GroovyScriptScanner(String scriptsDirPath, ObjectMapper mapper,
                               Marshaller marshaller, long callTimeoutMillis) {
        this.scriptsDirPath = scriptsDirPath;
        this.mapper = mapper;
        this.marshaller = marshaller;
        this.callTimeoutMillis = callTimeoutMillis;
    }

    /** Every .groovy file under the scripts dir, at any depth, sorted for a
     *  stable tool-registration order across restarts. */
    private List<java.nio.file.Path> scriptFiles() throws java.io.IOException {
        var root = java.nio.file.Path.of(scriptsDirPath);
        try (var walk = java.nio.file.Files.walk(root)) {
            // lib/ first (its classes must be on the shared loader before family
            // scripts reference them), then the rest in stable sorted order.
            return walk.filter(java.nio.file.Files::isRegularFile)
                .filter(p -> p.getFileName().toString().endsWith(".groovy"))
                // Shared helpers in lib/ must compile BEFORE the scripts that
                // import them: GroovyClassLoader resolves cross-references
                // against already-parsed classes, so one loader-wide pass in
                // dependency order is required (Files.walk is unordered). Within
                // lib/, uno_dynamic precedes uno_lib alphabetically (uno_lib
                // references UnoDynamic).
                .sorted(java.util.Comparator
                    .comparingInt((java.nio.file.Path p) ->
                        p.getParent() != null && p.getParent().getFileName().toString().equals("lib") ? 0 : 1)
                    .thenComparing(java.nio.file.Path::toString))
                .toList();
        }
    }

    public boolean hasChanges() {
        var dir = new File(scriptsDirPath);
        if (!dir.isDirectory()) return !fileCache.isEmpty();
        List<java.nio.file.Path> files;
        try {
            files = scriptFiles();
        } catch (java.io.IOException e) {
            OfficeLog.warn("Could not walk scripts dir: " + e.getMessage());
            return !fileCache.isEmpty();
        }
        var seen = new java.util.HashSet<String>();
        for (var f : files) {
            var path = f.toAbsolutePath().toString();
            seen.add(path);
            var cached = fileCache.get(path);
            if (cached == null || cached != f.toFile().lastModified()) return true;
        }
        for (var path : fileCache.keySet()) {
            if (!seen.contains(path)) return true;   // a deletion
        }
        return false;
    }

    public ScanResult scan() {
        var dir = new File(scriptsDirPath);
        if (!dir.isDirectory()) {
            OfficeLog.warn("Scripts directory not found: " + scriptsDirPath);
            return new ScanResult(List.of(), List.of(), Map.copyOf(fileCache));
        }

        var tools = new ArrayList<McpToolDefinition>();
        var resources = new ArrayList<McpResourceDefinition>();
        var newCache = new ConcurrentHashMap<String, Long>();

        List<java.nio.file.Path> files;
        try {
            files = scriptFiles();
        } catch (java.io.IOException e) {
            OfficeLog.warn("Could not walk scripts dir: " + e.getMessage());
            return new ScanResult(List.of(), List.of(), Map.copyOf(fileCache));
        }

        // New loader per scan; the old one (and its classes) becomes garbage with
        // the old ScanResult, bounding metaspace growth across reloads (R7).
        var gcl = new GroovyClassLoader(getClass().getClassLoader());
        for (var path : files) {
            var file = path.toFile();
            var absPath = file.getAbsolutePath();
            newCache.put(absPath, file.lastModified());
            try {
                var clazz = gcl.parseClass(file);
                var instance = clazz.getDeclaredConstructor().newInstance();
                var family = familyOf(path);   // once per file, not per method
                for (var method : clazz.getMethods()) {
                    buildTool(tools, instance, method, family);
                    buildResource(resources, instance, method);
                }
            } catch (Exception e) {
                var rel = dir.toPath().relativize(path).toString();
                var msg = "Failed to load " + rel + ": " + e.getMessage();
                OfficeLog.warn(msg);
            }
        }

        fileCache.clear();
        fileCache.putAll(newCache);
        return new ScanResult(tools, resources, Map.copyOf(fileCache));
    }

    private String familyOf(java.nio.file.Path script) {
        var rel = java.nio.file.Path.of(scriptsDirPath).toAbsolutePath().relativize(script.toAbsolutePath());
        if (rel.getNameCount() < 2) {
            return deriveFamily(script.getFileName().toString().replace(".groovy", ""));
        }
        var dirName = rel.getName(0).toString();
        if (!KNOWN_FAMILIES.contains(dirName)) {
            OfficeLog.warn("Scripts subdirectory '" + dirName + "' is not a known family ("
                + KNOWN_FAMILIES + "); tools from it are labelled '" + dirName + "' anyway");
        }
        return dirName;
    }

    // lib/ holds shared helper classes (uno_lib.groovy), not tools; recognized so
    // it does not emit a spurious "unknown family" warning (it registers no tools).
    private static final java.util.Set<String> KNOWN_FAMILIES =
        java.util.Set.of("core", "document", "writer", "calc", "admin", "lib");

    private void buildTool(List<McpToolDefinition> tools, Object instance, Method method, String family) {
        var ann = method.getAnnotation(McpTool.class);
        if (ann == null) return;

        // Marshal the whole method body onto the office thread (R1, R6).
        var handler = new McpToolDefinition.ToolHandler() {
            @Override
            public McpToolDefinition.ToolResult call(Map<String, Object> arguments) {
                try {
                    var text = marshaller.call(() -> {
                        Object result = (method.getParameterCount() == 0)
                            ? method.invoke(instance)
                            : method.invoke(instance, arguments != null ? arguments : Map.of());
                        return serialize(result);
                    }, callTimeoutMillis);
                    return new McpToolDefinition.ToolResult(
                        List.of(new McpToolDefinition.TextContent(text)), false);
                } catch (OfficeBusyException ob) {
                    var node = new LinkedHashMap<String, Object>();
                    node.put("error", ob.getMessage());
                    node.put("hint", "the document/office thread is busy (a modal dialog or long op); retry");
                    return new McpToolDefinition.ToolResult(
                        List.of(new McpToolDefinition.TextContent(mapToJson(node))), true);
                } catch (Exception e) {
                    return new McpToolDefinition.ToolResult(
                        List.of(new McpToolDefinition.TextContent(describe(e))), true);
                }
            }
        };

        var schema = buildInputSchema(method);
        tools.add(new McpToolDefinition(ann.name(), ann.description(), schema, ann.write(), family, handler));
        OfficeLog.info("Registered tool: " + ann.name() + " [" + family + "]"
            + (ann.write() ? " [write-tier]" : ""));
    }

    /** Name-derived family, fallback only once scripts live under scripts/<family>/. */
    static String deriveFamily(String name) {
        if (name.startsWith("document_") || name.startsWith("save_")) return "document";
        if (name.startsWith("writer_")) return "writer";
        if (name.startsWith("calc_") || name.startsWith("spreadsheet_")) return "calc";
        if (name.startsWith("admin_")) return "admin";
        return "core";
    }

    private Map<String, Object> buildInputSchema(Method method) {
        var schema = new LinkedHashMap<String, Object>();
        schema.put("type", "object");
        var properties = new LinkedHashMap<String, Object>();
        var required = new ArrayList<String>();
        for (var arg : method.getAnnotationsByType(McpToolArgument.class)) {
            var prop = new LinkedHashMap<String, Object>();
            prop.put("type", arg.type());
            if (!arg.description().isEmpty()) prop.put("description", arg.description());
            properties.put(arg.name(), prop);
            if (arg.required()) required.add(arg.name());
        }
        if (!properties.isEmpty()) schema.put("properties", properties);
        if (!required.isEmpty()) schema.put("required", required);
        return schema;
    }

    /**
     * Root-cause a tool/resource failure for the client. Method.invoke on a Groovy
     * script wraps the real failure in an InvocationTargetException whose own
     * getMessage() is null — unwrapping that (and logging the trace) is what turns
     * an opaque "Error: null" into an actionable message.
     */
    private String describe(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        OfficeLog.warn("tool/resource invocation failed: " + t, t);
        return "Error: " + t;
    }

    private void buildResource(List<McpResourceDefinition> resources, Object instance, Method method) {
        var ann = method.getAnnotation(McpResource.class);
        if (ann == null) return;
        var handler = new McpResourceDefinition.ResourceHandler() {
            @Override
            public McpResourceDefinition.ResourceResult read(Map<String, String> params) {
                try {
                    var text = marshaller.call(() -> {
                        Object result = (method.getParameterCount() == 0)
                            ? method.invoke(instance)
                            : method.invoke(instance, params != null ? params : Map.of());
                        return serialize(result);
                    }, callTimeoutMillis);
                    return new McpResourceDefinition.ResourceResult(text);
                } catch (Exception e) {
                    throw new RuntimeException(describe(e), e);
                }
            }
        };
        resources.add(new McpResourceDefinition(ann.uri(), ann.name(), ann.description(), ann.mimeType(), handler));
        OfficeLog.info("Registered resource: " + ann.name() + " [" + ann.uri() + "]");
    }

    private String serialize(Object result) {
        if (result == null) return "";
        if (result instanceof Map || result instanceof Collection || result instanceof Object[]) {
            try {
                return mapper.writeValueAsString(result);
            } catch (Exception e) {
                OfficeLog.warn("Failed to serialize result with Jackson: " + e.getMessage());
                return result.toString();
            }
        }
        return result.toString();
    }

    private String mapToJson(Object map) {
        try { return mapper.writeValueAsString(map); }
        catch (Exception e) { return "{\"error\":\"office-busy\"}"; }
    }

    public record ScanResult(
        List<McpToolDefinition> tools,
        List<McpResourceDefinition> resources,
        Map<String, Long> fileCache
    ) {}
}
