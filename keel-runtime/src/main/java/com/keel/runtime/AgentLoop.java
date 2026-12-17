package com.keel.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.api.*;
import com.keel.api.MemoryContextEngine.MemoryProposal;
import com.keel.hook.*;
import java.util.*;
import java.util.concurrent.TimeoutException;

import static com.keel.hook.Action.*;

/** One instance per run. Only the loop advances the step or commits a tool result. */
public final class AgentLoop {
    public record Output(String answer, List<AgentMessage> messages, int bytes,
                         int dropped, int calls, MemoryProposal proposal) {}
    public record Recall(List<AgentMessage> history, Map<String,String> facts, int dropped) {}
    public record ToolResult(String content, MemoryProposal proposal) {}
    public interface Services {
        HookReply invoke(HookRequest input, int step) throws Exception;
        Recall recall(boolean skipFacts);
        ModelResult infer(List<AgentMessage> messages, List<ToolDescriptor> tools) throws Exception;
        void modelFinished(ModelResult result, boolean custom);
        void authorize(Call call, String originalName) throws Exception;
        ToolResult execute(Call call, int step) throws Exception;
        void step(int step);
        void contextBuilt(long since);
    }

    private static final HookReply PASS = HookReply.newBuilder().setAction(CONTINUE).build();
    private final Services services;
    private final ObjectMapper json;
    private final List<ToolDescriptor> tools;
    private final Set<String> hooks;
    private final String query;
    private final boolean memoryEnabled;
    private final int inputLimit;
    private final long deadline;
    private final List<AgentMessage> messages = new ArrayList<>();
    private int step, calls, bytes, dropped, currentBytes;
    private MemoryProposal proposal;
    private final Set<String> toolCallIds = new HashSet<>();

    public AgentLoop(Services services, ObjectMapper json, List<ToolDescriptor> tools, Set<String> hooks,
                     String query, boolean memoryEnabled, int inputLimit, long deadline) {
        this.services = services;
        this.json = json;
        this.tools = tools;
        this.hooks = Set.copyOf(hooks);
        this.query = query;
        this.memoryEnabled = memoryEnabled;
        this.inputLimit = inputLimit;
        this.deadline = deadline;
    }

    public Output run(int limit) throws Exception {
        String answer;
        try {
            initialize();
            answer = decide(Math.min(32, limit));
        } catch (Terminate end) {
            answer = end.getMessage();
        }
        var finish = hook(HookRequest.newBuilder().setOnRunFinish(answer));
        if (finish.getAction() == MODIFY) answer = finish.getAnswer();
        if (answer.isBlank() || answer.length() > 16000) throw new IllegalArgumentException("最终回答无效");
        messages.add(AgentMessage.assistant(answer));
        var write = MemoryWrite.newBuilder().setQuery(query).setAnswer(answer);
        if (proposal != null) write.setProposal(Proposal.newBuilder().setKey(proposal.key()).setValue(proposal.value()));
        var policy = hook(HookRequest.newBuilder().setBeforeMemoryWrite(write));
        if (policy.getAction() == SKIP) proposal = null;
        if (policy.hasProposal()) {
            var p = policy.getProposal();
            if (!memoryEnabled || p.getKey().isBlank() || p.getValue().isBlank() || !query.contains(p.getKey())
                    || !query.contains(p.getValue()) || p.getKey().length() > 100 || p.getValue().length() > 500)
                throw new IllegalArgumentException("记忆提案无效");
            proposal = new MemoryProposal(p.getKey(), p.getValue());
        }
        return new Output(answer, List.copyOf(messages), bytes, dropped, calls, proposal);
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
            check();
            services.step(step);
            long since = System.nanoTime();
            var prepared = prepare();
            services.contextBuilt(since);
            HookReply before = PASS;
            if (hooks.contains("beforeLLM")) {
                var input = ModelInput.newBuilder().setMessages(Chat.encode(prepared));
                for (var t : tools) input.addTools(Tool.newBuilder().setName(t.name())
                        .setDescription(t.description()).setSchemaJson(t.parametersJsonSchema()));
                before = hook(HookRequest.newBuilder().setBeforeLlm(input));
            }
            if (before.hasMessages()) prepared = fit(Chat.decode(before.getMessages()));
            bytes += currentBytes;
            check();
            var result = before.hasModel() ? before.getModel() : services.infer(prepared, tools);
            HookContract.validateModel(result);
            services.modelFinished(result, before.hasModel());
            var after = hook(HookRequest.newBuilder().setAfterLlm(result));
            if (after.hasModel()) result = after.getModel();
            if (result.getToolCallsCount() == 0) return result.getContent();
            if (step + 1 >= limit || calls + result.getToolCallsCount() > 64) break;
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
                check();
                var observation = services.execute(call, step);
                calls++;
                if (observation.proposal() != null) proposal = observation.proposal();
                var response = hook(HookRequest.newBuilder().setAfterTool(Observation.newBuilder()
                        .setCall(call).setContent(observation.content())));
                messages.add(AgentMessage.toolResult(call.getId(), call.getName(),
                        response.hasToolResult() ? response.getToolResult() : observation.content()));
            }
        }
        throw new IllegalStateException("超过循环或工具上限");
    }

    private List<AgentMessage> prepare() throws Exception {
        if (!hooks.contains("buildContext")) return fit(messages);
        var built = hook(HookRequest.newBuilder().setBuildContext(Chat.encode(messages)));
        return fit(built.hasMessages() ? Chat.decode(built.getMessages()) : messages);
    }

    private List<AgentMessage> fit(List<AgentMessage> input) throws Exception {
        var budget = ModelBudget.fit(json, input, tools, inputLimit);
        currentBytes = budget.bytes();
        dropped += input.size() - budget.messages().size();
        return budget.messages();
    }

    private HookReply hook(HookRequest.Builder builder) throws Exception {
        check();
        var input = builder.build();
        if (!hooks.contains(HookContract.name(input))) return PASS;
        var reply = services.invoke(input, step);
        if (reply.getAction() == TERMINATE) throw new Terminate(reply.getAnswer());
        return reply;
    }

    private void check() throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (System.currentTimeMillis() >= deadline) throw new TimeoutException();
    }

    private static final class Terminate extends Exception {
        Terminate(String answer) { super(answer); }
    }
}
