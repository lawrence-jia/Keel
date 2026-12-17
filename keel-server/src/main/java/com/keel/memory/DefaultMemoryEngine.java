package com.keel.memory;

import com.keel.api.ToolDescriptor;
import com.keel.api.MemoryContextEngine;
import java.nio.charset.StandardCharsets;
import java.util.*;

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

    // Positive tokens are fact versions. A provisional turn also depends on the exact proposal revision.
    private static final long PENDING_PROPOSAL = 0;

    @Override
    public ContextSlice load(String scope, String sessionId, int maxBytes, int historyLimit, boolean includeFacts) {
        var context = store.loadContext(scope, sessionId, historyLimit);
        var snapshot = context.snapshot();
        var live = new HashSet<Long>();
        snapshot.facts().values().forEach(f -> live.add(f.version()));
        var dependencies = new HashSet<Long>();
        Map<String,String> facts = includeFacts ? snapshot.values().facts() : Map.of();
        if (includeFacts) dependencies.addAll(live);

        var selected = new ArrayList<ConversationTurn>();
        int remaining = maxBytes;
        for (var item : context.history()) {
            if (item.dependencies().stream().anyMatch(version -> version == PENDING_PROPOSAL
                    ? item.revision() != snapshot.revision() : !live.contains(version))) continue;
            var pair = item.pair();
            int cost = bytes(pair.question()) + bytes(pair.answer()) + 32;
            if (cost > remaining) continue;
            remaining -= cost;
            selected.add(pair);
            // A later turn may paraphrase a prior one even when beforeRecall skips default facts.
            dependencies.addAll(item.dependencies());
        }
        Collections.reverse(selected);
        return new ContextSlice(new Basis(snapshot.revision(), dependencies), facts,
                List.copyOf(selected), context.history().size() - selected.size());
    }

    private static int bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    @Override
    public void commit(TurnRecord turn) {
        var dependencies = new HashSet<>(turn.basis().dependencies());
        if (turn.proposal() != null) dependencies.add(PENDING_PROPOSAL);
        store.recordTurn(turn, dependencies);
    }
}
