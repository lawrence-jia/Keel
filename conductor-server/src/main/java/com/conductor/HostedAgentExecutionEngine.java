package com.conductor;

import com.conductor.memory.DefaultMemoryEngine;

import com.conductor.AuthGuard.AuthUser;
import com.conductor.LlmClient.LlmReply;
import com.conductor.ServerlessRegistryService.AgentRecord;
import com.conductor.ServerlessRegistryService.McpRecord;
import com.conductor.ServerlessRegistryService.StoredSession;
import com.conductor.ServerlessRegistryService.ToolSchemaView;
import com.conductor.protocol.*;
import com.conductor.sdk.*;
import com.conductor.sdk.AgentMessage.ToolCall;
import com.conductor.sdk.MemoryContextEngine.ContextSlice;
import com.conductor.sdk.MemoryContextEngine.MemoryProposal;
import com.conductor.sdk.MemoryContextEngine.TurnRecord;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.grpc.StatusRuntimeException;
import org.springframework.stereotype.Service;

import org.springframework.beans.factory.annotation.Value;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Domain-agnostic Serverless Agent execution loop hosting white-box {@code messages},
 * Worker lifecycle callbacks, MCP/tool dispatch with {@code agentId} governance,
 * and {@link MemoryContextEngine} lifecycle integration.
 */
@Service
public class HostedAgentExecutionEngine {
    public record HostedExecutionResult(String answer, List<Map<String, Object>> sources, Runnable persist) {}

    private final int inputLimit;
    private final ServerlessRegistryService registry;
    private final MemoryContextEngine memory;
    private final LlmClient llm;
    private final ObjectMapper mapper;

    public HostedAgentExecutionEngine(
            ServerlessRegistryService registry,
            MemoryContextEngine memory,
            LlmClient llm,
            @Value("${conductor.max-input-bytes}") int inputLimit, ObjectMapper mapper
    ) {
        this.registry = registry;
        this.memory = memory;
        this.llm = llm;
        this.mapper = mapper;
        this.inputLimit = inputLimit;
    }

    public HostedExecutionResult execute(
            AuthUser user,
            AgentRecord agent,
            String conversationId,
            String requestId,
            String question,
            Map<String, String> attributes,
            long deadlineMs,
            BooleanSupplier cancelled,
            Consumer<String> progressConsumer
    ) throws Exception {
        checkNotCancelled(cancelled);
        Map<String, String> cleanAttrs = Map.copyOf(attributes);
        String scopeAttr = cleanAttrs.getOrDefault("scopeKey", "");
        String scope = ServerlessRegistryService.computeScope(user.userId(), agent.agentId(), scopeAttr);
        String attrLabel = scopeAttr.isEmpty() ? "纯对话" : cleanAttrs.getOrDefault("scopeLabel", scopeAttr);
        String scopeLabel = agent.name() + " · " + user.username() + " · " + attrLabel;

        progressConsumer.accept("understand");
        ContextSlice slice = memory.load(scope, conversationId, 10_000, 6);
        checkNotCancelled(cancelled);

        StoredSession storedSession = registry.loadSession(conversationId, agent.agentId());
        long version = storedSession == null ? -1 : storedSession.version();
        if (storedSession != null && !scope.equals(storedSession.scope())) storedSession = null;
        List<AgentMessage> initialMessages = new ArrayList<>();
        if (agent.systemPrompt() != null && !agent.systemPrompt().isBlank()) {
            initialMessages.add(AgentMessage.system(agent.systemPrompt()));
        }
        if (storedSession != null && storedSession.proactiveDirty()) {
            for (AgentMessage m : storedSession.messages()) {
                if (m.role() != AgentMessage.Role.SYSTEM) {
                    initialMessages.add(m);
                }
            }
        } else {
            for (var turn : slice.history()) {
                initialMessages.add(AgentMessage.user(turn.question()));
                initialMessages.add(AgentMessage.assistant(turn.answer()));
            }
        }
        initialMessages.add(AgentMessage.user(question));

        Map<String, String> initialArtifacts = storedSession != null && storedSession.proactiveDirty()
                ? new LinkedHashMap<>(storedSession.artifacts()) : new LinkedHashMap<>();
        var call = HookRequest.newBuilder().setAgentId(agent.agentId()).setUserId(user.userId())
                .setConversationId(conversationId).setRequestId(requestId).setQuestion(question)
                .putAllAttributes(cleanAttrs).build();
        var session = new Run(agent, call, deadlineMs, cancelled,
                new MutableMessageBuffer(initialMessages, initialArtifacts));
        var start = session.hook(HookPhase.ON_SESSION_START, call.toBuilder().putAllFacts(slice.confirmedFacts()));
        var facts = start.getCustomMemory() ? start.getFactsMap() : slice.confirmedFacts();
        if (!facts.isEmpty()) {
            session.buffer.appendSystem("[长期记忆 v" + slice.revision() + "]\n" + mapper.writeValueAsString(facts));
        }

        var tools = new LinkedHashMap<String, ToolDescriptor>();
        var providers = new HashMap<String, McpRecord>();
        for (var tool : agent.tools()) register(tools, toDescriptor(tool));
        for (var provider : registry.resolveGrantedActiveMcps(agent.agentId())) {
            for (var tool : provider.tools()) {
                register(tools, toDescriptor(tool));
                providers.put(tool.name(), provider);
            }
        }
        if (agent.enableMemoryProposals()) register(tools, DefaultMemoryEngine.PROPOSE_TOOL_DESCRIPTOR);

        int steps = Math.min(32, Math.max(1, agent.maxToolSteps()));
        int calls = 0;
        MemoryProposal pending = null;
        String answer = "";
        for (int step = 0; step < steps; step++) {
            var current = call.toBuilder().setStep(step).build();
            var before = session.hook(HookPhase.BEFORE_MODEL, current.toBuilder());
            var decision = before.hasDecision() ? ProtoMapper.fromProto(before.getDecision())
                    : session.infer(current, before, List.copyOf(tools.values()));
            if (decision.toolCalls().isEmpty()) {
                answer = decision.content();
                break;
            }
            if (step + 1 == steps) {
                answer = decision.content().isBlank() ? session.infer(current, before, List.of()).content() : decision.content();
                break;
            }

            progressConsumer.accept("retrieve");
            session.buffer.append(decision);
            for (ToolCall tc : decision.toolCalls()) {
                if (++calls > 64) throw new IllegalArgumentException("工具调用次数超限");
                ExecuteToolReply result;
                if (agent.enableMemoryProposals() && DefaultMemoryEngine.PROPOSE_TOOL_NAME.equals(tc.name())) {
                    var candidate = parseProposal(tc.argumentsJson());
                    if (candidate != null && question.contains(candidate.key()) && question.contains(candidate.value())) {
                        pending = candidate;
                        result = ExecuteToolReply.newBuilder().setContent("记忆提案待确认，尚未写入。").build();
                    } else result = error("记忆提案必须来自当前问题原文");
                } else if (!tools.containsKey(tc.name())) {
                    result = error("未授权或未定义的工具");
                } else {
                    result = session.tool(tc, providers.get(tc.name()), user.token());
                }
                session.buffer.append(AgentMessage.toolResult(tc.id(), tc.name(), result.getContent()));
                session.hook(HookPhase.AFTER_TOOL, current.toBuilder().setToolName(tc.name())
                        .setToolContent(result.getContent()).setToolError(result.getIsError()));
            }
        }
        if (answer.isBlank()) throw new IllegalStateException("模型没有返回有效回答");
        progressConsumer.accept("answer");
        session.buffer.append(AgentMessage.assistant(answer));
        var finish = call.toBuilder().setToolContent(answer);
        if (pending != null) finish.setProposal(MemoryCandidate.newBuilder().setKey(pending.key()).setValue(pending.value()));
        var end = session.hook(HookPhase.ON_FINISH, finish);
        if (!agent.enableMemoryProposals()) pending = null;
        else if (end.getCustomMemory()) pending = end.hasProposal()
                ? new MemoryProposal(end.getProposal().getKey(), end.getProposal().getValue()) : null;
        var record = new TurnRecord(scope, conversationId, requestId, question, answer,
                session.bytes, slice.dropped() + session.dropped, calls, pending);
        return new HostedExecutionResult(answer, parseSources(session.buffer.artifact("sources")), () -> {
            registry.saveSession(conversationId, agent.agentId(), user.userId(), scope, scopeLabel, version,
                    session.buffer.snapshot(), session.buffer.artifacts(), session.logs);
            memory.commit(record);
        });
    }

    private static void register(Map<String, ToolDescriptor> tools, ToolDescriptor tool) {
        if (tools.putIfAbsent(tool.getName(), tool) != null)
            throw new IllegalArgumentException("重复的工具名 " + tool.getName());
    }

    private static ExecuteToolReply error(String text) {
        return ExecuteToolReply.newBuilder().setContent(text).setIsError(true).build();
    }

    private final class Run {
        final AgentRecord agent;
        final HookRequest call;
        final long deadline;
        final BooleanSupplier cancelled;
        final List<String> logs = new ArrayList<>();
        MutableMessageBuffer buffer;
        int bytes;
        int dropped;

        Run(AgentRecord agent, HookRequest call, long deadline, BooleanSupplier cancelled, MutableMessageBuffer buffer) {
            this.agent = agent;
            this.call = call;
            this.deadline = deadline;
            this.cancelled = cancelled;
            this.buffer = buffer;
        }

        Duration time() throws InterruptedException, TimeoutException {
            checkNotCancelled(cancelled);
            return remaining(deadline);
        }

        HookReply hook(HookPhase phase, HookRequest.Builder request) throws Exception {
            var reply = registry.invokeHook(agent.workerId(), request.setPhase(phase)
                    .addAllMessages(ProtoMapper.toProtoList(buffer.snapshot())).putAllArtifacts(buffer.artifacts())
                    .build(), time());
            buffer = new MutableMessageBuffer(ProtoMapper.fromProtoList(reply.getMessagesList()), reply.getArtifactsMap());
            for (var log : reply.getMutationLogsList()) logs.add(phase.name() + ": " + log);
            return reply;
        }

        AgentMessage infer(HookRequest step, HookReply before, List<ToolDescriptor> tools) throws Exception {
            var messages = before.getModelInputCount() == 0 ? buffer.snapshot() : ProtoMapper.fromProtoList(before.getModelInputList());
            var input = ModelInput.fit(mapper, messages, tools, inputLimit);
            bytes += input.bytes();
            dropped += messages.size() - input.messages().size();
            AgentMessage output;
            if (before.getWorkerModel()) {
                var response = registry.invokeHook(agent.workerId(), step.toBuilder().setPhase(HookPhase.MODEL)
                        .addAllMessages(ProtoMapper.toProtoList(input.messages())).addAllTools(tools).build(), time());
                output = ProtoMapper.fromProto(response.getDecision());
            } else {
                LlmReply reply = llm.complete(input.messages(), tools, time());
                output = AgentMessage.assistantToolCalls(reply.content(), reply.toolCalls());
            }
            var after = registry.invokeHook(agent.workerId(), step.toBuilder().setPhase(HookPhase.AFTER_MODEL)
                    .setDecision(ProtoMapper.toProto(output)).build(), time());
            return after.hasDecision() ? ProtoMapper.fromProto(after.getDecision()) : output;
        }

        ExecuteToolReply tool(ToolCall tc, McpRecord provider, String credential) throws Exception {
            String code = provider == null ? "" : provider.mcpCode();
            if (provider != null && !registry.isAgentMcpGrantedAndEnabled(agent.agentId(), code))
                return error("工具订阅已被撤销");
            var request = ExecuteToolRequest.newBuilder().setAgentId(agent.agentId()).setMcpCode(code)
                    .setToolName(tc.name()).setArgumentsJson(tc.argumentsJson()).setUserId(call.getUserId())
                    .setUserToken(credential).setConversationId(call.getConversationId())
                    .setRequestId(call.getRequestId()).putAllAttributes(call.getAttributesMap()).build();
            try {
                return registry.executeTool(provider == null ? agent.workerId() : provider.workerId(), request, time());
            } catch (StatusRuntimeException ex) {
                return error("工具调用失败 " + ex.getStatus().getCode());
            }
        }
    }

    private List<Map<String, Object>> parseSources(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            return mapper.readValue(raw, new TypeReference<>() {});
        } catch (Exception ex) {
            return List.of();
        }
    }

    private MemoryProposal parseProposal(String rawArgs) {
        if (rawArgs == null || rawArgs.isBlank()) return null;
        try {
            JsonNode node = mapper.readTree(rawArgs);
            String key = node.path("key").asText("").trim();
            String value = node.path("value").asText("").trim();
            if (key.isEmpty() || value.isEmpty()) return null;
            return new MemoryProposal(key, value);
        } catch (Exception ex) {
            return null;
        }
    }

    private static ToolDescriptor toDescriptor(ToolSchemaView tv) {
        return ToolDescriptor.newBuilder()
                .setName(tv.name())
                .setDescription(tv.description() == null ? "" : tv.description())
                .setParametersJsonSchema(tv.parametersJsonSchema() == null ? "" : tv.parametersJsonSchema())
                .build();
    }

    private static void checkNotCancelled(BooleanSupplier cancelled) throws InterruptedException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Task cancelled");
        }
    }

    private static Duration remaining(long deadlineMs) throws TimeoutException {
        long left = deadlineMs - System.currentTimeMillis();
        if (left <= 0) throw new TimeoutException("Deadline exceeded");
        return Duration.ofMillis(Math.min(left, 30_000L));
    }
}
