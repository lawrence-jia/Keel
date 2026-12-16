package com.conductor.sdk;

import java.util.Map;

/**
 * Caller identity and runtime attributes injected when Conductor dispatches a tool call.
 */
public interface ToolContext {
    String agentId();

    String mcpCode();

    String toolName();

    String userId();

    String userToken();

    String conversationId();

    String requestId();

    Map<String, String> attributes();

    default String attribute(String key) {
        return key == null ? null : attributes().get(key);
    }
}
