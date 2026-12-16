package com.haarer.lomcp.protocol;

import com.haarer.lomcp.handlers.GroovyScriptScanner;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public class McpSession {
    private final String id;
    private final List<McpToolDefinition> tools = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final List<McpResourceDefinition> resources = new java.util.concurrent.CopyOnWriteArrayList<>();

    // Global enabled-tool filter (shared across sessions), mirroring cameo:
    // null = every tool on; non-empty set = exactly those; EMPTY non-null set =
    // every tool OFF (a real, distinct state so the admin "Disable All" works).
    private static volatile Set<String> enabledTools = null;
    private static final ConcurrentHashMap<String, AtomicLong> toolCallCounts = new ConcurrentHashMap<>();

    public static void setEnabledTools(Set<String> toolNames) {
        enabledTools = toolNames == null || toolNames.isEmpty() ? null : Set.copyOf(toolNames);
    }

    public static void clearEnabledTools() { enabledTools = null; }

    public static void disableAllTools() { enabledTools = Set.of(); }

    public static Set<String> getEnabledTools() { return enabledTools; }

    public static boolean isToolEnabled(String toolName) {
        if (enabledTools == null) return true;
        return enabledTools.contains(toolName);
    }

    public static void incrementToolCallCount(String toolName) {
        toolCallCounts.computeIfAbsent(toolName, k -> new AtomicLong(0)).incrementAndGet();
    }

    public static long getToolCallCount(String toolName) {
        var c = toolCallCounts.get(toolName);
        return c != null ? c.get() : 0;
    }

    public static Map<String, Long> getToolCallCounts() {
        var map = new java.util.LinkedHashMap<String, Long>();
        for (var e : toolCallCounts.entrySet()) map.put(e.getKey(), e.getValue().get());
        return map;
    }

    public static long totalToolCalls() {
        long total = 0;
        for (var c : toolCallCounts.values()) total += c.get();
        return total;
    }

    public static void resetToolCallCounts() { toolCallCounts.clear(); }

    public McpSession(String id) { this.id = id; }

    public String getId() { return id; }

    public void syncFromScan(GroovyScriptScanner.ScanResult result) {
        tools.clear();
        var allTools = result.tools();
        if (enabledTools != null) {
            for (var tool : allTools) if (enabledTools.contains(tool.name())) tools.add(tool);
        } else {
            tools.addAll(allTools);
        }
        resources.clear();
        resources.addAll(result.resources());
    }

    public List<McpToolDefinition> getTools() { return tools; }
    public List<McpResourceDefinition> getResources() { return resources; }

    public static class Manager {
        private final Map<String, McpSession> sessions = new ConcurrentHashMap<>();
        private volatile GroovyScriptScanner.ScanResult latestScan =
            new GroovyScriptScanner.ScanResult(List.of(), List.of(), Map.of());

        public void setLatestScan(GroovyScriptScanner.ScanResult result) { this.latestScan = result; }
        public GroovyScriptScanner.ScanResult getLatestScan() { return latestScan; }

        public McpSession create(String id) {
            var session = new McpSession(id);
            session.syncFromScan(latestScan);
            sessions.put(id, session);
            return session;
        }
        public McpSession get(String id) { return sessions.get(id); }
        public void remove(String id) { sessions.remove(id); }
        public List<McpSession> getSessions() { return List.copyOf(sessions.values()); }
    }
}
