package com.conductor.sdk;

import java.util.Map;

/**
 * Execution metadata supplied to {@link AbstractHostedAgent} lifecycle hooks.
 */
public interface AgentTurnContext {
    default String question() { return ""; }

    String agentId();

    String userId();

    String conversationId();

    String requestId();

    int step();

    String toolName();

    String toolContent();

    boolean isToolError();

    Map<String, String> attributes();

    default String attribute(String key) {
        return key == null ? null : attributes().get(key);
    }

    default String attribute(String key, String defaultValue) {
        String val = attribute(key);
        return val == null || val.isBlank() ? defaultValue : val;
    }
}
