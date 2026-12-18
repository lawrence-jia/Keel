package com.keel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.ServerlessRegistryService.AgentRecord;
import com.keel.api.*;
import com.keel.memory.MemoryData;
import com.keel.memory.MemoryStore.*;
import com.keel.hook.*;
import com.keel.memory.DefaultMemoryPolicy;
import com.keel.runtime.AgentLoop;
import com.keel.runtime.RunContext;
import com.keel.runtime.AgentLoop.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

@Service
record HostedAgentExecutionEngine(MemoryData memory, DefaultMemoryPolicy defaults,
                                  JdbcTemplate db, ObjectMapper mapper, HookFinder finder,
                                  LlmClient model, SandboxProvider sandbox,
                                  @Value("${keel.max-input-bytes}") int inputLimit) {
    record HostedExecutionResult(String answer, Runnable persist) {}

    HostedExecutionResult execute(AgentStreamService.AskInput input, AgentRecord agent, long deadline,
                                  BooleanSupplier cancelled, Telemetry.Run trace, Consumer<String> progress) throws Exception {
        String question = input.question(), sessionId = input.sessionId();
        String scope = ServerlessRegistryService.computeScope(input.userId(), agent.agentId());
        var manifest = agent.manifest();
        var config = manifest.config();
        var ids = ExecutionContext.newBuilder().setRunId(trace.id).setTraceId(trace.traceId)
                .setRequestId(input.requestId()).setUserId(input.userId()).setAgentId(agent.agentId())
                .setDepartmentId(agent.departmentId()).setSessionId(sessionId)
                .setReleaseId(agent.releaseId()).setServiceVersion(Objects.toString(manifest.serviceVersion(),"")).build();

        var context = new RunContext(ids, deadline, cancelled);
        var tools = new ArrayList<ToolDescriptor>();
        for (var tool : manifest.tools()) tools.add(tool.descriptor());
        if (config.sandboxShell()) tools.add(SandboxProvider.SHELL);
        if (config.enableMemoryProposals()) tools.add(DefaultMemoryPolicy.PROPOSE_TOOL_DESCRIPTOR);

        var hooks = finder.find(manifest, context, trace);
        var stages = hooks.stages();
        var request = new Request(scope,sessionId,trace.id,question);
        var services = new Services() {
            Context snapshot;
            Basis basis;
            MemoryProposal candidate;
            boolean index;

            public HookReply invoke(HookRequest input, int step) throws Exception {
                return hooks.invoke(context.atStep(step),input,trace);
            }

            public Recall recall(boolean includeFacts) {
                long since = System.nanoTime();
                progress.accept("understand");
                var messages = new ArrayList<AgentMessage>();
                if (config.systemPrompt() != null && !config.systemPrompt().isBlank())
                    messages.add(AgentMessage.system(config.systemPrompt()));
                snapshot = memory.load(request,DefaultMemoryPolicy.WINDOW);
                var slice = defaults.recall(request,snapshot,includeFacts);
                basis = slice.basis();
                index = includeFacts;
                for (var turn : slice.history()) {
                    messages.add(AgentMessage.user(turn.question()));
                    messages.add(AgentMessage.assistant(turn.answer()));
                }
                trace.timed("HISTORY_LOADED", since);
                return new Recall(messages, slice.facts(), slice.dropped());
            }

            public Proposal proposal() {
                // An early answer can bypass recall. Pin its version before the write Hook.
                if (basis == null) basis = memory.emptyBasis(request);
                return candidate == null ? null : Proposal.newBuilder()
                        .setKey(candidate.key()).setValue(candidate.value()).build();
            }

            public void contextBuilt(long since) { trace.timed("CONTEXT_BUILT", since); }

            public AutoCloseable step(int index) {
                progress.accept("reason");
                return trace.step(index);
            }

            public Inference infer(List<AgentMessage> input, List<ToolDescriptor> offered) throws Exception {
                if (!model.configured()) throw new GlobalErrors.BizException("默认模型未配置");
                var budget = ModelBudget.fit(mapper,input,offered,inputLimit);
                long remaining = context.remainingMs();
                trace.modelStarted();
                try {
                    var reply = trace.call("agent.model", () ->
                            model.complete(budget.messages(), offered, Duration.ofMillis(Math.min(30_000, remaining))));
                    var result = ModelResult.newBuilder().setContent(Objects.toString(reply.content(), ""))
                            .setUsage(Usage.newBuilder().setInputTokens(reply.inputTokens()).setOutputTokens(reply.outputTokens()));
                    for (var c : reply.toolCalls()) result.addToolCalls(Call.newBuilder().setId(c.id())
                            .setName(c.name()).setArgumentsJson(c.argumentsJson()));
                    return new Inference(result.build(),budget.bytes(),input.size()-budget.messages().size());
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
                if (downgrade || tool.isEmpty()) {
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

            public String execute(Call call, int step) throws Exception {
                return trace.call("agent.tool", () -> executeTool(call, step));
            }

            private String executeTool(Call call, int step) throws Exception {
                String name = call.getName();
                if (!Boolean.TRUE.equals(db.queryForObject("""
                        SELECT EXISTS(SELECT 1 FROM t_keel_run r JOIN t_keel_agent a ON r.agent_id=a.agent_id
                        WHERE r.id=? AND r.status='RUNNING' AND r.deadline_at>clock_timestamp()
                        AND a.status='ENABLED' AND a.release_id IS NOT NULL)
                        """,Boolean.class,trace.id))) throw new GlobalErrors.BizException("运行已终止");
                authorize(call, name);
                context.remainingMs();
                progress.accept("tool");
                trace.event("TOOL_STARTED", name);
                try {
                    String result;
                    if (SandboxProvider.SHELL.name().equals(name)) {
                        String script = mapper.readTree(call.getArgumentsJson()).get("script").asText();
                        result = isolated(script, context.deadline(), trace);
                    } else if (DefaultMemoryPolicy.PROPOSE_TOOL_NAME.equals(name)) {
                        candidate = defaults.validate(mapper.readValue(call.getArgumentsJson(),MemoryProposal.class),
                                question,config.enableMemoryProposals());
                        result = "记忆提案待确认，尚未写入。";
                    } else {
                        var reply = invoke(HookRequest.newBuilder().setExecuteTool(call).build(), step);
                        result = reply.getToolResult();
                    }
                    trace.event("TOOL_FINISHED", name);
                    return result;
                } catch (Exception e) {
                    trace.event("TOOL_FAILED", name);
                    throw e;
                }
            }
        };

        var loop = new AgentLoop(services, mapper, tools, stages, question, context);
        var output = loop.run(agent.maxToolSteps());
        context.remainingMs();
        var p = output.proposal();
        var proposal = defaults.validate(p == null ? null : new MemoryProposal(p.getKey(),p.getValue()),
                question,config.enableMemoryProposals());
        var turn = new Turn(output.text(),output.inputBytes(),output.dropped(),output.toolCalls(),proposal);
        return new HostedExecutionResult(output.text(),
                () -> memory.commit(request,services.snapshot,services.basis,turn,services.index));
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
