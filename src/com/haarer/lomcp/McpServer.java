package com.haarer.lomcp;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.haarer.lomcp.dispatch.Marshaller;
import com.haarer.lomcp.dispatch.OfficeDispatcher;
import com.haarer.lomcp.handlers.GroovyScriptScanner;
import com.haarer.lomcp.protocol.McpProtocolHandler;
import com.haarer.lomcp.protocol.McpSession;

import com.sun.star.uno.XComponentContext;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Wires the Java core: OfficeDispatcher (RED marshalling) -> GroovyScriptScanner
 * (blue, holds the Marshaller) -> McpProtocolHandler -> McpTransport, plus a 2s
 * hot-reload poller that atomically swaps the tool set without dropping MCP
 * sessions (cameo's proven pattern).
 */
public final class McpServer {

    private static final String PROTOCOL_VERSION = "2024-11-05";

    private final McpTransport transport;
    private final McpSession.Manager sessionManager;
    private final GroovyScriptScanner scanner;
    private final ScheduledExecutorService reloadExecutor;
    private volatile boolean running = true;

    public McpServer(XComponentContext ctx, String scriptsDir, String host, int port,
                     long callTimeoutMillis) throws Exception {
        Marshaller marshaller = new OfficeDispatcher(ctx);

        var mapper = new ObjectMapper();
        this.sessionManager = new McpSession.Manager();
        this.scanner = new GroovyScriptScanner(scriptsDir, mapper, marshaller, callTimeoutMillis);
        var protocol = new McpProtocolHandler(mapper, sessionManager);

        // First scan before the transport opens so the first tools/list sees tools.
        sessionManager.setLatestScan(scanner.scan());

        this.transport = new McpTransport(host, port, protocol, sessionManager);
        this.transport.setScriptsDir(scriptsDir);

        this.reloadExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "mcp-script-reload");
            t.setDaemon(true);
            return t;
        });
        reloadExecutor.scheduleWithFixedDelay(this::reloadIfChanged, 2, 2, TimeUnit.SECONDS);

        OfficeLog.info("lo-mcp-server ready: scripts=" + scriptsDir + " host=" + host + ":" + port
            + " protocol=" + PROTOCOL_VERSION);
    }

    private void reloadIfChanged() {
        if (!running) return;
        try {
            if (!scanner.hasChanges()) return;
            var result = scanner.scan();
            sessionManager.setLatestScan(result);
            for (var session : sessionManager.getSessions()) session.syncFromScan(result);
            transport.broadcastNotification("notifications/tools/list_changed");
            OfficeLog.info("Reloaded scripts: " + result.tools().size() + " tools");
        } catch (Exception e) {
            OfficeLog.warn("Script reload failed: " + e.getMessage());
        }
    }

    public int getPort() { return transport.getPort(); }

    public void stop() {
        running = false;
        reloadExecutor.shutdownNow();
        transport.stop();
    }
}
