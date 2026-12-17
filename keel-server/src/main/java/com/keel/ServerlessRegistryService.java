package com.keel;

import com.keel.GlobalErrors.BizException;
import com.keel.api.AgentMessage;
import com.keel.api.ToolDescriptor;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

@Service
public class ServerlessRegistryService {
    public record McpSubView(String mcpCode, String reason) {}

    public record AgentRecord(
            String agentId, String name, String description, String systemPrompt,
            int maxToolSteps, boolean enableMemoryProposals,
            List<ToolDescriptor> tools, List<McpSubView> requestedMcps,
            String status, String departmentId, String releaseId,
            boolean online, String updatedAt,
            List<String> grantedMcps
    ) {}

    public record McpRecord(
            String mcpCode, String name, String description,
            List<ToolDescriptor> tools, boolean enabled,
            String releaseId, boolean online, String updatedAt
    ) {}

    public record SessionTraceView(
            String conversationId, String agentId, String userId,
            String scope, String scopeLabel,
            List<AgentMessage> messages, String updateTime
    ) {}

    public record AuditLogView(String id, String actor, String action, String targetType,
                               String targetId, String detail, String createTime) {}

    public record RegistryView(
            List<AgentRecord> agents,
            List<McpRecord> mcpProviders,
            List<SessionTraceView> recentSessions,
            List<AuditLogView> auditLogs
    ) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    public ServerlessRegistryService(
            JdbcTemplate jdbc,
            TransactionTemplate tx,
            ObjectMapper mapper
    ) {
        this.jdbc = jdbc;
        this.tx = tx;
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

    public boolean isAgentMcpGrantedAndEnabled(String agentId, String mcpCode) {
        Integer n = jdbc.queryForObject("""
                SELECT count(*)
                FROM t_keel_agent_mcp_grant g
                JOIN t_keel_agent a ON a.agent_id = g.agent_id AND a.status = 'ENABLED'
                JOIN t_keel_mcp m ON m.mcp_code = g.mcp_code AND m.enabled = 1 AND m.release_id = a.release_id AND m.department_id = a.department_id
                WHERE g.agent_id = ? AND g.mcp_code = ?
                """, Integer.class, agentId, mcpCode);
        return n != null && n > 0;
    }

    boolean permitsMcpTool(String agentId, String code, String tool) {
        return isAgentMcpGrantedAndEnabled(agentId, code) && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM t_keel_mcp m, jsonb_array_elements(m.tools_json::jsonb) t
                WHERE m.mcp_code=? AND t->>'name'=?)
                """, Boolean.class, code, tool));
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
        return new RegistryView(loadAgents(null),loadAllMcpRecords(),traces(null),logs);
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

    public RegistryView updateMcpGrants(String agentId, List<String> grantedMcps, String actor) {
        if (jdbc.queryForList("SELECT 1 FROM t_keel_agent WHERE agent_id=?",agentId).isEmpty())
            throw new BizException(HttpStatus.NOT_FOUND,"A000404","目标 Agent 不存在");
        Set<String> prevGrants = new HashSet<>(jdbc.queryForList(
                "SELECT mcp_code FROM t_keel_agent_mcp_grant WHERE agent_id = ?", String.class, agentId));
        Set<String> nextGrants = new LinkedHashSet<>(grantedMcps == null ? List.of() : grantedMcps);
        Set<String> validMcps = new HashSet<>(jdbc.queryForList("""
                SELECT m.mcp_code FROM t_keel_mcp m JOIN t_keel_agent a
                ON m.release_id=a.release_id AND m.department_id=a.department_id
                WHERE a.agent_id=? AND EXISTS (SELECT 1 FROM jsonb_array_elements(a.requested_mcps_json::jsonb) sub
                WHERE sub->>'mcpCode'=m.mcp_code)
                """, String.class, agentId));
        for (String m : nextGrants) {
            if (!validMcps.contains(m)) throw new BizException("包含未注册的 MCP：" + m);
        }
        Timestamp now = Timestamp.from(Instant.now());
        tx.executeWithoutResult(st -> {
            jdbc.update("DELETE FROM t_keel_agent_mcp_grant WHERE agent_id = ?", agentId);
            for (String m : nextGrants) {
                jdbc.update("INSERT INTO t_keel_agent_mcp_grant(agent_id, mcp_code, granted_by, create_time) VALUES(?, ?, ?, ?)",
                        agentId, m, actor, now);
            }
            for (String revoked : prevGrants) {
                if (!nextGrants.contains(revoked)) {
                    recordAudit(actor, "REVOKE_AGENT_MCP", "AGENT_MCP", agentId + ":" + revoked,
                            "收回 Agent 对 MCP [" + revoked + "] 的订阅权限");
                }
            }
            for (String added : nextGrants) {
                if (!prevGrants.contains(added)) {
                    recordAudit(actor, "GRANT_AGENT_MCP", "AGENT_MCP", agentId + ":" + added,
                            "批准 Agent 订阅 MCP [" + added + "]");
                }
            }
            recordAudit(actor, "UPDATE_AGENT_GOV", "AGENT", agentId,
                    "mcps=" + nextGrants);
        });
        return getAdminRegistryView();
    }

    public RegistryView setMcpEnabled(String mcpCode, boolean enabled, String actor) {
        int updated = jdbc.update("UPDATE t_keel_mcp SET enabled = ?, update_time = ? WHERE mcp_code = ?",
                enabled ? 1 : 0, Timestamp.from(Instant.now()), mcpCode);
        if (updated == 0) throw new BizException(HttpStatus.NOT_FOUND, "A000404", "目标 MCP 不存在");
        recordAudit(actor, enabled ? "ENABLE_MCP" : "DISABLE_MCP", "MCP", mcpCode,
                "切换 MCP 服务状态为 " + (enabled ? "启用" : "停用"));
        return getAdminRegistryView();
    }

    public Map<String, String> buildScopeLabelMap() {
        Map<String, String> labels = new HashMap<>();
        jdbc.query("""
                SELECT DISTINCT s.user_id,s.agent_id,a.name FROM t_keel_session s
                JOIN t_keel_agent a ON a.agent_id=s.agent_id
                """, rs -> {
            String user = rs.getString(1);
            labels.put(computeScope(user,rs.getString(2)),rs.getString(3)+" · "+user);
        });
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
        String filter = agentId == null ? "" : " WHERE agent_id = ?";
        Object[] args = agentId == null ? new Object[0] : new Object[]{agentId};
        Map<String, List<String>> grantedMap = new HashMap<>();
        jdbc.query("SELECT agent_id, mcp_code FROM t_keel_agent_mcp_grant" + filter + " ORDER BY mcp_code ASC", rs -> {
            grantedMap.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(rs.getString(2));
        }, args);
        return jdbc.query("""
                SELECT agent_id, name, description, system_prompt, max_tool_steps, enable_memory_proposals,
                       tools_json, requested_mcps_json, status, department_id, release_id, update_time
                FROM t_keel_agent
                """ + filter + " ORDER BY create_time ASC, agent_id ASC", (rs, i) -> {
            String id = rs.getString(1);
            String releaseId = rs.getString(11);
            boolean online = releaseId != null;
            return new AgentRecord(
                    id, rs.getString(2), rs.getString(3), rs.getString(4),
                    rs.getInt(5), rs.getInt(6) != 0,
                    readList(rs.getString(7),ToolDescriptor.class), readList(rs.getString(8),McpSubView.class),
                    rs.getString(9), rs.getString(10), releaseId,
                    online,
                    rs.getTimestamp(12) == null ? null : rs.getTimestamp(12).toInstant().toString(),
                    grantedMap.getOrDefault(id, List.of())
            );
        }, args);
    }

    private List<McpRecord> loadAllMcpRecords() {
        return jdbc.query("""
                SELECT mcp_code, name, description, tools_json, enabled, release_id, update_time,
                       EXISTS(SELECT 1 FROM t_keel_agent a WHERE a.release_id=t_keel_mcp.release_id)
                FROM t_keel_mcp
                ORDER BY create_time ASC, mcp_code ASC
                """, (rs, i) -> {
            String code = rs.getString(1);
            String releaseId = rs.getString(6);
            boolean online = releaseId != null && rs.getBoolean(8);
            return new McpRecord(
                    code, rs.getString(2), rs.getString(3),
                    readList(rs.getString(4),ToolDescriptor.class), rs.getInt(5) != 0,
                    releaseId, online,
                    rs.getTimestamp(7) == null ? null : rs.getTimestamp(7).toInstant().toString()
            );
        });
    }

    private <T> List<T> readList(String raw, Class<T> type) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            return mapper.readValue(raw, mapper.getTypeFactory().constructCollectionType(List.class,type));
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException("无法读取 " + type.getSimpleName(),ex);
        }
    }
}
