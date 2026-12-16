package com.haarer.lomcp;

/** Holds the singleton running server so a second OnStartApp / service
 *  instantiation does not bind the port twice. */
public final class McpRuntime {
    private static volatile McpServer server;
    private McpRuntime() {}
    public static boolean isRunning() { return server != null; }
    public static void set(McpServer s) { server = s; }
    public static McpServer get() { return server; }
    public static void clear() { server = null; }
}
