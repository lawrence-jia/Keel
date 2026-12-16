package com.conductor;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;

@RestController
@RequestMapping("/api/conductor/sessions")
public record SessionController(AuthGuard auth, JdbcTemplate jdbc) {
    record Session(String conversationId, String title, Instant lastTime) {}
    record Turn(String taskId, String agentId, String question, String answer, String status, Instant createdAt) {}

    @GetMapping
    public ApiResult<List<Session>> sessions(HttpServletRequest request,
                                              @RequestParam(defaultValue="0") int offset) {
        var user = auth.requireUser(request);
        return ApiResult.ok(jdbc.query("""
                SELECT conversation_id, title, last_time FROM t_conductor_session
                WHERE user_id=? ORDER BY last_time DESC, conversation_id LIMIT 50 OFFSET ?
                """, (r, i) -> new Session(r.getString(1), r.getString(2), r.getTimestamp(3).toInstant()),
                user.userId(), Math.max(0, offset)));
    }

    @GetMapping("/{id}/turns")
    public ApiResult<List<Turn>> turns(@PathVariable String id, HttpServletRequest request,
                                        @RequestParam(defaultValue="0") int offset) {
        var user = auth.requireUser(request);
        return ApiResult.ok(jdbc.query("""
                SELECT r.id, r.agent_id, q.content, a.content, r.status, r.create_time
                FROM t_conductor_run r
                JOIN t_conductor_message q ON q.id=r.user_message_id
                JOIN t_conductor_message a ON a.id=r.assistant_message_id
                WHERE r.conversation_id=? AND r.user_id=? ORDER BY r.create_time, r.id LIMIT 50 OFFSET ?
                """, (r, i) -> new Turn(r.getString(1), r.getString(2), r.getString(3),
                r.getString(4), r.getString(5), r.getTimestamp(6).toInstant()),
                id, user.userId(), Math.max(0, offset)));
    }
}
