package com.haarer.lomcp;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.haarer.lomcp.protocol.McpProtocolHandler;
import com.haarer.lomcp.protocol.McpSession;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Streamable-HTTP MCP transport on com.sun.net.httpserver (no SDK). Binds
 * 127.0.0.1 only (R12). Endpoint /mcp: POST (JSON-RPC), GET (SSE stream),
 * DELETE (close session). All UNO work is done by the tool handlers behind a
 * Marshaller, never here — these are the blue threads.
 */
public class McpTransport {

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
    private static String ts() { return LocalTime.now().format(TIME_FMT); }
    private static void trace(String m) { OfficeLog.info("[transport] " + m); }
    private static void info(String m)  { OfficeLog.info("[transport] " + m); }
    private static void warn(String m)  { OfficeLog.warn("[transport] " + m); }

    private final HttpServer httpServer;
    private final String host;
    private final int port;
    private final McpProtocolHandler handler;
    private final McpSession.Manager sessionManager;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, SseClient> sseClients = new ConcurrentHashMap<>();
    private final ScheduledExecutorService keepaliveExecutor;
    private volatile String scriptsDir = "(unknown)";
    private volatile long startedAt = System.currentTimeMillis();

    /** Set by McpServer after construction so the /admin page can show it. */
    public void setScriptsDir(String dir) { this.scriptsDir = dir; }

    public McpTransport(String host, int port, McpProtocolHandler handler,
                        McpSession.Manager sessionManager) throws IOException {
        this.host = host;
        this.port = port;
        this.handler = handler;
        this.sessionManager = sessionManager;
        this.httpServer = HttpServer.create(new InetSocketAddress(host, port), 0);
        this.httpServer.setExecutor(Executors.newCachedThreadPool());
        httpServer.createContext("/", this::handleExchange);
        this.keepaliveExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "mcp-sse-keepalive");
            t.setDaemon(true);
            return t;
        });
        keepaliveExecutor.scheduleWithFixedDelay(this::sendKeepalives, 15, 15, TimeUnit.SECONDS);
        httpServer.start();
        info("HTTP server started on " + host + ":" + port);
    }

    public int getPort() { return port; }
    public String getHost() { return host; }

    public void stop() {
        keepaliveExecutor.shutdownNow();
        for (var c : List.copyOf(sseClients.values())) removeClient(c);
        httpServer.stop(2);
        info("HTTP server stopped");
    }

    public int broadcastNotification(String method) {
        String frame = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"" + method + "\"}\n\n";
        int sent = 0;
        for (var client : sseClients.values()) {
            try { writeRaw(client, frame); sent++; }
            catch (Exception e) { warn("SSE write failed: " + e.getMessage()); removeClient(client); }
        }
        return sent;
    }

    private void sendKeepalives() {
        for (var client : sseClients.values()) {
            try { writeRaw(client, ": ka " + ts() + "\n\n"); }
            catch (Exception e) { removeClient(client); }
        }
    }

    private void writeRaw(SseClient client, String frame) throws IOException {
        synchronized (client) {
            client.out.write(frame.getBytes(StandardCharsets.UTF_8));
            client.out.flush();
        }
    }

    private void removeClient(SseClient client) {
        if (sseClients.remove(client.key) != null) info("SSE stream closed (" + sseClients.size() + " open)");
        client.closed.countDown();
        try { client.exchange.close(); } catch (Exception ignored) {}
    }

    private void handleSse(HttpExchange exchange) throws IOException {
        if (!isAuthorized(exchange)) { sendError(exchange, 401, "Unauthorized"); return; }
        String sessionId = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
        if (sessionId != null && sessionManager.get(sessionId) == null) { sendError(exchange, 404, "Session not found"); return; }
        var headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "text/event-stream");
        headers.set("Cache-Control", "no-cache");
        headers.set("Connection", "keep-alive");
        exchange.sendResponseHeaders(200, 0);
        var out = exchange.getResponseBody();
        var client = new SseClient(UUID.randomUUID().toString(), sessionId, exchange, out);
        sseClients.put(client.key, client);
        info("SSE stream opened (" + sseClients.size() + " open)");
        try { writeRaw(client, ": connected " + ts() + "\n\n"); }
        catch (IOException e) { removeClient(client); return; }
        try { client.closed.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private void handleDelete(HttpExchange exchange) throws IOException {
        if (!isAuthorized(exchange)) { sendError(exchange, 401, "Unauthorized"); return; }
        String sessionId = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
        if (sessionId != null) {
            sessionManager.remove(sessionId);
            for (var c : List.copyOf(sseClients.values())) if (sessionId.equals(c.sessionId)) removeClient(c);
        }
        exchange.sendResponseHeaders(200, -1);
    }

    private void setCorsHeaders(HttpExchange exchange) {
        var h = exchange.getResponseHeaders();
        h.set("Access-Control-Allow-Origin", "*");
        h.set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
        h.set("Access-Control-Allow-Headers", "Content-Type, Mcp-Session-Id, Authorization");
    }

    private boolean isAuthorized(HttpExchange exchange) {
        return TokenManager.getInstance().isAuthorized(exchange.getRequestHeaders().getFirst("Authorization"));
    }

    private void handleExchange(HttpExchange exchange) throws IOException {
        var uri = exchange.getRequestURI().getPath();
        var method = exchange.getRequestMethod();
        setCorsHeaders(exchange);

        if ("OPTIONS".equalsIgnoreCase(method)) { exchange.sendResponseHeaders(204, -1); exchange.getResponseBody().close(); return; }

        if ("GET".equalsIgnoreCase(method) && (uri.equals("/") || uri.equals("/health") || uri.isEmpty())) {
            var infoJson = "{\"status\":\"ok\",\"server\":\"lo-mcp-server\",\"sessions\":"
                + sessionManager.getSessions().size() + ",\"sseStreams\":" + sseClients.size() + "}";
            sendJson(exchange, 200, infoJson);
            return;
        }

        if ("GET".equalsIgnoreCase(method) && (uri.equals("/admin") || uri.equals("/admin/"))) {
            sendAdminPage(exchange);
            return;
        }


        boolean isMcp = uri.equals("/mcp") || uri.equals("/mcp/");
        if (!isMcp) { sendError(exchange, 404, "Not found"); return; }

        if ("GET".equalsIgnoreCase(method)) { handleSse(exchange); return; }
        if ("DELETE".equalsIgnoreCase(method)) { handleDelete(exchange); return; }
        if (!"POST".equalsIgnoreCase(method)) { sendError(exchange, 405, "Method not allowed"); return; }

        try {
            doPost(exchange);
        } catch (Exception e) {
            warn("doPost error: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            if (!exchange.getResponseHeaders().containsKey("Content-Type")) sendError(exchange, 500, "Internal error: " + e.getMessage());
        }
    }

    private void doPost(HttpExchange exchange) throws IOException {
        byte[] bodyBytes;
        try { bodyBytes = exchange.getRequestBody().readAllBytes(); }
        catch (IOException e) { sendError(exchange, 400, "Failed to read body"); return; }

        var tree = mapper.readTree(new String(bodyBytes, StandardCharsets.UTF_8));

        if (!isAuthorized(exchange)) { sendError(exchange, 401, "Unauthorized"); return; }

        String sessionId = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
        McpSession session = (sessionId != null) ? sessionManager.get(sessionId) : null;

        McpProtocolHandler.HandleResult result;
        try {
            result = handler.handleRequest(sessionId, session, tree);
        } catch (Exception e) {
            warn("Protocol handler error: " + e.getMessage());
            sendError(exchange, 500, "Protocol error: " + e.getMessage());
            return;
        }

        if (result == null) {           // JSON-RPC notification: 202, no body
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
            return;
        }

        var bytes = result.json().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        if (result.sessionId() != null) {
            exchange.getResponseHeaders().set("Mcp-Session-Id", result.sessionId());
        } else if (sessionId != null) {
            exchange.getResponseHeaders().set("Mcp-Session-Id", sessionId);
        }
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.getResponseBody().close();
    }

    /** Minimal dependency-free status page (menu "Show Server Status" opens this). */
    private void sendAdminPage(HttpExchange exchange) throws IOException {
        var scan = sessionManager.getLatestScan();
        int tools = scan.tools().size();
        int resources = scan.resources().size();
        long upSec = (System.currentTimeMillis() - startedAt) / 1000;
        String html = """
            <!doctype html><html><head><meta charset="utf-8"><title>lo-mcp-server</title>
            <style>body{font-family:system-ui,sans-serif;margin:2rem;max-width:40rem}
            h1{font-size:1.4rem} table{border-collapse:collapse} td,th{border:1px solid #ccc;padding:.3rem .6rem;text-align:left}
            .ok{color:#0a0}</style></head><body>
            <h1>lo-mcp-server</h1>
            <p class="ok">● running</p>
            <table>
            <tr><td>endpoint</td><td>http://%s:%d/mcp</td></tr>
            <tr><td>tools</td><td>%d</td></tr>
            <tr><td>resources</td><td>%d</td></tr>
            <tr><td>sessions</td><td>%d</td></tr>
            <tr><td>sse streams</td><td>%d</td></tr>
            <tr><td>uptime</td><td>%d s</td></tr>
            <tr><td>scripts dir</td><td>%s</td></tr>
            </table>
            <p>Auth: bearer token, loopback-only. MCP clients connect to the endpoint above.</p>
            </body></html>
            """.formatted(host, port, tools, resources,
                sessionManager.getSessions().size(), sseClients.size(), upSec,
                scriptsDir.replace("&", "&amp;").replace("<", "&lt;"));
        var bytes = html.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private void sendJson(HttpExchange exchange, int code, String json) throws IOException {
        var bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(code, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.getResponseBody().close();
    }

    private void sendError(HttpExchange exchange, int code, String message) throws IOException {
        var json = "{\"error\":\"" + message.replace("\"", "\\\"") + "\"}";
        sendJson(exchange, code, json);
    }

    private static final class SseClient {
        final String key, sessionId;
        final HttpExchange exchange;
        final java.io.OutputStream out;
        final CountDownLatch closed = new CountDownLatch(1);
        SseClient(String key, String sessionId, HttpExchange exchange, java.io.OutputStream out) {
            this.key = key; this.sessionId = sessionId; this.exchange = exchange; this.out = out;
        }
    }
}
