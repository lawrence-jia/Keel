package com.conductor.sdk;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Immutable chat message unit stored inside Conductor's white-box {@link MessageOperations} buffer.
 */
public record AgentMessage(
        String id,
        Role role,
        String content,
        String name,
        String toolCallId,
        List<ToolCall> toolCalls,
        Map<String, String> headers
) {
    public enum Role {
        SYSTEM, USER, ASSISTANT, TOOL
    }

    public record ToolCall(String id, String name, String argumentsJson) {
        public ToolCall {
            id = id == null ? "" : id;
            name = name == null ? "" : name;
            argumentsJson = argumentsJson == null ? "{}" : argumentsJson;
        }
    }

    public AgentMessage {
        id = (id == null || id.isBlank()) ? UUID.randomUUID().toString() : id;
        role = role == null ? Role.USER : role;
        content = content == null ? "" : content;
        name = name == null ? "" : name;
        toolCallId = toolCallId == null ? "" : toolCallId;
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        headers = headers == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
    }

    public static AgentMessage system(String content) {
        return new AgentMessage(null, Role.SYSTEM, content, "", "", List.of(), Map.of());
    }

    public static AgentMessage user(String content) {
        return new AgentMessage(null, Role.USER, content, "", "", List.of(), Map.of());
    }

    public static AgentMessage assistant(String content) {
        return new AgentMessage(null, Role.ASSISTANT, content, "", "", List.of(), Map.of());
    }

    public static AgentMessage assistantToolCalls(String content, List<ToolCall> toolCalls) {
        return new AgentMessage(null, Role.ASSISTANT, content, "", "", toolCalls, Map.of());
    }

    public static AgentMessage toolResult(String toolCallId, String name, String content) {
        return new AgentMessage(null, Role.TOOL, content, name, toolCallId, List.of(), Map.of());
    }

    public AgentMessage withContent(String nextContent) {
        return new AgentMessage(id, role, nextContent, name, toolCallId, toolCalls, headers);
    }

    public AgentMessage withHeader(String key, String value) {
        if (key == null || key.isBlank()) return this;
        Map<String, String> copy = new LinkedHashMap<>(headers);
        if (value == null) copy.remove(key);
        else copy.put(key, value);
        return new AgentMessage(id, role, content, name, toolCallId, toolCalls, copy);
    }
}
