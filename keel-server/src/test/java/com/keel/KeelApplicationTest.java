package com.keel;

import com.keel.memory.DefaultMemoryPolicy;
import com.keel.memory.MemoryStore;
import com.keel.memory.LongTermStore;
import com.keel.memory.ShortTermStore;
import com.keel.client.*;
import com.keel.protocol.ItemKind;
import com.keel.protocol.ItemQuery;
import com.keel.protocol.MemoryItem;
import com.keel.protocol.MemoryRead;
import com.keel.protocol.MemoryTurn;
import com.keel.protocol.RunStatus;
import com.keel.hook.*;
import com.keel.runtime.HookContract;
import io.grpc.StatusRuntimeException;
import io.opentelemetry.api.trace.Span;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static com.keel.hook.Action.*;
import com.keel.LlmClient.LlmReply;
import com.keel.api.*;
import com.keel.api.AgentMessage.Role;
import com.keel.api.AgentMessage.ToolCall;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

@org.springframework.test.annotation.DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class KeelApplicationTest {
    static final String ADMIN = UUID.randomUUID().toString();
    static final String CALLBACK = UUID.randomUUID().toString();
    @Autowired Telemetry telemetry;
    @Autowired RunLimits limits;
    @Autowired io.grpc.Server rpc;
    @Autowired com.fasterxml.jackson.databind.ObjectMapper json;
    private HookService department;
    static final List<HookRequest> callbacks = new CopyOnWriteArrayList<>();
    static volatile java.util.function.Function<HookRequest,HookReply> behavior;
    static final AtomicInteger acquisitions = new AtomicInteger();
    static final AtomicInteger releases = new AtomicInteger();
    static volatile boolean available;
    static volatile boolean configured;

    private static HookReply dispatch(ExecutionContext ctx, HookRequest.Builder input) {
        var request = input.setContext(ctx).build();
        callbacks.add(request);
        return behavior.apply(request);
    }

    private static KeelHooks binding(String id, String... names) {
        var hooks = new ArrayList<Hook<?>>();
        for (String name : names) {
            Hook<?> hook = switch (name) {
                case "onRunStart" -> (OnRunStartHook) (ctx, value) -> dispatch(ctx,HookRequest.newBuilder().setOnRunStart(value));
                case "beforeRecall" -> (BeforeRecallHook) (ctx, value) -> dispatch(ctx,HookRequest.newBuilder().setBeforeRecall(value));
                case "afterRecall" -> (AfterRecallHook) (ctx, value) -> dispatch(ctx,HookRequest.newBuilder().setAfterRecall(value));
                case "buildContext" -> (BuildContextHook) (ctx, value) -> dispatch(ctx,HookRequest.newBuilder().setBuildContext(value));
                case "beforeLLM" -> (BeforeLLMHook) (ctx, value) -> dispatch(ctx,HookRequest.newBuilder().setBeforeLlm(value));
                case "afterLLM" -> (AfterLLMHook) (ctx, value) -> dispatch(ctx,HookRequest.newBuilder().setAfterLlm(value));
                case "beforeTool" -> (BeforeToolHook) (ctx, value) -> dispatch(ctx,HookRequest.newBuilder().setBeforeTool(value));
                case "executeTool" -> new ExecuteToolHook() {
                    public String name() { return "lookup"; }
                    public HookReply execute(ExecutionContext ctx, Call call) {
                        return dispatch(ctx,HookRequest.newBuilder().setExecuteTool(call));
                    }
                };
                case "afterTool" -> (AfterToolHook) (ctx, value) -> dispatch(ctx,HookRequest.newBuilder().setAfterTool(value));
                case "onRunFinish" -> (FinalizeAnswerHook) (ctx, value) -> dispatch(ctx,HookRequest.newBuilder().setOnRunFinish(value));
                case "beforeMemoryWrite" -> (BeforeMemoryWriteHook) (ctx, value) -> dispatch(ctx,HookRequest.newBuilder().setBeforeMemoryWrite(value));
                default -> throw new IllegalArgumentException(name);
            };
            hooks.add(hook);
        }
        if (List.of(names).contains("executeTool") && !List.of(names).contains("onRunStart"))
            hooks.add((OnRunStartHook)(ctx,q) -> KeelHooks.start("",lookup()));
        return KeelHooks.discover(id,hooks.toArray(Hook[]::new));
    }

    @AfterEach void stopDepartment() {
        if (department != null) department.close();
    }

    static final List<List<AgentMessage>> observedLlmInputs = new CopyOnWriteArrayList<>();

    @TestConfiguration
    static class TestBeans {
        @Bean BeforeLLMHook localModel() {
            return new BeforeLLMHook() {
                public String agentId() { return "agt_local"; }
                public HookReply execute(ExecutionContext ctx, ModelInput input) {
                    assertEquals("agt_local",ctx.getAgentId());
                    return dispatch(ctx,HookRequest.newBuilder().setBeforeLlm(input));
                }
            };
        }

        @jakarta.annotation.PreDestroy
        void cleanup() throws SQLException {
            executeDdl("DROP SCHEMA " + SCHEMA + " CASCADE");
        }

        @Bean @Primary SandboxProvider testSandbox() {
            return () -> {
                acquisitions.incrementAndGet();
                if (!available) throw new java.io.IOException();
                return new SandboxProvider.Lease() {
                    public String run(String script) throws Exception {
                        return switch (script) {
                            case "fail" -> throw new java.io.IOException();
                            case "timeout" -> throw new TimeoutException();
                            case "wait" -> { Thread.sleep(10000); yield "late"; }
                            default -> "isolated";
                        };
                    }
                    public void close() { releases.incrementAndGet(); }
                };
            };
        }

        @Bean @Primary LlmClient testLlmClient() {
            return new LlmClient() {
                public boolean configured() { return configured; }
                public LlmReply stream(List<AgentMessage> messages, List<ToolDescriptor> tools,
                                       java.util.function.Consumer<String> preview) {
                    if ("stream-test".equals(messages.get(messages.size()-1).content())) {
                        preview.accept("默认");
                        preview.accept("回答");
                    }
                    return complete(messages,tools);
                }
                public LlmReply complete(List<AgentMessage> messages, List<ToolDescriptor> tools) {
                    observedLlmInputs.add(List.copyOf(messages));
                    if (messages.stream().noneMatch(m -> m.role() == Role.TOOL)
                            && messages.stream().anyMatch(m -> m.content().equals("请记住币种港元")))
                        return new LlmReply("", List.of(new ToolCall("tc-prop", "propose_memory",
                                "{\"key\":\"币种\",\"value\":\"港元\"}")));
                    return new LlmReply("默认回答", List.of());
                }
            };
        }
    }

    private static final String DB = System.getProperty("keel.test.db", "jdbc:postgresql://127.0.0.1:15432/keel");
    private static final String SCHEMA = "test_" + UUID.randomUUID().toString().replace("-", "");

    private static void executeDdl(String sql) throws SQLException {
        try (var connection = DriverManager.getConnection(DB, "keel", "keel_local");
             var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry reg) throws Exception {
        reg.add("keel.admin-token", () -> ADMIN);
        executeDdl("CREATE SCHEMA " + SCHEMA);
        reg.add("spring.datasource.url", () -> DB + "?currentSchema=" + SCHEMA);
        reg.add("spring.datasource.username", () -> "keel");
        reg.add("spring.datasource.password", () -> "keel_local");
        reg.add("KEEL_MASTER_KEY", () -> Base64.getEncoder().encodeToString(new byte[32]));
        reg.add("keel.grpc-port", () -> 0);
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    final HttpClient http = HttpClient.newHttpClient();

    @Autowired LongTermStore memory;
    @Autowired ShortTermStore historyStore;
    @Value("${keel.memory.tool-content}") boolean recordToolContent;
    @Autowired AgentRegistry registry;

    @BeforeEach
    void initTables() {
        telemetry.flush();
        jdbc.update("DELETE FROM t_keel_credential");
        jdbc.update("DELETE FROM t_keel_service_access");
        jdbc.update("DELETE FROM t_keel_audit_log");
        jdbc.update("DELETE FROM t_keel_agent");
        jdbc.update("DELETE FROM t_keel_run");
        jdbc.update("DELETE FROM t_keel_message");
        jdbc.update("DELETE FROM t_keel_session");
        observedLlmInputs.clear();
        callbacks.clear();
        acquisitions.set(0);
        releases.set(0);
        configured = true;
        available = false;
        behavior = req -> pass();
        jdbc.update("DELETE FROM t_keel_memory");
        jdbc.update("INSERT INTO t_keel_service_access VALUES('one',?,true)",ServiceAccess.hash("service-one"));
    }

    private String base() {
        return "http://127.0.0.1:" + port;
    }

    @Autowired DefaultMemoryPolicy policy;

    private DefaultMemoryPolicy.Selection history(String scope, String session, int budget, int limit, boolean facts) {
        return policy.select(historyStore.loadContext(scope,session,limit,null),budget,facts,List.of());
    }

    @Test void deletingOrReplacingAFactInvalidatesOnlyDependentTurns() throws Exception {
        String id = create();
        String a = session(id), b = session(id), scope = AgentRegistry.computeScope("u-admin",id);
        query(id,a,"prior A");
        query(id,b,"prior B");
        assertEquals(0,count("t_keel_memory"));
        assertEquals(0,memory.listScopes(1).get(0).factCount());
        memory.change(scope,new MemoryStore.Change(0L,"budget","30"));
        query(id,a,"based on 30");
        memory.change(scope,new MemoryStore.Change(1L,"locale","CN"));
        assertEquals(2,history(scope,a,1000,6,true).history().size());
        memory.change(scope,new MemoryStore.Change(2L,"budget","50"));
        var slice = history(scope,a,1000,6,true);
        assertEquals(Map.of("budget","50","locale","CN"),slice.facts());
        assertEquals(List.of("prior A"),slice.history().stream().map(MemoryStore.ConversationTurn::question).toList());
        assertEquals(1,slice.dropped());
        assertTrue(history("other",a,1000,6,true).history().isEmpty());
        assertEquals(2,history(scope,a,20,6,true).dropped());
        query(id,a,"based on 50");
        memory.change(scope,new MemoryStore.Change(3L,"budget",null));
        assertThrows(MemoryStore.Conflict.class, () -> memory.change(scope,new MemoryStore.Change(3L,"budget","stale")));
        assertEquals(Map.of("locale","CN"),memory.memory(scope).facts());
        assertEquals(6,registry.getSessionTrace(a).messages().size());
        assertEquals(4,memory.listRuns(scope,10).size());
        assertEquals(4,memory.listScopes(1).get(0).runCount());
        assertEquals(Map.of(scope,"部门助手 · u-admin"),registry.scopeLabels(Set.of("unknown",scope)));
        query(id,b,"follow up");
        assertTrue(observedLlmInputs.get(4).toString().contains("prior B"));
        assertFalse(observedLlmInputs.get(4).toString().contains("prior A"));
        memory.change(scope,new MemoryStore.Change(4L,"budget","30"));
        assertEquals(1,history(scope,a,1000,6,true).history().size());
    }

    private HttpResponse<String> post(String path, Object body, String token) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base()+"/api/keel/"+path))
                .header("Authorization", "Bearer " + token).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private com.fasterxml.jackson.databind.JsonNode post(String path, Object body) throws Exception {
        var reply = post(path,body,ADMIN);
        assertEquals(200,reply.statusCode(),reply.body());
        return json.readTree(reply.body()).get("data");
    }

    private String create() throws Exception {
        var created = post("agents",Map.of("name","部门助手","departmentId","one"));
        assertFalse(created.has("status"));
        return created.get("agentId").asText();
    }

    private String query(String id, String session, String question) {
        try (var client = com.keel.client.KeelClient.local(rpc.getPort(),ADMIN)) {
            var events = client.query("u-admin",id,session,question);
            var output = new StringBuilder();
            events.forEachRemaining(e -> output.append(e.getType()).append(e.getDataJson()));
            assertTrue(output.toString().contains("SUCCESS"), output.toString());
            return output.toString();
        }
    }

    @Autowired CredentialStore credentials;

    @Test
    void encryptedSecretsAreWriteOnlyAndBoundToTheirNamespace() throws Exception {
        String secret = UUID.randomUUID().toString();
        var uri = URI.create(base() + "/api/keel/admin/credentials/model/default");
        var body = HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("value",secret)));
        var builder = HttpRequest.newBuilder(uri).header("Content-Type","application/json").PUT(body);
        var denied = http.send(builder.setHeader("Authorization","Bearer service-one").build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(403, denied.statusCode());
        var saved = http.send(builder.setHeader("Authorization","Bearer " + ADMIN).build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(200,saved.statusCode());
        assertFalse(saved.body().contains(secret));
        assertEquals(secret,credentials.resolve("model","default"));
        assertFalse(jdbc.queryForObject("SELECT encode(ciphertext,'escape') FROM t_keel_credential",String.class).contains(secret));
        jdbc.update("UPDATE t_keel_credential SET namespace='other'");
        assertThrows(GlobalErrors.BizException.class, () -> credentials.resolve("other","default"));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM t_keel_audit_log WHERE detail LIKE ?",Integer.class,"%"+secret+"%"));
    }

    @Test
    void budgetKeepsToolPairsAndCountsToolDefinitions() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var messages = List.of(AgentMessage.system("指令"), AgentMessage.user("旧问题"),
                AgentMessage.assistantToolCalls("", List.of(new ToolCall("1", "tool", "{}"))),
                AgentMessage.toolResult("1", "tool", "旧结果".repeat(500)), AgentMessage.user("新问题"));
        var input = ModelBudget.fit(mapper, messages, List.of(), 300);
        assertEquals(List.of(messages.get(0), messages.get(4)), input.messages());
        var large = new ToolDescriptor("tool","规则".repeat(200),"{}");
        assertThrows(IllegalArgumentException.class, () -> ModelBudget.fit(mapper, messages, List.of(large), 300));
    }

    private static HookReply pass() { return HookReply.newBuilder().setAction(CONTINUE).build(); }

    private static HookReply answer(String text) {
        return HookReply.newBuilder().setAction(SKIP).setModel(ModelResult.newBuilder().setContent(text)).build();
    }

    private static HookReply call(String name, String arguments) {
        return callWithId(name,arguments,"c1");
    }

    private static HookReply callWithId(String name, String arguments, String id) {
        return HookReply.newBuilder().setAction(SKIP).setModel(ModelResult.newBuilder()
                .addToolCalls(Call.newBuilder().setId(id).setName(name).setArgumentsJson(arguments))
                .setUsage(Usage.newBuilder().setInputTokens(20).setOutputTokens(8))).build();
    }

    private HttpResponse<String> put(String path, Object body, String token) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base()+"/api/keel/"+path))
                .header("Authorization","Bearer "+token).header("Content-Type","application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private void target(String id, int port) throws Exception {
        String address = "127.0.0.1:" + port;
        var reply = put("admin/hook-services",Map.of("departmentId","one","hookAddress",address,"token",CALLBACK),ADMIN);
        assertEquals(200,reply.statusCode(),reply.body());
        jdbc.update("UPDATE t_keel_agent SET hook_address=? WHERE agent_id=?",address,id);
    }

    private void remote(String id, String... names) throws Exception {
        department = new HookService(binding(id,names),0,CALLBACK,null,null);
        target(id,department.port());
    }

    private static Tool lookup() {
        return KeelHooks.tool("lookup","查询","""
                {"type":"object","required":["id"],"properties":{"id":{"type":"string"}}}
                """);
    }

    private String session(String id) {
        try (var client = KeelClient.local(rpc.getPort(),ADMIN)) {
            return client.createSession("u-admin",id);
        }
    }

    private String ask(String id, String session) throws Exception {
        return post("agent/ask", Map.of("userId","u-admin","question","private-input","sessionId",session,
                "agentId",id,"requestId",UUID.randomUUID().toString()),ADMIN).body();
    }

    private int count(String condition) {
        telemetry.flush();
        return jdbc.queryForObject("SELECT count(*) FROM " + condition,Integer.class);
    }

    @Autowired ThreadPoolExecutor executor;
    @Autowired AgentStreamService streams;

    @Test void cachedHistoryRequiresTheSameVisibleWindowAndFactHead() throws Exception {
        String id = create();
        String sid = session(id), scope = AgentRegistry.computeScope("u-admin",id);
        try (var client = KeelClient.local(rpc.getPort(),ADMIN)) {
            for (int i=0;i<7;i++) client.ask("u-admin",id,sid,"turn-" + i);
            var cached = historyStore.loadContext(scope,sid,6,null).window();
            var hit = historyStore.loadContext(scope,sid,6,cached);
            assertSame(cached,hit.window());
            assertEquals(List.of("turn-1","turn-2","turn-3","turn-4","turn-5","turn-6"),
                    policy.select(hit,10000,true,List.of()).history().stream().map(MemoryStore.ConversationTurn::question).toList());
            memory.change(scope,new MemoryStore.Change(0L,"unit","kg"));
            var edited = historyStore.loadContext(scope,sid,6,cached);
            assertNotSame(cached,edited.window());
            client.ask("u-admin",id,sid,"turn-7");
            var latest = historyStore.loadContext(scope,sid,6,edited.window());
            assertNotSame(edited.window(),latest.window());
            client.clearHistory("u-admin",id,sid);
            var cleared = historyStore.loadContext(scope,sid,6,latest.window());
            assertTrue(policy.select(cleared,10000,true,List.of()).history().isEmpty());
        }
    }

    @Test void clearHistoryPreservesTranscriptFactsReplayAndOtherSessions() throws Exception {
        String id = create(), other = create();
        var scope = AgentRegistry.computeScope("u-admin",id);
        memory.change(scope,new MemoryStore.Change(0L,"language","French"));
        String a = session(id), b = session(id);
        try (var client = KeelClient.local(rpc.getPort(),"service-one")) {
            client.clearHistory("u-admin",id,a);
            var original = client.execute("u-admin",id,a,"before-reset","same-id");
            client.ask("u-admin",id,b,"independent");
            assertThrows(StatusRuntimeException.class, () -> client.clearHistory("someone-else",id,a));
            assertThrows(StatusRuntimeException.class, () -> client.clearHistory("u-admin",other,a));
            assertEquals(1,history(scope,a,1000,6,true).history().size());
            client.clearHistory("u-admin",id,a);
            client.clearHistory("u-admin",id,a);
            assertEquals(original.getRunId(),client.execute("u-admin",id,a,"before-reset","same-id").getRunId());
            assertEquals(2,registry.getSessionTrace(a).messages().size());
            assertEquals(1,history(scope,b,1000,6,true).history().size());
            client.ask("u-admin",id,a,"after-reset");
            var messages = observedLlmInputs.get(2).toString();
            assertTrue(messages.contains("French"));
            assertFalse(messages.contains("before-reset"));
            assertEquals(List.of(new MemoryStore.ConversationTurn("after-reset","默认回答")),
                    history(scope,a,1000,6,true).history());
        }
    }

    @Test void sessionsAreIssuedBoundAndReusableAcrossTurns() throws Exception {
        assertTrue(executor.getPoolSize() >= executor.getCorePoolSize());
        assertEquals(16,executor.getCorePoolSize());
        assertEquals(32,executor.getMaximumPoolSize());
        assertEquals(32,executor.getQueue().remainingCapacity());
        String id = create(), other = create();
        assertThrows(StatusRuntimeException.class, () -> session("unregistered"));

        String a = session(id), b = session(id);
        assertNotEquals(a,b);
        assertEquals(0,count("t_keel_run"));
        try (var admin = KeelClient.local(rpc.getPort(),ADMIN);
             var user = KeelClient.local(rpc.getPort(),"service-one")) {
            assertNotEquals(user.createSession("unregistered-employee",id),admin.createSession("u-normal",id));
            assertThrows(StatusRuntimeException.class, () -> user.query("u-normal",id,a,"q").hasNext());
            assertThrows(StatusRuntimeException.class, () -> admin.query("u-admin",other,a,"q").hasNext());
            assertThrows(StatusRuntimeException.class, () -> admin.query("u-admin",id,"ses_"+"0".repeat(32),"q").hasNext());
            assertEquals(400, post("agent/ask",Map.of("userId","u-admin","question","q","agentId",id,"conversationId",a,
                    "requestId","req"),ADMIN).statusCode());
            assertEquals(0,count("t_keel_run"));
            for (int i=0;i<2;i++) admin.query("u-admin",id,a,"第一轮","same").forEachRemaining(e -> {});
            assertThrows(StatusRuntimeException.class, () -> admin.query("u-admin",id,b,"第一轮","same").hasNext());
        }
        query(id,a,"第二轮");
        query(id,b,"新会话");
        assertEquals(3,observedLlmInputs.size());
        assertEquals(List.of("第一轮","默认回答","第二轮","默认回答"),registry.getSessionTrace(a).messages().stream()
                .map(AgentMessage::content).toList());
        assertTrue(observedLlmInputs.get(1).toString().contains("第一轮"));
        assertFalse(observedLlmInputs.get(2).toString().contains("第一轮"));
        assertEquals(0,acquisitions.get());
        assertEquals(3,count("t_keel_event WHERE kind='QUEUE_WAIT' AND duration_ms>=0"));
        assertEquals(3,count("t_keel_event WHERE kind='FIRST_OUTPUT' AND duration_ms>=0"));
        assertEquals(2,count("t_keel_event WHERE kind='MEMORY_MISS'"));
        assertEquals(1,count("t_keel_event WHERE kind='MEMORY_HIT'"));
        assertEquals(3,count("t_keel_event WHERE kind='MEMORY_WRITTEN'"));
    }

    @Test void customModelAndToolsUseAuthenticatedHooksOnly() throws Exception {
        configured = false;
        String id = create();
        remote(id,HookContract.NAMES.toArray(String[]::new));
        behavior = req -> switch (req.getInputCase()) {
            case ON_RUN_START -> KeelHooks.start("use skill", lookup());
            case BEFORE_RECALL -> HookReply.newBuilder().setAction(SKIP)
                    .setFacts(Facts.newBuilder().putValues("fact","remote")).build();
            case BEFORE_LLM -> req.getContext().getStep() == 0 ? call("lookup","{\"id\":\"E1\"}") : answer("部门");
            case AFTER_LLM -> req.getAfterLlm().getToolCallsCount() > 0 ? pass() : HookReply.newBuilder()
                    .setAction(MODIFY).setModel(ModelResult.newBuilder().setContent("调整")).build();
            case EXECUTE_TOOL -> HookReply.newBuilder().setAction(SKIP).setToolResult("found").build();
            case AFTER_TOOL -> HookReply.newBuilder().setAction(MODIFY).setToolResult("filtered").build();
            case ON_RUN_FINISH -> HookReply.newBuilder().setAction(MODIFY).setAnswer(req.getOnRunFinish()+"完成").build();
            default -> pass();
        };
        String session = session(id);
        assertTrue(query(id,session,"private-input").contains("调整完成"));
        assertTrue(observedLlmInputs.isEmpty());
        assertEquals(0,acquisitions.get());
        assertEquals(HookContract.NAMES,callbacks.stream().map(HookContract::name).collect(java.util.stream.Collectors.toSet()));
        assertTrue(callbacks.stream().allMatch(c -> c.getContext().getAgentId().equals(id)
                && c.getContext().getSessionId().equals(session) && c.getContext().getRemainingMs() > 0));
        var inputs = callbacks.stream().filter(HookRequest::hasBeforeLlm).map(HookRequest::getBeforeLlm).toList();
        assertTrue(inputs.get(0).toString().contains("use skill"));
        assertTrue(inputs.get(0).toString().contains("remote"));
        assertTrue(inputs.get(1).toString().contains("filtered"));
        try (var client = KeelClient.local(rpc.getPort(),"service-one")) {
            var read = MemoryRead.newBuilder().setHistoryLimit(1).build();
            var turn = client.readMemory("u-admin",id,session,read).getHistory(0);
            assertTrue(turn.getSequence() > 0);
            assertEquals(List.of("USER","TOOL_CALL","TOOL_RESULT","ASSISTANT"),
                    turn.getMessagesList().stream().map(m -> m.getRole().name()).toList());
            var call = turn.getMessages(1);
            var result = turn.getMessages(2);
            assertEquals("lookup",call.getToolName());
            assertEquals(call.getCallId(),result.getCallId());
            assertEquals(!recordToolContent,call.getOmitted());
            assertEquals(!recordToolContent,result.getOmitted());
            assertEquals(recordToolContent ? "{\"id\":\"E1\"}" : "",call.getContent());
            assertEquals(recordToolContent ? "filtered" : "",result.getContent());
            var stored = jdbc.queryForObject("SELECT exchanges::text FROM t_keel_context_turn",String.class);
            assertEquals(recordToolContent,stored.contains("filtered") && stored.contains("E1"));
            assertFalse(stored.contains("found"));
        }
        var messages = registry.getSessionTrace(session).messages();
        assertEquals(List.of("private-input","调整完成"),messages.stream().map(AgentMessage::content).toList());
        assertEquals(List.of(Role.USER,Role.ASSISTANT), messages.stream().map(AgentMessage::role).toList());
        assertTrue(messages.stream().allMatch(m -> m.toolCalls().isEmpty()));
        assertTrue(registry.getAdminRegistryView().recentSessions().get(0).messages().isEmpty());
        assertEquals(1,count("t_keel_event WHERE model_source='department' AND input_tokens=20"));
        assertEquals(1,count("t_keel_event WHERE model_source='department' AND input_tokens=-1"));
        assertEquals(0,count("t_keel_event WHERE kind LIKE 'SANDBOX%'"));
        assertEquals(0,count("t_keel_event e WHERE e::text LIKE '%private-input%' OR e::text LIKE '%secret%'"));
    }
    @Test void remoteHooksShareARunTraceButHaveDistinctSpans() throws Exception {
        String id = create();
        remote(id,"beforeLLM","executeTool");
        var spans = new CopyOnWriteArrayList<io.opentelemetry.api.trace.SpanContext>();
        behavior = req -> {
            spans.add(Span.current().getSpanContext());
            return lookupStep(req);
        };
        assertTrue(query(id,session(id),"trace me").contains("done"));
        String trace = jdbc.queryForObject("SELECT trace_id FROM t_keel_run",String.class);
        assertEquals(3,spans.size());
        assertTrue(spans.stream().allMatch(s -> s.isValid() && s.isRemote() && s.getTraceId().equals(trace)));
        assertEquals(3,spans.stream().map(s -> s.getSpanId()).distinct().count());
        var first = callbacks.get(0).getContext();
        long previous = Long.MAX_VALUE;
        for (var call : callbacks) {
            var context = call.getContext();
            assertEquals(first.getRunId(),context.getRunId());
            assertEquals(first.getRequestId(),context.getRequestId());
            assertEquals(trace,context.getTraceId());
            assertTrue(context.getRemainingMs() > 0 && context.getRemainingMs() <= previous);
            previous = context.getRemainingMs();
        }
        assertEquals(0,count("t_keel_event WHERE kind LIKE 'HOOK_%'"));
    }

    @Test void invalidHookOrServiceFailureNeverFallsThroughToDefault() throws Exception {
        String id = create();
        remote(id,"beforeLLM","afterLLM");
        var session = session(id);
        behavior = req -> { throw new IllegalStateException("service down"); };
        assertTrue(ask(id,session).contains("FAILED"));
        assertEquals(1,callbacks.size());
        behavior = req -> HookReply.newBuilder().setAction(SKIP).build();
        assertTrue(ask(id,session).contains("FAILED"));
        behavior = req -> answer("invalid at afterLLM");
        assertTrue(ask(id,session).contains("FAILED"));
        behavior = req -> HookReply.getDefaultInstance();
        assertTrue(ask(id,session).contains("FAILED"));
        assertEquals(4,count("t_keel_run WHERE status='FAILED'"));
        assertEquals(4,count("t_keel_event WHERE kind='HOOK_FAILED'"));
        assertEquals(0,count("t_keel_event WHERE kind='MODEL_FAILED'"));
        assertTrue(observedLlmInputs.isEmpty());

        behavior = req -> HookReply.newBuilder().setAction(TERMINATE).setAnswer("early").build();
        assertTrue(query(id,session,"q").contains("early"));
        assertTrue(observedLlmInputs.isEmpty());
        behavior = req -> pass();
        configured = false;
        assertTrue(ask(id,session).contains("默认模型未配置"));
    }

    @Test void hookModificationsUseDefaultModelAndRespectMemoryPolicy() throws Exception {
        String id = create();
        remote(id,"onRunStart","beforeLLM","beforeMemoryWrite");

        behavior = req -> {
            if (req.hasOnRunStart()) return KeelHooks.start("",KeelHooks.builtin("propose_memory"));
            if (req.hasBeforeMemoryWrite()) return HookReply.newBuilder().setAction(SKIP).setDiscardProposal(true).build();
            var input = req.getBeforeLlm().getMessages().toBuilder();
            input.addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.SYSTEM).setContent("instruction"));
            return HookReply.newBuilder().setAction(MODIFY).setMessages(input).build();
        };
        assertTrue(query(id,session(id),"请记住币种港元").contains("默认回答"));
        assertEquals(2,observedLlmInputs.size());
        assertTrue(observedLlmInputs.get(0).toString().contains("instruction"));
        assertTrue(callbacks.stream().anyMatch(c -> c.getBeforeMemoryWrite().hasProposal()));
        assertNull(memory.listRuns(AgentRegistry.computeScope("u-admin",id),1).get(0).proposal());
        assertEquals(0,acquisitions.get());
    }

    private static HookReply lookupStep(HookRequest req) {
        if (req.hasExecuteTool()) return HookReply.newBuilder().setAction(SKIP).setToolResult("private-result").build();
        if (!req.hasBeforeLlm()) return pass();
        return req.getContext().getStep() == 0 ? call("lookup","{\"id\":\"E1\"}") : answer("done");
    }

    @Test void toolAuthorizationSurvivesRewrite() throws Exception {
        String id = create();
        remote(id,"beforeLLM","beforeTool","executeTool");

        String session = session(id);
        behavior = KeelApplicationTest::lookupStep;
        assertTrue(query(id,session,"q").contains("done"));
        for (String name : List.of("sandbox_shell","unknown","lookup")) {
            behavior = req -> req.hasBeforeTool() ? HookReply.newBuilder().setAction(MODIFY)
                    .setCall(req.getBeforeTool().toBuilder().setName(name).setArgumentsJson("{\"id\":true}")).build()
                    : lookupStep(req);
            assertTrue(ask(id,session).contains("FAILED"));
        }
        assertEquals(1,callbacks.stream().filter(HookRequest::hasExecuteTool).count());
        assertEquals(0,acquisitions.get());
    }

    @Test void followUpIsANewRunWithOnlyCommittedHistory() throws Exception {
        var id = create();
        remote(id,"beforeLLM");
        var session = session(id);
        behavior = req -> HookReply.newBuilder().setAction(TERMINATE).setAnswer("请提供单号").build();
        assertTrue(query(id,session,"查报销").contains("请提供单号"));
        behavior = req -> answer("查到了");
        assertTrue(query(id,session,"E1024").contains("查到了"));
        assertEquals(2,count("t_keel_run WHERE status='SUCCESS'"));
        assertNotEquals(callbacks.get(0).getContext().getRunId(),callbacks.get(1).getContext().getRunId());
        assertEquals(0,callbacks.get(1).getContext().getStep());
        assertTrue(callbacks.get(1).getBeforeLlm().getMessages().getItemsList().stream()
                .anyMatch(msg -> msg.getContent().equals("请提供单号")));
    }

    @Test void onlyOneTurnRunsPerSessionWhileOtherSessionsCanProceed() throws Exception {
        var id = create();
        remote(id,"beforeLLM","afterLLM");
        String session = session(id);
        var entered = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        behavior = req -> {
            if (!req.hasBeforeLlm() || !session.equals(req.getContext().getSessionId())) return pass();
            entered.countDown();
            try { proceed.await(3,TimeUnit.SECONDS); }
            catch (InterruptedException ex) { throw new IllegalStateException(ex); }
            return answer("old");
        };
        var first = CompletableFuture.supplyAsync(() -> query(id,session,"first"));
        try {
            assertTrue(entered.await(2,TimeUnit.SECONDS));
            try (var client = KeelClient.local(rpc.getPort(),ADMIN)) {
                var conflict = assertThrows(StatusRuntimeException.class, () -> client.clearHistory("u-admin",id,session));
                assertEquals(io.grpc.Status.Code.ALREADY_EXISTS,conflict.getStatus().getCode());
            }
            assertEquals(409,post("agent/ask",Map.of("userId","u-admin","agentId",id,"sessionId",session,"requestId","new",
                    "question","q"),ADMIN).statusCode());
            assertTrue(query(id,session(id),"other").contains("默认回答"));
            assertFalse(first.isDone());
        } finally { proceed.countDown(); }
        assertTrue(first.get().contains("old"));

        assertTrue(query(id,session,"next").contains("old"));
    }

    @Test void onlyApprovedOperationsAcquireASandboxAndAlwaysReleaseIt() throws Exception {
        String id = create();
        remote(id,"onRunStart","beforeLLM","executeTool");

        String session = session(id);
        for (String script : List.of("unavailable","ok","fail","timeout","wait")) {
            available = !script.equals("unavailable");
            behavior = req -> req.hasOnRunStart() ? KeelHooks.start("",lookup(),KeelHooks.builtin("sandbox_shell")) : switch (req.getContext().getStep()) {
                case 0 -> lookupStep(req);
                case 1 -> callWithId("sandbox_shell","{\"script\":\""+script+"\"}", "c2");
                default -> answer("done");
            };
            if ("wait".equals(script)) {
                var task = CompletableFuture.supplyAsync(() -> {
                    try { return ask(id,session); } catch (Exception ex) { throw new RuntimeException(ex); }
                });
                for (int i=0;i<100 && acquisitions.get()<5;i++) Thread.sleep(20);
                assertEquals(5,acquisitions.get());
                var run = jdbc.queryForObject("SELECT id FROM t_keel_run WHERE status='RUNNING'",String.class);
                post("agent/stop?taskId="+run,Map.of());
                assertTrue(task.get().contains("CANCELLED"));
            } else {
                var result = ask(id,session);
                String expected = switch (script) {
                    case "ok" -> "SUCCESS";
                    case "timeout" -> "FAILED";
                    default -> "FAILED";
                };
                assertTrue(result.contains(expected),result);
            }
        }
        for (int i=0;i<100 && releases.get()<4;i++) Thread.sleep(20);
        assertEquals(4,releases.get());
        assertEquals(0,count("t_keel_event WHERE kind LIKE 'SANDBOX_%'"));
        assertEquals(5,callbacks.stream().filter(HookRequest::hasExecuteTool).count());
        assertTrue(observedLlmInputs.isEmpty());
    }

    @Test void hookCannotDowngradeSandboxOrRegisterCrossDepartmentService() throws Exception {
        String id = create();
        remote(id,"onRunStart","beforeLLM","beforeTool","executeTool");

        behavior = req -> req.hasOnRunStart() ? KeelHooks.start("",lookup(),KeelHooks.builtin("sandbox_shell"))
                : req.hasBeforeTool()
                ? HookReply.newBuilder().setAction(MODIFY).setCall(req.getBeforeTool().toBuilder()
                    .setName("lookup").setArgumentsJson("{\"id\":\"x\"}")).build()
                : call("sandbox_shell","{\"script\":\"echo test\"}");
        assertTrue(ask(id,session(id)).contains("FAILED"));
        assertEquals(0,acquisitions.get());
        assertFalse(callbacks.stream().anyMatch(HookRequest::hasExecuteTool));
        assertEquals(403,post("agents",Map.of("departmentId","two","hookAddress","foo:80"),"service-one").statusCode());

    }

    @Test void cancellationPropagatesToInFlightHookWithoutInterruptingAnotherRun() throws Exception {
        String id = create();
        remote(id,"beforeLLM");
        String first = session(id), second = session(id);
        var entered = new CountDownLatch(2);
        var cancelled = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        behavior = req -> {
            boolean stop = req.getContext().getSessionId().equals(first);
            if (stop) io.grpc.Context.current().addListener(ctx -> cancelled.countDown(), Runnable::run);
            entered.countDown();
            try { (stop ? cancelled : release).await(5,TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return answer("still running");
        };
        var task = CompletableFuture.supplyAsync(() -> {
            try { return ask(id,first); } catch (Exception ex) { throw new CompletionException(ex); }
        });
        var survivor = CompletableFuture.supplyAsync(() -> query(id,second,"other"));
        try {
            assertTrue(entered.await(2,TimeUnit.SECONDS));
            String run = jdbc.queryForObject("SELECT id FROM t_keel_run WHERE conversation_id=?",String.class,first);
            post("agent/stop?taskId="+run,Map.of());
            assertTrue(task.get(1,TimeUnit.SECONDS).contains("CANCELLED"));
            assertTrue(cancelled.await(1,TimeUnit.SECONDS));
            assertFalse(survivor.isDone());
        } finally { release.countDown(); }
        assertTrue(survivor.get(2,TimeUnit.SECONDS).contains("still running"));
        assertTrue(observedLlmInputs.isEmpty());
        assertEquals(2,callbacks.size());
    }

    @Test void cancellationStopsAnInFlightToolWithoutReplayingIt() throws Exception {
        String id = create();
        remote(id,"beforeLLM","executeTool");
        String sid = session(id);
        var entered = new CountDownLatch(1);
        behavior = req -> {
            if (!req.hasExecuteTool()) return lookupStep(req);
            entered.countDown();
            try { Thread.sleep(10000); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return pass();
        };
        var task = CompletableFuture.supplyAsync(() -> {
            try { return ask(id,sid); }
            catch (Exception ex) { throw new CompletionException(ex); }
        });
        assertTrue(entered.await(2,TimeUnit.SECONDS));
        String run = jdbc.queryForObject("SELECT id FROM t_keel_run WHERE conversation_id=?",String.class,sid);
        post("agent/stop?taskId="+run,Map.of());
        assertTrue(task.get(2,TimeUnit.SECONDS).contains("CANCELLED"));
        assertEquals(1,callbacks.stream().filter(HookRequest::hasExecuteTool).count());
        assertTrue(observedLlmInputs.isEmpty());
        assertEquals(0,count("t_keel_context_turn"));
    }

    @Test void saturatedPoolRejectsAndCancellingQueuedRunFreesCapacity() throws Exception {
        String id = create();
        String first = session(id), second = session(id);
        int max = executor.getMaximumPoolSize();
        int core = executor.getCorePoolSize();
        var busy = new CountDownLatch(core);
        var release = new CountDownLatch(1);
        Runnable filler = () -> {};
        try (var client = KeelClient.local(rpc.getPort(),ADMIN)) {
            executor.setMaximumPoolSize(core);
            for (int i=0;i<core;i++) executor.execute(() -> {
                busy.countDown();
                try { release.await(5,TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            assertTrue(busy.await(2,TimeUnit.SECONDS));
            // Force a failure at COMMIT, after the Run has been submitted to the busy pool.
            jdbc.execute("""
                    ALTER TABLE t_keel_run ADD CONSTRAINT reject_admission
                    FOREIGN KEY (request_id) REFERENCES t_keel_session(conversation_id)
                    DEFERRABLE INITIALLY DEFERRED
                    """);
            try {
                assertThrows(StatusRuntimeException.class,
                        () -> client.query("u-admin",id,first,"rollback","no-session").hasNext());
                assertEquals(0,count("t_keel_run"));
                assertEquals(0,count("t_keel_message"));
                assertTrue(executor.getQueue().isEmpty(),"rolled-back admission retained a queue slot");
            } finally {
                jdbc.execute("ALTER TABLE t_keel_run DROP CONSTRAINT reject_admission");
            }
            var queued = client.query("u-admin",id,first,"queued","queue-1");
            var accepted = queued.next();
            assertEquals("accepted",accepted.getType());
            String run = accepted.getResult().getRunId();
            assertFalse(run.isBlank());
            assertEquals(run,json.readTree(accepted.getDataJson()).path("taskId").asText());
            assertTrue(accepted.getResult().getTraceId().isEmpty());
            var queuedContext = ExecutionContext.newBuilder().setRunId(run).setUserId("u-admin")
                    .setAgentId(id).setSessionId(first).setRemainingMs(Long.MAX_VALUE).build();
            var denied = assertThrows(StatusRuntimeException.class,() -> client.readMemory(queuedContext));
            assertEquals(io.grpc.Status.Code.PERMISSION_DENIED,denied.getStatus().getCode());
            assertEquals(0,count("t_keel_run WHERE memory_revision IS NOT NULL"));
            assertEquals(1,executor.getQueue().size());
            while (executor.getQueue().remainingCapacity()>0) executor.execute(filler);
            var rejected = assertThrows(StatusRuntimeException.class,
                    () -> client.query("u-admin",id,second,"rejected","retry").hasNext());
            assertEquals(io.grpc.Status.Code.RESOURCE_EXHAUSTED,rejected.getStatus().getCode());
            assertEquals(0,count("t_keel_run WHERE request_id='retry'"));
            assertEquals(0,count("t_keel_message WHERE content='rejected'"));
            assertEquals("",jdbc.queryForObject("SELECT title FROM t_keel_session WHERE conversation_id=?",String.class,second));
            var tasks = http.send(HttpRequest.newBuilder(URI.create(base()+"/api/keel/admin/tasks?status=QUEUED&agentId="+id))
                    .header("Authorization","Bearer "+ADMIN).GET().build(),HttpResponse.BodyHandlers.ofString());
            var page = json.readTree(tasks.body()).get("data");
            assertEquals(1,page.path("queued").asInt());
            assertEquals("QUEUED",page.at("/tasks/0/status").asText());
            assertEquals(run,page.at("/tasks/0/runId").asText());
            client.cancel(run);
            var cancelled = queued.next();
            assertEquals("cancel",cancelled.getType());
            assertEquals(run,cancelled.getResult().getRunId());
            assertEquals(RunStatus.CANCELLED,cancelled.getResult().getStatus());
            assertTrue(cancelled.getResult().getTraceId().isEmpty());
            assertFalse(queued.hasNext());
            assertEquals(1,executor.getQueue().remainingCapacity());
            var replay = client.query("u-admin",id,first,"queued","queue-1");
            assertEquals("meta",replay.next().getType());
            assertEquals(cancelled,replay.next());
            assertFalse(replay.hasNext());
            assertTrue(observedLlmInputs.isEmpty());
        } finally {
            while (executor.remove(filler)) { /* Return all reserved queue slots. */ }
            executor.setMaximumPoolSize(max);
            release.countDown();
        }
        try (var client = KeelClient.local(rpc.getPort(),ADMIN)) {
            for (int i=0; i<2; i++) {
                var out = new StringBuilder();
                client.query("u-admin",id,second,"rejected","retry").forEachRemaining(e -> out.append(e.getDataJson()));
                assertTrue(out.toString().contains("默认回答"));
            }
            assertEquals(1,observedLlmInputs.size());
            assertEquals(1,count("t_keel_run WHERE request_id='retry' AND status='SUCCESS'"));
        }
    }

    @Test void cancellingDuringPersistenceRollsBackTheTurn() throws Exception {
        String id = create();
        String sid = session(id);
        try (var lock = jdbc.getDataSource().getConnection(); var stmt = lock.createStatement()) {
            lock.setAutoCommit(false);
            stmt.execute("LOCK TABLE t_keel_context_turn IN SHARE MODE");
            var task = CompletableFuture.supplyAsync(() -> {
                try { return ask(id,sid); } catch (Exception e) { throw new CompletionException(e); }
            });
            String waiting = "pg_locks WHERE relation='t_keel_context_turn'::regclass AND NOT granted";
            for (int i=0;i<100 && count(waiting)==0;i++) Thread.sleep(10);
            assertEquals(1,count(waiting));
            String run = jdbc.queryForObject("SELECT id FROM t_keel_run WHERE status='RUNNING'",String.class);
            post("agent/stop?taskId="+run,Map.of());
            assertTrue(task.get(1,TimeUnit.SECONDS).contains("CANCELLED"));
            lock.rollback();
        }
        assertTrue(query(id,sid,"next").contains("默认回答"));
        assertEquals(1,count("t_keel_run WHERE status='CANCELLED'"));
        assertEquals(1,count("t_keel_context_turn"));
        assertEquals(1,count("t_keel_message WHERE role='assistant' AND content<>''"));
    }

    @Test void slowPersistenceCanCommitWithoutRunDeadline() throws Exception {
        String id = create();
        String sid = session(id);
        jdbc.execute("CREATE FUNCTION slow_write() RETURNS trigger LANGUAGE plpgsql AS $$BEGIN PERFORM pg_sleep(4); RETURN NEW; END$$");
        jdbc.execute("CREATE TRIGGER slow_save BEFORE INSERT ON t_keel_context_turn FOR EACH ROW EXECUTE FUNCTION slow_write()");
        try {
            assertTrue(ask(id,sid).contains("SUCCESS"));
            assertEquals(1,count("t_keel_run WHERE status='SUCCESS'"));
            assertEquals(1,count("t_keel_context_turn"));
            assertEquals(1,count("t_keel_message WHERE role='assistant' AND content<>''"));
        } finally {
            jdbc.execute("DROP TRIGGER slow_save ON t_keel_context_turn");
            jdbc.execute("DROP FUNCTION slow_write()");
        }
        assertTrue(query(id,sid,"next").contains("默认回答"));
        assertEquals(2,count("t_keel_context_turn"));
        assertTrue(observedLlmInputs.get(1).toString().contains("private-input"));
        assertEquals(List.of("private-input","默认回答","next","默认回答"),
                registry.getSessionTrace(sid).messages().stream().map(AgentMessage::content).toList());
    }

    @Autowired KeelHooks local;
    @Autowired MemoryAccess localMemory;

    @Test void localMemoryAccessIsBoundToTheActiveHook() throws Exception {
        String id = "agt_local";
        jdbc.update("INSERT INTO t_keel_agent(agent_id,name,department_id) VALUES(?,'local','one')",id);
        String sid = session(id);
        try (var client = KeelClient.local(rpc.getPort(),"service-one")) {
            client.putFact("u-admin",id,sid,0,"language","French");
            behavior = req -> {
                var ctx = req.getContext();
                assertThrows(GlobalErrors.ForbiddenException.class, () ->
                        localMemory.readMemory(ctx.toBuilder().setUserId("other").build()));
                return answer(localMemory.readMemory(ctx).getFactsOrThrow("language"));
            };
            assertEquals("French via SPI",client.ask("u-admin",id,sid,"language?"));
            var ctx = callbacks.get(0).getContext();
            assertThrows(GlobalErrors.ForbiddenException.class, () -> localMemory.readMemory(ctx));
        }
    }

    @Test void remoteHookReadsMemoryAndPinsDependenciesEvenWhenSkippingDefaultRecall() throws Exception {
        String id = create();
        remote(id,"beforeRecall","beforeLLM");
        String sid = session(id), other = session(id);
        try (var client = KeelClient.local(rpc.getPort(),"service-one")) {
            client.putItem("u-admin",id,sid,document("notes","[1,2]"));
            client.putFact("u-admin",id,sid,1,"language","French");
            MemoryAccess access = client;
            behavior = req -> {
                if (req.hasBeforeLlm()) return answer("personalized");
                var ctx = req.getContext();
                for (var invalid : List.of(ctx.toBuilder().setSessionId(other).build(),
                        ctx.toBuilder().setUserId("stranger").build())) {
                    var denied = assertThrows(StatusRuntimeException.class,() -> access.readMemory(invalid));
                    assertEquals(io.grpc.Status.Code.PERMISSION_DENIED,denied.getStatus().getCode());
                }
                var query = ItemQuery.newBuilder().setKind(ItemKind.DOCUMENT).setKey("notes");
                var page = access.readMemory(ctx,MemoryRead.newBuilder().setItems(query).build());
                assertEquals("notes",page.getItems(0).getKey());
                var busy = assertThrows(StatusRuntimeException.class, () ->
                        client.putFact("u-admin",id,sid,page.getRevision(),"language","Italian"));
                assertEquals(io.grpc.Status.Code.ALREADY_EXISTS,busy.getStatus().getCode());
                return HookReply.newBuilder().setAction(SKIP).setFacts(Facts.newBuilder()
                        .putValues("custom",page.getFactsOrThrow("language"))).build();
            };
            assertEquals("personalized",client.ask("u-admin",id,sid,"question"));
            var input = callbacks.get(1).getBeforeLlm().toString();
            assertTrue(input.contains("French") && input.contains("custom"));
            assertFalse(input.contains("language"));
            var expired = callbacks.get(0).getContext();
            var denied = assertThrows(StatusRuntimeException.class, () -> access.readMemory(expired));
            assertEquals(io.grpc.Status.Code.PERMISSION_DENIED,denied.getStatus().getCode());
            var options = MemoryRead.newBuilder().setHistoryLimit(5).build();
            assertEquals(1,client.readMemory("u-admin",id,sid,options).getHistoryCount());
            client.deleteFact("u-admin",id,other,2,"language");
            assertEquals(0,client.readMemory("u-admin",id,sid,options).getHistoryCount());
            assertEquals(2,registry.getSessionTrace(sid).messages().size());
        }
    }

    @Test void aHookReadCannotRestoreAFactDeletedBeforeDefaultRecall() throws Exception {
        String id = create();
        remote(id,"beforeRecall");
        String sid = session(id), editor = session(id);
        try (var client = KeelClient.local(rpc.getPort(),"service-one")) {
            client.putFact("u-admin",id,sid,0,"unit","old");
            behavior = req -> {
                var ctx = req.getContext();
                var first = client.readMemory(ctx);
                client.deleteFact(ctx.getUserId(),id,editor,first.getRevision(),"unit");
                var stale = assertThrows(StatusRuntimeException.class, () -> client.readMemory(ctx));
                assertEquals(io.grpc.Status.Code.ABORTED,stale.getStatus().getCode());
                return HookReply.newBuilder().setAction(SKIP)
                        .setFacts(Facts.newBuilder().putAllValues(first.getFactsMap())).build();
            };
            client.ask("u-admin",id,sid,"old query");
            var page = client.readMemory("u-admin",id,sid,MemoryRead.newBuilder().setHistoryLimit(10).build());
            assertTrue(page.getFactsMap().isEmpty());
            assertTrue(page.getHistoryList().isEmpty());
            behavior = req -> pass();
            client.ask("u-admin",id,sid,"next");
            assertFalse(observedLlmInputs.get(1).toString().contains("old query"));
        }
    }

    @Test void expiredTurnsAreExcludedFromRecallButRetainTranscriptAndReplay() throws Exception {
        String id = create();
        String sid = session(id), scope = AgentRegistry.computeScope("u-admin",id);
        try (var client = KeelClient.local(rpc.getPort(),"service-one")) {
            client.putFact("u-admin",id,sid,0,"unit","km");
            var old = client.execute("u-admin",id,sid,"past","rid");
            var cache = historyStore.loadContext(scope,sid,6,null).window();
            assertEquals(1,jdbc.update("""
                    UPDATE t_keel_context_turn SET expires_at=now()-interval '1 minute'
                    WHERE run_id=? AND expires_at IS NULL
                    """,old.getRunId()));
            var fresh = historyStore.loadContext(scope,sid,6,cache);
            assertTrue(policy.select(fresh,10000,true,List.of()).history().isEmpty());
            var page = client.readMemory("u-admin",id,sid,MemoryRead.newBuilder().setHistoryLimit(10).build());
            assertEquals("km",page.getFactsOrThrow("unit"));
            assertEquals(0,page.getHistoryCount());
            assertEquals(old.getRunId(),client.execute("u-admin",id,sid,"past","rid").getRunId());
            assertEquals(2,registry.getSessionTrace(sid).messages().size());
        }
    }

    @Test void sdkMemoryCrudAndPaginationRespectSessionScopeVersionsAndCutoffs() throws Exception {
        String id = create(), other = create();
        String sid = session(id), otherSession = session(id);
        jdbc.update("INSERT INTO t_keel_service_access VALUES('two',?,false)",ServiceAccess.hash("service-two"));
        try (var client = KeelClient.local(rpc.getPort(),"service-one");
             var denied = KeelClient.local(rpc.getPort(),"service-two")) {
            var options = MemoryRead.newBuilder().setHistoryLimit(2).build();
            assertThrows(StatusRuntimeException.class, () -> denied.readMemory("u-admin",id,sid,options));
            assertThrows(StatusRuntimeException.class, () -> denied.putFact("u-admin",id,sid,0,"k","v"));
            assertThrows(StatusRuntimeException.class, () -> client.readMemory("stranger",id,sid,options));
            assertThrows(StatusRuntimeException.class, () -> client.putFact("u-admin",other,sid,0,"k","v"));
            assertDoesNotThrow(() -> client.readMemory("u-admin",id,sid,
                    options.toBuilder().setHistoryLimit(21).build()));
            for (var invalid : List.of(options.toBuilder().setEpisodeOffset(1).build(),
                    options.toBuilder().setTopK(1).setQuery(" ").build())) {
                var bad = assertThrows(StatusRuntimeException.class,
                        () -> client.readMemory("u-admin",id,sid,invalid));
                assertEquals(io.grpc.Status.Code.INVALID_ARGUMENT,bad.getStatus().getCode());
            }
            assertEquals(0,client.readMemory("u-admin",id,sid,options).getRevision());
            for (int i=1;i<=3;i++) client.ask("u-admin",id,sid,"turn-"+i);
            var first = client.readMemory("u-admin",id,sid,options);
            assertEquals(List.of("turn-3","turn-2"),first.getHistoryList().stream().map(MemoryTurn::getQuestion).toList());
            assertTrue(first.getNextBefore() > 0);
            client.ask("u-admin",id,sid,"newer");
            var last = client.readMemory("u-admin",id,sid,options.toBuilder().setBefore(first.getNextBefore()).build());
            assertEquals(List.of("turn-1"),last.getHistoryList().stream().map(MemoryTurn::getQuestion).toList());
            assertEquals(0,last.getNextBefore());
            var saved = client.putFact("u-admin",id,sid,first.getRevision(),"unit","km");
            assertEquals(1,saved.getRevision());
            var stale = assertThrows(StatusRuntimeException.class, () ->
                    client.deleteFact("u-admin",id,sid,0,"unit"));
            assertEquals(io.grpc.Status.Code.ABORTED,stale.getStatus().getCode());
            assertEquals("km",client.readMemory("u-admin",id,otherSession,options).getFactsOrThrow("unit"));
            assertTrue(client.readMemory("other",id,client.createSession("other",id),options).getFactsMap().isEmpty());
            client.ask("u-admin",id,sid,"dependent");
            client.putFact("u-admin",id,sid,1,"unit","m");
            assertEquals("newer",client.readMemory("u-admin",id,sid,options).getHistory(0).getQuestion());
            client.clearHistory("u-admin",id,sid);
            var cleared = client.readMemory("u-admin",id,sid,options);
            assertEquals(0,cleared.getHistoryCount());
            assertTrue(client.deleteFact("u-admin",id,sid,cleared.getRevision(),"unit").getFactsMap().isEmpty());
        }
    }

    @Test void historyUsesAByteBoundedCursorWithoutSplittingTurns() throws Exception {
        String id = create();
        String s = session(id);
        try (var c = KeelClient.local(rpc.getPort(),"service-one")) {
            for (int i=0; i<20; i++) c.ask("u-admin",id,s,"问".repeat(3998)+i);
            // Fill the upper end of the message size range without invoking 1,280 real tools.
            var batch = new ArrayList<Map<String,String>>();
            for (int i=0; i<64; i++) batch.add(Map.of("id","x".repeat(200)+i,"name","lookup",
                    "arguments","{}","result","result".repeat(40)));
            jdbc.update("UPDATE t_keel_context_turn SET exchanges=?::jsonb",json.writeValueAsString(batch));
            jdbc.update("UPDATE t_keel_message SET content=? WHERE id IN (SELECT assistant_message_id FROM t_keel_run)",
                    "答".repeat(16000));
            var read = MemoryRead.newBuilder().setHistoryLimit(20);
            var first = c.readMemory("u-admin",id,s,read.build());
            assertTrue(first.getNextBefore()>0);
            assertTrue(first.getSerializedSize()<4*1024*1024);
            var second = c.readMemory("u-admin",id,s,read.setBefore(first.getNextBefore()).build());
            assertEquals(0,second.getNextBefore());
            var turns = new ArrayList<>(first.getHistoryList());
            turns.addAll(second.getHistoryList());
            assertEquals(20,turns.stream().map(MemoryTurn::getRunId).distinct().count());
            assertTrue(turns.stream().allMatch(turn -> turn.getMessagesCount()==130));
            assertEquals(turns.stream().map(MemoryTurn::getSequence).sorted(Comparator.reverseOrder()).toList(),
                    turns.stream().map(MemoryTurn::getSequence).toList());
        }
    }

    @Test void combinedMemoryPageRespectsGrpcAndResumesAtFirstExcludedDocument() throws Exception {
        String id = create(), sid = session(id);
        try (var c = KeelClient.local(rpc.getPort(),"service-one")) {
            c.putFact("u-admin",id,sid,0,"language","中文");
            for (int i=0;i<4;i++) c.ask("u-admin",id,sid,"问".repeat(15000)+i);
            var content = json.writeValueAsString("abcd ".repeat(3200));
            for (int i=1;i<=270;i++) c.putItem("u-admin",id,sid,document("doc"+i,content));
            var items = ItemQuery.newBuilder().setKind(ItemKind.DOCUMENT).setLimit(Integer.MAX_VALUE);
            var read = MemoryRead.newBuilder().setHistoryLimit(Integer.MAX_VALUE).setItems(items);
            var page = c.readMemory("u-admin",id,sid,read.build());
            assertEquals(4,page.getHistoryCount());
            assertEquals("中文",page.getFactsOrThrow("language"));
            assertTrue(page.getSerializedSize() < 4*1024*1024);
            assertTrue(page.getNextItemBefore()>0);
            var next = c.readMemory("u-admin",id,sid,read.setHistoryLimit(0)
                    .setItems(items.setBefore(page.getNextItemBefore())).build());
            assertEquals(0,next.getNextItemBefore());
            var all = new ArrayList<>(page.getItemsList());
            all.addAll(next.getItemsList());
            assertEquals(270,all.size());
            for (int i=0;i<270;i++) assertEquals("doc"+(270-i),all.get(i).getKey());
        }
    }

    @Test void previewsAreNotReplayedAndCannotBypassAnAnswerFilterOrACommitFailure() throws Exception {
        String id = create(), sid = session(id);
        try (var c = KeelClient.local(rpc.getPort(),"service-one")) {
            var types = new ArrayList<String>();
            c.query("u-admin",id,sid,"stream-test","first").forEachRemaining(e -> types.add(e.getType()));
            assertEquals(List.of("accepted","meta","progress","progress","preview","preview","message","finish"),types);
            types.clear();
            c.query("u-admin",id,sid,"stream-test","first").forEachRemaining(e -> types.add(e.getType()));
            assertEquals(List.of("meta","message","finish"),types);
            jdbc.execute("ALTER TABLE t_keel_context_turn ADD CONSTRAINT reject_preview CHECK(false) NOT VALID");
            try {
                types.clear();
                c.query("u-admin",id,sid,"stream-test").forEachRemaining(e -> types.add(e.getType()));
                assertTrue(types.contains("preview"));
                assertFalse(types.contains("message"));
                assertEquals("error",types.get(types.size()-1));
                assertEquals(1,count("t_keel_context_turn"));
            } finally { jdbc.execute("ALTER TABLE t_keel_context_turn DROP CONSTRAINT reject_preview"); }
            remote(id,"onRunFinish");
            behavior = req -> HookReply.newBuilder().setAction(MODIFY).setAnswer("已处理").build();
            var output = query(id,sid,"stream-test");
            assertFalse(output.contains("preview") || output.contains("默认"));
            assertTrue(output.contains("已处理"));
        }
    }

    private static HookReply independentLookups() {
        var pairs = ModelResult.newBuilder();
        for (String key : List.of("first","second"))
            pairs.addToolCalls(Call.newBuilder().setName("lookup").setId(key).setArgumentsJson("{\"id\":\""+key+"\"}"));
        return KeelHooks.model(pairs.build());
    }

    @Test void failedOrCancelledParallelCallsStopTheirSiblingsAndNeverCommit() throws Exception {
        String id = create(), sid = session(id);
        remote(id,"onRunStart","beforeLLM","executeTool","afterTool");
        try (var client = KeelClient.local(rpc.getPort(),ADMIN)) {
            for (boolean cancel : List.of(false,true)) {
                var started = new CountDownLatch(2);
                var interrupted = new CountDownLatch(cancel ? 2 : 1);
                behavior = req -> switch (req.getInputCase()) {
                    case ON_RUN_START -> KeelHooks.start("",KeelHooks.parallelTool("lookup","查询",lookup().getSchemaJson()));
                    case BEFORE_LLM -> independentLookups();
                    case EXECUTE_TOOL -> {
                        boolean fail = !cancel && req.getExecuteTool().getId().equals("first");
                        if (!fail) io.grpc.Context.current().addListener(c -> interrupted.countDown(),Runnable::run);
                        started.countDown();
                        try {
                            if (!started.await(3,TimeUnit.SECONDS) || fail) throw new IllegalStateException();
                            interrupted.await(5,TimeUnit.SECONDS);
                        } catch (InterruptedException e) { throw new IllegalStateException(e); }
                        yield KeelHooks.toolResult("late");
                    }
                    default -> pass();
                };
                var events = client.query("u-admin",id,sid,"parallel");
                String run = events.next().getResult().getRunId();
                assertTrue(started.await(3,TimeUnit.SECONDS));
                if (cancel) client.cancel(run);
                var last = com.keel.protocol.RunResult.getDefaultInstance();
                while (events.hasNext()) last = events.next().getResult();
                assertEquals(cancel ? RunStatus.CANCELLED : RunStatus.FAILED,last.getStatus());
                assertTrue(interrupted.await(2,TimeUnit.SECONDS));
                assertEquals(0,count("t_keel_context_turn"));
                assertFalse(callbacks.stream().anyMatch(HookRequest::hasAfterTool));
            }
        }
    }

    @Test void independentCallsOverlapButResultsAndHooksKeepModelOrder() throws Exception {
        String id = create(), sid = session(id);
        remote(id,"onRunStart","beforeLLM","executeTool","afterTool");
        var gate = new CountDownLatch(2);
        var second = new CountDownLatch(1);
        behavior = req -> switch(req.getInputCase()) {
            case ON_RUN_START -> KeelHooks.start("",KeelHooks.parallelTool("lookup","查询",lookup().getSchemaJson()));
            case BEFORE_LLM -> req.getContext().getStep()==0 ? independentLookups() : answer("done");
            case EXECUTE_TOOL -> {
                String key = req.getExecuteTool().getId();
                gate.countDown();
                try {
                    if (!gate.await(3,TimeUnit.SECONDS)) throw new IllegalStateException("serial execution");
                    if (key.equals("first")) {
                        if (!second.await(3,TimeUnit.SECONDS)) throw new IllegalStateException();
                    } else second.countDown();
                } catch (InterruptedException e) { throw new IllegalStateException(e); }
                yield KeelHooks.toolResult(key);
            }
            default -> pass();
        };
        assertTrue(query(id,sid,"batch").contains("done"));
        assertEquals(List.of("first","second"),callbacks.stream().filter(HookRequest::hasAfterTool)
                .map(r -> r.getAfterTool().getContent()).toList());
        var model = callbacks.stream().filter(HookRequest::hasBeforeLlm).skip(1).findFirst().orElseThrow();
        assertEquals(List.of("first","second"),model.getBeforeLlm().getMessages().getItemsList().stream()
                .filter(m -> m.getRole()==ChatMessage.Role.TOOL).map(ChatMessage::getContent).toList());
        assertEquals(2,count("t_keel_event WHERE kind='TOOL_FINISHED' AND duration_ms>=0"));
        behavior = req -> req.hasOnRunStart() ? KeelHooks.start("",KeelHooks.builtin("sandbox_shell")
                .toBuilder().setParallelSafe(true).build()) : pass();
        assertTrue(ask(id,sid).contains("FAILED"));
    }

    private MemoryItem document(String key, String json) {
        return MemoryItem.newBuilder().setKind(ItemKind.DOCUMENT).setKey(key).setValue(json).build();
    }

    @Test void itemsSupportScopedSearchKeysetPagingAndProvenanceWithoutPromptInjection() throws Exception {
        String id = create();
        String a = session(id), b = session(id);
        try (var c = KeelClient.local(rpc.getPort(),"service-one")) {
            var run = c.execute("u-admin",id,a,"first");
            var doc = document("notes","{\"topic\":\"internal ledger 记忆管理\"}").toBuilder()
                    .setSourceRunId(run.getRunId()).build();
            assertThrows(StatusRuntimeException.class, () -> c.putItem("u-admin",id,b,doc));
            var written = c.putItem("u-admin",id,a,doc).getItems(0);
            assertEquals(1,written.getVersion());
            c.putItem("u-admin",id,b,document("more","\"another ledger\""));
            var query = ItemQuery.newBuilder().setKind(ItemKind.DOCUMENT).setText("Ledger").setLimit(1);
            var opts = MemoryRead.newBuilder().setItems(query).build();
            var page = c.readMemory("u-admin",id,b,opts);
            assertEquals("more",page.getItems(0).getKey());
            assertEquals(2,page.getNextItemBefore());
            c.putItem("u-admin",id,b,document("latest","\"ledger\""));
            var next = opts.toBuilder().setItems(query.setBefore(page.getNextItemBefore())).build();
            var last = c.readMemory("u-admin",id,a,next);
            assertEquals(0,last.getNextItemBefore());
            assertEquals(run.getRunId(),last.getItems(0).getSourceRunId());
            var chinese = ItemQuery.newBuilder().setKey("notes").setText("记忆");
            assertEquals(1,c.readMemory("u-admin",id,b,opts.toBuilder().setItems(chinese).build()).getItemsCount());
            assertEquals(0,c.readMemory("other",id,c.createSession("other",id),opts).getItemsCount());
            assertEquals(0,c.readMemory("u-admin",id,b,MemoryRead.getDefaultInstance()).getItemsCount());
            c.ask("u-admin",id,b,"follow-up");
            assertFalse(observedLlmInputs.get(1).toString().contains("ledger"));
            c.clearHistory("u-admin",id,a);
            assertThrows(StatusRuntimeException.class, () ->
                    c.putItem("u-admin",id,a,doc.toBuilder().setKey("expired-source").build()));
            assertEquals(1,c.readMemory("u-admin",id,a,next).getItemsCount());
        }
    }

    @Test void itemVersionsCascadeAcrossKindsAndStaleEditsRollBack() throws Exception {
        String id = create();
        String sid = session(id);
        try (var c = KeelClient.local(rpc.getPort(),"service-one")) {
            var original = document("source","[1,2]");
            var first = c.putItem("u-admin",id,sid,original).getItems(0);
            var second = document("summary","\"summary\"").toBuilder().addDependencies(first.getVersion()).build();
            var parent = c.putItem("u-admin",id,sid,second).getItems(0);
            var fact = MemoryItem.newBuilder().setKind(ItemKind.FACT).setKey("currency").setValue("HKD")
                    .addDependencies(parent.getVersion()).build();
            var derived = c.putItem("u-admin",id,sid,fact).getItems(0);
            assertEquals(List.of(1L,2L),derived.getDependenciesList());
            c.ask("u-admin",id,sid,"dependent");
            var options = MemoryRead.newBuilder().setItems(ItemQuery.getDefaultInstance()).setHistoryLimit(1).build();
            var failed = assertThrows(StatusRuntimeException.class, () ->
                    c.putItem("u-admin",id,sid,first.toBuilder().addDependencies(derived.getVersion()).build()));
            assertEquals(io.grpc.Status.Code.ABORTED,failed.getStatus().getCode());
            var stable = c.readMemory("u-admin",id,sid,options);
            assertEquals(3,stable.getRevision());
            assertEquals(3,stable.getItemsCount());
            assertEquals("HKD",stable.getFactsOrThrow("currency"));
            c.deleteItem("u-admin",id,sid,ItemKind.DOCUMENT,"source",first.getVersion());
            var cleared = c.readMemory("u-admin",id,sid,options);
            assertEquals(0,cleared.getHistoryCount());
            assertTrue(cleared.getFactsMap().isEmpty());
            assertEquals(0,cleared.getItemsCount());
            c.putItem("u-admin",id,sid,original);
            assertThrows(StatusRuntimeException.class, () -> c.putItem("u-admin",id,sid,first));
            assertThrows(StatusRuntimeException.class, () -> c.putItem("u-admin",id,sid,second));
            assertEquals(5,c.readMemory("u-admin",id,sid,options).getItems(0).getVersion());
        }
    }

    @Test void independentItemEditsCanBothCommitButOnlyOneWriterWinsForTheSameVersion() throws Exception {
        String id = create();
        var sessions = List.of(session(id),session(id));
        try (var c = KeelClient.local(rpc.getPort(),"service-one")) {
            for (boolean same : List.of(false,true)) {
                var start = new CountDownLatch(1);
                var target = c.readMemory("u-admin",id,sessions.get(0),MemoryRead.newBuilder()
                        .setItems(ItemQuery.newBuilder().setKey(sessions.get(0))).build());
                var writers = sessions.stream().map(sid -> CompletableFuture.supplyAsync(() -> {
                    try {
                        start.await();
                        var item = document(same ? sessions.get(0) : sid,"[42]");
                        if (same) item = item.toBuilder().setValue("[7]").setVersion(target.getItems(0).getVersion()).build();
                        c.putItem("u-admin",id,sid,item);
                        return true;
                    } catch (StatusRuntimeException e) {
                        assertEquals(io.grpc.Status.Code.ABORTED,e.getStatus().getCode());
                        return false;
                    } catch (InterruptedException e) { throw new CompletionException(e); }
                })).toList();
                start.countDown();
                assertEquals(same ? 1 : 2,writers.stream().filter(CompletableFuture::join).count());
            }
        }
    }

    @Test void invalidDocumentsAndInvalidSearchNeverMutateData() throws Exception {
        String id = create();
        String s = session(id);
        try (var c = KeelClient.local(rpc.getPort(),"service-one")) {
            for (String invalid : List.of("oops","{} []","\""+ "x".repeat(16384)+"\"")) {
                var error = assertThrows(StatusRuntimeException.class, () ->
                        c.putItem("u-admin",id,s,document("d",invalid)));
                assertEquals(io.grpc.Status.Code.INVALID_ARGUMENT,error.getStatus().getCode());
            }
            var largeQuery = MemoryRead.newBuilder().setHistoryLimit(1000)
                    .setTopK(1000).setQuery("查询".repeat(3000))
                    .setItems(ItemQuery.newBuilder().setLimit(1000)
                            .setText("文本".repeat(1000))).build();
            assertDoesNotThrow(() -> c.readMemory("u-admin",id,s,largeQuery));
            assertEquals(0,count("t_keel_memory"));
        }
    }

    @Test void springAndJavaSpiShareTheSameAgentScopedIndex() throws Exception {
        String id = "agt_local";
        jdbc.update("INSERT INTO t_keel_agent(agent_id,name,department_id) VALUES(?,'local','one')",id);
        assertEquals(Set.of("beforeLLM","onRunFinish"),Set.copyOf(local.find(id).capabilities().getHooksList()));
        assertNull(local.find("other"));
        BeforeLLMHook hook = (ctx,input) -> answer("conflict");
        assertThrows(IllegalArgumentException.class, () -> KeelHooks.discover(id,hook,hook));
        configured = false;
        behavior = req -> {
            var span = Span.current().getSpanContext();
            assertEquals(req.getContext().getTraceId(),span.getTraceId());
            assertFalse(span.isRemote());
            return answer("local");
        };
        String session = session(id);
        assertTrue(query(id,session,"Q").contains("local via SPI"));
        assertEquals(1,callbacks.size());

        assertEquals(0,count("t_keel_credential"));
        behavior = req -> HookReply.newBuilder().setAction(SKIP).build();
        assertTrue(ask(id,session).contains("FAILED"));
        assertTrue(observedLlmInputs.isEmpty());
    }

    @Test void aLocalHookClearingTheInterruptCannotContinueACancelledRun() throws Exception {
        String id = "agt_local";
        jdbc.update("INSERT INTO t_keel_agent(agent_id,name,department_id) VALUES(?,'local','one')",id);
        var entered = new CountDownLatch(1);
        behavior = req -> {
            entered.countDown();
            try { Thread.sleep(5000); } catch (InterruptedException ignored) {}
            return pass();
        };
        try (var client = KeelClient.local(rpc.getPort(),ADMIN)) {
            var task = client.query("u-admin",id,session(id),"cancel me");
            assertTrue(entered.await(2,TimeUnit.SECONDS));
            String run = jdbc.queryForObject("SELECT id FROM t_keel_run WHERE status='RUNNING'",String.class);
            post("agent/stop?taskId="+run,Map.of());
            task.forEachRemaining(event -> {});
            for (int i=0;i<100 && executor.getActiveCount()>0;i++) Thread.sleep(10);
            assertEquals(0,executor.getActiveCount());
            assertEquals(1,count("t_keel_run WHERE status='CANCELLED'"));
            assertTrue(observedLlmInputs.isEmpty());
            assertEquals(0,count("t_keel_context_turn"));
        }
    }

    @Test void remoteBindingsUseLogicalServiceNamesAndNeedNoRunningInstance() throws Exception {
        String name = "finance-hooks.finance.svc:9443";
        var binding = Map.of("departmentId","one","hookAddress",name,"token",CALLBACK);
        var created = post("agents",Map.of("departmentId","one","hookAddress",name));
        String id = created.get("agentId").asText();
        assertEquals(name,registry.requireAgent(id,new ServiceAccess.Caller("one",false)).hookAddress());
        assertFalse(created.toString().contains(CALLBACK));
        assertNotNull(session(id));
        assertEquals(200,put("admin/hook-services",binding,ADMIN).statusCode());

        for (String target : List.of("10.2.3.4:9443","0.0.0.0:80","https://finance:443","finance:70000","a:80,b:80")) {
            var invalid = new HashMap<>(binding);
            invalid.put("hookAddress",target);
            assertEquals(400,put("admin/hook-services",invalid,ADMIN).statusCode(),target);
            invalid.remove("token");
            assertEquals(400,post("agents",invalid,ADMIN).statusCode(),target);

        }
    }

    @Test void remoteDiscoversOnlyOncePerRunAndRefreshesOnNextQuery() throws Exception {
        var probes = new AtomicInteger();
        var calls = new AtomicInteger();
        String id = create();
        var service = new HooksGrpc.HooksImplBase() {
            @Override public void describe(Probe p, io.grpc.stub.StreamObserver<Capabilities> out) {
                var capabilities = Capabilities.newBuilder().setContractVersion("v1");
                if (probes.incrementAndGet() == 1) capabilities.addHooks("onRunStart").addHooks("beforeLLM");
                out.onNext(capabilities.build());
                out.onCompleted();
            }
            @Override public void invoke(HookRequest req, io.grpc.stub.StreamObserver<HookReply> out) {
                if (req.hasOnRunStart()) {
                    out.onNext(KeelHooks.start("",KeelHooks.builtin("propose_memory")));
                    out.onCompleted();
                    return;
                }
                assertTrue(req.hasBeforeLlm());
                calls.incrementAndGet();
                var step = req.getContext().getStep();
                out.onNext(step < 2 ? callWithId("propose_memory","{\"key\":\"币种\",\"value\":\"港元\"}","c"+step)
                        : answer("three steps"));
                out.onCompleted();
            }
        };
        var connections = new AtomicInteger();
        var server = io.grpc.ServerBuilder.forPort(0).addService(service)
                .addTransportFilter(new io.grpc.ServerTransportFilter() {
                    @Override public io.grpc.Attributes transportReady(io.grpc.Attributes attrs) {
                        connections.incrementAndGet();
                        return attrs;
                    }
                }).build().start();
        try {
            target(id,server.getPort());

            var sid = session(id);
            assertEquals(0,probes.get());
            assertTrue(query(id,sid,"记住币种港元").contains("three steps"));
            assertEquals(1,probes.get());
            assertEquals(3,calls.get());
            assertTrue(query(id,sid,"next").contains("默认回答"));
            assertEquals(2,probes.get());
            assertEquals(3,calls.get());
            assertEquals(1,connections.get());
        } finally { server.shutdownNow(); }
        assertTrue(ask(id,session(id)).contains("FAILED"));
        assertEquals(1,observedLlmInputs.size());
    }

    @Test void differentAgentsOnOneServiceHaveSeparateCapabilities() throws Exception {
        String a = create(), unknown = create();
        String b = post("agents",Map.of("departmentId","two","name","other")).path("agentId").asText();
        var both = KeelHooks.discover(a,(BeforeLLMHook)(ctx,q) -> answer("first"),new FinalizeAnswerHook() {
            public String agentId() { return b; }
            public HookReply execute(ExecutionContext ctx, String text) {
                return HookReply.newBuilder().setAction(MODIFY).setAnswer(text+" second").build();
            }
        });
        department = new HookService(both,0,CALLBACK,null,null);
        for (var agent : List.of(a,unknown)) target(agent,department.port());
        assertTrue(query(a,session(a),"q").contains("first"));
        String address = "127.0.0.1:" + department.port();
        var binding = new HashMap<>(Map.of("departmentId","two","hookAddress",address,
                "token",UUID.randomUUID().toString()));
        assertEquals(200,put("admin/hook-services",binding,ADMIN).statusCode());
        jdbc.update("UPDATE t_keel_agent SET hook_address=? WHERE agent_id=?",address,b);
        String sid = session(b);
        assertTrue(ask(b,sid).contains("UNAUTHENTICATED"));
        binding.put("token",CALLBACK);
        assertEquals(200,put("admin/hook-services",binding,ADMIN).statusCode());
        assertTrue(query(b,sid,"q").contains("默认回答 second"));

        assertTrue(query(a,session(a),"q").contains("first"));
        assertTrue(ask(unknown,session(unknown)).contains("FAILED"));

        assertEquals(1,observedLlmInputs.size());
    }

    @Test void serviceCredentialsScopeDepartmentsWithoutLookingUpEmployees() throws Exception {
        var id = create();
        remote(id,"beforeLLM");
        behavior = req -> answer(req.getContext().getUserId());
        var response = put("admin/departments/one/token",Map.of(),ADMIN);
        String token = json.readTree(response.body()).path("data").path("token").asText();
        assertEquals(403, post("agents",Map.of("departmentId","one","name","x"),token).statusCode());
        var other = post("agents",Map.of("departmentId","two","name","x")).path("agentId").asText();
        try (var client = KeelClient.local(rpc.getPort(),token);
             var wrong = KeelClient.local(rpc.getPort(),CALLBACK)) {
            assertThrows(StatusRuntimeException.class, () -> wrong.createSession("u",id));
            assertThrows(StatusRuntimeException.class, () -> client.createSession("u",other));
            String user = "employee-external-42";
            var session = client.createSession(user,id);
            client.query(user,id,session,"q").forEachRemaining(e -> {});
            assertEquals(user,callbacks.get(0).getContext().getUserId());
            assertThrows(StatusRuntimeException.class, () -> client.query("another",id,session,"q").hasNext());
            put("admin/departments/one/token",Map.of(),ADMIN);
            assertThrows(StatusRuntimeException.class, () -> client.createSession(user,id));
        }
        assertEquals(200,put("admin/hook-services",Map.of("departmentId","one",
                "hookAddress","127.0.0.1:"+department.port(),"token",UUID.randomUUID().toString()),ADMIN).statusCode());
        assertTrue(ask(id,session(id)).contains("UNAUTHENTICATED"));
        assertEquals(1,callbacks.size());
        assertTrue(observedLlmInputs.isEmpty());
    }

    @Test void repeatingAToolIdInAnotherStepNeverExecutesItTwice() throws Exception {
        var id = create();
        remote(id,"beforeLLM","executeTool");
        behavior = req -> req.hasExecuteTool() ? KeelHooks.toolResult("done") : call("lookup","{\"id\":\"E1\"}");
        assertTrue(ask(id,session(id)).contains("FAILED"));
        assertEquals(1,callbacks.stream().filter(HookRequest::hasExecuteTool).count());
    }

    @Test void eventStorageFailureDoesNotRollBackTurnsOrLockTheSession() throws Exception {
        var id = create();
        remote(id,"beforeLLM");
        String sid = session(id);
        jdbc.execute("ALTER TABLE t_keel_event ADD CONSTRAINT reject_events CHECK(false) NOT VALID");
        try {
            behavior = req -> { throw new IllegalStateException(); };
            assertTrue(ask(id,sid).contains("FAILED"));
            behavior = req -> answer("ok");
            assertTrue(query(id,sid,"hi").contains("ok"));
            assertEquals(0,count("t_keel_event"));
            assertEquals(0,count("t_keel_run WHERE status='RUNNING'"));
            assertEquals(1,count("t_keel_context_turn"));
        } finally { jdbc.execute("ALTER TABLE t_keel_event DROP CONSTRAINT reject_events"); }
        assertTrue(query(id,sid,"after").contains("ok"));
        assertEquals(1,count("t_keel_event WHERE kind='RUN_SUCCESS'"));
    }

    @Test void springBootExposesOnlyTheConfiguredHooksWithoutRegistration() throws Exception {
        String id = create();
        var configuration = org.springframework.boot.autoconfigure.AutoConfigurations.of(HookAutoConfiguration.class);
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withConfiguration(configuration)
                .withPropertyValues("keel.hooks.agent-id="+id,"keel.hooks.port=0","keel.hooks.token="+CALLBACK)

                .withBean(BeforeLLMHook.class, () -> (ctx, input) -> KeelHooks.answer("auto-configured"))
                .run(application -> {
                    var service = application.getBean(HookService.class);
                    target(id,service.port());
                    assertTrue(query(id,session(id),"hello").contains("auto-configured"));
                });
        assertTrue(ask(id,session(id)).contains("FAILED"));
        assertTrue(observedLlmInputs.isEmpty());
    }

    @Test void concurrentSessionsNeverShareShortTermMessages() throws Exception {
        String id = create();
        var tasks = new ArrayList<CompletableFuture<Void>>();
        for (int i=0;i<12;i++) {
            String sid = session(id);
            tasks.add(CompletableFuture.runAsync(() -> {
                query(id,sid,"first " + sid);
                query(id,sid,"second " + sid);
            }));
        }
        CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new)).get(15,TimeUnit.SECONDS);
        assertEquals(24,observedLlmInputs.size());
        for (var turn : observedLlmInputs) {
            var prompts = turn.stream().filter(m -> m.role()==Role.USER).map(AgentMessage::content).toList();
            if (prompts.get(prompts.size()-1).startsWith("second"))
                assertEquals(List.of(prompts.get(1).replace("second","first"), prompts.get(1)),prompts);
        }
        assertEquals(24,count("t_keel_run WHERE status='SUCCESS'"));
    }

    @Test void concurrentEditsUseCompareAndSetEvenForTheFirstFact() throws Exception {
        String scope = "scope-a";
        for (long expected : List.of(0L,1L)) {
            var start = new CountDownLatch(1);
            var writers = new ArrayList<CompletableFuture<Boolean>>();
            for (var key : List.of("one","two","three","four")) {
                writers.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        start.await();
                        memory.change(scope,new MemoryStore.Change(expected,key,"v"+expected));
                        return true;
                    } catch (MemoryStore.Conflict conflict) {
                        return false;
                    } catch (InterruptedException e) { throw new CompletionException(e); }
                }));
            }
            start.countDown();
            assertEquals(1,writers.stream().filter(CompletableFuture::join).count());
            assertEquals(expected+1,memory.memory(scope).revision());
        }
        assertEquals(1,count("t_keel_memory"));
        assertTrue(memory.memory("scope-b").facts().isEmpty());
    }

    @Test void twoSessionsCanRecallAndCommitWhileALongTermWriterIsBlocked() throws Exception {
        String id = create();
        String scope = AgentRegistry.computeScope("u-admin",id);
        memory.change(scope,new MemoryStore.Change(0L,"field","visible"));
        String a = session(id), b = session(id);
        try (var conn = jdbc.getDataSource().getConnection(); var stmt = conn.createStatement()) {
            conn.setAutoCommit(false);
            stmt.execute("UPDATE t_keel_memory SET head=head WHERE scope='"+scope+"'");
            var first = CompletableFuture.supplyAsync(() -> query(id,a,"one"));
            var second = CompletableFuture.supplyAsync(() -> query(id,b,"two"));
            CompletableFuture.allOf(first,second).get(2,TimeUnit.SECONDS);
            assertEquals(2,observedLlmInputs.size());
            assertTrue(observedLlmInputs.stream().allMatch(messages -> messages.toString().contains("visible")));
            assertEquals(2,count("t_keel_context_turn WHERE revision=1"));
            conn.rollback();
        }
    }

    @Test void staleCompletionRemainsAuditableButCannotRestoreDeletedFactsOrConfirmAProposal() throws Exception {
        String id = create();
        remote(id,"beforeLLM","beforeMemoryWrite");

        String session = session(id), scope = AgentRegistry.computeScope("u-admin",id);
        memory.change(scope,new MemoryStore.Change(0L,"secret","old-value"));
        behavior = req -> {
            if (req.hasBeforeMemoryWrite()) return HookReply.newBuilder().setAction(MODIFY)
                    .setProposal(Proposal.newBuilder().setKey("currency").setValue("USD")).build();
            memory.change(scope,new MemoryStore.Change(1L,"secret",null));
            return answer("derived old-value");
        };
        try (var client = KeelClient.local(rpc.getPort(),"service-one")) {
            var result = client.execute("u-admin",id,session,"currency USD","original");
            assertEquals("derived old-value",result.getAnswer());
            assertTrue(callbacks.get(0).getBeforeLlm().toString().contains("old-value"));
            assertEquals(1,count("t_keel_context_turn WHERE revision=1"));
            assertEquals(2,registry.getSessionTrace(session).messages().size());
            assertNull(memory.listRuns(scope,1).get(0).proposal());
            assertThrows(MemoryStore.Conflict.class, () ->
                    memory.confirm(scope,new MemoryStore.Confirmation(session,"original")));
            behavior = req -> req.hasBeforeLlm() ? answer("safe") : pass();
            assertEquals("safe",client.ask("u-admin",id,session,"next"));
            assertFalse(callbacks.get(2).getBeforeLlm().toString().contains("old-value"));
        }
    }

    @Test void memoryHooksAreOrderedOncePerRunAndReplayIsReadOnly() throws Exception {
        String id = create();
        remote(id,"beforeRecall","afterRecall","beforeLLM","onRunFinish","beforeMemoryWrite");

        String sid = session(id), scope = AgentRegistry.computeScope("u-admin",id);
        memory.change(scope,new MemoryStore.Change(0L,"language","French"));
        behavior = req -> switch (req.getInputCase()) {
            case AFTER_RECALL -> HookReply.newBuilder().setAction(MODIFY)
                    .setFacts(Facts.newBuilder().putValues("region","Europe")).build();
            case BEFORE_LLM -> answer("draft");
            case ON_RUN_FINISH -> HookReply.newBuilder().setAction(MODIFY).setAnswer("final").build();
            case BEFORE_MEMORY_WRITE -> HookReply.newBuilder().setAction(MODIFY)
                    .setProposal(Proposal.newBuilder().setKey("currency").setValue("EUR")).build();
            default -> pass();
        };
        try (var client = KeelClient.local(rpc.getPort(),"service-one")) {
            for (int i=0;i<2;i++) assertEquals("final",
                    client.execute("u-admin",id,sid,"currency EUR","same").getAnswer());
        }
        assertEquals(List.of("beforeRecall","afterRecall","beforeLLM","onRunFinish","beforeMemoryWrite"),
                callbacks.stream().map(HookContract::name).toList());
        assertEquals(Map.of("language","French"),callbacks.get(1).getAfterRecall().getValuesMap());
        assertTrue(callbacks.get(2).getBeforeLlm().toString().contains("Europe"));
        assertFalse(callbacks.get(2).getBeforeLlm().toString().contains("French"));
        assertEquals("final",callbacks.get(4).getBeforeMemoryWrite().getAnswer());
        assertEquals(1,memory.pending(scope,1).size());
        assertEquals(Map.of("language","French"),memory.memory(scope).facts());
    }

    @Test void earlyAnswersKeepTheReadBasisAndHookProposalsRequireVerbatimEvidence() throws Exception {
        String id = create();
        remote(id,"beforeRecall","afterRecall","beforeMemoryWrite");
        String sid = session(id), scope = AgentRegistry.computeScope("u-admin",id);
        memory.change(scope,new MemoryStore.Change(0L,"language","French"));
        behavior = req -> req.hasBeforeMemoryWrite() ? pass()
                : HookReply.newBuilder().setAction(TERMINATE).setAnswer("early").build();
        query(id,sid,"first");
        behavior = req -> req.hasAfterRecall()
                ? HookReply.newBuilder().setAction(TERMINATE).setAnswer("dependent").build() : pass();
        query(id,sid,"second");
        assertTrue(observedLlmInputs.isEmpty());
        assertEquals(List.of("beforeRecall","beforeMemoryWrite","beforeRecall","afterRecall","beforeMemoryWrite"),
                callbacks.stream().map(HookContract::name).toList());
        memory.change(scope,new MemoryStore.Change(1L,"language",null));
        assertEquals(List.of(new MemoryStore.ConversationTurn("first","early")),
                history(scope,sid,1000,6,true).history());
        behavior = req -> req.hasBeforeMemoryWrite() ? HookReply.newBuilder().setAction(MODIFY)
                .setProposal(Proposal.newBuilder().setKey("currency").setValue("USD")).build() : pass();
        try (var client = KeelClient.local(rpc.getPort(),ADMIN)) {
            assertEquals(RunStatus.FAILED,client.execute("u-admin",id,sid,"currency EUR").getStatus());
            assertEquals(RunStatus.SUCCESS,client.execute("u-admin",id,sid,"currency USD").getStatus());
        }
        assertEquals(3,count("t_keel_context_turn"));
        assertEquals(1,memory.pending(scope,2).size());
        assertTrue(memory.memory(scope).facts().isEmpty());
    }

    @Test void skippedRecallStillInheritsOnlyDependenciesFromSelectedHistory() throws Exception {
        String id = create();
        remote(id,"beforeRecall","beforeLLM");
        String a = session(id), b = session(id), scope = AgentRegistry.computeScope("u-admin",id);
        memory.change(scope,new MemoryStore.Change(0L,"field","visible"));
        behavior = req -> req.hasBeforeLlm() ? answer("dependent") : pass();
        query(id,a,"use memory");
        behavior = req -> req.hasBeforeRecall()
                ? HookReply.newBuilder().setAction(SKIP).setFacts(Facts.getDefaultInstance()).build()
                : answer("copied");
        query(id,a,"follow up");
        query(id,b,"independent");
        memory.change(scope,new MemoryStore.Change(1L,"field",null));
        assertTrue(history(scope,a,10000,6,false).history().isEmpty());
        assertEquals(1,history(scope,b,10000,6,false).history().size());
        assertEquals(3,count("t_keel_context_turn"));
    }

    @Test void proposedFactsRequireACommittedTurnAndAreConfirmedOnlyOnce() throws Exception {
        String id = create();
        remote(id,"onRunStart");
        behavior = req -> KeelHooks.start("",KeelHooks.builtin("propose_memory"));
        String a = session(id), b = session(id), scope = AgentRegistry.computeScope("u-admin",id);
        query(id,a,"请记住币种港元");
        var proposal = memory.listRuns(scope,1).get(0);
        assertNotNull(proposal.proposal());
        assertEquals(1,memory.pending(scope,0).size());
        assertTrue(memory.memory(scope).facts().isEmpty());
        var request = new MemoryStore.Confirmation(a,proposal.requestId());
        assertThrows(MemoryStore.Conflict.class, () ->
                memory.confirm(scope,new MemoryStore.Confirmation(b,proposal.requestId())));
        assertEquals(Map.of("币种","港元"),memory.confirm(scope,request).facts());
        assertTrue(memory.pending(scope,1).isEmpty());
        assertThrows(MemoryStore.Conflict.class, () -> memory.confirm(scope,request));
        query(id,b,"other");
        assertTrue(observedLlmInputs.get(2).toString().contains("港元"));
        memory.change(scope,new MemoryStore.Change(1L,"币种",null));
        assertTrue(history(scope,a,10000,6,true).history().isEmpty());
        assertTrue(history(scope,b,10000,6,true).history().isEmpty());
        assertEquals(2,count("t_keel_context_turn"));
    }

    @Test void largeTurnsKeepTheSameQueryAnswerAndHistoryBoundaries() throws Exception {
        String id = create();
        remote(id,"beforeLLM");
        String session = session(id);
        String question = "问".repeat(limits.maxQueryChars());
        String reply = "答".repeat(limits.maxAnswerChars());
        behavior = req -> answer(reply);
        try (var client = KeelClient.local(rpc.getPort(),"service-one")) {
            assertEquals(reply, client.ask("u-admin", id, session, question));
            behavior = req -> answer("继续");
            assertEquals("继续", client.ask("u-admin", id, session, "下一轮"));
            assertTrue(callbacks.get(1).getBeforeLlm().getMessages().getItemsList().stream()
                    .anyMatch(msg -> reply.equals(msg.getContent())));
            assertThrows(io.grpc.StatusRuntimeException.class, () -> client.ask("u-admin", id, session, question + "x"));
            behavior = req -> answer(reply + "x");
            assertEquals(RunStatus.FAILED, client.execute("u-admin", id, session, "超限").getStatus());
        }
    }

    @Test void defaultModelBudgetAppliesOnlyAfterTheCustomModelDecision() throws Exception {
        String id = create();
        remote(id,"beforeLLM","executeTool");
        String large = "X".repeat(limits.maxInputBytes());
        behavior = req -> req.hasExecuteTool() ? KeelHooks.toolResult(large) : lookupStep(req);
        assertTrue(query(id,session(id),"custom").contains("done"));
        assertTrue(callbacks.get(2).getBeforeLlm().toString().contains(large));
        assertTrue(memory.listRuns(null,1).get(0).inputBytes() > large.length());
        behavior = req -> req.hasExecuteTool() ? KeelHooks.toolResult(large)
                : req.getContext().getStep() == 0 ? lookupStep(req) : pass();
        assertTrue(ask(id,session(id)).contains("FAILED"));
        assertTrue(observedLlmInputs.isEmpty());
    }

    @Test void instructionAndToolsAreDecidedForEveryRequestEvenInTheSameSession() throws Exception {
        String id = create();
        remote(id,"onRunStart","beforeLLM","executeTool");
        var sid = session(id);
        behavior = req -> req.hasOnRunStart()
                ? (req.getOnRunStart().getQuery().equals("first") ? KeelHooks.start("one-time",lookup()) : pass())
                : lookupStep(req);
        assertTrue(query(id,sid,"first").contains("done"));
        assertTrue(ask(id,sid).contains("FAILED"));
        var inputs = callbacks.stream().filter(HookRequest::hasBeforeLlm).map(HookRequest::getBeforeLlm).toList();
        assertEquals("lookup",inputs.get(0).getTools(0).getName());
        assertEquals("one-time",inputs.get(0).getMessages().getItems(0).getContent());
        assertEquals(0,inputs.get(2).getToolsCount());
        assertFalse(inputs.get(2).toString().contains("one-time"));
        assertEquals(1,callbacks.stream().filter(HookRequest::hasExecuteTool).count());
        assertEquals(1,count("t_keel_event WHERE kind='TOOL_DENIED'"));
    }

    @Test void invalidRuntimeToolDeclarationsStopBeforeInference() throws Exception {
        String id = create();
        remote(id,"onRunStart","executeTool");
        for (var invalid : List.of(KeelHooks.start("",lookup(),lookup()),
                KeelHooks.start("",KeelHooks.tool("missing","description","{\"type\":\"object\",\"properties\":{}}")),
                KeelHooks.start("",KeelHooks.tool("lookup","description","{}")),
                KeelHooks.start("",KeelHooks.tool("sandbox_shell","override","{}")))) {
            behavior = req -> invalid;
            assertTrue(ask(id,session(id)).contains("FAILED"));
        }
        assertTrue(observedLlmInputs.isEmpty());
        assertEquals(0,acquisitions.get());
    }

    @Test void registrationAcceptsOnlyIdentityAndRouting() throws Exception {
        for (String field : List.of("config","hooks","tools","status","serviceVersion","localHooks")) {
            assertEquals(400,post("agents",Map.of("departmentId","one",field,"x"),ADMIN).statusCode());
        }
        var created = post("agents",Map.of("departmentId","one"));
        var id = created.get("agentId").asText();
        assertEquals(1,created.size());
        assertTrue(query(id,session(id),"default").contains("默认回答"));
        assertEquals(404,post("releases",Map.of("agentId",id),ADMIN).statusCode());
        assertEquals(404,post("agents/"+id+"/unpublish",Map.of(),ADMIN).statusCode());
    }

    @Test void sdkPreservesSubMillisecondTimeoutsAndRejectsNegativeDurations() throws Exception {
        String id = create(), sid = session(id);
        var channel = io.grpc.ManagedChannelBuilder.forAddress("127.0.0.1",rpc.getPort()).usePlaintext().build();
        try {
            assertThrows(IllegalArgumentException.class,() ->
                    new KeelClient(channel,ADMIN,java.time.Duration.ofNanos(-1)));
            try (var client = new KeelClient(channel,ADMIN,java.time.Duration.ofNanos(1))) {
                var expired = assertThrows(StatusRuntimeException.class,() -> client.ask("u-admin",id,sid,"expired"));
                assertEquals(io.grpc.Status.Code.DEADLINE_EXCEEDED,expired.getStatus().getCode());
            }
            try (var client = new KeelClient(channel,ADMIN,java.time.Duration.ZERO)) {
                assertEquals("默认回答",client.ask("u-admin",id,sid,"no timeout"));
            }
        } finally { channel.shutdownNow(); }
    }

    @Test void sdkReplaysTypedResultsWithTheSameTraceAndReportsFailures() throws Exception {
        String id = create();
        remote(id,"beforeLLM");
        String sid = session(id);
        behavior = req -> answer(req.getContext().getRequestId());
        try (var client = KeelClient.local(rpc.getPort(),"service-one")) {
            var result = client.execute("u-admin",id,sid,"first","req-1");
            assertEquals("req-1",result.getAnswer());
            assertEquals(32,result.getTraceId().length());
            assertEquals(RunStatus.SUCCESS,result.getStatus());
            assertEquals(result,client.execute("u-admin",id,sid,"first","req-1"));
            var replay = client.query("u-admin",id,sid,"first","req-1");
            assertEquals(result.getTraceId(),replay.next().getResult().getTraceId());
            replay.forEachRemaining(e -> {});
            assertEquals(1,callbacks.size());
            behavior = req -> { throw new IllegalStateException(); };
            var failed = client.execute("u-admin",id,sid,"second","req-2");
            assertEquals(RunStatus.FAILED,failed.getStatus());
            assertEquals("HOOK_FAILED",failed.getErrorCode());
            assertEquals(failed,client.execute("u-admin",id,sid,"second","req-2"));
            var err = assertThrows(KeelClient.RunException.class, () -> client.ask("u-admin",id,sid,"third"));
            assertEquals(RunStatus.FAILED,err.result().getStatus());
            assertEquals(3,callbacks.size());
        }
    }

    @Test void grpcCancelIsDepartmentScopedAndIdempotent() throws Exception {
        String id = create();
        remote(id,"beforeLLM");
        String sid = session(id);
        jdbc.update("INSERT INTO t_keel_service_access VALUES('two',?,false)",ServiceAccess.hash("other"));
        var release = new CountDownLatch(1);
        behavior = req -> {
            try { release.await(4,TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return answer("late");
        };
        try (var client = KeelClient.local(rpc.getPort(),"service-one");
             var other = KeelClient.local(rpc.getPort(),"other")) {
            var events = client.query("u-admin",id,sid,"stop","cancel-1");
            var accepted = events.next();
            assertEquals("accepted",accepted.getType());
            var started = events.next();
            assertEquals("meta",started.getType());
            var meta = started.getResult();
            assertEquals(accepted.getResult().getRunId(),meta.getRunId());
            assertEquals(32,meta.getTraceId().length());
            assertFalse(meta.getRunId().isEmpty());
            var denied = assertThrows(StatusRuntimeException.class, () -> other.cancel(meta.getRunId()));
            assertEquals(io.grpc.Status.Code.NOT_FOUND,denied.getStatus().getCode());
            client.cancel(meta.getRunId());
            client.cancel(meta.getRunId());
            events.forEachRemaining(e -> {});
            var replay = client.execute("u-admin",id,sid,"stop","cancel-1");
            assertEquals(RunStatus.CANCELLED,replay.getStatus());
            assertEquals(meta.getRunId(),replay.getRunId());
            assertEquals(meta.getTraceId(),replay.getTraceId());
            assertEquals(0,count("t_keel_context_turn"));
        } finally { release.countDown(); }
    }

    @Test void finalizeAnswerRunsBeforeCommitAndCannotReportSuccess() throws Exception {
        String id = create();
        remote(id,"onRunFinish","beforeMemoryWrite");
        behavior = req -> req.hasOnRunFinish()
                ? HookReply.newBuilder().setAction(MODIFY).setAnswer("prepared").build() : pass();
        jdbc.execute("ALTER TABLE t_keel_context_turn ADD CONSTRAINT reject_commit CHECK(false) NOT VALID");
        try (var client = KeelClient.local(rpc.getPort(),ADMIN)) {
            var outcome = client.execute("u-admin",id,session(id),"fail");
            assertEquals(RunStatus.FAILED,outcome.getStatus());
            assertEquals("",outcome.getAnswer());
            assertTrue(callbacks.get(0).hasOnRunFinish());
            assertEquals("prepared",callbacks.get(1).getBeforeMemoryWrite().getAnswer());
            assertEquals(0,count("t_keel_event WHERE kind IN ('RUN_SUCCESS','MEMORY_WRITTEN')"));
            assertEquals(0,count("t_keel_context_turn"));
        } finally { jdbc.execute("ALTER TABLE t_keel_context_turn DROP CONSTRAINT reject_commit"); }
    }
}
