package com.keel.memory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.GlobalErrors.BizException;
import com.keel.protocol.MemoryTurn;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

@Component
public class MemoryStore {
    public static class Conflict extends BizException {
        public Conflict() { super(HttpStatus.CONFLICT, "MEMORY_CONFLICT", "记忆版本或提案已变化，请刷新后重试"); }
    }

    public record ConversationTurn(String question, String answer) {}
    public record MemoryProposal(String key, String value) {}

    public record Basis(long revision, Set<Long> dependencies) {
        public Basis { dependencies = Set.copyOf(dependencies); }
    }

    public record Request(String scope, String session, String runId, String query) {}
    public record Turn(String text, int inputBytes, int dropped, int toolCalls, MemoryProposal proposal) {}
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

    private final JdbcTemplate db;
    private final ObjectMapper json;

    private final long historyTtlMs;

    public MemoryStore(JdbcTemplate db, ObjectMapper json, @Value("${keel.memory.history-ttl}") Duration ttl) {
        if (ttl.isNegative()) throw new IllegalArgumentException("历史有效期不能为负数");
        this.historyTtlMs = ttl.toMillis();
        this.db = db;
        this.json = json;
    }

    public boolean healthy() {
        try {
            db.queryForList("SELECT scope FROM t_keel_memory LIMIT 1");
            return true;
        } catch (DataAccessException unavailable) {
            return false;
        }
    }

    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    private <T> T decode(String text, TypeReference<T> type) {
        if (text == null) return null;
        try { return json.readValue(text, type); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    private Snapshot snapshot(String scope) {
        if (scope == null || !scope.matches("[a-zA-Z0-9_-]{1,128}")) throw new IllegalArgumentException("invalid scope");
        return db.query("SELECT head, facts FROM t_keel_memory WHERE scope=?",
                (rs,i) -> new Snapshot(rs.getLong(1), decode(rs.getString(2), new TypeReference<>() {})), scope)
                .stream().findFirst().orElseGet(() -> new Snapshot(0, Map.of()));
    }

    public Memory memory(String scope) { return snapshot(scope).values(); }

    public List<Pending> pending(String scope, long revision) {
        return db.query("""
                SELECT r.conversation_id,r.request_id,c.proposal->>'key',c.proposal->>'value'
                FROM t_keel_context_turn c JOIN t_keel_run r ON c.run_id=r.id
                WHERE r.scope=? AND r.status='SUCCESS' AND c.revision=? AND c.proposal IS NOT NULL
                ORDER BY c.generation DESC LIMIT 20
                """, (rs,i) -> new Pending(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),revision),
                scope,revision);
    }

    public Memory confirm(String scope, Confirmation request) {
        var change = db.query("""
                SELECT c.revision, c.proposal->>'key', c.proposal->>'value'
                FROM t_keel_run r JOIN t_keel_context_turn c ON c.run_id=r.id
                WHERE r.scope=? AND r.conversation_id=? AND r.request_id=? AND r.status='SUCCESS'
                  AND c.proposal IS NOT NULL
                """, (rs,i) -> new Change(rs.getLong(1),rs.getString(2),rs.getString(3)),
                scope, request.conversation(), request.requestId()).stream().findFirst().orElseThrow(Conflict::new);
        return change(scope, change);
    }

    public Memory change(String scope, Change change) {
        if (change.expected() == null || change.key() == null || change.key().isBlank() || change.key().length() > 100
                || change.value() != null && (change.value().isBlank() || change.value().length() > 500))
            throw new IllegalArgumentException("invalid fact");
        var current = snapshot(scope);
        if (current.revision() != change.expected()) throw new Conflict();
        var facts = new TreeMap<>(current.facts());
        long next = current.revision() + 1;
        var previous = facts.get(change.key());
        if (change.value() == null) {
            if (facts.remove(change.key()) == null) throw new Conflict();
        } else if (previous == null || !previous.value().equals(change.value())) {
            facts.put(change.key(), new Fact(change.value(), next));
        }
        var result = new Snapshot(next, facts).values();
        if (encode(result.facts()).getBytes(StandardCharsets.UTF_8).length > 6000)
            throw new IllegalArgumentException("memory limit");

        // A single conditional write is the linearization point, including concurrent first inserts.
        int rows = current.revision() == 0
                ? db.update("INSERT INTO t_keel_memory(scope,head,facts) VALUES(?,?,?::jsonb) ON CONFLICT DO NOTHING",
                        scope, next, encode(facts))
                : db.update("UPDATE t_keel_memory SET head=?,facts=?::jsonb WHERE scope=? AND head=?",
                        next, encode(facts), scope, current.revision());
        if (rows != 1) throw new Conflict();
        return result;
    }

    // Check all references against this MVCC snapshot without fetching the message bodies.
    private static final String RECENT = """
            FROM t_keel_run r JOIN t_keel_session s ON s.conversation_id=r.conversation_id
            JOIN t_keel_context_turn c ON c.run_id=r.id
            WHERE r.conversation_id=? AND r.scope=? AND r.status='SUCCESS' AND c.generation>s.context_cutoff
              AND (c.expires_at IS NULL OR c.expires_at>now())
            ORDER BY r.finished_at DESC,r.id DESC LIMIT ?
            """;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Context loadContext(String scope, String session, int limit, Window cached) {
        var snapshot = snapshot(scope);
        if (cached != null && cached.revision() == snapshot.revision() && !cached.turns().isEmpty()) {
            var ids = db.queryForList("SELECT r.id " + RECENT, String.class,session,scope,limit);
            if (ids.equals(cached.turns().stream().map(History::runId).toList()))
                return new Context(snapshot,cached,limit);
        }

        var history = db.query("""
                SELECT r.id,q.content,a.content,r.revision,r.dependencies FROM (
                    SELECT r.id,r.user_message_id,r.assistant_message_id,r.finished_at,c.revision,c.dependencies
                """ + RECENT + """
                ) r
                JOIN t_keel_message q ON q.id=r.user_message_id
                JOIN t_keel_message a ON a.id=r.assistant_message_id
                ORDER BY r.finished_at DESC,r.id DESC
                """, (rs,i) -> new History(rs.getString(1),new ConversationTurn(rs.getString(2),rs.getString(3)),
                        rs.getLong(4), Arrays.asList((Long[])rs.getArray(5).getArray())),
                session,scope,limit);
        return new Context(snapshot,new Window(snapshot.revision(),history),limit);
    }

    record Page(Snapshot snapshot, List<MemoryTurn> history, long next) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Page page(Request request, int limit, long before) {
        var snapshot = snapshot(request.scope());
        if (limit == 0) return new Page(snapshot,List.of(),0);
        var live = snapshot.versions();
        live.add(EXACT_REVISION);
        // Apply validity before pagination. The cursor is exclusive, newest first.
        return db.query("""
                SELECT c.generation,r.id,q.content,a.content
                FROM t_keel_run r JOIN t_keel_context_turn c ON c.run_id=r.id
                JOIN t_keel_session s ON s.conversation_id=r.conversation_id
                JOIN t_keel_message q ON q.id=r.user_message_id
                JOIN t_keel_message a ON a.id=r.assistant_message_id
                WHERE r.scope=? AND r.conversation_id=? AND r.status='SUCCESS'
                  AND c.generation>s.context_cutoff AND c.generation<?
                  AND (c.expires_at IS NULL OR c.expires_at>now())
                  AND c.dependencies <@ ?::bigint[] AND (c.revision=? OR NOT (0=ANY(c.dependencies)))
                ORDER BY c.generation DESC LIMIT ?
                """, rs -> {
                    var turns = new ArrayList<MemoryTurn>();
                    long cursor = 0;
                    while (rs.next()) {
                        if (turns.size() == limit) return new Page(snapshot,turns,cursor);
                        cursor = rs.getLong(1);
                        turns.add(MemoryTurn.newBuilder().setRunId(rs.getString(2))
                                .setQuestion(rs.getString(3)).setAnswer(rs.getString(4)).build());
                    }
                    return new Page(snapshot,turns,0);
                }, request.scope(),request.session(),before == 0 ? Long.MAX_VALUE : before,
                live.toArray(Long[]::new),snapshot.revision(),limit+1);
    }

    // A Hook can bypass default recall and reuse any page. Record its dependency across JVMs.
    void pin(Request request, long revision) {
        if (db.update("""
                UPDATE t_keel_run SET memory_revision=?
                WHERE id=? AND scope=? AND conversation_id=? AND status='RUNNING'
                  AND deadline_at>clock_timestamp() AND (memory_revision IS NULL OR memory_revision=?)
                """,revision,request.runId(),request.scope(),request.session(),revision) != 1)
            throw new Conflict();
    }

    // Admission and clearing take the same session lock. Message and fact rows are untouched.
    @Transactional(propagation = Propagation.MANDATORY)
    public void clearHistory(String session) {
        db.update("""
                UPDATE t_keel_session SET context_cutoff=greatest(context_cutoff,(
                    SELECT max(c.generation) FROM t_keel_run r JOIN t_keel_context_turn c ON c.run_id=r.id
                    WHERE r.conversation_id=? AND r.status='SUCCESS'
                )) WHERE conversation_id=?
                """,session,session);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    History recordTurn(Request request, Basis basis, Turn answer) {
        var proposal = answer.proposal();
        var dependencies = new HashSet<>(basis.dependencies());
        if (proposal != null) dependencies.add(EXACT_REVISION);
        // If a Hook observed an older snapshot, never promote the answer to a newer revision.
        return db.queryForObject("""
                INSERT INTO t_keel_context_turn(run_id,revision,dependencies,input_bytes,dropped,tool_calls,proposal,expires_at)
                SELECT id,least(memory_revision,?::bigint),
                       CASE WHEN memory_revision IS NULL THEN ?::bigint[] ELSE ARRAY[0]::bigint[] END,
                       ?,?,?,?::jsonb,clock_timestamp() + nullif(?::bigint,0) * interval '1 millisecond'
                FROM t_keel_run WHERE id=?
                RETURNING revision,dependencies
                """, (rs,i) -> new History(request.runId(),new ConversationTurn(request.query(),answer.text()),
                        rs.getLong(1),Arrays.asList((Long[])rs.getArray(2).getArray())),
                basis.revision(),dependencies.toArray(Long[]::new),answer.inputBytes(),answer.dropped(),
                answer.toolCalls(),proposal == null ? null : encode(proposal),historyTtlMs,request.runId());
    }

    public List<ScopeSummaryRow> listScopes(int limit) {
        int size = Math.max(1,Math.min(limit,200));
        return db.query("""
                WITH scopes AS (
                    (SELECT scope FROM t_keel_memory ORDER BY scope LIMIT ?)
                    UNION
                    (SELECT DISTINCT scope FROM t_keel_run WHERE status='SUCCESS' ORDER BY scope LIMIT ?)
                    ORDER BY scope LIMIT ?
                )
                SELECT s.scope, coalesce(head,0), (SELECT count(*) FROM jsonb_object_keys(facts)),
                       (SELECT count(*) FROM t_keel_run r WHERE r.scope=s.scope AND r.status='SUCCESS')
                FROM scopes s LEFT JOIN t_keel_memory USING(scope) ORDER BY s.scope
                """, (rs,i) -> new ScopeSummaryRow(rs.getString(1),rs.getLong(2),rs.getInt(3),rs.getInt(4)),
                size,size,size);
    }

    public List<RunRow> listRuns(String scope, int limit) {
        boolean all = scope == null || scope.isBlank();
        int size = Math.max(1, Math.min(limit,200));
        return db.query("""
                SELECT c.generation, r.scope, r.conversation_id, r.request_id, q.content, a.content,
                       c.revision, c.input_bytes, c.dropped, c.tool_calls,
                       CASE WHEN c.revision=coalesce(m.head,0) THEN c.proposal END
                FROM t_keel_context_turn c JOIN t_keel_run r ON r.id=c.run_id
                JOIN t_keel_message q ON q.id=r.user_message_id
                JOIN t_keel_message a ON a.id=r.assistant_message_id
                LEFT JOIN t_keel_memory m ON m.scope=r.scope
                WHERE r.status='SUCCESS'
                """ + (all ? "" : " AND r.scope=?") + " ORDER BY c.generation DESC LIMIT ?",
                (rs,i) -> new RunRow(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),
                        rs.getString(5),rs.getString(6),rs.getLong(7),rs.getInt(8),rs.getInt(9),
                        rs.getInt(10),decode(rs.getString(11),new TypeReference<>() {})),
                all ? new Object[]{size} : new Object[]{scope,size});
    }
}
