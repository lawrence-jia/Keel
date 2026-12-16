package com.conductor.sdk;

/**
 * Declares an Agent's requested subscription to a registered {@link AbstractMcpProvider}.
 */
public record McpSubscription(String mcpCode, String reason) {
    public McpSubscription {
        if (mcpCode == null || mcpCode.isBlank()) {
            throw new IllegalArgumentException("mcpCode must not be blank");
        }
        mcpCode = mcpCode.trim();
        reason = reason == null ? "" : reason.trim();
    }
}
