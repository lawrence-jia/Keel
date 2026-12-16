package com.keel.sdk;

import com.keel.protocol.ProtoAgentMessage;
import com.keel.protocol.ProtoToolCall;
import com.keel.sdk.AgentMessage.Role;
import com.keel.sdk.AgentMessage.ToolCall;

import java.util.List;

/**
 * Bidirectional protobuf mapper between SDK domain types and wire {@link ProtoAgentMessage}.
 */
public final class ProtoMapper {
    private ProtoMapper() {}

    public static ProtoAgentMessage toProto(AgentMessage msg) {
        ProtoAgentMessage.Builder b = ProtoAgentMessage.newBuilder()
                .setId(msg.id())
                .setRole(msg.role().name())
                .setContent(msg.content())
                .setName(msg.name())
                .setToolCallId(msg.toolCallId())
                .putAllHeaders(msg.headers());
        for (ToolCall tc : msg.toolCalls()) {
            b.addToolCalls(ProtoToolCall.newBuilder()
                    .setId(tc.id())
                    .setName(tc.name())
                    .setArgumentsJson(tc.argumentsJson()));
        }
        return b.build();
    }

    public static AgentMessage fromProto(ProtoAgentMessage p) {
        Role role;
        try {
            role = Role.valueOf(p.getRole());
        } catch (IllegalArgumentException ex) {
            role = Role.USER;
        }
        List<ToolCall> calls = p.getToolCallsList().stream()
                .map(tc -> new ToolCall(tc.getId(), tc.getName(), tc.getArgumentsJson()))
                .toList();
        return new AgentMessage(p.getId(), role, p.getContent(), p.getName(),
                p.getToolCallId(), calls, p.getHeadersMap());
    }

    public static List<ProtoAgentMessage> toProtoList(List<AgentMessage> messages) {
        return messages.stream().map(ProtoMapper::toProto).toList();
    }

    public static List<AgentMessage> fromProtoList(List<ProtoAgentMessage> messages) {
        return messages.stream().map(ProtoMapper::fromProto).toList();
    }
}
