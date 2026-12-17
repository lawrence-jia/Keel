package com.keel.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.api.*;
import com.keel.api.MemoryContextEngine.MemoryProposal;
import com.keel.hook.*;
import java.util.*;

import static com.keel.hook.Action.*;

/** One instance per run. Only the loop advances the step or commits a tool result. */
public final class AgentLoop {
    public record Output(String answer, int bytes, int dropped, int calls, MemoryProposal proposal) {}
    public record Recall(List<AgentMessage> history, Map<String,String> facts, int dropped) {}
    public record Inference(ModelResult model, int bytes, int dropped) {}
    public record ToolResult(String content, MemoryProposal proposal) {}
    public interface Services {
        HookReply invoke(HookRequest input, int step) throws Exception;
        Recall recall(boolean skipFacts);
        Inference infer(List<AgentMessage> messages, List<ToolDescriptor> tools) throws Exception;
        void modelFinished(ModelResult result, boolean custom);
        void authorize(Call call, String originalName) throws Exception;
        ToolResult execute(Call call, int step) throws Exception;
        AutoCloseable step(int step);
        void contextBuilt(long since);
    }

    private static final HookReply PASS = HookReply.newBuilder().setAction(CONTINUE).build();
    private final Services services;
    private final ObjectMapper json;
    private final List<ToolDescriptor> tools;
    private final Set<String> hooks;
    private final String query;
    private final boolean memoryEnabled;
    private final RunContext context;
    private final List<AgentMessage> messages = new ArrayList<>();
    private int step, calls, bytes, dropped;
    private MemoryProposal proposal;
    private final Set<String> toolCallIds = new HashSet<>();

    public AgentLoop(Services services, ObjectMapper json, List<ToolDescriptor> tools, Set<String> hooks,
                     String query, boolean memoryEnabled, RunContext context) {
        this.services = services;
        this.json = json;
        this.tools = List.copyOf(tools);
        this.hooks = Set.copyOf(hooks);
        this.query = query;
        this.memoryEnabled = memoryEnabled;
        this.context = context;
    }

    public Output run(int limit) throws Exception {
        String answer;
        try {
            initialize();
            answer = decide(Math.min(32, limit));
        } catch (Terminate end) {
            answer = end.getMessage();
        }
        answer = finalizeAnswer(answer);
        if (answer.isBlank() || answer.length() > 16000) throw new IllegalArgumentException("最终回答无效");
        var write = MemoryWrite.newBuilder().setQuery(query).setAnswer(answer);
        if (proposal != null) write.setProposal(Proposal.newBuilder().setKey(proposal.key()).setValue(proposal.value()));
        var policy = hook(HookRequest.newBuilder().setBeforeMemoryWrite(write));
        if (policy.getAction() == SKIP) proposal = null;
        if (policy.hasProposal()) {
            var p = policy.getProposal();
            proposal = new MemoryProposal(p.getKey(), p.getValue());
            if (!memoryEnabled || !proposal.validFor(query)) throw new IllegalArgumentException("记忆提案无效");
        }
        return new Output(answer, bytes, dropped, calls, proposal);
    }

    private String finalizeAnswer(String answer) throws Exception {
        // v1 calls this field onRunFinish. No transaction has committed yet.
        var reply = hook(HookRequest.newBuilder().setOnRunFinish(answer));
        return reply.getAction() == MODIFY ? reply.getAnswer() : answer;
    }

    private void initialize() throws Exception {
        var question = Question.newBuilder().setQuery(query);
        var start = hook(HookRequest.newBuilder().setOnRunStart(question));
        var before = hook(HookRequest.newBuilder().setBeforeRecall(question));
        var recall = services.recall(before.hasFacts());
        var facts = before.hasFacts() ? before.getFacts()
                : Facts.newBuilder().putAllValues(recall.facts()).build();
        var after = hook(HookRequest.newBuilder().setAfterRecall(facts));
        if (after.hasFacts()) facts = after.getFacts();
        dropped = recall.dropped();
        messages.addAll(recall.history());
        if (start.hasInstruction()) messages.add(AgentMessage.system(start.getInstruction()));
        if (facts.getValuesCount() > 0)
            messages.add(AgentMessage.system("[长期记忆]\n" + json.writeValueAsString(facts.getValuesMap())));
        messages.add(AgentMessage.user(query));
    }

    private String decide(int limit) throws Exception {
        for (; step < limit; step++) {
            context.remainingMs();
            try (var scope = services.step(step)) {
                var answer = decideStep(limit);
                if (answer != null) return answer;
            }
        }
        throw new IllegalStateException("超过循环或工具上限");
    }

    private String decideStep(int limit) throws Exception {
        long since = System.nanoTime();
        var prepared = prepare();
        services.contextBuilt(since);
        HookReply before = PASS;
        int customBytes = 0;
        if (hooks.contains("beforeLLM")) {
            var input = ModelInput.newBuilder().setMessages(Chat.encode(prepared));
            for (var t : tools) input.addTools(Tool.newBuilder().setName(t.name())
                    .setDescription(t.description()).setSchemaJson(t.parametersJsonSchema()));
            var modelInput = input.build();
            customBytes = modelInput.getSerializedSize();
            before = hook(HookRequest.newBuilder().setBeforeLlm(modelInput));
        }
        if (before.hasMessages()) prepared = Chat.decode(before.getMessages());
        context.remainingMs();
        var inference = before.hasModel() ? new Inference(before.getModel(),customBytes,0)
                : services.infer(prepared, tools);
        bytes += inference.bytes();
        dropped += inference.dropped();
        var result = inference.model();
        HookContract.validateModel(result);
        services.modelFinished(result, before.hasModel());
        var after = hook(HookRequest.newBuilder().setAfterLlm(result));
        if (after.hasModel()) result = after.getModel();
        if (result.getToolCallsCount() == 0) return result.getContent();
        if (step + 1 >= limit || calls + result.getToolCallsCount() > 64)
            throw new IllegalStateException("超过循环或工具上限");
        var batch = new ArrayList<Call>();
        for (var call : result.getToolCallsList()) {
            if (!toolCallIds.add(call.getId())) throw new IllegalArgumentException("本轮工具调用 ID 重复");
            services.authorize(call, call.getName());
            var change = hook(HookRequest.newBuilder().setBeforeTool(call));
            var selected = change.hasCall() ? change.getCall() : call;
            if (change.hasCall()) services.authorize(selected, call.getName());
            batch.add(selected);
        }
        messages.add(AgentMessage.assistantToolCalls(result.getContent(), batch.stream().map(Chat::decode).toList()));
        for (var call : batch) {
            context.remainingMs();
            var observation = services.execute(call, step);
            calls++;
            if (observation.proposal() != null) proposal = observation.proposal();
            var response = hook(HookRequest.newBuilder().setAfterTool(Observation.newBuilder()
                    .setCall(call).setContent(observation.content())));
            messages.add(AgentMessage.toolResult(call.getId(), call.getName(),
                    response.hasToolResult() ? response.getToolResult() : observation.content()));
        }
        return null;
    }

    private List<AgentMessage> prepare() throws Exception {
        if (!hooks.contains("buildContext")) return messages;
        var built = hook(HookRequest.newBuilder().setBuildContext(Chat.encode(messages)));
        return built.hasMessages() ? Chat.decode(built.getMessages()) : messages;
    }

    private HookReply hook(HookRequest.Builder builder) throws Exception {
        context.remainingMs();
        var input = builder.build();
        if (!hooks.contains(HookContract.name(input))) return PASS;
        var reply = services.invoke(input, step);
        if (reply.getAction() == TERMINATE) throw new Terminate(reply.getAnswer());
        return reply;
    }

    private static final class Terminate extends Exception {
        Terminate(String answer) { super(answer); }
    }
}
