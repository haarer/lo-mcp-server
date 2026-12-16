package com.haarer.lomcp.protocol;

import java.util.List;
import java.util.Map;

public record McpToolDefinition(
    String name,
    String description,
    Map<String, Object> inputSchema,
    boolean write,
    // Capability family, derived by the scanner (GroovyScriptScanner): the
    // scripts/<family>/ subdirectory is the truth. For lo-mcp-server the
    // families are core, document, writer, calc, admin (dev/ is never shipped).
    String family,
    ToolHandler handler
) {
    @FunctionalInterface
    public interface ToolHandler {
        ToolResult call(Map<String, Object> arguments);
    }

    public record ToolResult(
        List<TextContent> content,
        boolean isError
    ) {}

    public record TextContent(
        String text
    ) {}
}
