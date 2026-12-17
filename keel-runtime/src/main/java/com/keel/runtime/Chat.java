package com.keel.runtime;

import com.keel.api.AgentMessage;
import com.keel.api.AgentMessage.ToolCall;
import com.keel.hook.*;
import java.util.*;

final class Chat {
    private Chat() {}

    static Call encode(ToolCall call) {
        return Call.newBuilder().setId(call.id()).setName(call.name()).setArgumentsJson(call.argumentsJson()).build();
    }

    static ToolCall decode(Call call) {
        return new ToolCall(call.getId(), call.getName(), call.getArgumentsJson());
    }

    static Messages encode(List<AgentMessage> messages) {
        var result = Messages.newBuilder();
        for (var m : messages) {
            result.addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.valueOf(m.role().name()))
                    .setContent(m.content()).setName(m.name()).setToolCallId(m.toolCallId())
                    .addAllToolCalls(m.toolCalls().stream().map(Chat::encode).toList()));
        }
        return result.build();
    }

    static List<AgentMessage> decode(Messages messages) {
        var result = new ArrayList<AgentMessage>();
        Map<String,String> pending = new HashMap<>();
        boolean user = false;
        for (var m : messages.getItemsList()) {
            var role = AgentMessage.Role.valueOf(m.getRole().name());
            if (role == AgentMessage.Role.USER) user = true;
            if (role == AgentMessage.Role.TOOL) {
                if (!m.getName().equals(pending.remove(m.getToolCallId()))) throw invalid();
            } else if (!pending.isEmpty() || !m.getToolCallId().isEmpty()) throw invalid();
            for (var c : m.getToolCallsList()) {
                if (role != AgentMessage.Role.ASSISTANT || c.getId().isBlank() || c.getName().isBlank()
                        || pending.put(c.getId(), c.getName()) != null) throw invalid();
            }
            result.add(new AgentMessage(null, role, m.getContent(), m.getName(), m.getToolCallId(),
                    m.getToolCallsList().stream().map(Chat::decode).toList(), Map.of()));
        }
        if (!user || !pending.isEmpty()) throw invalid();
        return result;
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("消息角色或工具关联无效"); }
}
