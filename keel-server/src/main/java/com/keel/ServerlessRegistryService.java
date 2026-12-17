package com.keel;

import com.keel.GlobalErrors.BizException;
import com.keel.api.AgentMessage;
import com.keel.ReleaseController.Manifest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

@Service
public class ServerlessRegistryService {
    public record AgentRecord(String agentId, String name, String description, int maxToolSteps,
                              String status, String departmentId, String releaseId, boolean online,
                              String updatedAt, Manifest manifest) {}

    public record SessionTraceView(
            String conversationId, String agentId, String userId,
            String scope, String scopeLabel,
            List<AgentMessage> messages, String updateTime
    ) {}

    public record AuditLogView(String id, String actor, String action, String targetType,
                               String targetId, String detail, String createTime) {}

    public record RegistryView(
            List<AgentRecord> agents,
            List<SessionTraceView> recentSessions,
            List<AuditLogView> auditLogs
    ) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    public ServerlessRegistryService(
            JdbcTemplate jdbc,
            ObjectMapper mapper
    ) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public AgentRecord requireActiveAgent(String rawAgentId, ServiceAccess.Caller caller) {
        if (rawAgentId == null || rawAgentId.isBlank()) throw new BizException("缺少 agentId");
        String agentId = rawAgentId.trim();
        List<AgentRecord> rows = loadAgents(agentId);
        if (rows.isEmpty()) {
            throw new BizException(HttpStatus.NOT_FOUND, "A000404", "所选 Agent 未在底座注册：" + agentId);
        }
        AgentRecord agent = rows.get(0);
        if (!caller.admin() && !caller.department().equals(agent.departmentId())) throw new GlobalErrors.ForbiddenException();
        if (!"ENABLED".equals(agent.status())) {
            throw new BizException(HttpStatus.FORBIDDEN, "A000403", "所选 Agent 已停用");
        }
        if (!agent.online()) {
            throw new BizException(HttpStatus.SERVICE_UNAVAILABLE, "B000503",
                    "Agent 对应版本未就绪（" + agent.releaseId() + "）");
        }
        return agent;
    }

    void requireEnabled(AgentRecord agent) {
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM t_keel_agent WHERE agent_id=? AND status='ENABLED' AND release_id IS NOT NULL)
                """, Boolean.class, agent.agentId()))) throw new GlobalErrors.ForbiddenException();
    }

    private List<SessionTraceView> traces(String session) {
        String filter = session == null ? "" : " AND s.conversation_id=?";
        Object[] args = session == null ? new Object[0] : new Object[]{session};
        return jdbc.query("""
                SELECT s.conversation_id,s.agent_id,s.user_id,a.name,s.last_time
                FROM t_keel_session s JOIN t_keel_agent a ON s.agent_id=a.agent_id
                WHERE EXISTS (SELECT 1 FROM t_keel_run r WHERE r.conversation_id=s.conversation_id
                    AND r.agent_id=s.agent_id AND r.user_id=s.user_id AND r.status='SUCCESS')
                """ + filter + " ORDER BY s.last_time DESC LIMIT 20", (rs,i) -> {
            String agent = rs.getString(2), user = rs.getString(3);
            return new SessionTraceView(rs.getString(1),agent,user,computeScope(user,agent),
                    rs.getString(4)+" · "+user,List.of(),rs.getTimestamp(5).toInstant().toString());
        },args);
    }

    public RegistryView getAdminRegistryView() {
        List<AuditLogView> logs = jdbc.query("""
                SELECT id, actor, action, target_type, target_id, detail, create_time
                FROM t_keel_audit_log
                ORDER BY create_time DESC
                LIMIT 100
                """, (rs, i) -> new AuditLogView(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                rs.getString(6), rs.getTimestamp(7) == null ? null : rs.getTimestamp(7).toInstant().toString()
        ));
        return new RegistryView(loadAgents(null),traces(null),logs);
    }

    public SessionTraceView getSessionTrace(String conversationId) {
        var session = traces(conversationId).stream().findFirst().orElseThrow(() ->
                new BizException(HttpStatus.NOT_FOUND,"A000404","未找到该会话的消息轨迹"));
        var messages = jdbc.query("""
                SELECT m.id,m.role,m.content FROM (
                    SELECT user_message_id,assistant_message_id,finished_at,id FROM t_keel_run
                    WHERE conversation_id=? AND agent_id=? AND user_id=? AND status='SUCCESS'
                    ORDER BY finished_at DESC,id DESC LIMIT 20
                ) r JOIN t_keel_message m ON m.id IN (r.user_message_id,r.assistant_message_id)
                WHERE m.conversation_id=? ORDER BY r.finished_at,r.id,m.id=r.assistant_message_id
                """,(rs,i) -> new AgentMessage(rs.getString(1),AgentMessage.Role.valueOf(rs.getString(2).toUpperCase(Locale.ROOT)),
                        rs.getString(3),null,null,null,null),conversationId,session.agentId(),session.userId(),conversationId);
        return new SessionTraceView(conversationId,session.agentId(),session.userId(),session.scope(),
                session.scopeLabel(),messages,session.updateTime());
    }

    public RegistryView setAgentStatus(String agentId, String status, String actor) {
        String cleanStatus = status == null ? "" : status.trim();
        if (!"ENABLED".equals(cleanStatus) && !"DISABLED".equals(cleanStatus)) {
            throw new BizException("状态必须为 ENABLED 或 DISABLED");
        }
        int updated = jdbc.update("UPDATE t_keel_agent SET status = ?, update_time = ? WHERE agent_id = ?",
                cleanStatus, Timestamp.from(Instant.now()), agentId);
        if (updated == 0) throw new BizException(HttpStatus.NOT_FOUND, "A000404", "目标 Agent 不存在");
        recordAudit(actor, "ENABLED".equals(cleanStatus) ? "ENABLE_AGENT" : "DISABLE_AGENT",
                "AGENT", agentId, "切换 Agent 状态为 " + cleanStatus);
        return getAdminRegistryView();
    }

    Map<String,String> scopeLabels(Set<String> scopes) {
        var labels = new HashMap<String,String>();
        jdbc.query("""
                SELECT s.scope,r.user_id,a.name FROM unnest(?::text[]) s(scope)
                JOIN LATERAL (
                    SELECT user_id,agent_id FROM t_keel_run WHERE scope=s.scope AND status='SUCCESS'
                    ORDER BY finished_at DESC,id DESC LIMIT 1
                ) r ON true JOIN t_keel_agent a ON a.agent_id=r.agent_id
                """, rs -> {
            labels.put(rs.getString(1),rs.getString(3)+" · "+rs.getString(2));
        }, (Object)scopes.toArray(String[]::new));
        return labels;
    }

    public int onlineAgentCount() {
        return jdbc.queryForObject("SELECT count(*) FROM t_keel_agent WHERE status='ENABLED' AND release_id IS NOT NULL",Integer.class);
    }

    public void recordAudit(String actor, String action, String targetType, String targetId, String detail) {
        String id = UUID.randomUUID().toString().replace("-", "");
        String cleanActor = (actor == null || actor.isBlank()) ? "system" : actor.trim();
        if (cleanActor.length() > 64) cleanActor = cleanActor.substring(0, 64);
        String cleanDetail = detail == null ? "" : detail.trim();
        if (cleanDetail.length() > 480) cleanDetail = cleanDetail.substring(0, 480);
        jdbc.update("""
                INSERT INTO t_keel_audit_log(id, actor, action, target_type, target_id, detail)
                VALUES(?, ?, ?, ?, ?, ?)
                """, id, cleanActor, action, targetType, targetId, cleanDetail);
    }

    static String computeScope(String userId, String agentId) {
        return "web-" + ServiceAccess.hash(userId + "\n" + agentId + "\n");
    }

    private List<AgentRecord> loadAgents(String agentId) {
        String filter = agentId == null ? "" : " WHERE a.agent_id=?";
        return jdbc.query("""
                SELECT a.agent_id,a.name,a.description,a.max_tool_steps,a.status,
                       a.department_id,a.release_id,a.update_time,r.manifest
                FROM t_keel_agent a LEFT JOIN t_keel_release r ON r.release_id=a.release_id
                    AND r.department_id=a.department_id AND r.status='READY'
                """ + filter + " ORDER BY a.create_time,a.agent_id", (rs,i) -> {
            var manifest = manifest(rs.getString(9));
            var id = rs.getString(1);
            return new AgentRecord(id,rs.getString(2),rs.getString(3),rs.getInt(4),
                    rs.getString(5),rs.getString(6),rs.getString(7),manifest != null && id.equals(manifest.agentId()),
                    rs.getTimestamp(8).toInstant().toString(),manifest);
        }, agentId == null ? new Object[0] : new Object[]{agentId});
    }

    private Manifest manifest(String raw) {
        if (raw == null) return null;
        try { return mapper.readValue(raw, Manifest.class); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("发布配置无效",e);
        }
    }
}
