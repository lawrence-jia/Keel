package com.conductor.memory;

import com.conductor.sdk.MemoryContextEngine.MemoryProposal;
import com.conductor.GlobalErrors.BizException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

@Component
public class MemoryStore {
    public static class Conflict extends BizException {
        public Conflict() { super(HttpStatus.CONFLICT, "MEMORY_CONFLICT", "记忆版本或请求内容已变化，请刷新后重试"); }
    }
    public record Result(String answer, long revision, long applied, int inputBytes, int dropped,
                         int toolCalls, MemoryProposal proposal) {}
    private record Turn(String conversation, String requestId, String question) {}
    public record Memory(long revision, long applied, Map<String, String> facts) {}
    public record Change(Long expected, String key, String value) {}
    public record Confirmation(String conversation, String requestId) {}
    public record ScopeSummaryRow(String scope, long revision, long applied, int factCount, int runCount) {}
    public record RunRow(long generation, String scope, String conversation, String requestId, String question, Result result) {}
    public record TurnPair(String question, String answer) {}
    public record ContextSlice(long revision, long applied, Map<String, String> facts, List<TurnPair> history) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final MemoryJson json;

    public MemoryStore(JdbcTemplate db, TransactionTemplate tx, MemoryJson json) {
        this.db = db;
        this.tx = tx;
        this.json = json;
    }

    public boolean healthy() {
        try {
            db.queryForList("select scope from t_conductor_memory limit 1");
            return true;
        } catch (org.springframework.dao.DataAccessException unavailable) {
            return false;
        }
    }

    private void ensure(String scope) {
        if (scope == null || !scope.matches("[a-zA-Z0-9_-]{1,128}")) throw new IllegalArgumentException("invalid scope");
        if (db.queryForObject("select count(*) from t_conductor_memory where scope=?", Integer.class, scope) == 0) {
            try {
                db.update("insert into t_conductor_memory(scope) values(?)", scope);
            } catch (DuplicateKeyException race) {
                // A different instance created the same workspace.
            }
        }
    }

    private long lock(String scope) {
        return db.queryForObject("select head from t_conductor_memory where scope=? for update", Long.class, scope);
    }

    public Memory memory(String scope) {
        ensure(scope);
        return tx.execute(status -> {
            lock(scope);
            return load(scope);
        });
    }

    private Memory load(String scope) {
        var row = db.queryForObject("select head, applied, snapshot from t_conductor_memory where scope=?",
                (rs, i) -> new Memory(rs.getLong(1), rs.getLong(2), facts(rs.getString(3))), scope);
        db.query("select fact, body from t_conductor_memory_change where scope=? and revision>? order by revision",
                rs -> {
                    String key = rs.getString(1);
                    String value = rs.getString(2);
                    if (value == null) row.facts().remove(key);
                    else row.facts().put(key, value);
                }, scope, row.applied());
        return row;
    }

    private Map<String, String> facts(String encoded) {
        var facts = new TreeMap<String, String>();
        json.read(encoded, com.fasterxml.jackson.databind.JsonNode.class).fields()
                .forEachRemaining(entry -> facts.put(entry.getKey(), entry.getValue().textValue()));
        return facts;
    }

    public Memory confirm(String scope, Confirmation request) {
        ensure(scope);
        return tx.execute(status -> {
            long revision = lock(scope);
            var found = db.query("select reply from t_conductor_memory_turn where scope=? and conversation=? and request_id=?",
                    (rs, i) -> json.read(rs.getString(1), Result.class),
                    scope, request.conversation(), request.requestId());
            if (found.isEmpty() || found.get(0).revision() != revision) throw new Conflict();
            var proposal = found.get(0).proposal();
            if (proposal == null) throw new Conflict();
            return change(scope, new Change(revision, proposal.key(), proposal.value()));
        });
    }

    public Memory change(String scope, Change change) {
        if (change.expected() == null || change.key() == null || change.key().isBlank() || change.key().length() > 100
                || change.value() != null && (change.value().isBlank() || change.value().length() > 500)) {
            throw new IllegalArgumentException();
        }
        ensure(scope);
        return tx.execute(status -> {
            long head = lock(scope);
            if (head != change.expected()) throw new Conflict();
            if (change.value() == null) {
                if (!load(scope).facts().containsKey(change.key())) throw new Conflict();
                // Clear derived replies too. References cannot identify every paraphrase of a deleted fact.
                db.update("delete from t_conductor_memory_turn where scope=?", scope);
                db.update("update t_conductor_memory_change set body=null where scope=? and fact=?", scope, change.key());
                db.update("update t_conductor_memory set snapshot='{}', applied=0 where scope=?", scope);
            }
            db.update("insert into t_conductor_memory_change(scope,revision,fact,body) values(?,?,?,?)",
                    scope, head + 1, change.key(), change.value());
            db.update("update t_conductor_memory set head=? where scope=?", head + 1, scope);
            var memory = load(scope);
            if (json.write(memory.facts()).getBytes(StandardCharsets.UTF_8).length > 6000) {
                throw new IllegalArgumentException("memory limit");
            }
            return memory;
        });
    }

    @Scheduled(fixedDelay = 1000)
    public void compact() {
        var scopes = db.queryForList("select scope from t_conductor_memory where applied<head limit 32", String.class);
        for (var scope : scopes) {
            tx.executeWithoutResult(status -> {
                lock(scope);
                var memory = load(scope);
                db.update("update t_conductor_memory set applied=?, snapshot=? where scope=?",
                        memory.revision(), json.write(memory.facts()), scope);
            });
        }
    }

    public List<ScopeSummaryRow> listScopes(int limit) {
        int clamped = limit <= 0 ? 50 : Math.min(limit, 200);
        var scopes = db.queryForList("select scope from t_conductor_memory order by scope asc limit ?", String.class, clamped);
        var rows = new ArrayList<ScopeSummaryRow>(scopes.size());
        for (var scope : scopes) {
            Memory mem = load(scope);
            Integer runs = db.queryForObject("select count(*) from t_conductor_memory_turn where scope=?", Integer.class, scope);
            rows.add(new ScopeSummaryRow(scope, mem.revision(), mem.applied(), mem.facts().size(), runs == null ? 0 : runs));
        }
        return rows;
    }

    public List<RunRow> listRuns(String scope, int limit) {
        int clamped = limit <= 0 ? 50 : Math.min(limit, 200);
        RowMapper<RunRow> mapper = (rs, i) -> new RunRow(
                rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                json.read(rs.getString(6), Result.class));
        if (scope == null || scope.isBlank()) {
            return db.query(
                    "select generation, scope, conversation, request_id, question, reply from t_conductor_memory_turn order by generation desc limit ?",
                    mapper, clamped);
        }
        return db.query(
                "select generation, scope, conversation, request_id, question, reply from t_conductor_memory_turn where scope=? order by generation desc limit ?",
                mapper, scope, clamped);
    }

    public ContextSlice loadContext(String scope, String conversation, int limit) {
        ensure(scope);
        int clamped = limit <= 0 ? 6 : Math.min(limit, 20);
        return tx.execute(status -> {
            lock(scope);
            Memory mem = load(scope);
            List<TurnPair> history = (conversation == null || conversation.isBlank())
                    ? List.of()
                    : db.query("select question, reply from t_conductor_memory_turn where scope=? and conversation=? order by generation desc limit ?",
                    (rs, i) -> new TurnPair(rs.getString(1), json.read(rs.getString(2), Result.class).answer()),
                    scope, conversation, clamped);
            return new ContextSlice(mem.revision(), mem.applied(), mem.facts(), history);
        });
    }

    public Result recordTurn(String scope, String conversation, String requestId, String question,
                                     String answer, int inputBytes, int dropped, int toolCalls, MemoryProposal rawProposal) {
        Turn turn = new Turn(conversation, requestId, question);
        if (answer == null || answer.isBlank() || answer.length() > 16000) {
            throw new IllegalArgumentException("invalid answer");
        }
        MemoryProposal cleanProposal = (rawProposal != null
                && rawProposal.key() != null && !rawProposal.key().isBlank() && rawProposal.key().length() <= 100
                && rawProposal.value() != null && !rawProposal.value().isBlank() && rawProposal.value().length() <= 500
                && question.contains(rawProposal.key()) && question.contains(rawProposal.value()))
                ? rawProposal : null;
        ensure(scope);
        return tx.execute(status -> {
            long head = lock(scope);
            String fp = fingerprint(turn);
            var old = db.query("select fingerprint, reply from t_conductor_memory_turn where scope=? and conversation=? and request_id=?",
                    (rs, i) -> {
                        if (!fp.equals(rs.getString(1))) throw new Conflict();
                        return json.read(rs.getString(2), Result.class);
                    }, scope, conversation, requestId);
            if (!old.isEmpty()) return old.get(0);
            Memory mem = load(scope);
            Result result = new Result(answer, head, mem.applied(),
                    Math.max(0, inputBytes), Math.max(0, dropped), Math.max(0, toolCalls), cleanProposal);
            db.update("""
                    insert into t_conductor_memory_turn(scope, conversation, request_id, fingerprint, question, reply)
                    values(?, ?, ?, ?, ?, ?)
                    """, scope, conversation, requestId, fp, question, json.write(result));
            return result;
        });
    }

    private String fingerprint(Turn turn) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(json.write(turn).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
