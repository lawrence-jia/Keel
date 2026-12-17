package com.keel.runtime;

import com.keel.api.ToolDescriptor;
import com.keel.api.AgentMessage;
import com.keel.api.AgentMessage.Role;
import com.keel.api.AgentMessage.ToolCall;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.*;

public record ModelBudget(List<AgentMessage> messages, int bytes) {
    public static ModelBudget fit(ObjectMapper mapper, List<AgentMessage> messages, List<ToolDescriptor> tools,
                          int limit) throws IOException {
        var input = new ArrayList<>(messages);
        while (true) {
            int size = mapper.writeValueAsBytes(payload(mapper, input, tools)).length;
            if (size <= limit) return new ModelBudget(List.copyOf(input), size);
            // Drop a complete old turn, never detach tool results from the assistant's calls.
            int first = -1, next = -1;
            for (int i = 0; i < input.size(); i++) {
                if (input.get(i).role() != Role.USER) continue;
                if (first < 0) first = i;
                else { next = i; break; }
            }
            if (next < 0) throw new IllegalArgumentException("当前请求与工具定义超出输入预算");
            input.subList(first, next).removeIf(m -> m.role() != Role.SYSTEM);
        }
    }

    public static Map<String, Object> payload(ObjectMapper mapper, List<AgentMessage> messages, List<ToolDescriptor> tools) {
        var result = new LinkedHashMap<String, Object>();
        result.put("messages", encodeMessages(messages));
        if (!tools.isEmpty()) result.put("tools", encodeTools(mapper, tools));
        return result;
    }

    private static List<Map<String, Object>> encodeMessages(List<AgentMessage> messages) {
        List<Map<String, Object>> out = new ArrayList<>(messages.size());
        for (AgentMessage m : messages) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("role", m.role().name().toLowerCase(Locale.ROOT));
            row.put("content", m.content());
            if (m.role() == Role.TOOL) {
                row.put("tool_call_id", m.toolCallId());
                if (!m.name().isBlank()) row.put("name", m.name());
            } else if (m.role() == Role.ASSISTANT && !m.toolCalls().isEmpty()) {
                List<Map<String, Object>> encodedCalls = new ArrayList<>(m.toolCalls().size());
                for (ToolCall tc : m.toolCalls()) {
                    Map<String, Object> fn = new LinkedHashMap<>();
                    fn.put("name", tc.name());
                    fn.put("arguments", tc.argumentsJson());
                    encodedCalls.add(Map.of(
                            "id", tc.id(),
                            "type", "function",
                            "function", fn
                    ));
                }
                row.put("tool_calls", encodedCalls);
            }
            out.add(row);
        }
        return out;
    }

    private static List<Map<String, Object>> encodeTools(ObjectMapper mapper, List<ToolDescriptor> tools) {
        List<Map<String, Object>> out = new ArrayList<>(tools.size());
        for (ToolDescriptor t : tools) {
            Map<String, Object> schema;
            try {
                if (t.parametersJsonSchema() != null && !t.parametersJsonSchema().isBlank()) {
                    schema = mapper.readValue(t.parametersJsonSchema(), new TypeReference<>() {});
                } else {
                    schema = Map.of("type", "object", "properties", Map.of());
                }
            } catch (Exception ex) {
                schema = Map.of("type", "object", "properties", Map.of());
            }
            Map<String, Object> fn = new LinkedHashMap<>();
            fn.put("name", t.name());
            fn.put("description", t.description());
            fn.put("parameters", schema);
            out.add(Map.of("type", "function", "function", fn));
        }
        return out;
    }
}
