package com.conductor.sdk;

import java.util.List;
import java.util.Map;

/**
 * Service Provider Interface (SPI) decoupling Conductor's execution loop from concrete Memory & Context Engines.
 */
public interface MemoryContextEngine {
    record ConversationTurn(String question, String answer) {}

    record ContextSlice(
            String scope,
            long revision,
            long applied,
            Map<String, String> confirmedFacts,
            List<ConversationTurn> history,
            int dropped
    ) {}

    record MemoryProposal(String key, String value) {}

    record TurnRecord(
            String scope,
            String conversationId,
            String requestId,
            String question,
            String answer,
            int inputBytes,
            int dropped,
            int toolCalls,
            MemoryProposal proposal
    ) {}

    ContextSlice load(String scope, String conversationId, int maxBytes, int historyLimit);

    void commit(TurnRecord record);
}
