package com.keel;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

/** Cross-instance view of accepted requests. No question, answer, or tool data. */
@RestController
@RequestMapping("/api/keel/admin/tasks")
public record TaskController(ServiceAccess auth, JdbcTemplate db) {
    private static final int PAGE = 50;
    public record Task(String runId, String requestId, String agentId, String agentName, String userId,
                       String sessionId, String status, Instant createdAt, long elapsedMs,
                       String errorCode, String errorMessage) {}
    public record Tasks(long queued, long running, List<Task> tasks, boolean more) {}

    @GetMapping
    public ApiResult<Tasks> tasks(@RequestParam(defaultValue = "ACTIVE") String status,
                                  @RequestParam(defaultValue = "") String agentId,
                                  @RequestParam(defaultValue = "0") int offset,
                                  HttpServletRequest request) {
        auth.requireAdmin(request);
        if (offset < 0) throw new IllegalArgumentException();
        var args = new ArrayList<Object>();
        String filter = switch (status) {
            case "ACTIVE" -> "r.status='RUNNING'";
            case "QUEUED" -> "r.status='RUNNING' AND r.trace_id IS NULL";
            case "RUNNING" -> "r.status='RUNNING' AND r.trace_id IS NOT NULL";
            case "FAILED", "CANCELLED", "TIMEOUT", "SUCCESS" -> {
                args.add(status);
                yield "r.status=?";
            }
            case "ALL" -> "true";
            default -> throw new IllegalArgumentException();
        };
        if (!agentId.isBlank()) {
            filter += " AND r.agent_id=?";
            args.add(agentId);
        }
        args.add(PAGE+1);
        args.add(offset);
        var rows = db.query("""
                SELECT r.id,r.request_id,r.agent_id,a.name,r.user_id,r.conversation_id,
                    CASE WHEN r.status='RUNNING' AND r.trace_id IS NULL THEN 'QUEUED' ELSE r.status END,
                    r.create_time, greatest(0,extract(epoch FROM (coalesce(r.finished_at,localtimestamp)-r.create_time))*1000)::bigint,
                    r.error_code,r.error_message
                FROM t_keel_run r JOIN t_keel_agent a ON a.agent_id=r.agent_id
                WHERE %s ORDER BY r.create_time DESC,r.id DESC LIMIT ? OFFSET ?
                """.formatted(filter),
                (rs,n) -> new Task(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),
                        rs.getString(6),rs.getString(7),rs.getTimestamp(8).toInstant(),rs.getLong(9),
                        rs.getString(10),rs.getString(11)),args.toArray());
        var counts = db.queryForObject("""
                SELECT count(*) FILTER (WHERE trace_id IS NULL), count(trace_id)
                FROM t_keel_run WHERE status='RUNNING'
                """, (rs,n) -> new Tasks(rs.getLong(1),rs.getLong(2),
                rows.subList(0,Math.min(rows.size(),PAGE)),rows.size()>PAGE));
        return ApiResult.ok(counts);
    }
}
