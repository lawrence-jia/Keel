package com.conductor;

import com.conductor.GlobalErrors.BizException;
import com.conductor.protocol.*;
import com.conductor.sdk.AgentMessage;
import com.conductor.sdk.ProtoMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.grpc.*;
import io.grpc.stub.MetadataUtils;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Serverless Agent Base registry managing Worker connections, Agents, MCP Providers,
 * Agent-to-MCP subscription grants, white-box session messages, and governance audit logs.
 */
@Service
public class ServerlessRegistryService implements AutoCloseable {
    private static final long HEARTBEAT_TTL_MS = 30_000L;
    private static final Metadata.Key<String> WORKER_SECRET_HEADER =
            Metadata.Key.of("x-worker-secret", Metadata.ASCII_STRING_MARSHALLER);

    public record ToolSchemaView(String name, String description, String parametersJsonSchema) {}
    public record McpSubView(String mcpCode, String reason) {}

    public record AgentRecord(
            String agentId, String name, String description, String systemPrompt,
            int maxToolSteps, boolean enableMemoryProposals,
            List<ToolSchemaView> tools, List<McpSubView> requestedMcps,
            String status, String accessMode, String workerId,
            boolean online, String callbackEndpoint, String lastSeen,
            List<String> grantedMcps, List<String> authorizedUserIds
    ) {}

    public record McpRecord(
            String mcpCode, String name, String description,
            List<ToolSchemaView> tools, boolean enabled,
            String workerId, boolean online, String lastSeen
    ) {}

    public record SessionTraceView(
            String conversationId, String agentId, String userId,
            String scope, String scopeLabel,
            List<AgentMessage> messages, Map<String, String> artifacts,
            List<String> mutationLogs, String updateTime
    ) {}

    public record UserOption(String id, String username, String role) {}

    public record AuditLogView(String id, String actor, String action, String targetType,
                               String targetId, String detail, String createTime) {}

    public record RegistryView(
            List<AgentRecord> agents,
            List<McpRecord> mcpProviders,
            List<SessionTraceView> recentSessions,
            List<AuditLogView> auditLogs,
            List<UserOption> users
    ) {}

    public record CatalogAgentView(
            String agentId, String name, String description, String workerId,
            boolean online, String status, String accessMode,
            int localToolCount, List<String> activeMcps, List<String> subscribedMcps,
            boolean hasTools, boolean canProposeMemory
    ) {}

    public record StoredSession(
            List<AgentMessage> messages, Map<String, String> artifacts,
            List<String> mutationLogs, boolean proactiveDirty, String scope, long version
    ) {}

    private static final class LiveWorker {
        final String workerId;
        final String callbackHost;
        final int callbackPort;
        final ManagedChannel channel;
        final BusinessWorkerCallbackServiceGrpc.BusinessWorkerCallbackServiceBlockingStub stub;
        final Set<String> agentIds;
        final Set<String> mcpCodes;
        final String signature;
        volatile long lastHeartbeatMs;

        LiveWorker(String workerId, String callbackHost, int callbackPort, ManagedChannel channel,
                   BusinessWorkerCallbackServiceGrpc.BusinessWorkerCallbackServiceBlockingStub stub,
                   Set<String> agentIds, Set<String> mcpCodes, String signature, long nowMs) {
            this.workerId = workerId;
            this.callbackHost = callbackHost;
            this.callbackPort = callbackPort;
            this.channel = channel;
            this.stub = stub;
            this.agentIds = agentIds;
            this.mcpCodes = mcpCodes;
            this.signature = signature;
            this.lastHeartbeatMs = nowMs;
        }
    }

    private final IdentityProvider identities;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    private final WorkerKeys keys;
    private final AtomicInteger auditSeq = new AtomicInteger();
    private final ConcurrentMap<String, LiveWorker> liveWorkers = new ConcurrentHashMap<>();

    public ServerlessRegistryService(
            IdentityProvider identities, JdbcTemplate jdbc,
            TransactionTemplate tx,
            ObjectMapper mapper,
            WorkerKeys keys
    ) {
        this.identities = identities;
        this.jdbc = jdbc;
        this.tx = tx;
        this.mapper = mapper;
        this.keys = keys;
    }

    public synchronized void registerWorker(RegisterWorkerRequest req) {
        String workerId = req.getWorkerId().trim();
        if (!workerId.matches("[a-z0-9][a-z0-9_-]{1,63}")) {
            throw new IllegalArgumentException("invalid workerId");
        }
        String host = req.getCallbackHost().isBlank() ? "127.0.0.1" : req.getCallbackHost().trim();
        int port = req.getCallbackPort();
        if (!host.equals("127.0.0.1") && !host.equals("localhost") && !host.equals("::1")) throw new IllegalArgumentException("loopback required");
        if (port <= 0 || port > 65535) throw new IllegalArgumentException("invalid callbackPort");

        long nowMs = System.currentTimeMillis();
        Timestamp nowTs = Timestamp.from(Instant.ofEpochMilli(nowMs));

        Set<String> agentIds = new LinkedHashSet<>();
        Set<String> mcpCodes = new LinkedHashSet<>();
        req.getAgentsList().forEach(a -> agentIds.add(a.getAgentId().trim()));
        req.getMcpProvidersList().forEach(m -> mcpCodes.add(m.getMcpCode().trim()));
        String sig = host + ":" + port + "|agents=" + agentIds + "|mcps=" + mcpCodes;

        tx.executeWithoutResult(st -> {
            for (McpProviderDescriptor m : req.getMcpProvidersList()) {
                String mcpCode = m.getMcpCode().trim();
                List<ToolSchemaView> tools = m.getToolsList().stream()
                        .map(t -> new ToolSchemaView(t.getName(), t.getDescription(), t.getParametersJsonSchema()))
                        .toList();
                String toolsJson = writeJson(tools);
                if (!mcpCode.matches("[a-zA-Z0-9_.-]{1,64}")) throw new IllegalArgumentException("Invalid identifier");
                var owners = jdbc.queryForList("SELECT worker_id FROM t_conductor_mcp WHERE mcp_code=?", String.class, mcpCode);
                if (!owners.isEmpty()) {
                    if (!workerId.equals(owners.get(0))) throw new IllegalArgumentException("Identifier already assigned");
                    jdbc.update("""
                            UPDATE t_conductor_mcp
                            SET name = ?, description = ?, tools_json = ?, worker_id = ?, last_seen = ?, update_time = ?
                            WHERE mcp_code = ?
                            """, m.getName(), m.getDescription(), toolsJson, workerId, nowTs, nowTs, mcpCode);
                } else {
                    jdbc.update("""
                            INSERT INTO t_conductor_mcp(mcp_code, name, description, tools_json, enabled, worker_id, last_seen, create_time, update_time)
                            VALUES(?, ?, ?, ?, 1, ?, ?, ?, ?)
                            """, mcpCode, m.getName(), m.getDescription(), toolsJson, workerId, nowTs, nowTs, nowTs);
                }
            }

            for (HostedAgentDescriptor a : req.getAgentsList()) {
                String agentId = a.getAgentId().trim();
                List<ToolSchemaView> tools = a.getToolsList().stream()
                        .map(t -> new ToolSchemaView(t.getName(), t.getDescription(), t.getParametersJsonSchema()))
                        .toList();
                List<McpSubView> subs = a.getMcpSubscriptionsList().stream()
                        .map(s -> new McpSubView(s.getMcpCode().trim(), s.getReason()))
                        .toList();
                String toolsJson = writeJson(tools);
                String subsJson = writeJson(subs);
                if (!agentId.matches("[a-zA-Z0-9_.-]{1,64}")) throw new IllegalArgumentException("Invalid identifier");
                var owners = jdbc.queryForList("SELECT worker_id FROM t_conductor_agent WHERE agent_id=?", String.class, agentId);
                if (!owners.isEmpty()) {
                    if (!workerId.equals(owners.get(0))) throw new IllegalArgumentException("Identifier already assigned");
                    jdbc.update("""
                            UPDATE t_conductor_agent
                            SET name = ?, description = ?, system_prompt = ?, max_tool_steps = ?,
                                enable_memory_proposals = ?, tools_json = ?, requested_mcps_json = ?,
                                worker_id = ?, last_seen = ?, update_time = ?
                            WHERE agent_id = ?
                            """, a.getName(), a.getDescription(), a.getSystemPrompt(),
                            Math.max(1, a.getMaxToolSteps()), a.getEnableMemoryProposals() ? 1 : 0,
                            toolsJson, subsJson, workerId, nowTs, nowTs, agentId);
                } else {
                    jdbc.update("""
                            INSERT INTO t_conductor_agent(agent_id, name, description, system_prompt, max_tool_steps,
                                                          enable_memory_proposals, tools_json, requested_mcps_json,
                                                          status, access_mode, worker_id, last_seen, create_time, update_time)
                            VALUES(?, ?, ?, ?, ?, ?, ?, ?, 'ENABLED', 'PUBLIC', ?, ?, ?, ?)
                            """, agentId, a.getName(), a.getDescription(), a.getSystemPrompt(),
                            Math.max(1, a.getMaxToolSteps()), a.getEnableMemoryProposals() ? 1 : 0,
                            toolsJson, subsJson, workerId, nowTs, nowTs, nowTs);
                }

            }
        });

        LiveWorker prev = liveWorkers.get(workerId);
        if (prev != null && prev.callbackHost.equals(host) && prev.callbackPort == port) {
            liveWorkers.put(workerId, new LiveWorker(workerId, host, port, prev.channel, prev.stub,
                    Set.copyOf(agentIds), Set.copyOf(mcpCodes), sig, nowMs));
            if (!sig.equals(prev.signature)) {
                recordAudit(workerId, "WORKER_REGISTER", "WORKER", workerId,
                        "更新挂载 Agent=" + agentIds + " MCP=" + mcpCodes + " (" + host + ":" + port + ")");
            }
        } else {
            if (prev != null) prev.channel.shutdownNow();
            ManagedChannel ch = ManagedChannelBuilder.forAddress(host, port).usePlaintext().disableRetry().build();
            var baseStub = BusinessWorkerCallbackServiceGrpc.newBlockingStub(ch);
            Metadata headers = new Metadata();
            headers.put(WORKER_SECRET_HEADER, keys.key(workerId));
            baseStub = baseStub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
            liveWorkers.put(workerId, new LiveWorker(workerId, host, port, ch, baseStub,
                    Set.copyOf(agentIds), Set.copyOf(mcpCodes), sig, nowMs));
            recordAudit(workerId, "WORKER_REGISTER", "WORKER", workerId,
                    "业务 Worker 上线并挂载 Agent=" + agentIds + " MCP=" + mcpCodes + " (" + host + ":" + port + ")");
        }
    }

    public boolean heartbeat(String workerId) {
        LiveWorker lw = liveWorkers.get(workerId);
        if (lw == null) return false;
        long nowMs = System.currentTimeMillis();
        lw.lastHeartbeatMs = nowMs;
        Timestamp nowTs = Timestamp.from(Instant.ofEpochMilli(nowMs));
        jdbc.update("UPDATE t_conductor_agent SET last_seen = ? WHERE worker_id = ?", nowTs, workerId);
        jdbc.update("UPDATE t_conductor_mcp SET last_seen = ? WHERE worker_id = ?", nowTs, workerId);
        return true;
    }

    public boolean isWorkerOnline(String workerId) {
        if (workerId == null || workerId.isBlank()) return false;
        LiveWorker lw = liveWorkers.get(workerId);
        return lw != null && (System.currentTimeMillis() - lw.lastHeartbeatMs) <= HEARTBEAT_TTL_MS;
    }

    public HookReply invokeHook(String workerId, HookRequest request, Duration timeout) {
        LiveWorker lw = liveWorkers.get(workerId);
        if (lw == null || !isWorkerOnline(workerId)) {
            throw new BizException(HttpStatus.SERVICE_UNAVAILABLE, "B000503", "业务端 Worker 暂不在线：" + workerId);
        }
        return lw.stub.withDeadlineAfter(Math.max(1, timeout.toMillis()), TimeUnit.MILLISECONDS)
                .invokeLifecycleHook(request);
    }

    public ExecuteToolReply executeTool(String workerId, ExecuteToolRequest request, Duration timeout) {
        LiveWorker lw = liveWorkers.get(workerId);
        if (lw == null || !isWorkerOnline(workerId)) {
            throw new BizException(HttpStatus.SERVICE_UNAVAILABLE, "B000503", "工具所属 Worker 暂不在线：" + workerId);
        }
        return lw.stub.withDeadlineAfter(Math.max(1, timeout.toMillis()), TimeUnit.MILLISECONDS)
                .executeTool(request);
    }

    public AgentRecord requireAuthorizedOnlineAgent(String rawAgentId, String userId) {
        String agentId = (rawAgentId == null || rawAgentId.isBlank()) ? pickDefaultAgentId(userId) : rawAgentId.trim();
        if (agentId == null || agentId.isBlank()) {
            throw new BizException(HttpStatus.SERVICE_UNAVAILABLE, "B000503", "暂无可用的在线业务 Agent，请先启动业务端 Worker");
        }
        List<AgentRecord> rows = loadAllAgentRecords().stream()
                .filter(a -> a.agentId().equals(agentId))
                .toList();
        if (rows.isEmpty()) {
            throw new BizException(HttpStatus.NOT_FOUND, "A000404", "所选 Agent 未在底座注册：" + agentId);
        }
        AgentRecord agent = rows.get(0);
        if (!"ENABLED".equals(agent.status())) {
            throw new BizException(HttpStatus.FORBIDDEN, "A000403", "所选 Agent 已停用");
        }
        if ("RESTRICTED".equals(agent.accessMode()) && !agent.authorizedUserIds().contains(userId)) {
            throw new BizException(HttpStatus.FORBIDDEN, "A000403", "当前账号无权使用该 Agent");
        }
        if (!agent.online()) {
            throw new BizException(HttpStatus.SERVICE_UNAVAILABLE, "B000503",
                    "Agent 所属业务端当前离线（Worker: " + agent.workerId() + "）");
        }
        return agent;
    }

    private String pickDefaultAgentId(String userId) {
        for (CatalogAgentView a : listCatalogForUser(userId)) {
            if (a.online()) return a.agentId();
        }
        return null;
    }

    public List<CatalogAgentView> listCatalogForUser(String userId) {
        List<AgentRecord> allAgents = loadAllAgentRecords();
        Map<String, McpRecord> mcpMap = new HashMap<>();
        for (McpRecord m : loadAllMcpRecords()) {
            mcpMap.put(m.mcpCode(), m);
        }
        List<CatalogAgentView> out = new ArrayList<>();
        for (AgentRecord a : allAgents) {
            if (!"ENABLED".equals(a.status())) continue;
            if ("RESTRICTED".equals(a.accessMode()) && !a.authorizedUserIds().contains(userId)) continue;
            List<String> activeMcps = a.grantedMcps().stream()
                    .filter(code -> {
                        McpRecord m = mcpMap.get(code);
                        return m != null && m.enabled() && m.online();
                    })
                    .toList();
            boolean hasMcpTools = activeMcps.stream().anyMatch(c -> !mcpMap.get(c).tools().isEmpty());
            boolean hasTools = !a.tools().isEmpty() || hasMcpTools;
            out.add(new CatalogAgentView(
                    a.agentId(), a.name(), a.description(), a.workerId(), a.online(),
                    a.status(), a.accessMode(), a.tools().size(), activeMcps,
                    a.grantedMcps(), hasTools, a.enableMemoryProposals()
            ));
        }
        return out;
    }

    public List<McpRecord> resolveGrantedActiveMcps(String agentId) {
        Set<String> granted = new HashSet<>(jdbc.queryForList(
                "SELECT mcp_code FROM t_conductor_agent_mcp_grant WHERE agent_id = ?",
                String.class, agentId));
        return loadAllMcpRecords().stream()
                .filter(m -> granted.contains(m.mcpCode()) && m.enabled() && m.online())
                .toList();
    }

    public boolean isAgentMcpGrantedAndEnabled(String agentId, String mcpCode) {
        Integer n = jdbc.queryForObject("""
                SELECT count(*)
                FROM t_conductor_agent_mcp_grant g
                JOIN t_conductor_agent a ON a.agent_id = g.agent_id AND a.status = 'ENABLED'
                JOIN t_conductor_mcp m ON m.mcp_code = g.mcp_code AND m.enabled = 1
                WHERE g.agent_id = ? AND g.mcp_code = ?
                """, Integer.class, agentId, mcpCode);
        return n != null && n > 0;
    }

    public StoredSession loadSession(String conversationId, String agentId) {
        if (conversationId == null || conversationId.isBlank()) return null;
        List<StoredSession> rows = jdbc.query("""
                SELECT messages_json, artifacts_json, mutation_logs_json, proactive_dirty, scope, version
                FROM t_conductor_session_messages
                WHERE conversation_id = ? AND agent_id = ?
                """, (rs, i) -> new StoredSession(
                readMessages(rs.getString(1)),
                readMap(rs.getString(2)),
                readStringList(rs.getString(3)),
                rs.getInt(4) != 0, rs.getString(5), rs.getLong(6)
        ), conversationId, agentId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void saveSession(String conversationId, String agentId, String userId, String scope, String scopeLabel, long expected,
                            List<AgentMessage> messages, Map<String, String> artifacts, List<String> mutationLogs) {
        Timestamp now = Timestamp.from(Instant.now());
        String msgJson = writeJson(messages);
        String artJson = writeJson(artifacts);
        String mutJson = writeJson(mutationLogs);
        if (expected >= 0) {
            int changed = jdbc.update("""
                    UPDATE t_conductor_session_messages
                    SET scope=?, scope_label=?, messages_json=?, artifacts_json=?, mutation_logs_json=?,
                        proactive_dirty=0, update_time=?, version=version+1
                    WHERE conversation_id=? AND agent_id=? AND version=?
                    """, scope, scopeLabel, msgJson, artJson, mutJson, now, conversationId, agentId, expected);
            if (changed != 1) throw new BizException(HttpStatus.CONFLICT, "STALE_MESSAGES", "会话消息已变化，请重试");
        } else {
            jdbc.update("""
                    INSERT INTO t_conductor_session_messages(conversation_id, agent_id, user_id, scope, scope_label,
                                                             messages_json, artifacts_json, mutation_logs_json,
                                                             proactive_dirty, update_time)
                    VALUES(?, ?, ?, ?, ?, ?, ?, ?, 0, ?)
                    """, conversationId, agentId, userId, scope, scopeLabel, msgJson, artJson, mutJson, now);
        }
    }

    public boolean ownsAgent(String worker, String agent) {
        var live = liveWorkers.get(worker);
        return live != null && live.agentIds.contains(agent) && isWorkerOnline(worker);
    }

    public SessionMessagesReply getSessionMessagesRpc(SessionMessagesRequest req) {
        StoredSession s = loadSession(req.getConversationId(), req.getAgentId());
        var b = SessionMessagesReply.newBuilder().setConversationId(req.getConversationId());
        if (s != null) {
            b.setVersion(s.version()).addAllMessages(ProtoMapper.toProtoList(s.messages()));
        }
        return b.build();
    }

    public SessionMessagesReply mutateSessionMessagesRpc(MutateSessionMessagesRequest req) {
        String convId = req.getConversationId();
        String agentId = req.getAgentId();
        List<AgentMessage> nextMessages = ProtoMapper.fromProtoList(req.getMessagesList());
        Timestamp now = Timestamp.from(Instant.now());
        StoredSession existing = loadSession(convId, agentId);
        if (existing == null) throw Status.NOT_FOUND.asRuntimeException();
        List<String> muts = new ArrayList<>(existing.mutationLogs());
        String reason = req.getReason().isBlank() ? "业务端主动改写 messages" : req.getReason();
        muts.add("proactive:" + reason + " (count=" + nextMessages.size() + ")");
        int changed = jdbc.update("""
                UPDATE t_conductor_session_messages
                SET messages_json=?, mutation_logs_json=?, proactive_dirty=1, update_time=?, version=version+1
                WHERE conversation_id=? AND agent_id=? AND version=?
                """, writeJson(nextMessages), writeJson(muts), now, convId, agentId, req.getExpectedVersion());
        if (changed != 1) throw Status.ABORTED.withDescription("Messages changed").asRuntimeException();
        recordAudit("worker:" + agentId, "BIZ_MUTATE_MESSAGES", "SESSION", convId + ":" + agentId, reason);
        return SessionMessagesReply.newBuilder()
                .setConversationId(convId)
                .addAllMessages(ProtoMapper.toProtoList(nextMessages))
                .build();
    }

    public RegistryView getAdminRegistryView() {
        List<AgentRecord> agents = loadAllAgentRecords();
        List<McpRecord> mcps = loadAllMcpRecords();
        List<SessionTraceView> sessions = jdbc.query("""
                SELECT conversation_id, agent_id, user_id, scope, scope_label,
                       messages_json, artifacts_json, mutation_logs_json, update_time
                FROM t_conductor_session_messages
                ORDER BY update_time DESC
                LIMIT 20
                """, (rs, i) -> new SessionTraceView(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                readMessages(rs.getString(6)), readMap(rs.getString(7)), readStringList(rs.getString(8)),
                rs.getTimestamp(9) == null ? null : rs.getTimestamp(9).toInstant().toString()
        ));
        List<AuditLogView> logs = jdbc.query("""
                SELECT id, actor, action, target_type, target_id, detail, create_time
                FROM t_conductor_audit_log
                ORDER BY id DESC
                LIMIT 100
                """, (rs, i) -> new AuditLogView(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                rs.getString(6), rs.getTimestamp(7) == null ? null : rs.getTimestamp(7).toInstant().toString()
        ));
        return new RegistryView(agents, mcps, sessions, logs, listUsers());
    }

    public SessionTraceView getSessionTrace(String conversationId) {
        List<SessionTraceView> rows = jdbc.query("""
                SELECT conversation_id, agent_id, user_id, scope, scope_label,
                       messages_json, artifacts_json, mutation_logs_json, update_time
                FROM t_conductor_session_messages
                WHERE conversation_id = ?
                ORDER BY update_time DESC
                LIMIT 1
                """, (rs, i) -> new SessionTraceView(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                readMessages(rs.getString(6)), readMap(rs.getString(7)), readStringList(rs.getString(8)),
                rs.getTimestamp(9) == null ? null : rs.getTimestamp(9).toInstant().toString()
        ), conversationId);
        if (rows.isEmpty()) throw new BizException(HttpStatus.NOT_FOUND, "A000404", "未找到该会话的 Messages 轨迹");
        return rows.get(0);
    }

    public RegistryView setAgentStatus(String agentId, String status, String actor) {
        String cleanStatus = status == null ? "" : status.trim();
        if (!"ENABLED".equals(cleanStatus) && !"DISABLED".equals(cleanStatus)) {
            throw new BizException("状态必须为 ENABLED 或 DISABLED");
        }
        int updated = jdbc.update("UPDATE t_conductor_agent SET status = ?, update_time = ? WHERE agent_id = ?",
                cleanStatus, Timestamp.from(Instant.now()), agentId);
        if (updated == 0) throw new BizException(HttpStatus.NOT_FOUND, "A000404", "目标 Agent 不存在");
        recordAudit(actor, "ENABLED".equals(cleanStatus) ? "ENABLE_AGENT" : "DISABLE_AGENT",
                "AGENT", agentId, "切换 Agent 状态为 " + cleanStatus);
        return getAdminRegistryView();
    }

    public RegistryView updateAgentGovernance(String agentId, String accessMode, List<String> authorizedUserIds,
                                              List<String> grantedMcps, String actor) {
        Integer exists = jdbc.queryForObject(
                "SELECT count(*) FROM t_conductor_agent WHERE agent_id = ?", Integer.class, agentId);
        if (exists == null || exists == 0) {
            throw new BizException(HttpStatus.NOT_FOUND, "A000404", "目标 Agent 不存在");
        }
        String mode = (accessMode == null || accessMode.isBlank()) ? "PUBLIC" : accessMode.trim();
        if (!"PUBLIC".equals(mode) && !"RESTRICTED".equals(mode)) {
            throw new BizException("访问范围必须为 PUBLIC 或 RESTRICTED");
        }
        Set<String> prevGrants = new HashSet<>(jdbc.queryForList(
                "SELECT mcp_code FROM t_conductor_agent_mcp_grant WHERE agent_id = ?", String.class, agentId));
        Set<String> nextGrants = new LinkedHashSet<>(grantedMcps == null ? List.of() : grantedMcps);
        Set<String> validMcps = new HashSet<>(jdbc.queryForList("SELECT mcp_code FROM t_conductor_mcp", String.class));
        for (String m : nextGrants) {
            if (!validMcps.contains(m)) throw new BizException("包含未注册的 MCP：" + m);
        }
        Set<String> validUsers = listUsers().stream().map(UserOption::id).collect(java.util.stream.Collectors.toSet());
        List<String> cleanUsers = new ArrayList<>();
        if ("RESTRICTED".equals(mode) && authorizedUserIds != null) {
            for (String u : authorizedUserIds) {
                if (u != null && validUsers.contains(u.trim())) cleanUsers.add(u.trim());
            }
        }
        Timestamp now = Timestamp.from(Instant.now());
        tx.executeWithoutResult(st -> {
            jdbc.update("UPDATE t_conductor_agent SET access_mode = ?, update_time = ? WHERE agent_id = ?",
                    mode, now, agentId);
            jdbc.update("DELETE FROM t_conductor_user_agent_grant WHERE agent_id = ?", agentId);
            for (String u : cleanUsers) {
                jdbc.update("INSERT INTO t_conductor_user_agent_grant(user_id, agent_id, granted_by, remark, create_time) VALUES(?, ?, ?, '', ?)",
                        u, agentId, actor, now);
            }
            jdbc.update("DELETE FROM t_conductor_agent_mcp_grant WHERE agent_id = ?", agentId);
            for (String m : nextGrants) {
                jdbc.update("INSERT INTO t_conductor_agent_mcp_grant(agent_id, mcp_code, granted_by, create_time) VALUES(?, ?, ?, ?)",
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
                    "更新治理策略 accessMode=" + mode + " mcps=" + nextGrants);
        });
        return getAdminRegistryView();
    }

    public RegistryView setMcpEnabled(String mcpCode, boolean enabled, String actor) {
        int updated = jdbc.update("UPDATE t_conductor_mcp SET enabled = ?, update_time = ? WHERE mcp_code = ?",
                enabled ? 1 : 0, Timestamp.from(Instant.now()), mcpCode);
        if (updated == 0) throw new BizException(HttpStatus.NOT_FOUND, "A000404", "目标 MCP 不存在");
        recordAudit(actor, enabled ? "ENABLE_MCP" : "DISABLE_MCP", "MCP", mcpCode,
                "切换 MCP 服务状态为 " + (enabled ? "启用" : "停用"));
        return getAdminRegistryView();
    }

    public Map<String, String> buildScopeLabelMap() {
        Map<String, String> labels = new HashMap<>();
        try {
            jdbc.query("SELECT DISTINCT scope, scope_label FROM t_conductor_session_messages WHERE scope_label IS NOT NULL AND scope_label <> ''",
                    rs -> {
                        labels.put(rs.getString(1), rs.getString(2));
                    });
        } catch (Exception ignored) {
        }
        return labels;
    }

    public int onlineWorkerCount() {
        return (int) liveWorkers.values().stream().filter(w -> isWorkerOnline(w.workerId)).count();
    }

    public int onlineAgentCount() {
        return (int) loadAllAgentRecords().stream().filter(AgentRecord::online).count();
    }

    public void recordAudit(String actor, String action, String targetType, String targetId, String detail) {
        int seq = auditSeq.updateAndGet(x -> (x + 1) % 1_000_000);
        String id = String.format("%013d-%06d", System.currentTimeMillis(), seq);
        String cleanActor = (actor == null || actor.isBlank()) ? "system" : actor.trim();
        if (cleanActor.length() > 64) cleanActor = cleanActor.substring(0, 64);
        String cleanDetail = detail == null ? "" : detail.trim();
        if (cleanDetail.length() > 480) cleanDetail = cleanDetail.substring(0, 480);
        jdbc.update("""
                INSERT INTO t_conductor_audit_log(id, actor, action, target_type, target_id, detail)
                VALUES(?, ?, ?, ?, ?, ?)
                """, id, cleanActor, action, targetType, targetId, cleanDetail);
    }

    public static String computeScope(String userId, String agentId, String scopeAttr) {
        String key = userId + "\n" + agentId + "\n" + (scopeAttr == null ? "" : scopeAttr);
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return "web-" + HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private List<AgentRecord> loadAllAgentRecords() {
        Map<String, List<String>> grantedMap = new HashMap<>();
        jdbc.query("SELECT agent_id, mcp_code FROM t_conductor_agent_mcp_grant ORDER BY mcp_code ASC", rs -> {
            grantedMap.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(rs.getString(2));
        });
        Map<String, List<String>> userMap = new HashMap<>();
        jdbc.query("SELECT agent_id, user_id FROM t_conductor_user_agent_grant ORDER BY user_id ASC", rs -> {
            userMap.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(rs.getString(2));
        });
        return jdbc.query("""
                SELECT agent_id, name, description, system_prompt, max_tool_steps, enable_memory_proposals,
                       tools_json, requested_mcps_json, status, access_mode, worker_id, last_seen
                FROM t_conductor_agent
                ORDER BY create_time ASC, agent_id ASC
                """, (rs, i) -> {
            String id = rs.getString(1);
            String workerId = rs.getString(11);
            LiveWorker lw = workerId == null ? null : liveWorkers.get(workerId);
            boolean online = lw != null && isWorkerOnline(workerId) && lw.agentIds.contains(id);
            String endpoint = lw == null ? "" : (lw.callbackHost + ":" + lw.callbackPort);
            return new AgentRecord(
                    id, rs.getString(2), rs.getString(3), rs.getString(4),
                    rs.getInt(5), rs.getInt(6) != 0,
                    readTools(rs.getString(7)), readSubs(rs.getString(8)),
                    rs.getString(9), rs.getString(10), workerId,
                    online, endpoint,
                    rs.getTimestamp(12) == null ? null : rs.getTimestamp(12).toInstant().toString(),
                    grantedMap.getOrDefault(id, List.of()),
                    userMap.getOrDefault(id, List.of())
            );
        });
    }

    private List<McpRecord> loadAllMcpRecords() {
        return jdbc.query("""
                SELECT mcp_code, name, description, tools_json, enabled, worker_id, last_seen
                FROM t_conductor_mcp
                ORDER BY create_time ASC, mcp_code ASC
                """, (rs, i) -> {
            String code = rs.getString(1);
            String workerId = rs.getString(6);
            LiveWorker lw = workerId == null ? null : liveWorkers.get(workerId);
            boolean online = lw != null && isWorkerOnline(workerId) && lw.mcpCodes.contains(code);
            return new McpRecord(
                    code, rs.getString(2), rs.getString(3),
                    readTools(rs.getString(4)), rs.getInt(5) != 0,
                    workerId, online,
                    rs.getTimestamp(7) == null ? null : rs.getTimestamp(7).toInstant().toString()
            );
        });
    }

    private List<UserOption> listUsers() {
        return identities.users();
    }

    private String writeJson(Object obj) {
        try {
            return mapper.writeValueAsString(obj);
        } catch (Exception ex) {
            return "[]";
        }
    }

    private List<ToolSchemaView> readTools(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            return mapper.readValue(raw, new TypeReference<>() {});
        } catch (Exception ex) {
            return List.of();
        }
    }

    private List<McpSubView> readSubs(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            return mapper.readValue(raw, new TypeReference<>() {});
        } catch (Exception ex) {
            return List.of();
        }
    }

    private List<AgentMessage> readMessages(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            return mapper.readValue(raw, new TypeReference<>() {});
        } catch (Exception ex) {
            return List.of();
        }
    }

    private Map<String, String> readMap(String raw) {
        if (raw == null || raw.isBlank()) return Map.of();
        try {
            return mapper.readValue(raw, new TypeReference<>() {});
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private List<String> readStringList(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            return mapper.readValue(raw, new TypeReference<>() {});
        } catch (Exception ex) {
            return List.of();
        }
    }

    @Override
    public void close() {
        for (LiveWorker lw : liveWorkers.values()) {
            lw.channel.shutdownNow();
        }
        liveWorkers.clear();
    }
}
