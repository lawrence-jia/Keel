package com.conductor;

import com.conductor.AuthGuard.AuthUser;
import com.conductor.GlobalErrors.BizException;
import com.conductor.HostedAgentExecutionEngine.HostedExecutionResult;
import com.conductor.ServerlessRegistryService.AgentRecord;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.grpc.Context;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

@Service
public class AgentStreamService {
    private static final long DEADLINE_MS = 45_000L;

    public record AskInput(String question, String agentId, String conversationId,
                           String requestId, Map<String, String> attributes) {}

    private static final class ActiveTask {
        final String taskId;
        final String userId;
        final AuthUser user;
        final AgentRecord agent;
        final String conversationId;
        final String userMessageId;
        final String assistantMessageId;
        final Map<String, String> attributes;
        final String question;
        final long deadlineAt;
        final Context.CancellableContext rpc = Context.ROOT.withCancellation();

        final Object lock = new Object();
        SseEmitter emitter;
        String stage = "understand";
        String answer = "";
        List<Map<String, Object>> sources = List.of();
        String terminalStatus;
        String errorMessage;

        ActiveTask(String taskId, AuthUser user, AgentRecord agent, String conversationId, String userMessageId,
                   String assistantMessageId, Map<String, String> attributes, String question,
                   long deadlineAt, SseEmitter emitter) {
            this.taskId = taskId;
            this.userId = user.userId();
            this.user = user;
            this.agent = agent;
            this.conversationId = conversationId;
            this.userMessageId = userMessageId;
            this.assistantMessageId = assistantMessageId;
            this.attributes = attributes;
            this.question = question;
            this.deadlineAt = deadlineAt;
            this.emitter = emitter;
        }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    private final ServerlessRegistryService registry;
    private final HostedAgentExecutionEngine engine;
    private final ExecutorService executor;
    private final ConcurrentMap<String, ActiveTask> activeTasks = new ConcurrentHashMap<>();

    public AgentStreamService(JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper mapper,
                              ServerlessRegistryService registry, HostedAgentExecutionEngine engine,
                              ExecutorService executor) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.mapper = mapper;
        this.registry = registry;
        this.engine = engine;
        this.executor = executor;
    }

    public SseEmitter startAsk(AuthUser user, AskInput input) {
        String question = input.question() == null ? "" : input.question().trim();
        if (question.isEmpty() || question.length() > 4000) {
            throw new BizException("问题不能为空且不能超过 4000 字符");
        }
        String requestId = input.requestId() == null ? "" : input.requestId().trim();
        if (!requestId.matches("[a-zA-Z0-9_-]{1,58}")) {
            throw new BizException("请求标识无效");
        }

        AgentRecord agent = registry.requireAuthorizedOnlineAgent(input.agentId(), user.userId());
        Map<String, String> attrs = new LinkedHashMap<>();
        if (input.attributes() != null) {
            input.attributes().forEach((k, v) -> {
                if (k != null && !k.isBlank() && v != null) attrs.put(k.trim(), v);
            });
        }
        String scope = ServerlessRegistryService.computeScope(user.userId(), agent.agentId(), attrs.getOrDefault("scopeKey", ""));
        String taskRequestId = "agent-" + requestId;
        String fingerprint = LocalDirectory.hash(mapper.valueToTree(List.of(
                scope, Objects.toString(input.conversationId(), ""), question, new TreeMap<>(attrs))).toString());

        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT id, request_fingerprint FROM t_conductor_run WHERE user_id = ? AND request_id = ?",
                user.userId(), taskRequestId);
        if (!existing.isEmpty()) {
            String existingTaskId = String.valueOf(existing.get(0).get("id"));
            String existingFp = String.valueOf(existing.get(0).get("request_fingerprint"));
            if (!fingerprint.equals(existingFp)) {
                throw new BizException(HttpStatus.CONFLICT, "A000409", "请求标识已用于其他问题");
            }
            return resume(user, existingTaskId);
        }

        long nowMs = System.currentTimeMillis();
        long deadlineMs = nowMs + DEADLINE_MS;
        Timestamp nowTs = Timestamp.from(Instant.ofEpochMilli(nowMs));
        Timestamp deadlineTs = Timestamp.from(Instant.ofEpochMilli(deadlineMs));
        boolean createConv = input.conversationId() == null || input.conversationId().isBlank();
        String conversationId = createConv ? UUID.randomUUID().toString() : input.conversationId().trim();
        if (!createConv && conversationId.length() > 64) {
            throw new BizException("会话标识无效");
        }
        String userMsgId = UUID.randomUUID().toString();
        String assistantMsgId = UUID.randomUUID().toString();
        String taskId = "task-" + UUID.randomUUID();

        try {
            tx.executeWithoutResult(status -> {
                if (createConv) {
                    String title = question.length() > 60 ? question.substring(0, 60) : question;
                    jdbc.update("""
                            INSERT INTO t_conductor_session(conversation_id, user_id, title, last_time, create_time, update_time)
                            VALUES(?, ?, ?, ?, ?, ?)
                            """, conversationId, user.userId(), title, nowTs, nowTs, nowTs);
                } else {
                    var owners = jdbc.queryForList(
                            "SELECT user_id FROM t_conductor_session WHERE conversation_id=? AND user_id=? FOR UPDATE",
                            String.class, conversationId, user.userId());
                    if (owners.isEmpty()) {
                        throw new BizException(HttpStatus.NOT_FOUND, "A000404", "对话不存在");
                    }
                    jdbc.update("""
                            UPDATE t_conductor_run
                            SET status = 'FAILED', error_code = 'TIMEOUT', error_message = '任务已超时',
                                finished_at = ?, update_time = ?
                            WHERE user_id = ? AND conversation_id = ? AND status = 'RUNNING' AND deadline_at < ?
                            """, nowTs, nowTs, user.userId(), conversationId, nowTs);
                    Integer runningCount = jdbc.queryForObject(
                            "SELECT count(*) FROM t_conductor_run WHERE user_id = ? AND conversation_id = ? AND status = 'RUNNING'",
                            Integer.class, user.userId(), conversationId);
                    if (runningCount != null && runningCount > 0) {
                        throw new BizException(HttpStatus.CONFLICT, "A000409", "当前会话有正在进行的问答，请稍候或先停止");
                    }
                    jdbc.update("UPDATE t_conductor_session SET last_time = ?, update_time = ? WHERE conversation_id = ? AND user_id = ?",
                            nowTs, nowTs, conversationId, user.userId());
                }

                String insert = """
                        INSERT INTO t_conductor_message(id, conversation_id, role, content, create_time, update_time)
                        VALUES(?, ?, ?, ?, ?, ?)
                        """;
                jdbc.update(insert, userMsgId, conversationId, "user", question, nowTs, nowTs);
                jdbc.update(insert, assistantMsgId, conversationId, "assistant", "", nowTs, nowTs);
                jdbc.update("""
                        INSERT INTO t_conductor_run(id, user_id, conversation_id, request_id, request_fingerprint, agent_id, scope,
                                                user_message_id, assistant_message_id, status, deadline_at, finished_at, create_time, update_time)
                        VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, 'RUNNING', ?, NULL, ?, ?)
                        """, taskId, user.userId(), conversationId, taskRequestId, fingerprint,
                        agent.agentId(), scope, userMsgId, assistantMsgId, deadlineTs, nowTs, nowTs);
            });
        } catch (DataIntegrityViolationException dup) {
            throw new BizException(HttpStatus.CONFLICT, "A000409", "请勿重复提交或并发发送消息");
        }

        SseEmitter emitter = new SseEmitter(DEADLINE_MS + 10_000L);
        ActiveTask task = new ActiveTask(taskId, user, agent, conversationId, userMsgId, assistantMsgId,
                attrs, question, deadlineMs, emitter);
        activeTasks.put(taskId, task);
        emitter.onCompletion(() -> detachEmitter(task, emitter));
        emitter.onTimeout(() -> detachEmitter(task, emitter));
        emitter.onError(err -> detachEmitter(task, emitter));

        try {
            executor.execute(() -> runTask(task, taskRequestId));
        } catch (RejectedExecutionException busy) {
            markFailed(task, "RESOURCE_EXHAUSTED", "智能推理队列已满，请稍后重试");
            activeTasks.remove(taskId);
            throw new BizException(HttpStatus.TOO_MANY_REQUESTS, "B000429", "智能推理队列已满，请稍后重试");
        }
        return emitter;
    }

    public void stop(AuthUser user, String taskId) {
        if (taskId == null || taskId.isBlank()) throw new BizException("缺少 taskId");
        ActiveTask task = activeTasks.get(taskId);
        if (task != null) {
            if (!user.userId().equals(task.userId)) throw new BizException(HttpStatus.FORBIDDEN, "A000403", "无权操作该任务");
            cancelActiveTask(task);
            return;
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT conversation_id, assistant_message_id, status FROM t_conductor_run WHERE id = ? AND user_id = ?",
                taskId, user.userId());
        if (rows.isEmpty()) throw new BizException(HttpStatus.NOT_FOUND, "A000404", "任务不存在");
        if ("RUNNING".equals(rows.get(0).get("status"))) {
            Timestamp nowTs = Timestamp.from(Instant.now());
            jdbc.update("""
                    UPDATE t_conductor_run SET status = 'CANCELLED', error_code = 'CANCELLED', error_message = '用户取消',
                           finished_at = ?, update_time = ?
                    WHERE id = ? AND user_id = ? AND status = 'RUNNING'
                    """, nowTs, nowTs, taskId, user.userId());
        }
    }

    public SseEmitter resume(AuthUser user, String taskId) {
        if (taskId == null || taskId.isBlank()) throw new BizException("缺少 taskId");
        ActiveTask active = activeTasks.get(taskId);
        if (active != null) {
            if (!user.userId().equals(active.userId)) throw new BizException(HttpStatus.FORBIDDEN, "A000403", "无权访问该任务");
            SseEmitter next = new SseEmitter(Math.max(5000L, active.deadlineAt - System.currentTimeMillis() + 5000L));
            SseEmitter prev;
            String stageSnapshot;
            String answerSnapshot;
            List<Map<String, Object>> sourcesSnapshot;
            String doneStatus;
            String errMsg;
            synchronized (active.lock) {
                prev = active.emitter;
                active.emitter = next;
                stageSnapshot = active.stage;
                answerSnapshot = active.answer;
                sourcesSnapshot = active.sources;
                doneStatus = active.terminalStatus;
                errMsg = active.errorMessage;
            }
            if (prev != null && prev != next) {
                try {
                    prev.send(SseEmitter.event().name("replaced").data(Map.of()));
                    prev.complete();
                } catch (Exception ignored) {
                }
            }
            next.onCompletion(() -> detachEmitter(active, next));
            next.onTimeout(() -> detachEmitter(active, next));
            next.onError(err -> detachEmitter(active, next));

            sendEvent(next, "meta", Map.of("conversationId", active.conversationId, "taskId", active.taskId,
                    "messageId", active.assistantMessageId));
            if (doneStatus == null) {
                sendEvent(next, "progress", Map.of("stage", stageSnapshot));
                if (!sourcesSnapshot.isEmpty()) sendEvent(next, "sources", Map.of("sources", sourcesSnapshot));
                if (!answerSnapshot.isEmpty()) {
                    sendEvent(next, "snapshot", Map.of("taskId", active.taskId, "content", answerSnapshot, "sequence", 1));
                }
            } else {
                replayTerminal(next, active.conversationId, active.taskId, active.assistantMessageId,
                        doneStatus, answerSnapshot, sourcesSnapshot, errMsg);
            }
            return next;
        }

        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT t.conversation_id, t.assistant_message_id, t.status, t.error_message,
                       m.content, m.sources
                FROM t_conductor_run t
                JOIN t_conductor_message m ON m.id = t.assistant_message_id
                WHERE t.id = ? AND t.user_id = ?
                """, taskId, user.userId());
        if (rows.isEmpty()) throw new BizException(HttpStatus.NOT_FOUND, "A000404", "任务不存在");
        Map<String, Object> row = rows.get(0);
        String convId = String.valueOf(row.get("conversation_id"));
        String msgId = String.valueOf(row.get("assistant_message_id"));
        String status = String.valueOf(row.get("status"));
        String err = row.get("error_message") == null ? "生成失败" : String.valueOf(row.get("error_message"));
        String content = row.get("content") == null ? "" : String.valueOf(row.get("content"));
        Object rawSources = row.get("sources");

        if ("RUNNING".equals(status)) {
            Timestamp nowTs = Timestamp.from(Instant.now());
            jdbc.update("""
                    UPDATE t_conductor_run SET status = 'FAILED', error_code = 'INTERRUPTED', error_message = '任务已中断',
                           finished_at = ?, update_time = ?
                    WHERE id = ? AND user_id = ? AND status = 'RUNNING'
                    """, nowTs, nowTs, taskId, user.userId());
            status = "FAILED";
            err = "任务已中断";
        }

        SseEmitter replay = new SseEmitter(5000L);
        sendEvent(replay, "meta", Map.of("conversationId", convId, "taskId", taskId, "messageId", msgId));
        if (rawSources != null && !"[]".equals(rawSources.toString().trim())) {
            try {
                Object parsed = mapper.readValue(rawSources.toString(), List.class);
                sendEvent(replay, "sources", Map.of("sources", parsed));
            } catch (Exception ignored) {
            }
        }
        if (!content.isEmpty()) {
            sendEvent(replay, "snapshot", Map.of("taskId", taskId, "content", content, "sequence", 1));
        }
        replayTerminal(replay, convId, taskId, msgId, status, "", List.of(), err);
        return replay;
    }

    private void runTask(ActiveTask task, String taskRequestId) {
        Context previous = task.rpc.attach();
        try {
            emit(task, "meta", Map.of("conversationId", task.conversationId, "taskId", task.taskId,
                    "messageId", task.assistantMessageId));

            HostedExecutionResult res = engine.execute(
                    task.user,
                    task.agent,
                    task.conversationId,
                    taskRequestId,
                    task.question,
                    task.attributes,
                    task.deadlineAt,
                    () -> task.rpc.isCancelled() || "CANCELLED".equals(task.terminalStatus),
                    stage -> {
                        setStage(task, stage);
                        emit(task, "progress", Map.of("stage", stage));
                    }
            );
            if (task.rpc.isCancelled() || "CANCELLED".equals(task.terminalStatus)) return;

            String sourcesJson = mapper.writeValueAsString(res.sources());
            Timestamp nowTs = Timestamp.from(Instant.now());
            SseEmitter target;
            synchronized (task.lock) {
                if (task.terminalStatus != null || task.rpc.isCancelled()) return;
                if (System.currentTimeMillis() >= task.deadlineAt) throw new TimeoutException();
                tx.executeWithoutResult(status -> {
                    int updated = jdbc.update("""
                            UPDATE t_conductor_run SET status='SUCCESS', finished_at=?, update_time=?
                            WHERE id=? AND status='RUNNING'
                            """, nowTs, nowTs, task.taskId);
                    if (updated != 1) throw new CancellationException();
                    res.persist().run();
                    jdbc.update("UPDATE t_conductor_message SET content=?, sources=?, update_time=? WHERE id=?",
                            res.answer(), sourcesJson, nowTs, task.assistantMessageId);
                    jdbc.update("UPDATE t_conductor_session SET last_time=?, update_time=? WHERE conversation_id=?",
                            nowTs, nowTs, task.conversationId);
                });
                task.stage = "answer";
                task.sources = res.sources();
                task.answer = res.answer();
                task.terminalStatus = "SUCCESS";
                target = task.emitter;
            }
            if (target != null) {
                sendEvent(target, "progress", Map.of("stage", "answer"));
                if (!res.sources().isEmpty()) sendEvent(target, "sources", Map.of("sources", res.sources()));
                sendEvent(target, "message", Map.of("type", "response", "delta", res.answer(), "sequence", 1));
                sendEvent(target, "finish", Map.of("conversationId", task.conversationId, "taskId", task.taskId,
                        "messageId", task.assistantMessageId, "status", "SUCCESS"));
                target.complete();
            }
        } catch (BizException biz) {
            if ("CANCELLED".equals(task.terminalStatus) || task.rpc.isCancelled()) {
                finishCancelled(task);
            } else {
                markFailed(task, biz.code(), biz.getMessage());
            }
        } catch (InterruptedException ex) {
            finishCancelled(task);
        } catch (TimeoutException ex) {
            if ("CANCELLED".equals(task.terminalStatus) || task.rpc.isCancelled()) {
                finishCancelled(task);
            } else {
                markFailed(task, "B000504", "智能推理超时，请稍后重试");
            }
        } catch (Exception ex) {
            if ("CANCELLED".equals(task.terminalStatus) || task.rpc.isCancelled()) {
                finishCancelled(task);
            } else {
                markFailed(task, "B000500", "智能推理失败: " + (ex.getMessage() == null ? "请检查 Worker 与模型配置" : ex.getMessage()));
            }
        } finally {
            task.rpc.detach(previous);
            task.rpc.close();
            activeTasks.remove(task.taskId, task);
        }
    }

    private void cancelActiveTask(ActiveTask task) {
        synchronized (task.lock) {
            if (task.terminalStatus != null) return;
            task.terminalStatus = "CANCELLED";
        }
        task.rpc.cancel(null);
        finishCancelled(task);
    }

    private void finishCancelled(ActiveTask task) {
        Timestamp nowTs = Timestamp.from(Instant.now());
        jdbc.update("""
                UPDATE t_conductor_run SET status = 'CANCELLED', error_code = 'CANCELLED', error_message = '用户取消',
                       finished_at = ?, update_time = ?
                WHERE id = ? AND status = 'RUNNING'
                """, nowTs, nowTs, task.taskId);
        SseEmitter target;
        synchronized (task.lock) {
            task.terminalStatus = "CANCELLED";
            target = task.emitter;
        }
        if (target != null) {
            sendEvent(target, "cancel", Map.of("conversationId", task.conversationId, "taskId", task.taskId,
                    "messageId", task.assistantMessageId, "status", "CANCELLED"));
            target.complete();
        }
    }

    private void markFailed(ActiveTask task, String code, String message) {
        Timestamp nowTs = Timestamp.from(Instant.now());
        String shortMsg = message != null && message.length() > 240 ? message.substring(0, 240) : message;
        jdbc.update("""
                UPDATE t_conductor_run SET status = 'FAILED', error_code = ?, error_message = ?,
                       finished_at = ?, update_time = ?
                WHERE id = ? AND status = 'RUNNING'
                """, code, shortMsg, nowTs, nowTs, task.taskId);
        SseEmitter target;
        synchronized (task.lock) {
            task.terminalStatus = "FAILED";
            task.errorMessage = message;
            target = task.emitter;
        }
        if (target != null) {
            sendEvent(target, "error", Map.of("error", message == null ? "生成失败" : message));
            target.complete();
        }
    }

    private void setStage(ActiveTask task, String stage) {
        synchronized (task.lock) {
            task.stage = stage;
        }
    }

    private void emit(ActiveTask task, String event, Object payload) {
        SseEmitter target;
        synchronized (task.lock) {
            target = task.emitter;
        }
        if (target != null) sendEvent(target, event, payload);
    }

    private void detachEmitter(ActiveTask task, SseEmitter who) {
        synchronized (task.lock) {
            if (task.emitter == who) task.emitter = null;
        }
    }

    private void replayTerminal(SseEmitter target, String convId, String taskId, String msgId,
                                String status, String answer, List<Map<String, Object>> sources, String errMsg) {
        if ("SUCCESS".equals(status)) {
            if (!sources.isEmpty()) sendEvent(target, "sources", Map.of("sources", sources));
            if (!answer.isEmpty()) sendEvent(target, "snapshot", Map.of("taskId", taskId, "content", answer, "sequence", 1));
            sendEvent(target, "finish", Map.of("conversationId", convId, "taskId", taskId,
                    "messageId", msgId, "status", "SUCCESS"));
        } else if ("CANCELLED".equals(status)) {
            sendEvent(target, "cancel", Map.of("conversationId", convId, "taskId", taskId,
                    "messageId", msgId, "status", "CANCELLED"));
        } else {
            sendEvent(target, "error", Map.of("error", errMsg == null ? "生成失败" : errMsg));
        }
        target.complete();
    }

    private static void sendEvent(SseEmitter emitter, String name, Object data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data));
        } catch (IOException | IllegalStateException ignored) {
        }
    }

}
