package com.keel;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;

@RestController
@RequestMapping("/api/keel/sessions")
public record SessionController(ServiceAccess auth, JdbcTemplate jdbc, AgentStreamService streams,
                                ServerlessRegistryService registry) {
    record NewSession(String userId, String agentId) {}
    record CreatedSession(String sessionId) {}

    @PostMapping
    public ApiResult<CreatedSession> create(@RequestBody NewSession body, HttpServletRequest request) {
        return ApiResult.ok(new CreatedSession(streams.createSession(auth.requireService(request), body.userId(), body.agentId())));
    }

    record Session(String conversationId, String agentId, String title, Instant lastTime) {}
    record Turn(String taskId, String agentId, String question, String answer, String status, Instant createdAt) {}

    @GetMapping
    public ApiResult<List<Session>> sessions(HttpServletRequest request,
            @RequestParam String userId, @RequestParam String agentId,
            @RequestParam(defaultValue="0") int offset) {
        registry.requireActiveAgent(agentId,auth.requireService(request));
        return ApiResult.ok(jdbc.query("""
                SELECT conversation_id, agent_id, title, last_time FROM t_keel_session
                WHERE user_id=? AND agent_id=? ORDER BY last_time DESC, conversation_id LIMIT 50 OFFSET ?
                """, (r, i) -> new Session(r.getString(1), r.getString(2), r.getString(3), r.getTimestamp(4).toInstant()),
                userId, agentId, Math.max(0, offset)));
    }

    @GetMapping("/{id}/turns")
    public ApiResult<List<Turn>> turns(@PathVariable String id, HttpServletRequest request,
            @RequestParam String userId, @RequestParam String agentId,
            @RequestParam(defaultValue="0") int offset) {
        registry.requireActiveAgent(agentId,auth.requireService(request));
        return ApiResult.ok(jdbc.query("""
                SELECT r.id, r.agent_id, q.content, a.content, r.status, r.create_time
                FROM t_keel_run r
                JOIN t_keel_message q ON q.id=r.user_message_id
                JOIN t_keel_message a ON a.id=r.assistant_message_id
                WHERE r.conversation_id=? AND r.user_id=? AND r.agent_id=? ORDER BY r.create_time, r.id LIMIT 50 OFFSET ?
                """, (r, i) -> new Turn(r.getString(1), r.getString(2), r.getString(3),
                r.getString(4), r.getString(5), r.getTimestamp(6).toInstant()),
                id, userId, agentId, Math.max(0, offset)));
    }
}
