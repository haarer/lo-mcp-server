package com.haarer.lomcp.protocol;

import java.util.Map;

public record McpResourceDefinition(
    String uri,
    String name,
    String description,
    String mimeType,
    ResourceHandler handler
) {
    @FunctionalInterface
    public interface ResourceHandler {
        ResourceResult read(Map<String, String> params);
    }

    public record ResourceResult(
        String text
    ) {}
}
