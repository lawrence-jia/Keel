package com.keel.api;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Internal SPI. A turn carries the exact memory basis it read, including inherited dependencies. */
public interface MemoryContextEngine {
    record ConversationTurn(String question, String answer) {}
    record MemoryProposal(String key, String value) {
        public boolean validFor(String query) {
            return key != null && !key.isBlank() && key.length() <= 100 && query.contains(key)
                    && value != null && !value.isBlank() && value.length() <= 500 && query.contains(value);
        }
    }

    record Basis(long revision, Set<Long> dependencies) {
        public Basis { dependencies = Set.copyOf(dependencies); }
    }

    record ContextSlice(Basis basis, Map<String, String> confirmedFacts,
                        List<ConversationTurn> history, int dropped) {}

    // Alternate engines receive the turn directly and never need to query Keel's message tables.
    record TurnRecord(String runId, String scope, String conversationId, String requestId,
                      String question, String answer, Basis basis, int inputBytes, int dropped,
                      int toolCalls, MemoryProposal proposal) {}

    ContextSlice load(String scope, String sessionId, int maxBytes, int historyLimit, boolean includeFacts);

    void commit(TurnRecord record);
}
