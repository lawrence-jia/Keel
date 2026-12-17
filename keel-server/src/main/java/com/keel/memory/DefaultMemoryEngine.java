package com.keel.memory;

import com.keel.api.ToolDescriptor;
import com.keel.api.MemoryContextEngine;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;

public record DefaultMemoryEngine(MemoryStore store) implements MemoryContextEngine {
    public static final String PROPOSE_TOOL_NAME = "propose_memory";

    public static final ToolDescriptor PROPOSE_TOOL_DESCRIPTOR = new ToolDescriptor(
            PROPOSE_TOOL_NAME, "仅当用户明确要求记住某项个人偏好或长期约束时调用，用于生成待确认记忆提案；参数 key 与 value 必须逐字摘自用户当前问题原文。",
            """
                    {
                      "type": "object",
                      "properties": {
                        "key": { "type": "string", "description": "属性名（必须逐字出现在当前问题原文中）" },
                        "value": { "type": "string", "description": "属性值（必须逐字出现在当前问题原文中）" }
                      },
                      "required": ["key", "value"]
                    }
                    """);

    @Override
    public ContextSlice load(String scope, String conversationId, int maxBytes, int historyLimit) {
        var state = store.loadContext(scope, conversationId, historyLimit);
        int remaining = maxBytes;
        for (var fact : state.facts().entrySet()) {
            remaining -= bytes(fact.getKey()) + bytes(fact.getValue()) + 12;
        }
        var selected = new ArrayList<ConversationTurn>();
        for (var pair : state.history()) {
            int cost = bytes(pair.question()) + bytes(pair.answer()) + 32;
            if (cost > remaining) continue;
            selected.add(new ConversationTurn(pair.question(), pair.answer()));
            remaining -= cost;
        }
        Collections.reverse(selected);
        return new ContextSlice(scope, state.revision(), state.applied(), state.facts(),
                selected, state.history().size() - selected.size());
    }

    @Override
    public java.util.List<ConversationTurn> history(String scope, String conversationId, int limit) {
        var turns = new ArrayList<ConversationTurn>();
        for (var pair : store.history(scope, conversationId, limit))
            turns.add(new ConversationTurn(pair.question(), pair.answer()));
        Collections.reverse(turns);
        return turns;
    }

    private static int bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    @Override
    public void commit(TurnRecord turn) {
        store.recordTurn(turn.scope(), turn.conversationId(), turn.requestId(), turn.question(),
                turn.answer(), turn.inputBytes(), turn.dropped(), turn.toolCalls(), turn.proposal());
    }
}
