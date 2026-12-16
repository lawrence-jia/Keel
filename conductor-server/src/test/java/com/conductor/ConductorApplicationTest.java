package com.conductor;

import com.conductor.memory.MemoryStore;
import com.conductor.LlmClient.LlmReply;
import com.conductor.sdk.*;
import com.conductor.sdk.AgentMessage.Role;
import com.conductor.sdk.AgentMessage.ToolCall;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConductorApplicationTest {
    static final String OTHER_SECRET = UUID.randomUUID().toString();
    static final String WORKER_SECRET = "abcdef0123456789abcdef0123456789";
    static final Map<String, String> TOKENS = Map.of("tok-admin", "u-admin", "tok-user", "u-normal");
    static int workerHostPort;
    static final List<List<AgentMessage>> observedLlmInputs = new CopyOnWriteArrayList<>();

    @TestConfiguration
    static class TestBeans {
        @Bean
        @Primary
        LlmClient testLlmClient() {
            return (messages, tools, timeout) -> {
                observedLlmInputs.add(List.copyOf(messages));
                boolean hasToolOutput = messages.stream().anyMatch(m -> m.role() == Role.TOOL);
                boolean hasBizSearch = tools.stream().anyMatch(t -> t.getName().equals("biz_search"));
                boolean asksPropose = messages.stream()
                        .anyMatch(m -> m.role() == Role.USER && m.content().contains("请记住币种港元"));
                boolean alreadyProposed = messages.stream()
                        .anyMatch(m -> m.role() == Role.TOOL && "propose_memory".equals(m.name()));

                if (!hasToolOutput && hasBizSearch && !asksPropose) {
                    return new LlmReply("", List.of(new ToolCall("tc-1", "biz_search", "{\"query\":\"合同规则\"}")));
                }
                if (asksPropose && !alreadyProposed) {
                    return new LlmReply("", List.of(new ToolCall("tc-prop", "propose_memory",
                            "{\"key\":\"币种\",\"value\":\"港元\"}")));
                }
                if (hasToolOutput) {
                    String toolTxt = messages.stream()
                            .filter(m -> m.role() == Role.TOOL)
                            .reduce((a, b) -> b)
                            .map(AgentMessage::content)
                            .orElse("");
                    return new LlmReply("基于工具结果完成回答：" + toolTxt, List.of());
                }
                return new LlmReply("纯对话直接回答", List.of());
            };
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry reg) throws IOException {
        try (ServerSocket ss = new ServerSocket(0)) {
            workerHostPort = ss.getLocalPort();
        }

        reg.add("spring.datasource.url", () -> "jdbc:h2:mem:conductortest;MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        reg.add("spring.datasource.username", () -> "sa");
        reg.add("spring.datasource.password", () -> "");
        reg.add("conductor.worker-port", () -> workerHostPort);
        reg.add("conductor.worker-keys", () -> "demo-biz-worker=" + WORKER_SECRET + ",other-worker=" + OTHER_SECRET);
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    final HttpClient http = HttpClient.newHttpClient();

    @Autowired MemoryStore memory;
    @Autowired ServerlessRegistryService registry;

    @BeforeEach
    void initTables() {
        jdbc.update("DELETE FROM t_conductor_audit_log");
        jdbc.update("DELETE FROM t_conductor_session_messages");
        jdbc.update("DELETE FROM t_conductor_user_agent_grant");
        jdbc.update("DELETE FROM t_conductor_agent_mcp_grant");
        jdbc.update("DELETE FROM t_conductor_agent");
        jdbc.update("DELETE FROM t_conductor_mcp");
        jdbc.update("DELETE FROM t_conductor_run");
        jdbc.update("DELETE FROM t_conductor_message");
        jdbc.update("DELETE FROM t_conductor_session");
        jdbc.update("DELETE FROM t_conductor_user");
        observedLlmInputs.clear();
        jdbc.update("DELETE FROM t_conductor_memory_turn");
        jdbc.update("DELETE FROM t_conductor_memory_change");
        jdbc.update("DELETE FROM t_conductor_memory");
        memory.change(ServerlessRegistryService.computeScope("u-normal", "demo-sdk-agent", "team-99"),
                new MemoryStore.Change(0L, "默认语言", "中文"));

        TOKENS.forEach((token, id) -> jdbc.update(
                "INSERT INTO t_conductor_user(id, username, role, token_hash) VALUES(?,?,?,?)",
                id, id, id.equals("u-admin") ? "admin" : "user", LocalDirectory.hash(token)));
    }

    private String base() {
        return "http://127.0.0.1:" + port;
    }

    @Autowired MemoryContextEngine engine;

    @Test
    void memoryOverlaysChangesAndSeparatesScopes() {
        String scope = "scope-test";
        memory.change(scope, new MemoryStore.Change(0L, "预算", "30万"));
        memory.compact();
        memory.change(scope, new MemoryStore.Change(1L, "预算", "50万"));
        assertEquals("50万", engine.load(scope, "session", 1000, 6).confirmedFacts().get("预算"));
        assertTrue(engine.load("scope-other", "session", 1000, 6).confirmedFacts().isEmpty());
        assertThrows(MemoryStore.Conflict.class, () -> memory.change(scope, new MemoryStore.Change(1L, "预算", "旧值")));
        var turn = new MemoryContextEngine.TurnRecord(scope, "session", "one", "预算", "50万", 8, 0, 0,
                new MemoryContextEngine.MemoryProposal("偏好", "未提供"));
        engine.commit(turn);
        engine.commit(turn);
        assertEquals(1, memory.listRuns(scope, 10).size());
        assertNull(memory.listRuns(scope, 1).get(0).result().proposal());
        assertEquals(1, engine.load(scope, "session", 1000, 6).history().size());
        assertEquals(1, engine.load(scope, "session", 20, 6).dropped());
        assertTrue(engine.load(scope, "other", 1000, 6).history().isEmpty());
        memory.change(scope, new MemoryStore.Change(2L, "预算", null));
        memory.compact();
        assertTrue(engine.load(scope, "session", 1000, 6).confirmedFacts().isEmpty());
        assertTrue(engine.load(scope, "session", 1000, 6).history().isEmpty());
    }

    @Test
    void serverlessSdkWorkerLifecycleMessagesHooksMcpGovernanceAndMemoryEndToEnd() throws Exception {
        var health = http.send(HttpRequest.newBuilder(URI.create(base() + "/api/conductor/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, health.statusCode());
        assertTrue(health.body().contains("\"UP\""));

        // 2. Auth guards
        assertEquals(401, http.send(HttpRequest.newBuilder(URI.create(base() + "/api/conductor/admin/registry")).GET().build(),
                HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(403, http.send(HttpRequest.newBuilder(URI.create(base() + "/api/conductor/admin/registry"))
                .header("Authorization", "tok-user").GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode());

        // 3. Spin up real Business Worker using conductor-sdk
        List<String> observedCallerAgents = new CopyOnWriteArrayList<>();
        AbstractMcpProvider bizMcp = new AbstractMcpProvider() {
            @Override public String mcpCode() { return "biz.mcp.data"; }
            @Override public String name() { return "业务资料检索 MCP"; }
            @Override
            public void verifyCaller(ToolContext ctx) {
                super.verifyCaller(ctx);
                observedCallerAgents.add(ctx.agentId() + "@" + ctx.userId());
            }
            @Override
            public List<AgentTool> tools() {
                return List.of(new AgentTool() {
                    @Override public String name() { return "biz_search"; }
                    @Override public String description() { return "检索业务条款"; }
                    @Override public String parametersJsonSchema() {
                        return "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"}}}";
                    }
                    @Override public String execute(ToolContext ctx, String argumentsJson) {
                        return "第8条：试用期不收服务费（attr=" + ctx.attribute("scopeKey") + "）";
                    }
                });
            }
        };

        AbstractHostedAgent demoAgent = new AbstractHostedAgent() {
            @Override public String agentId() { return "demo-sdk-agent"; }
            @Override public String name() { return "SDK 演示智能体"; }
            @Override public String description() { return "通过 conductor-sdk 注册并操作 messages"; }
            @Override public String systemPrompt() { return "你是严谨的业务助手"; }
            @Override public List<McpSubscription> mcpSubscriptions() {
                return List.of(new McpSubscription("biz.mcp.data", "检索业务资料"));
            }
            @Override
            public List<AgentTool> tools() {
                return List.of(new AgentTool() {
                    @Override public String name() { return "echo_note"; }
                    @Override public String description() { return "备注工具"; }
                    @Override public String parametersJsonSchema() { return "{\"type\":\"object\",\"properties\":{}}"; }
                    @Override public String execute(ToolContext ctx, String argumentsJson) { return "note-ok"; }
                });
            }
            @Override
            public void onSessionStart(AgentTurnContext ctx, MessageOperations messages) {
                messages.appendSystem("[SDK Hook onSessionStart] 属性范围=" + ctx.attribute("scopeKey", "无"));
                messages.recordNote("onSessionStart 注入范围约束");
            }
            @Override
            public void beforeModel(AgentTurnContext ctx, MessageOperations messages) {
                messages.retainLastNonSystem(8);
                messages.recordNote("beforeModel step=" + ctx.step());
            }
            @Override
            public void afterTool(AgentTurnContext ctx, MessageOperations messages) {
                if ("biz_search".equals(ctx.toolName())) {
                    messages.transform(m -> m.role() == Role.TOOL
                            ? m.withContent("[业务核验证据] " + m.content())
                            : m);
                    messages.putArtifact("sources",
                            "[{\"index\":1,\"docId\":\"d1\",\"docName\":\"测试规则.pdf\",\"fileType\":\"pdf\",\"snippet\":\"试用期不收服务费\"}]");
                    messages.recordNote("afterTool 改写 TOOL 消息并挂接 sources");
                }
            }
            @Override
            public void onFinish(AgentTurnContext ctx, MessageOperations messages) {
                messages.recordNote("onFinish 归档完毕");
            }
        };

        try (ConductorAgentWorker worker = new ConductorAgentWorker(
                "demo-biz-worker", "127.0.0.1", workerHostPort, WORKER_SECRET,
                "127.0.0.1", 0, List.of(demoAgent), List.of(bizMcp))) {
            worker.start();
            assertTrue(worker.registerNow());

            assertFalse(registry.isAgentMcpGrantedAndEnabled("demo-sdk-agent", "biz.mcp.data"));
            registry.updateAgentGovernance("demo-sdk-agent", "PUBLIC", List.of(), List.of("biz.mcp.data"), "admin");

            // Verify catalog & registry reflect live worker
            var catRes = http.send(HttpRequest.newBuilder(URI.create(base() + "/api/conductor/agent/catalog"))
                    .header("Authorization", "tok-user").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, catRes.statusCode());
            assertTrue(catRes.body().contains("demo-sdk-agent"));
            assertTrue(catRes.body().contains("biz.mcp.data"));

            // 4. Ask with attributes -> invokes ON_SESSION_START -> BEFORE_MODEL -> biz_search MCP -> AFTER_TOOL -> ON_FINISH -> RecordTurn
            var askRes = http.send(HttpRequest.newBuilder(URI.create(base() + "/api/conductor/agent/ask"))
                    .header("Authorization", "tok-user")
                    .header("Accept", "text/event-stream")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("""
                            {
                              "question": "合同规则怎么规定的？",
                              "agentId": "demo-sdk-agent",
                              "attributes": {"scopeKey": "team-99"},
                              "requestId": "sdk-req-1"
                            }
                            """))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, askRes.statusCode());
            assertTrue(askRes.body().contains("测试规则.pdf"));
            assertTrue(askRes.body().contains("[业务核验证据] 第8条：试用期不收服务费（attr=team-99）"));
            assertEquals(List.of("demo-sdk-agent@u-normal"), observedCallerAgents);

            // Verify confirmed facts + SDK hook system message actually reached the LLM
            assertTrue(observedLlmInputs.get(0).stream()
                    .anyMatch(m -> m.role() == Role.SYSTEM && m.content().contains("默认语言")));
            assertTrue(observedLlmInputs.get(0).stream()
                    .anyMatch(m -> m.role() == Role.SYSTEM && m.content().contains("属性范围=team-99")));
            assertEquals(1, memory.listRuns(null, 10).size());

            // 5. Inspect white-box session messages via admin endpoint
            String convId = jdbc.queryForObject("SELECT conversation_id FROM t_conductor_session WHERE user_id='u-normal'", String.class);
            var traceRes = http.send(HttpRequest.newBuilder(URI.create(base() + "/api/conductor/admin/sessions/" + convId + "/messages"))
                    .header("Authorization", "tok-admin").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, traceRes.statusCode());
            assertTrue(traceRes.body().contains("onSessionStart 注入范围约束"));
            assertTrue(traceRes.body().contains("afterTool 改写 TOOL 消息"));

            // 6. Business backend proactively mutates Agent's messages via SDK, and proposes memory in next turn
            var mutated = worker.mutateSessionMessages(convId, "demo-sdk-agent", "注入工单上下文",
                    ops -> ops.append(AgentMessage.user("工单补丁：高优通道")));
            assertTrue(mutated.stream().anyMatch(m -> m.content().contains("工单补丁：高优通道")));

            var proposeAsk = http.send(HttpRequest.newBuilder(URI.create(base() + "/api/conductor/agent/ask"))
                    .header("Authorization", "tok-user")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("""
                            {
                              "question": "请记住币种港元",
                              "agentId": "demo-sdk-agent",
                              "conversationId": "%s",
                              "attributes": {"scopeKey": "team-99"},
                              "requestId": "sdk-req-2"
                            }
                            """.formatted(convId)))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, proposeAsk.statusCode());
            assertTrue(observedLlmInputs.get(observedLlmInputs.size() - 1).stream()
                    .anyMatch(m -> m.content().contains("工单补丁：高优通道")));
            var run = memory.listRuns(null, 1).get(0);
            assertEquals("港元", run.result().proposal().value());
            var confirmation = new MemoryStore.Confirmation(convId, run.requestId());
            assertEquals("港元", memory.confirm(run.scope(), confirmation).facts().get("币种"));
            assertThrows(MemoryStore.Conflict.class, () -> memory.confirm(run.scope(), confirmation));

            worker.mutateSessionMessages(convId, "demo-sdk-agent", "限定在原范围",
                    ops -> ops.append(AgentMessage.user("仅限原范围的补丁")));
            observedLlmInputs.clear();
            var switched = http.send(HttpRequest.newBuilder(URI.create(base() + "/api/conductor/agent/ask"))
                    .header("Authorization", "tok-user")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("""
                            {"question":"另一份合同","agentId":"demo-sdk-agent","conversationId":"%s",
                             "attributes":{"scopeKey":"team-100"},"requestId":"sdk-req-3"}
                            """.formatted(convId)))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(switched.body().contains("SUCCESS"));
            assertFalse(observedLlmInputs.isEmpty());
            assertTrue(observedLlmInputs.stream().flatMap(List::stream).noneMatch(m ->
                    m.content() != null && (m.content().contains("仅限原范围的补丁") || m.content().contains("港元"))));

            // 7. Revoke MCP subscription via Governance API -> activeMcps immediately cleared & MCP tool blocked
            var revokeRes = http.send(HttpRequest.newBuilder(URI.create(base() + "/api/conductor/admin/agents/demo-sdk-agent/governance"))
                    .header("Authorization", "tok-admin")
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString("""
                            {"accessMode":"PUBLIC","authorizedUserIds":[],"grantedMcps":[]}
                            """))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, revokeRes.statusCode());
            assertTrue(revokeRes.body().contains("REVOKE_AGENT_MCP"));
            assertTrue(revokeRes.body().contains("BIZ_MUTATE_MESSAGES"));

            var catAfterRevoke = http.send(HttpRequest.newBuilder(URI.create(base() + "/api/conductor/agent/catalog"))
                    .header("Authorization", "tok-user").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(catAfterRevoke.body().contains("\"activeMcps\":[]"));

            // Existing online memory PUT & 409 check still works cleanly
            memory.change("web-test", new MemoryStore.Change(0L, "预算", "30万"));
            var putConflict = http.send(HttpRequest.newBuilder(URI.create(base() + "/api/conductor/admin/memory"))
                    .header("Authorization", "tok-admin")
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(
                            "{\"scope\":\"web-test\",\"expected\":0,\"key\":\"预算\",\"value\":\"50万\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(409, putConflict.statusCode());
        }
    }

    private ConductorAgentWorker worker(String id, String secret, AbstractHostedAgent... definitions) throws IOException {
        var worker = new ConductorAgentWorker(id, "127.0.0.1", workerHostPort, secret,
                "127.0.0.1", 0, List.of(definitions), List.of());
        worker.start();
        assertTrue(worker.registerNow());
        return worker;
    }

    private HttpResponse<String> ask(String id, String requestId, String question) throws Exception {
        return ask(id, requestId, question, "{}");
    }

    private HttpResponse<String> ask(String id, String requestId, String question, String attributes) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base() + "/api/conductor/agent/ask"))
                .header("Authorization", "Bearer tok-user").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"agentId":"%s","requestId":"%s","question":"%s","attributes":%s}
                        """.formatted(id, requestId, question, attributes))).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static class PlainAgent extends AbstractHostedAgent {
        public String agentId() { return "plain"; }
        public String name() { return agentId(); }
        public String systemPrompt() { return "平台默认"; }
    }

    @Test
    void independentPoliciesAndWorkerOwnership() throws Exception {
        var custom = new PlainAgent() {
            public String agentId() { return "custom"; }
            public MemoryPolicy memory() {
                return new MemoryPolicy() {
                    public Map<String, String> recall(AgentTurnContext ctx, Map<String, String> facts) {
                        return Map.of("偏好", "使用表格");
                    }
                    public Optional<MemoryContextEngine.MemoryProposal> propose(AgentTurnContext ctx,
                            List<AgentMessage> messages, Optional<MemoryContextEngine.MemoryProposal> candidate) {
                        return Optional.of(new MemoryContextEngine.MemoryProposal("版本", "甲"));
                    }
                };
            }
            public List<Skill> skills() {
                return List.of((ctx, messages) -> messages.appendSystem("核对版本"));
            }
            public List<AgentMessage> context(AgentTurnContext ctx, List<AgentMessage> messages) {
                return messages.stream().filter(m -> !m.content().equals("平台默认")).toList();
            }
            public Optional<AgentModel> model() {
                return Optional.of((ctx, input, tools) -> {
                    String combined = input.toString();
                    return AgentMessage.assistant(combined.contains("使用表格") && combined.contains("核对版本")
                            && !combined.contains("平台默认") ? "业务模型" : "组装错误");
                });
            }
            public AgentMessage afterModel(AgentTurnContext ctx, AgentMessage answer) {
                return answer.withContent(answer.content() + "已校验");
            }
            public Optional<AgentMessage> nextStep(AgentTurnContext ctx, List<AgentMessage> messages) {
                return ctx.question().equals("跳过推理") ? Optional.of(AgentMessage.assistant("直接完成")) : Optional.empty();
            }
        };
        var contextOnly = new PlainAgent() {
            public String agentId() { return "context-only"; }
            public List<AgentMessage> context(AgentTurnContext ctx, List<AgentMessage> messages) {
                return List.of(AgentMessage.user("只替换了上下文"));
            }
        };
        try (var a = worker("demo-biz-worker", WORKER_SECRET, new PlainAgent(), contextOnly);
             var b = worker("other-worker", OTHER_SECRET, custom)) {
            assertTrue(ask("custom", "mine", "版本甲").body().contains("业务模型已校验"));
            assertEquals(409, ask("custom", "mine", "版本甲", "{\"mode\":\"other\"}").statusCode());
            var record = memory.listRuns(null, 1).get(0);
            assertEquals("甲", record.result().proposal().value());
            assertTrue(ask("custom", "bypass", "跳过推理").body().contains("直接完成"));
            assertTrue(observedLlmInputs.isEmpty());
            assertTrue(ask("context-only", "single", "问题").body().contains("纯对话直接回答"));
            assertEquals("只替换了上下文", observedLlmInputs.get(0).get(0).content());
            assertTrue(ask("plain", "normal", "问题").body().contains("纯对话直接回答"));
            assertFalse(observedLlmInputs.toString().contains("使用表格"));
            assertEquals(409, ask("plain", "normal", "修改了问题").statusCode());
            assertTrue(ask("plain", "normal", "问题").body().contains("SUCCESS"));
            assertEquals(2, observedLlmInputs.size());
            var denied = assertThrows(io.grpc.StatusRuntimeException.class,
                    () -> a.getSessionMessages(record.conversation(), "custom"));
            assertEquals(io.grpc.Status.Code.PERMISSION_DENIED, denied.getStatus().getCode());
            assertFalse(b.getSessionMessages(record.conversation(), "custom").isEmpty());
            var stale = assertThrows(io.grpc.StatusRuntimeException.class, () ->
                b.mutateSessionMessages(record.conversation(), "custom", "旧版本", changes ->
                    b.mutateSessionMessages(record.conversation(), "custom", "新版本",
                        newer -> newer.append(AgentMessage.user("新消息")))));
            assertEquals(io.grpc.Status.Code.ABORTED, stale.getStatus().getCode());
            var uri = URI.create(base() + "/api/conductor/sessions/" + record.conversation() + "/turns");
            for (var token : TOKENS.keySet()) {
                var history = http.send(HttpRequest.newBuilder(uri).header("Authorization", token).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, history.statusCode());
                assertEquals(token.equals("tok-user"), history.body().contains("业务模型已校验"));
            }
        }
    }

    @Test
    void budgetKeepsToolPairsAndCountsToolDefinitions() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var messages = List.of(AgentMessage.system("指令"), AgentMessage.user("旧问题"),
                AgentMessage.assistantToolCalls("", List.of(new ToolCall("1", "tool", "{}"))),
                AgentMessage.toolResult("1", "tool", "旧结果".repeat(500)), AgentMessage.user("新问题"));
        var input = ModelInput.fit(mapper, messages, List.of(), 300);
        assertEquals(List.of(messages.get(0), messages.get(4)), input.messages());
        var large = com.conductor.protocol.ToolDescriptor.newBuilder().setName("tool")
                .setDescription("规则".repeat(200)).build();
        assertThrows(IllegalArgumentException.class, () -> ModelInput.fit(mapper, messages, List.of(large), 300));
    }
}
