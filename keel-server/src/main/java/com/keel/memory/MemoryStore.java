package com.keel.memory;

import com.keel.GlobalErrors.BizException;
import com.keel.hook.Observation;
import org.springframework.http.HttpStatus;
import java.util.*;

/** Values shared by the stores, the runtime and the administration API. */
public final class MemoryStore {
    private MemoryStore() {}

    public static class Conflict extends BizException {
        public Conflict() { super(HttpStatus.CONFLICT, "MEMORY_CONFLICT", "记忆版本或提案已变化，请刷新后重试"); }
    }

    public record ConversationTurn(String question, String answer) {}
    public record MemoryProposal(String key, String value) {}

    public record Basis(long revision, Set<Long> dependencies) {
        public Basis { dependencies = Set.copyOf(dependencies); }
    }

    public record Request(String scope, String session, String runId, String query) {}
    public record Turn(String text, int inputBytes, int dropped, int toolCalls, MemoryProposal proposal,
                       List<Observation> exchanges) {}
    public record Memory(long revision, Map<String,String> facts) {}
    public record Change(Long expected, String key, String value) {}
    public record Confirmation(String conversation, String requestId) {}
    public record Pending(String conversationId, String requestId, String key, String value, long revision) {}
    public record ScopeSummaryRow(String scope, long revision, int factCount, int runCount) {}
    public record RunRow(long generation, String scope, String conversation, String requestId,
                         String question, String answer, long revision, int inputBytes,
                         int dropped, int toolCalls, MemoryProposal proposal) {}

    // Explicit Hook reads and tentative proposals depend on the exact snapshot revision.
    static final long EXACT_REVISION = 0L;
    record Fact(String value, long version) {}
    record Snapshot(long revision, Map<String,Fact> facts) {
        Memory values() {
            var values = new TreeMap<String,String>();
            facts.forEach((key, fact) -> values.put(key, fact.value()));
            return new Memory(revision, values);
        }

        Set<Long> versions() {
            var versions = new HashSet<Long>();
            facts.values().forEach(f -> versions.add(f.version()));
            return versions;
        }
    }
    record History(String runId, ConversationTurn pair, long revision, List<Long> dependencies) {}
    record Window(long revision, List<History> turns) {}
    public record Context(Snapshot snapshot, Window window, int limit) {
        List<History> validHistory() {
            var live = snapshot.versions();
            return window.turns().stream().filter(turn -> turn.dependencies().stream().allMatch(
                    v -> v == EXACT_REVISION ? turn.revision() == snapshot.revision() : live.contains(v))).toList();
        }
    }

}
