package com.keel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.ReleaseController.Manifest;
import com.keel.ServerlessRegistryService.AgentRecord;
import com.keel.api.*;
import com.keel.api.MemoryContextEngine.*;
import com.keel.hook.*;
import com.keel.memory.DefaultMemoryEngine;
import com.keel.runtime.AgentLoop;
import com.keel.runtime.AgentLoop.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

@Service
record HostedAgentExecutionEngine(ServerlessRegistryService registry, MemoryContextEngine memory,
                                  JdbcTemplate db, ObjectMapper mapper, HookFinder finder,
                                  LlmClient model, SandboxProvider sandbox,
                                  @Value("${keel.max-input-bytes}") int inputLimit) {
    record HostedExecutionResult(String answer, Runnable persist) {}

    HostedExecutionResult execute(String userId, AgentRecord agent, String sessionId, String requestId,
                                  String question, long deadline, Telemetry.Run trace,
                                  Consumer<String> progress) throws Exception {
        String scope = ServerlessRegistryService.computeScope(userId, agent.agentId());
        var release = db.queryForMap("""
                SELECT department_id,manifest FROM t_keel_release WHERE release_id=? AND status='READY'
                """,agent.releaseId());
        var manifest = mapper.readValue((String)release.get("manifest"), Manifest.class);
        if (!agent.agentId().equals(manifest.agentId())) throw new GlobalErrors.ForbiddenException();
        var context = ExecutionContext.newBuilder().setRunId(trace.id).setTraceId(trace.traceId)
                .setRequestId(requestId).setUserId(userId).setAgentId(agent.agentId())
                .setDepartmentId((String)release.get("department_id")).setSessionId(sessionId)
                .setReleaseId(agent.releaseId()).setServiceVersion(Objects.toString(manifest.serviceVersion(),"")).build();

        var providers = new HashMap<String,String>();
        var tools = new ArrayList<ToolDescriptor>();
        for (var tool : manifest.tools()) {
            if (tool.mcpCode() != null && !registry.isAgentMcpGrantedAndEnabled(agent.agentId(), tool.mcpCode())) continue;
            providers.put(tool.name(),tool.mcpCode());
            tools.add(tool.descriptor());
        }
        if (manifest.config().sandboxShell()) tools.add(SandboxProvider.SHELL);
        if (agent.enableMemoryProposals()) tools.add(DefaultMemoryEngine.PROPOSE_TOOL_DESCRIPTOR);

        try (var hooks = finder.find(manifest, context, providers.keySet(), deadline, trace)) {
            var services = new Services() {
                public HookReply invoke(HookRequest input, int step) throws Exception {
                    return hooks.invoke(context.toBuilder().setStep(step).build(), input, deadline, trace);
                }

                public Recall recall(boolean skipFacts) {
                    long since = System.nanoTime();
                    progress.accept("understand");
                    var messages = new ArrayList<AgentMessage>();
                    if (agent.systemPrompt() != null && !agent.systemPrompt().isBlank())
                        messages.add(AgentMessage.system(agent.systemPrompt()));
                    var slice = skipFacts ? null : memory.load(scope, sessionId, 10_000, 6);
                    var history = skipFacts ? memory.history(scope, sessionId, 6) : slice.history();
                    for (var turn : history) {
                        messages.add(AgentMessage.user(turn.question()));
                        messages.add(AgentMessage.assistant(turn.answer()));
                    }
                    trace.timed("HISTORY_LOADED", since);
                    return new Recall(messages, skipFacts ? Map.of() : slice.confirmedFacts(), skipFacts ? 0 : slice.dropped());
                }

                public void contextBuilt(long since) { trace.timed("CONTEXT_BUILT", since); }

                public void step(int index) {
                    trace.step(index);
                    progress.accept("reason");
                }

                public ModelResult infer(List<AgentMessage> input, List<ToolDescriptor> offered) throws Exception {
                    if (!model.configured()) throw new GlobalErrors.BizException("默认模型未配置");
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) throw new TimeoutException();
                    trace.modelStarted();
                    try {
                        var reply = model.complete(input, offered, Duration.ofMillis(Math.min(30_000, remaining)));
                        var result = ModelResult.newBuilder().setContent(Objects.toString(reply.content(), ""))
                                .setUsage(Usage.newBuilder().setInputTokens(reply.inputTokens()).setOutputTokens(reply.outputTokens()));
                        for (var c : reply.toolCalls()) result.addToolCalls(Call.newBuilder().setId(c.id())
                                .setName(c.name()).setArgumentsJson(c.argumentsJson()));
                        return result.build();
                    } catch (Exception ex) {
                        trace.event("MODEL_FAILED");
                        throw ex;
                    }
                }

                public void modelFinished(ModelResult result, boolean custom) {
                    trace.modelFinished(custom ? "department" : "default", result.hasUsage() ? result.getUsage().getInputTokens() : -1,
                            result.hasUsage() ? result.getUsage().getOutputTokens() : -1);
                }

                public void authorize(Call call, String originalName) throws Exception {
                    String name = call.getName();
                    var tool = tools.stream().filter(t -> t.name().equals(name)).findFirst();
                    boolean downgrade = SandboxProvider.SHELL.name().equals(originalName) && !originalName.equals(name);
                    String provider = providers.get(name);
                    if (downgrade || tool.isEmpty() || provider != null && !registry.permitsMcpTool(agent.agentId(), provider, name)) {
                        trace.event("TOOL_DENIED");
                        throw new GlobalErrors.BizException("工具未授权");
                    }
                    try {
                        ToolSchema.arguments(mapper, mapper.readTree(tool.get().parametersJsonSchema()), call.getArgumentsJson());
                    } catch (Exception invalid) {
                        trace.event("TOOL_INVALID", name);
                        throw new GlobalErrors.BizException("工具参数无效");
                    }
                }

                public ToolResult execute(Call call, int step) throws Exception {
                    String name = call.getName();
                    if (!Boolean.TRUE.equals(db.queryForObject("""
                            SELECT EXISTS(SELECT 1 FROM t_keel_run r JOIN t_keel_agent a ON r.agent_id=a.agent_id
                            WHERE r.id=? AND r.status='RUNNING' AND r.deadline_at>clock_timestamp()
                            AND a.status='ENABLED' AND a.release_id IS NOT NULL)
                            """,Boolean.class,trace.id))) throw new GlobalErrors.BizException("运行已终止");
                    authorize(call, name);
                    progress.accept("tool");
                    trace.event("TOOL_STARTED", name);
                    try {
                        ToolResult result;
                        if (SandboxProvider.SHELL.name().equals(name)) {
                            String script = mapper.readTree(call.getArgumentsJson()).get("script").asText();
                            result = new ToolResult(isolated(script, deadline, trace), null);
                        } else if (DefaultMemoryEngine.PROPOSE_TOOL_NAME.equals(name)) {
                            var p = mapper.readValue(call.getArgumentsJson(), MemoryProposal.class);
                            if (p.key().isBlank() || p.value().isBlank() || !question.contains(p.key()) || !question.contains(p.value()))
                                throw new GlobalErrors.BizException("记忆提案需要来自当前问题");
                            result = new ToolResult("记忆提案待确认，尚未写入。", p);
                        } else {
                            var reply = invoke(HookRequest.newBuilder().setExecuteTool(call).build(), step);
                            result = new ToolResult(reply.getToolResult(), null);
                        }
                        trace.event("TOOL_FINISHED", name);
                        return result;
                    } catch (Exception e) {
                        trace.event("TOOL_FAILED", name);
                        throw e;
                    }
                }
            };

            var loop = new AgentLoop(services, mapper, tools, hooks.stages(), question,
                    agent.enableMemoryProposals(), inputLimit, deadline);
            var output = loop.run(agent.maxToolSteps());
            var turn = new TurnRecord(scope, sessionId, requestId, question, output.answer(), output.bytes(),
                    output.dropped(), output.calls(), output.proposal());
            return new HostedExecutionResult(output.answer(), () -> {
                registry.saveSession(sessionId, agent, userId, scope, output.messages());
                memory.commit(turn);
            });
        }
    }

    private String isolated(String script, long deadline, Telemetry.Run trace) throws Exception {
        trace.event("SANDBOX_REQUESTED");
        SandboxProvider.Lease lease;
        try {
            lease = sandbox.acquire(deadline);
        } catch (Exception e) {
            trace.event("SANDBOX_UNAVAILABLE");
            throw e;
        }
        try {
            trace.event("SANDBOX_ACQUIRED");
            trace.event("SANDBOX_EXECUTING");
            return lease.run(script);
        } finally {
            try {
                lease.close();
            } catch (Exception e) {
                trace.event("SANDBOX_RELEASE_FAILED");
                throw e;
            }
            trace.event("SANDBOX_RELEASED");
        }
    }
}
