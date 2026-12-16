package com.haarer.lomcp.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Hand-written MCP JSON-RPC 2.0 subset (protocol 2024-11-05): initialize,
 * tools/list, tools/call, resources/list, resources/read, ping. No MCP SDK.
 */
public class McpProtocolHandler {

    private static final String SERVER_NAME = "lo-mcp-server";
    private static final String SERVER_VERSION = "0.1.0";
    private static final String PROTOCOL_VERSION = "2024-11-05";

    // HTTP-side write gate: write-tier tools serialize here so concurrent
    // calls answer write-busy instead of piling on the single office thread.
    // (The OfficeDispatcher additionally serializes UNO onto the office thread
    // for ALL tools; this gate is the caller-visible backpressure.)
    private static final ReentrantLock WRITE_LOCK = new ReentrantLock();
    private static final AtomicReference<String> ACTIVE_WRITER = new AtomicReference<>();
    private static final long WRITE_WAIT_SECONDS = 60;

    private final ObjectMapper mapper;
    private final McpSession.Manager sessionManager;

    public McpProtocolHandler(ObjectMapper mapper, McpSession.Manager sessionManager) {
        this.mapper = mapper;
        this.sessionManager = sessionManager;
    }

    public HandleResult handleRequest(String sessionId, McpSession session, JsonNode request) throws Exception {
        String method = request.has("method") ? request.get("method").asText() : null;
        Object id = nodeToValue(request.has("id") ? request.get("id") : null);

        if ("initialize".equals(method)) return handleInitialize(request, id);

        if (sessionId == null || session == null)
            return HandleResult.error(this, id, -32001, "Session not found");

        return switch (method) {
            case "tools/list" -> HandleResult.ok(handleToolsList(session, id));
            case "tools/call" -> handleToolsCall(session, request, id);
            case "resources/list" -> HandleResult.ok(handleResourcesList(session, id));
            case "resources/read" -> handleResourcesRead(session, request, id);
            case "ping" -> HandleResult.ok(buildSuccessResponse(id, mapper.createObjectNode()));
            case "notifications/initialized", "initialized", "notifications/cancelled" -> null; // notifications: no response
            default -> HandleResult.error(this, id, -32601, "Method not found: " + method);
        };
    }

    public HandleResult handleInitialize(JsonNode request, Object id) throws Exception {
        var sessionId = UUID.randomUUID().toString();
        sessionManager.create(sessionId);

        var initResult = mapper.createObjectNode();
        initResult.put("protocolVersion", PROTOCOL_VERSION);

        var serverNode = mapper.createObjectNode();
        serverNode.put("name", SERVER_NAME);
        serverNode.put("version", SERVER_VERSION);
        initResult.set("serverInfo", serverNode);

        var caps = mapper.createObjectNode();
        var toolsCaps = mapper.createObjectNode();
        toolsCaps.put("listChanged", true);
        caps.set("tools", toolsCaps);

        var resourcesCaps = mapper.createObjectNode();
        resourcesCaps.put("listChanged", false);
        resourcesCaps.put("subscribe", false);
        caps.set("resources", resourcesCaps);

        initResult.set("capabilities", caps);
        return HandleResult.ok(buildSuccessResponse(id, initResult), sessionId);
    }

    private String handleToolsList(McpSession session, Object id) throws Exception {
        var toolsArray = mapper.createArrayNode();
        for (var tool : session.getTools()) {
            if (!McpSession.isToolEnabled(tool.name())) continue;
            var node = mapper.createObjectNode();
            node.put("name", tool.name());
            node.put("description", tool.description());
            node.set("inputSchema", mapToNode(tool.inputSchema()));
            toolsArray.add(node);
        }
        var result = mapper.createObjectNode();
        result.set("tools", toolsArray);
        return buildSuccessResponse(id, result);
    }

    private JsonNode mapToNode(Map<String, Object> map) {
        if (map == null) return mapper.createObjectNode().put("type", "object");
        return mapper.valueToTree(map);
    }

    private HandleResult handleToolsCall(McpSession session, JsonNode request, Object id) throws Exception {
        var params = request.has("params") ? request.get("params") : null;
        if (params == null) return HandleResult.error(this, id, -32602, "Missing params");

        String toolName = params.has("name") ? params.get("name").asText() : null;
        if (toolName == null) return HandleResult.error(this, id, -32602, "Missing tool name");
        if (!McpSession.isToolEnabled(toolName))
            return HandleResult.error(this, id, -32602, "Tool not found: " + toolName);

        var arguments = nodeToMap(params.has("arguments") ? params.get("arguments") : null);

        for (var tool : session.getTools()) {
            if (!tool.name().equals(toolName)) continue;
            McpSession.incrementToolCallCount(toolName);
            if (tool.write() && !acquireWriteGate(toolName)) {
                var busy = mapper.createObjectNode();
                busy.put("error", "write-busy");
                busy.put("activeWrite", ACTIVE_WRITER.get());
                busy.put("waitedSeconds", WRITE_WAIT_SECONDS);
                busy.put("hint", "another write is in flight; retry");
                return HandleResult.ok(toolErrorResponse(id, busy.toString()));
            }
            try {
                var toolResult = tool.handler().call(arguments);
                var contentArray = mapper.createArrayNode();
                for (var tc : toolResult.content()) {
                    var textNode = mapper.createObjectNode();
                    textNode.put("type", "text");
                    textNode.put("text", tc.text());
                    contentArray.add(textNode);
                }
                var result = mapper.createObjectNode();
                result.set("content", contentArray);
                if (toolResult.isError()) result.put("isError", true);
                return HandleResult.ok(buildSuccessResponse(id, result));
            } catch (Exception e) {
                var contentArray = mapper.createArrayNode();
                var textNode = mapper.createObjectNode();
                textNode.put("type", "text");
                textNode.put("text", "Error: " + e.getMessage());
                contentArray.add(textNode);
                var result = mapper.createObjectNode();
                result.set("content", contentArray);
                result.put("isError", true);
                return HandleResult.ok(buildSuccessResponse(id, result));
            } finally {
                if (tool.write()) {
                    ACTIVE_WRITER.set(null);
                    WRITE_LOCK.unlock();
                }
            }
        }
        return HandleResult.error(this, id, -32602, "Tool not found: " + toolName);
    }

    private boolean acquireWriteGate(String toolName) {
        try {
            if (WRITE_LOCK.tryLock(WRITE_WAIT_SECONDS, TimeUnit.SECONDS)) {
                ACTIVE_WRITER.set(toolName);
                return true;
            }
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private String toolErrorResponse(Object id, String text) throws Exception {
        var contentArray = mapper.createArrayNode();
        var textNode = mapper.createObjectNode();
        textNode.put("type", "text");
        textNode.put("text", text);
        contentArray.add(textNode);
        var result = mapper.createObjectNode();
        result.set("content", contentArray);
        result.put("isError", true);
        return buildSuccessResponse(id, result);
    }

    private String handleResourcesList(McpSession session, Object id) throws Exception {
        var resourcesArray = mapper.createArrayNode();
        for (var res : session.getResources()) {
            var node = mapper.createObjectNode();
            node.put("uri", res.uri());
            node.put("name", res.name());
            node.put("description", res.description());
            if (res.mimeType() != null) node.put("mimeType", res.mimeType());
            resourcesArray.add(node);
        }
        var result = mapper.createObjectNode();
        result.set("resources", resourcesArray);
        return buildSuccessResponse(id, result);
    }

    private HandleResult handleResourcesRead(McpSession session, JsonNode request, Object id) throws Exception {
        var params = request.has("params") ? request.get("params") : null;
        if (params == null) return HandleResult.error(this, id, -32602, "Missing params");
        String uri = params.has("uri") ? params.get("uri").asText() : null;
        if (uri == null) return HandleResult.error(this, id, -32602, "Missing uri");
        for (var res : session.getResources()) {
            if (res.uri().equals(uri)) return readResource(res, uri, Map.of(), id);
        }
        for (var res : session.getResources()) {
            var tp = matchTemplate(res.uri(), uri);
            if (tp != null) return readResource(res, uri, tp, id);
        }
        return HandleResult.error(this, id, -32602, "Resource not found: " + uri);
    }

    private HandleResult readResource(McpResourceDefinition res, String uri, Map<String, String> params, Object id) {
        try {
            var text = res.handler().read(params).text();
            var contentsArray = mapper.createArrayNode();
            var contentNode = mapper.createObjectNode();
            contentNode.put("uri", uri);
            contentNode.put("mimeType", res.mimeType());
            contentNode.put("text", text);
            contentsArray.add(contentNode);
            var result = mapper.createObjectNode();
            result.set("contents", contentsArray);
            return HandleResult.ok(buildSuccessResponse(id, result));
        } catch (Exception e) {
            return HandleResult.error(this, id, -32603, "Resource read error: " + e.getMessage());
        }
    }

    private Map<String, String> matchTemplate(String template, String uri) {
        String[] t = template.split("/");
        String[] u = uri.split("/");
        if (t.length != u.length) return null;
        Map<String, String> captured = null;
        for (int i = 0; i < t.length; i++) {
            String ts = t[i];
            if (ts.startsWith("{") && ts.endsWith("}") && ts.length() > 2) {
                if (captured == null) captured = new LinkedHashMap<>();
                captured.put(ts.substring(1, ts.length() - 1), u[i]);
            } else if (!ts.equals(u[i])) {
                return null;
            }
        }
        return captured;
    }

    String buildSuccessResponse(Object id, ObjectNode result) throws Exception {
        var response = mapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", valueToNode(id));
        response.set("result", result);
        return mapper.writeValueAsString(response);
    }

    String buildErrorResponse(Object id, int code, String message) throws Exception {
        var error = mapper.createObjectNode();
        error.put("code", code);
        error.put("message", message);
        var response = mapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", valueToNode(id));
        response.set("error", error);
        return mapper.writeValueAsString(response);
    }

    private JsonNode valueToNode(Object value) {
        if (value == null) return mapper.getNodeFactory().nullNode();
        if (value instanceof Integer i) return mapper.getNodeFactory().numberNode(i);
        if (value instanceof Long l) return mapper.getNodeFactory().numberNode(l);
        if (value instanceof Number n) return mapper.getNodeFactory().numberNode(n.doubleValue());
        return mapper.getNodeFactory().textNode(value.toString());
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> nodeToMap(JsonNode node) {
        if (node == null || !node.isObject()) return Map.of();
        var map = new LinkedHashMap<String, Object>();
        node.fields().forEachRemaining(e -> map.put(e.getKey(), nodeToValue(e.getValue())));
        return map;
    }

    static Object nodeToValue(JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (node.isTextual()) return node.asText();
        if (node.isInt()) return node.asInt();
        if (node.isLong()) return node.asLong();
        if (node.isDouble() || node.isFloat()) return node.asDouble();
        if (node.isBoolean()) return node.booleanValue();
        if (node.isArray()) {
            var list = new ArrayList<Object>();
            node.forEach(child -> list.add(nodeToValue(child)));
            return list;
        }
        if (node.isObject()) return nodeToMap(node);
        return node.asText();
    }

    public record HandleResult(boolean success, String json, String sessionId) {
        public static HandleResult ok(String json) { return new HandleResult(true, json, null); }
        public static HandleResult ok(String json, String sessionId) { return new HandleResult(true, json, sessionId); }
        public static HandleResult error(McpProtocolHandler handler, Object id, int code, String message) {
            try {
                return new HandleResult(false, handler.buildErrorResponse(id, code, message), null);
            } catch (Exception e) {
                return new HandleResult(false,
                    "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":" + code + ",\"message\":\"error building response\"}}", null);
            }
        }
    }
}
