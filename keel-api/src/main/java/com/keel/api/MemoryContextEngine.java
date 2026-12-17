package com.keel.api;

import com.keel.hook.ExecutionContext;
import com.keel.hook.HookReply;
import com.keel.hook.HookRequest;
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

    record Request(ExecutionContext ids, String scope, String query, boolean proposals) {}
    record Answer(String text, int step, int inputBytes, int dropped, int toolCalls) {}

    @FunctionalInterface
    interface Callback {
        HookReply invoke(HookRequest request, int step) throws Exception;
    }

    /** Only the returned local write participates in the success transaction. */
    interface RunMemory {
        ContextSlice recall() throws Exception;
        void propose(MemoryProposal proposal);
        Runnable prepare(Answer answer) throws Exception;
    }

    RunMemory open(Request request, Set<String> stages, Callback callback);
}
