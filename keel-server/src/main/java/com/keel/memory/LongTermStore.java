package com.keel.memory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.memory.MemoryStore.*;
import com.keel.protocol.ItemKind;
import com.keel.protocol.MemoryItem;
import com.keel.protocol.MemoryPage;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.*;

@Component
public class LongTermStore {
    private final JdbcTemplate db;
    private final ObjectMapper json;

    record Written(String scope, long version) {}
    private final ApplicationEventPublisher events;

    LongTermStore(JdbcTemplate db, ObjectMapper json, ApplicationEventPublisher events) {
        this.events = events;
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

    private static void validateScope(String scope) {
        if (scope == null || !scope.matches("[a-zA-Z0-9_-]{1,128}")) throw new IllegalArgumentException("invalid scope");
    }

    Snapshot snapshot(String scope) {
        validateScope(scope);
        return db.query("""
                SELECT m.head,i.item_key,i.body #>> '{}',i.version FROM t_keel_memory m
                LEFT JOIN t_keel_memory_item i ON i.scope=m.scope AND i.kind='FACT'
                WHERE m.scope=?
                """, rs -> {
            long head = 0;
            var facts = new TreeMap<String,Fact>();
            while (rs.next()) {
                head = rs.getLong(1);
                if (rs.getString(2) != null) facts.put(rs.getString(2),new Fact(rs.getString(3),rs.getLong(4)));
            }
            return new Snapshot(head,facts);
        },scope);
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

    @Transactional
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

    // Allocate and lock the scope revision in one statement, including the first concurrent edit.
    // Any conflict or invalid dependency rolls the allocation back with the edit.
    private long advance(String scope) {
        validateScope(scope);
        return db.queryForObject("""
                INSERT INTO t_keel_memory(scope,head) VALUES(?,1)
                ON CONFLICT (scope) DO UPDATE SET head=t_keel_memory.head+1 RETURNING head
                """,Long.class,scope);
    }

    @Transactional
    public Memory change(String scope, Change change) {
        if (change.expected() == null || change.key() == null) throw new IllegalArgumentException("invalid fact");
        long revision = advance(scope);
        if (change.expected() != revision - 1) throw new Conflict();
        var old = snapshot(scope).facts().get(change.key());
        if (old == null || !old.value().equals(change.value())) {
            var fact = MemoryItem.newBuilder().setKind(ItemKind.FACT).setKey(change.key())
                    .setVersion(old == null ? 0 : old.version()).setValue(Objects.toString(change.value(),"")).build();
            replace(scope,null,fact,change.value() == null,revision);
        }
        return checkedFacts(scope);
    }

    @Transactional
    public MemoryPage edit(String scope, String session, MemoryItem item, boolean delete) {
        long revision = advance(scope);
        var updated = replace(scope,session,item,delete,revision);
        if (item.getKind() == ItemKind.FACT) checkedFacts(scope);
        var page = MemoryPage.newBuilder().setRevision(revision);
        if (updated != null) page.addItems(updated);
        return page.build();
    }

    private Memory checkedFacts(String scope) {
        var result = memory(scope);
        try {
            if (json.writeValueAsBytes(result.facts()).length > 6000) throw new IllegalArgumentException("memory limit");
        } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
        return result;
    }

    private MemoryItem replace(String scope, String session, MemoryItem item, boolean delete, long revision) {
        var kind = item.getKind();
        String key = item.getKey(), source = item.getSourceRunId();
        long expected = item.getVersion();
        if ((kind != ItemKind.FACT && kind != ItemKind.DOCUMENT) || key.isBlank() || key.length() > 100 || key.indexOf(0) >= 0
                || expected < 0 || source.length() > 64 || source.indexOf(0) >= 0 || item.getDependenciesCount() > 64)
            throw new IllegalArgumentException("invalid memory item");
        if (delete && expected == 0) throw new Conflict();
        if (expected > 0) {
            if (db.update("""
                    DELETE FROM t_keel_memory_item WHERE scope=? AND kind=? AND item_key=? AND version=?
                    """,scope,kind.name(),key,expected) != 1) throw new Conflict();
            db.update("""
                    DELETE FROM t_keel_memory_item WHERE scope=? AND cardinality(dependencies)>0
                        AND dependencies @> ARRAY[?]::bigint[]
                    """,scope,expected);
        }
        if (delete) return null;
        if (!source.isEmpty() && db.queryForList("""
                SELECT 1 FROM v_keel_visible_turn WHERE run_id=? AND scope=? AND conversation_id=?
                """,source,scope,session).isEmpty()) throw new Conflict();

        var dependencies = dependencies(scope,item);
        try {
            int inserted = db.update("""
                    INSERT INTO t_keel_memory_item(scope,kind,item_key,version,body,source_run_id,dependencies)
                    VALUES(?,?,?,?,?::jsonb,nullif(?,''),?::bigint[])
                    ON CONFLICT (scope,kind,item_key) DO NOTHING
                    """,scope,kind.name(),key,revision,body(item),source,dependencies.toArray(Long[]::new));
            if (inserted == 0) throw new Conflict();
        } catch (DataIntegrityViolationException e) {
            if (e.getMostSpecificCause() instanceof java.sql.SQLException sql && sql.getSQLState() != null
                    && sql.getSQLState().startsWith("22"))
                throw new IllegalArgumentException("invalid memory item");
            throw e;
        }
        events.publishEvent(new Written(scope,revision));
        return item.toBuilder().setVersion(revision).clearDependencies().addAllDependencies(dependencies).build();
    }

    // Only live versions can be parents. Materialize their ancestors so one indexed delete
    // invalidates all descendants, even across kinds. The old version has already been removed.
    private Set<Long> dependencies(String scope, MemoryItem item) {
        var parents = new TreeSet<>(item.getDependenciesList());
        if (parents.isEmpty()) return parents;
        var ancestors = db.query("""
                SELECT dependencies FROM t_keel_memory_item WHERE scope=? AND version=ANY(?::bigint[])
                """,(rs,i) -> (Long[])rs.getArray(1).getArray(),scope,parents.toArray(Long[]::new));
        if (ancestors.size() != parents.size()) throw new Conflict();
        ancestors.forEach(a -> Collections.addAll(parents,a));
        if (parents.size() > 64) throw new IllegalArgumentException("too many dependencies");
        return parents;
    }

    private String body(MemoryItem item) {
        String value = item.getValue();
        if (value.isBlank() || value.getBytes(StandardCharsets.UTF_8).length > 16384)
            throw new IllegalArgumentException("invalid item size");
        if (item.getKind() == ItemKind.DOCUMENT) return value; // Validated by PostgreSQL's jsonb input.
        if (value.length() > 500) throw new IllegalArgumentException("invalid fact");
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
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
                SELECT s.scope, coalesce(head,0), (SELECT count(*) FROM t_keel_memory_item i WHERE i.scope=s.scope AND kind='FACT'),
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
                       CASE WHEN c.revision=coalesce(m.head,0) THEN c.proposal->>'key' END,
                       c.proposal->>'value'
                FROM t_keel_context_turn c JOIN t_keel_run r ON r.id=c.run_id
                JOIN t_keel_message q ON q.id=r.user_message_id
                JOIN t_keel_message a ON a.id=r.assistant_message_id
                LEFT JOIN t_keel_memory m ON m.scope=r.scope
                WHERE r.status='SUCCESS'
                """ + (all ? "" : " AND r.scope=?") + " ORDER BY c.generation DESC LIMIT ?",
                (rs,i) -> new RunRow(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),
                        rs.getString(5),rs.getString(6),rs.getLong(7),rs.getInt(8),rs.getInt(9),
                        rs.getInt(10),rs.getString(11) == null ? null : new MemoryProposal(rs.getString(11),rs.getString(12))),
                all ? new Object[]{size} : new Object[]{scope,size});
    }
}
