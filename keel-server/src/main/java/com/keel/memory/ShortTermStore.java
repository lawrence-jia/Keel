package com.keel.memory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.hook.Observation;
import com.keel.memory.MemoryStore.*;
import com.keel.protocol.MemoryMessage;
import com.keel.protocol.MemoryPage;
import com.keel.protocol.MemoryTurn;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.*;

import static com.keel.memory.MemoryStore.EXACT_REVISION;
import static com.keel.protocol.MemoryMessage.Role.*;

@Component
public class ShortTermStore {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final LongTermStore items;
    private final boolean toolContent;
    private final long historyTtlMs;

    ShortTermStore(JdbcTemplate db, ObjectMapper json, LongTermStore items,
                   @Value("${keel.memory.history-ttl}") Duration ttl,
                   @Value("${keel.memory.tool-content}") boolean toolContent) {
        if (ttl.isNegative()) throw new IllegalArgumentException("历史有效期不能为负数");
        this.historyTtlMs = ttl.toMillis();
        this.db = db;
        this.json = json;
        this.items = items;
        this.toolContent = toolContent;
    }

    private record Exchange(String id, String name, String arguments, String result) {}

    private String exchanges(List<Observation> observations) {
        var pairs = new ArrayList<Exchange>();
        int remaining = 32 * 1024;
        for (var observation : observations) {
            var call = observation.getCall();
            int size = toolContent ? observation.getSerializedSize() : 0;
            boolean keep = toolContent && size <= remaining && observation.getContent().indexOf(0) < 0
                    && call.getArgumentsJson().indexOf(0) < 0;
            if (keep) remaining -= size;
            pairs.add(new Exchange(call.getId(),call.getName(),
                    keep ? call.getArgumentsJson() : null,keep ? observation.getContent() : null));
        }
        return encode(pairs);
    }

    private MemoryTurn turn(long sequence, String id, String question, String answer, String exchanges) {
        var turn = MemoryTurn.newBuilder().setSequence(sequence).setRunId(id).setQuestion(question).setAnswer(answer)
                .addMessages(MemoryMessage.newBuilder().setRole(USER).setContent(question));
        try {
            for (var pair : json.readValue(exchanges,Exchange[].class)) {
                var msg = MemoryMessage.newBuilder().setCallId(pair.id()).setToolName(pair.name())
                        .setOmitted(pair.arguments() == null);
                turn.addMessages(msg.setRole(TOOL_CALL).setContent(Objects.toString(pair.arguments(),"")));
                turn.addMessages(msg.setRole(TOOL_RESULT).setContent(Objects.toString(pair.result(),"")));
            }
        } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
        return turn.addMessages(MemoryMessage.newBuilder().setRole(ASSISTANT).setContent(answer)).build();
    }

    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    private static final String RECENT = """
            FROM v_keel_visible_turn WHERE conversation_id=? AND scope=?
            ORDER BY generation DESC LIMIT ?
            """;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Context loadContext(String scope, String session, int limit, Window cached) {
        var snapshot = items.snapshot(scope);
        if (cached != null && cached.revision() == snapshot.revision() && !cached.turns().isEmpty()) {
            var ids = db.queryForList("SELECT run_id " + RECENT, String.class,session,scope,limit);
            if (ids.equals(cached.turns().stream().map(History::runId).toList()))
                return new Context(snapshot,cached,limit);
        }

        var history = db.query("""
                SELECT r.run_id,q.content,a.content,r.revision,r.dependencies FROM (
                    SELECT run_id,user_message_id,assistant_message_id,generation,revision,dependencies
                """ + RECENT + """
                ) r
                JOIN t_keel_message q ON q.id=r.user_message_id
                JOIN t_keel_message a ON a.id=r.assistant_message_id
                ORDER BY r.generation DESC
                """, (rs,i) -> new History(rs.getString(1),new ConversationTurn(rs.getString(2),rs.getString(3)),
                        rs.getLong(4), Arrays.asList((Long[])rs.getArray(5).getArray())),
                session,scope,limit);
        return new Context(snapshot,new Window(snapshot.revision(),history),limit);
    }

    void history(Request request, Snapshot snapshot, int limit, long before, MemoryPage.Builder result) {
        var live = snapshot.versions();
        live.add(EXACT_REVISION);
        // Apply validity before pagination. The cursor is exclusive, newest first.
        db.query("""
                SELECT c.generation,c.run_id,q.content,a.content,c.exchanges
                FROM v_keel_visible_turn c
                JOIN t_keel_message q ON q.id=c.user_message_id
                JOIN t_keel_message a ON a.id=c.assistant_message_id
                WHERE c.scope=? AND c.conversation_id=? AND c.generation<?
                  AND c.dependencies <@ ?::bigint[] AND (c.revision=? OR NOT (0=ANY(c.dependencies)))
                ORDER BY c.generation DESC LIMIT ?
                """, rs -> {
                    int remaining = 3 * 1024 * 1024; // Leave room for items and episodes.
                    while (rs.next()) {
                        var next = turn(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5));
                        remaining -= next.getSerializedSize();
                        int count = result.getHistoryCount();
                        if (count == limit || (remaining < 0 && count > 0)) {
                            result.setNextBefore(result.getHistory(count-1).getSequence());
                            break;
                        }
                        result.addHistory(next);
                    }
                    return result;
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
                    SELECT max(generation) FROM t_keel_context_turn c
                    WHERE c.conversation_id=t_keel_session.conversation_id
                )) WHERE conversation_id=?
                """,session);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    History recordTurn(Request request, Basis basis, Turn answer, boolean index) {
        var proposal = answer.proposal();
        var dependencies = new HashSet<>(basis.dependencies());
        if (proposal != null) dependencies.add(EXACT_REVISION);
        // If a Hook observed an older snapshot, never promote the answer to a newer revision.
        return db.queryForObject("""
                INSERT INTO t_keel_context_turn(run_id,conversation_id,revision,dependencies,input_bytes,dropped,tool_calls,proposal,exchanges,indexable,expires_at)
                SELECT id,conversation_id,least(memory_revision,?::bigint),
                       CASE WHEN memory_revision IS NULL THEN ?::bigint[] ELSE ARRAY[0]::bigint[] END,
                       ?,?,?,?::jsonb,?::jsonb,? AND memory_revision IS NULL,
                       clock_timestamp() + nullif(?::bigint,0) * interval '1 millisecond'
                FROM t_keel_run WHERE id=?
                RETURNING revision,dependencies
                """, (rs,i) -> new History(request.runId(),new ConversationTurn(request.query(),answer.text()),
                        rs.getLong(1),Arrays.asList((Long[])rs.getArray(2).getArray())),
                basis.revision(),dependencies.toArray(Long[]::new),answer.inputBytes(),answer.dropped(),
                answer.toolCalls(),proposal == null ? null : encode(proposal),exchanges(answer.exchanges()),
                index && !dependencies.contains(EXACT_REVISION),historyTtlMs,request.runId());
    }
}
