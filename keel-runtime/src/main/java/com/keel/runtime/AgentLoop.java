package com.keel.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.api.*;
import com.keel.hook.*;
import java.util.*;

import static com.keel.hook.Action.*;

/** One instance per run. Only the loop advances the step or commits a tool result. */
public final class AgentLoop {
    public record Answer(String text, int inputBytes, int dropped, int toolCalls, Proposal proposal, List<Observation> exchanges) {}
    public record Recall(List<AgentMessage> history, Map<String,String> facts, int dropped) {}
    public record Inference(ModelResult model, int bytes, int dropped) {}
    public interface Services {
        HookReply invoke(HookRequest input, int step) throws Exception;
        List<ToolDescriptor> tools(List<Tool> requested) throws Exception;
        Recall recall(boolean includeFacts);
        Proposal proposal();
        Inference infer(List<AgentMessage> messages, List<ToolDescriptor> tools) throws Exception;
        void modelFinished(ModelResult result, boolean custom);
        void authorize(Call call, String originalName) throws Exception;
        String execute(Call call, int step) throws Exception;
        AutoCloseable step(int step);
        void contextBuilt(long since);
    }

    private static final int STEP_LIMIT = 4;
    private static final HookReply PASS = HookReply.newBuilder().setAction(CONTINUE).build();
    private final Services services;
    private final ObjectMapper json;
    private List<ToolDescriptor> tools;
    private final Set<String> hooks;
    private List<Tool> hookTools;
    private final String query;
    private final RunContext context;
    private final List<AgentMessage> messages = new ArrayList<>();
    private final List<Observation> exchanges = new ArrayList<>();
    private int step, calls, bytes, dropped;
    private final Set<String> toolCallIds = new HashSet<>();

    public AgentLoop(Services services, ObjectMapper json, Set<String> hooks,
                     String query, RunContext context) {
        this.services = services;
        this.json = json;
        this.hooks = Set.copyOf(hooks);
        this.query = query;
        this.context = context;
    }

    public Answer run() throws Exception {
        String answer;
        try {
            initialize();
            answer = decide();
        } catch (Terminate end) {
            answer = end.getMessage();
        }
        answer = finalizeAnswer(answer);
        if (answer.isBlank() || answer.length() > 16000) throw new IllegalArgumentException("最终回答无效");
        var proposal = services.proposal();
        if (hooks.contains("beforeMemoryWrite")) {
            var write = MemoryWrite.newBuilder().setQuery(query).setAnswer(answer);
            if (proposal != null) write.setProposal(proposal);
            var reply = hook(HookRequest.newBuilder().setBeforeMemoryWrite(write));
            if (reply.getDiscardProposal()) proposal = null;
            if (reply.hasProposal()) proposal = reply.getProposal();
        }
        return new Answer(answer, bytes, dropped, calls, proposal, List.copyOf(exchanges));
    }

    private String finalizeAnswer(String answer) throws Exception {
        // v1 calls this field onRunFinish. No transaction has committed yet.
        var reply = hook(HookRequest.newBuilder().setOnRunFinish(answer));
        return reply.getAction() == MODIFY ? reply.getAnswer() : answer;
    }

    private void initialize() throws Exception {
        var question = Question.newBuilder().setQuery(query);
        var start = hook(HookRequest.newBuilder().setOnRunStart(question));
        tools = services.tools(start.getToolsList());
        hookTools = hooks.contains("beforeLLM") ? tools.stream()
                .map(t -> Tool.newBuilder().setName(t.name()).setDescription(t.description())
                        .setSchemaJson(t.parametersJsonSchema()).build()).toList() : List.of();
        var before = hook(HookRequest.newBuilder().setBeforeRecall(question));
        var recall = services.recall(!before.hasFacts());
        var facts = before.hasFacts() ? before.getFacts() : Facts.newBuilder().putAllValues(recall.facts()).build();
        var after = hook(HookRequest.newBuilder().setAfterRecall(facts));
        if (after.hasFacts()) facts = after.getFacts();
        dropped = recall.dropped();
        if (start.hasInstruction()) messages.add(AgentMessage.system(start.getInstruction()));
        messages.addAll(recall.history());
        if (facts.getValuesCount() > 0)
            messages.add(AgentMessage.system("[长期记忆]\n" + json.writeValueAsString(facts.getValuesMap())));
        messages.add(AgentMessage.user(query));
    }

    private String decide() throws Exception {
        for (; step < STEP_LIMIT; step++) {
            context.remainingMs();
            try (var scope = services.step(step)) {
                var answer = decideStep();
                if (answer != null) return answer;
            }
        }
        throw new IllegalStateException("超过循环或工具上限");
    }

    private String decideStep() throws Exception {
        long since = System.nanoTime();
        var prepared = prepare();
        services.contextBuilt(since);
        HookReply before = PASS;
        int customBytes = 0;
        if (hooks.contains("beforeLLM")) {
            var modelInput = ModelInput.newBuilder().setMessages(Chat.encode(prepared)).addAllTools(hookTools).build();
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
        if (step + 1 >= STEP_LIMIT || calls + result.getToolCallsCount() > 64)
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
            var response = hook(HookRequest.newBuilder().setAfterTool(Observation.newBuilder()
                    .setCall(call).setContent(observation)));
            String content = response.hasToolResult() ? response.getToolResult() : observation;
            exchanges.add(Observation.newBuilder().setCall(call).setContent(content).build());
            messages.add(AgentMessage.toolResult(call.getId(), call.getName(), content));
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
