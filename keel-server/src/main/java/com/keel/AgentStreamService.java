package com.keel;

import com.keel.GlobalErrors.BizException;
import com.keel.HostedAgentExecutionEngine.HostedExecutionResult;
import com.keel.ServerlessRegistryService.AgentRecord;
import com.keel.ServiceAccess.Caller;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.concurrent.*;

@Service
public class AgentStreamService {
    public interface Events {
        void send(String type, Object data);
        void complete();
        void onDisconnect(Runnable action);
    }

    public record AskInput(String userId, String question, String agentId, String requestId, String sessionId) {}

    private final class Run implements Runnable {
        final String id = "task-" + UUID.randomUUID();
        final String messageId = UUID.randomUUID().toString();
        final long queued = System.nanoTime();
        final long deadline = System.currentTimeMillis() + deadlineMs;
        final AgentRecord agent;
        final AskInput input;
        volatile Events stream;
        Thread runner;
        volatile boolean done;
        Telemetry.Run trace;

        Run(AgentRecord agent, AskInput input, Events stream) {
            this.agent = agent;
            this.input = input;
            this.stream = stream;
        }

        synchronized void send(String kind, Object data) {
            var target = stream;
            if (!done && target != null) target.send(kind,data);
        }

        @Override public void run() {
            try {
                synchronized (this) {
                    if (active.get(id) != this) return;
                    runner = Thread.currentThread();
                    trace = telemetry.start(id,agent.releaseId());
                    if (db.update("UPDATE t_keel_run SET trace_id=? WHERE id=? AND status='RUNNING'",trace.traceId,id) == 0) {
                        observeTerminal(this);
                        return;
                    }
                    trace.queued(queued);
                }
                send("meta",Map.of("conversationId",input.sessionId(),"taskId",id,"messageId",messageId,"traceId",trace.traceId));
                registry.requireEnabled(agent);
                var output = engine.execute(input,agent,deadline,() -> done,trace,
                        stage -> send("progress",Map.of("stage",stage)));
                complete(this,output);
            } catch (BizException ex) {
                fail(this,"FAILED",ex.code(),ex.getMessage());
            } catch (TimeoutException | java.net.http.HttpTimeoutException ex) {
                fail(this,"TIMEOUT","TIMEOUT","运行超时");
            } catch (Exception ex) {
                if (System.currentTimeMillis() >= deadline) fail(this,"TIMEOUT","TIMEOUT","运行超时");
                else fail(this,"FAILED","EXECUTION_FAILED","执行失败，请查看运行轨迹");
            } finally {
                synchronized (this) { runner = null; }
                active.remove(id,this);
            }
        }
    }

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final HostedAgentExecutionEngine engine;
    private final ServerlessRegistryService registry;
    private final Telemetry telemetry;
    private final ThreadPoolExecutor executor;
    private final long deadlineMs;
    // Only for cancelling in-flight work. No session state or routing depends on this map.
    private final ConcurrentMap<String,Run> active = new ConcurrentHashMap<>();

    AgentStreamService(JdbcTemplate db, TransactionTemplate tx, HostedAgentExecutionEngine engine,
                       ThreadPoolExecutor executor, ServerlessRegistryService registry, Telemetry telemetry,
                       @Value("${keel.deadline-ms:45000}") long deadlineMs) {
        this.registry = registry;
        this.telemetry = telemetry;
        this.db = db;
        this.tx = tx;
        this.engine = engine;
        this.executor = executor;
        this.deadlineMs = deadlineMs;
    }

    String createSession(Caller caller, String userId, String agentId) {
        var agent = registry.requireActiveAgent(agentId,caller);
        String id = "ses_" + UUID.randomUUID().toString().replace("-", "");
        db.update("""
                INSERT INTO t_keel_session(conversation_id,user_id,agent_id,title,last_time,create_time,update_time)
                VALUES(?,?,?,'',now(),now(),now())
                """, id, userId, agent.agentId());
        return id;
    }

    void startAsk(Caller caller, AskInput input, Events stream) {
        String question = Objects.toString(input.question(),"").trim();
        if (question.isEmpty() || question.length() > 4000) throw new BizException("问题不能为空且不能超过 4000 字符");
        String request = input.requestId() == null ? UUID.randomUUID().toString() : input.requestId();
        if (!request.matches("[a-zA-Z0-9_-]{1,58}")) throw new BizException("请求标识无效");
        if (input.sessionId() == null || input.sessionId().isBlank()) throw new BizException("缺少 sessionId");
        var agent = registry.requireActiveAgent(input.agentId(),caller);
        var run = new Run(agent,new AskInput(input.userId(),question,agent.agentId(),"agent-"+request,input.sessionId()),stream);
        stream.onDisconnect(() -> run.stream = null);
        Map<String,Object> previous;
        // The worker takes this same lock before starting. Only a committed Run becomes active.
        synchronized (run) {
            try {
                previous = tx.execute(st -> {
                    var existing = begin(run);
                    if (existing == null) executor.execute(run);
                    return existing;
                });
                if (previous == null) active.put(run.id,run);
            } catch (RejectedExecutionException ex) {
                throw new BizException(HttpStatus.TOO_MANY_REQUESTS,"B000429","执行队列已满");
            } catch (DuplicateKeyException ex) {
                throw conflict();
            }
        }
        if (previous != null) {
            String id = (String) previous.get("id");
            String msg = (String) previous.get("assistant_message_id");
            stream.send("meta", Map.of("taskId",id,"messageId",msg,"conversationId",input.sessionId()));
            respond(stream,id,input.sessionId(),msg,(String)previous.get("status"),
                    (String)previous.get("content"),(String)previous.get("error_message"));
        }
    }

    private static BizException conflict() {
        return new BizException(HttpStatus.CONFLICT,"A000409","请求标识已使用或本轮尚未结束");
    }

    private Map<String,Object> begin(Run run) {
        var q = run.input;
        String sid = q.sessionId();
        if (db.queryForList("""
                SELECT 1 FROM t_keel_session WHERE conversation_id=? AND user_id=? AND agent_id=? FOR UPDATE
                """,sid,q.userId(),q.agentId()).isEmpty()) throw new BizException(HttpStatus.NOT_FOUND,"A000404","对话不存在");
        String scope = ServerlessRegistryService.computeScope(q.userId(),q.agentId());
        String fingerprint = ServiceAccess.hash(scope + "\n" + sid + "\n" + q.question());
        var rows = db.queryForList("""
                SELECT r.id, r.assistant_message_id, r.request_fingerprint, r.status, r.error_message, m.content
                FROM t_keel_run r JOIN t_keel_message m ON m.id=r.assistant_message_id
                WHERE r.user_id=? AND r.agent_id=? AND r.request_id=?
                """,q.userId(),q.agentId(),q.requestId());
        if (!rows.isEmpty()) {
            var row = rows.get(0);
            if (!fingerprint.equals(row.get("request_fingerprint")) || "RUNNING".equals(row.get("status"))) throw conflict();
            return row;
        }
        if (!db.queryForList("SELECT 1 FROM t_keel_run WHERE conversation_id=? AND status='RUNNING'",sid).isEmpty())
            throw conflict();
        db.update("""
                UPDATE t_keel_session SET title=CASE WHEN title='' THEN left(?,60) ELSE title END,
                last_time=now(),update_time=now() WHERE conversation_id=?
                """,q.question(),sid);
        String userMessage = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO t_keel_message(id,conversation_id,role,content,create_time,update_time)
                VALUES(?,?,'user',?,now(),now()),(?,?,'assistant','',now(),now())
                """,userMessage,sid,q.question(),run.messageId,sid);
        db.update("""
                INSERT INTO t_keel_run(id,user_id,conversation_id,request_id,request_fingerprint,agent_id,scope,
                    user_message_id,assistant_message_id,status,deadline_at,create_time,update_time,release_id)
                VALUES(?,?,?,?,?,?,?,?,?,'RUNNING',clock_timestamp()+? * interval '1 millisecond',now(),now(),?)
                """,run.id,q.userId(),sid,q.requestId(),fingerprint,q.agentId(),scope,userMessage,run.messageId,
                run.deadline-System.currentTimeMillis(),run.agent.releaseId());
        return null;
    }

    private void complete(Run run, HostedExecutionResult res) throws TimeoutException {
        if (run.done) return;
        boolean committed = Boolean.TRUE.equals(tx.execute(st -> {
            long remaining = run.deadline - System.currentTimeMillis();
            if (remaining <= 0) return false;
            db.queryForObject("SELECT set_config('statement_timeout',?,true)",String.class,remaining + "ms");
            registry.requireEnabled(run.agent);
            res.persist().run();
            db.update("UPDATE t_keel_message SET content=?,update_time=now() WHERE id=?",res.answer(),run.messageId);
            db.update("UPDATE t_keel_session SET last_time=now(),update_time=now() WHERE conversation_id=?",run.input.sessionId());
            // A cancellation or deadline during persistence must roll back the entire turn.
            if (db.update("""
                    UPDATE t_keel_run SET status='SUCCESS',finished_at=clock_timestamp(),update_time=clock_timestamp()
                    WHERE id=? AND status='RUNNING' AND deadline_at>clock_timestamp()
                    """,run.id) == 0 || System.currentTimeMillis() >= run.deadline) {
                st.setRollbackOnly();
                return false;
            }
            return true;
        }));
        if (!committed) throw new TimeoutException();
        synchronized (run) {
            run.trace.event("MEMORY_WRITTEN");
            finish(run,"SUCCESS",res.answer(),null,true);
        }
    }

    private void fail(Run run, String status, String code, String message) {
        synchronized (run) {
            if (run.done) return;
            if (db.update("""
                    UPDATE t_keel_run SET status=?,error_code=?,error_message=?,finished_at=clock_timestamp(),update_time=clock_timestamp()
                    WHERE id=? AND status='RUNNING'
                    """,status,code,message,run.id) == 1) finish(run,status,null,message,true);
            else observeTerminal(run);
        }
    }

    private void observeTerminal(Run run) {
        var row = db.queryForMap("SELECT status,error_message FROM t_keel_run WHERE id=?",run.id);
        if ("SUCCESS".equals(row.get("status"))) return; // The committing worker delivers the answer.
        finish(run,(String)row.get("status"),null,(String)row.get("error_message"),false);
    }

    private void finish(Run run, String status, String answer, String error, boolean ownsTransition) {
        run.done = true;
        active.remove(run.id,run);
        if (run.runner == null) executor.remove(run);
        else if (run.runner != Thread.currentThread()) run.runner.interrupt();
        if (run.trace != null) run.trace.finish(status,ownsTransition);
        else if (ownsTransition) telemetry.terminal(run.id,status);
        var target = run.stream;
        if (target != null) respond(target,run.id,run.input.sessionId(),run.messageId,status,answer,error);
    }

    private static void respond(Events stream, String id, String session, String message, String status,
                                String answer, String error) {
        if ("SUCCESS".equals(status) || "CANCELLED".equals(status)) {
            if (answer != null && !answer.isEmpty())
                stream.send("message",Map.of("type","response","delta",answer,"sequence",1));
            stream.send("SUCCESS".equals(status) ? "finish" : "cancel",
                    Map.of("conversationId",session,"taskId",id,"messageId",message,"status",status));
        } else stream.send("error",Map.of("status",status,"error",Objects.toString(error,"执行失败")));
        stream.complete();
    }

    @Scheduled(fixedDelay=500)
    void expire() {
        var ids = List.copyOf(active.keySet());
        if (!ids.isEmpty()) {
            var ended = new NamedParameterJdbcTemplate(db).queryForList(
                    "SELECT id FROM t_keel_run WHERE id IN (:ids) AND status IN ('CANCELLED','TIMEOUT')",Map.of("ids",ids),String.class);
            ended.forEach(this::signal);
        }
        for (var run : active.values())
            if (System.currentTimeMillis() >= run.deadline) fail(run,"TIMEOUT","TIMEOUT","运行超时");
        // No startup-wide reset. Only reclaim runs whose absolute deadline has passed.
        var expired = db.queryForList("""
                UPDATE t_keel_run SET status='TIMEOUT',error_code='TIMEOUT',error_message='运行超时',
                    finished_at=clock_timestamp(),update_time=clock_timestamp()
                WHERE status='RUNNING' AND deadline_at<=now() RETURNING id
                """,String.class);
        expired.forEach(id -> telemetry.terminal(id,"TIMEOUT"));
    }

    private void signal(String id) {
        var run = active.get(id);
        if (run != null) synchronized (run) {
            if (!run.done) observeTerminal(run);
        }
    }

    void stop(Caller caller, String id) {
        requireRun(caller,id);
        if (db.update("""
                UPDATE t_keel_run SET status='CANCELLED',error_code='CANCELLED',error_message='已取消',
                    finished_at=clock_timestamp(),update_time=clock_timestamp() WHERE id=? AND status='RUNNING'
                """,id) == 1) {
            telemetry.terminal(id,"CANCELLED");
            signal(id);
        }
    }

    private void requireRun(Caller caller, String id) {
        var deps = db.queryForList("""
                SELECT a.department_id FROM t_keel_run r JOIN t_keel_agent a ON r.agent_id=a.agent_id WHERE r.id=?
                """, String.class,id);
        if (deps.isEmpty() || !caller.admin() && !caller.department().equals(deps.get(0)))
            throw new BizException(HttpStatus.NOT_FOUND,"A000404","任务不存在");
    }

    List<Map<String,Object>> events(Caller caller, String id) {
        requireRun(caller,id);
        return db.queryForList("""
                SELECT r.trace_id,r.release_id,e.* FROM t_keel_run r JOIN t_keel_event e ON r.id=e.run_id
                WHERE r.id=? ORDER BY e.sequence
                """,id);
    }
}
