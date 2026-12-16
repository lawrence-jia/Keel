package com.conductor.sdk;

import com.conductor.sdk.MemoryContextEngine.MemoryProposal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** A department may replace retrieval, processing, or both. Proposals still require confirmation. */
public interface MemoryPolicy {
    MemoryPolicy DEFAULT = new MemoryPolicy() {};

    default Map<String, String> recall(AgentTurnContext ctx, Map<String, String> confirmed) {
        return confirmed;
    }

    default Optional<MemoryProposal> propose(AgentTurnContext ctx, List<AgentMessage> messages,
                                              Optional<MemoryProposal> candidate) {
        return candidate;
    }
}
