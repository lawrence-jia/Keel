package com.keel;

import com.keel.GlobalErrors.BizException;
import com.keel.ServiceAccess.Caller;
import com.keel.client.MemoryAccess;
import com.keel.hook.ExecutionContext;
import com.keel.memory.*;
import com.keel.protocol.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Function;

import static com.keel.AgentRegistry.computeScope;

/** Local Hooks and authenticated SDK calls share the same data access rules. */
@Component
record SessionMemory(JdbcTemplate db, TransactionTemplate tx, AgentRegistry registry,
                     MemoryData data, LongTermStore store, ShortTermStore history) implements MemoryAccess {
    @Override public MemoryPage readMemory(ExecutionContext ctx, MemoryRead options) {
        if (!ctx.equals(HookInvoker.CURRENT.get())) throw new GlobalErrors.ForbiddenException();
        return data.read(new MemoryStore.Request(computeScope(ctx.getUserId(),ctx.getAgentId()),
                ctx.getSessionId(),ctx.getRunId(),options.getQuery()),options);
    }

    MemoryPage read(Caller caller, ReadMemoryRequest request) {
        var target = request.getTarget();
        String agent = registry.requireAgent(target.getAgentId(),caller).agentId();
        requireRunTarget(request.getRunId(),target.getUserId(),agent,target.getSessionId());
        requireSession(target.getSessionId(),target.getUserId(),agent,false);
        var options = request.getOptions();
        return data.read(new MemoryStore.Request(computeScope(target.getUserId(),agent),
                target.getSessionId(),request.getRunId(),options.getQuery()),options);
    }

    MemoryPage change(Caller caller, ChangeFactRequest request) {
        if (!request.hasExpectedRevision() || request.getExpectedRevision() < 0
                || (!request.hasValue() && !request.getDelete())) throw new BizException("请指定版本和事实变更");
        return edit(caller,request.getTarget(),scope -> {
            var change = new MemoryStore.Change(request.getExpectedRevision(),request.getKey(),
                    request.hasValue() ? request.getValue() : null);
            var updated = store.change(scope,change);
            return MemoryPage.newBuilder().setRevision(updated.revision()).putAllFacts(updated.facts()).build();
        });
    }

    MemoryPage change(Caller caller, ChangeItemRequest request) {
        return edit(caller,request.getTarget(),scope -> store.edit(scope,request.getTarget().getSessionId(),
                request.getItem(),request.getDelete()));
    }

    private MemoryPage edit(Caller caller, MemoryTarget target, Function<String,MemoryPage> action) {
        String agent = registry.requireAgent(target.getAgentId(),caller).agentId();
        return tx.execute(status -> {
            requireSession(target.getSessionId(),target.getUserId(),agent,true);
            requireIdle(target.getSessionId());
            return action.apply(computeScope(target.getUserId(),agent));
        });
    }

    void clear(Caller caller, ClearHistoryRequest request) {
        String agent = registry.requireAgent(request.getAgentId(),caller).agentId();
        tx.executeWithoutResult(status -> {
            requireSession(request.getSessionId(),request.getUserId(),agent,true);
            requireIdle(request.getSessionId());
            history.clearHistory(request.getSessionId());
        });
    }

    // Admission and explicit writes take the same lock. Reads never wait on a running model.
    void requireSession(String session, String user, String agent, boolean lock) {
        String sql = "SELECT 1 FROM t_keel_session WHERE conversation_id=? AND user_id=? AND agent_id=?";
        if (db.queryForList(sql + (lock ? " FOR UPDATE" : ""),session,user,agent).isEmpty())
            throw new BizException(HttpStatus.NOT_FOUND,"A000404","对话不存在");
    }

    private void requireRunTarget(String runId, String user, String agent, String session) {
        if (runId.isEmpty()) return; // Standalone SDK read, outside a Hook.
        // accepted returns the ID before execution. Only a started Run can pin a snapshot.
        if (db.queryForList("""
                SELECT 1 FROM t_keel_run
                WHERE id=? AND user_id=? AND agent_id=? AND conversation_id=?
                  AND status='RUNNING' AND trace_id IS NOT NULL
                """,runId,user,agent,session).isEmpty())
            throw new GlobalErrors.ForbiddenException();
    }

    void requireIdle(String session) {
        if (!db.queryForList("SELECT 1 FROM t_keel_run WHERE conversation_id=? AND status='RUNNING'",session).isEmpty())
            throw new BizException(HttpStatus.CONFLICT,"A000409","本轮尚未结束");
    }
}
