package com.keel.memory;

import com.keel.api.ToolDescriptor;
import com.keel.api.MemoryContextEngine.*;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Component
public class DefaultMemoryPolicy {
    static final int WINDOW = 6;
    static final int HISTORY_BYTES = 10_000;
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

    public ContextSlice select(MemoryStore.Context context, int maxBytes, boolean includeFacts) {
        var snapshot = context.snapshot();
        var dependencies = includeFacts ? snapshot.versions() : new HashSet<Long>();
        Map<String,String> facts = includeFacts ? snapshot.values().facts() : Map.of();
        var selected = new ArrayList<ConversationTurn>();
        int remaining = maxBytes;
        for (var item : context.validHistory()) {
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
                List.copyOf(selected), context.window().turns().size() - selected.size());
    }

    private static int bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }
}
