package com.keel.client;

import com.keel.hook.*;
import com.keel.hook.HookRequest.InputCase;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Stream;
import static com.keel.hook.HookRequest.InputCase.*;

/** An application-scoped index. Handlers must not retain request state. */
public final class KeelHooks {
    @FunctionalInterface
    public interface Invoker {
        HookReply invoke(HookRequest input) throws Exception;
    }

    public record Binding(Capabilities capabilities, Invoker invoker) {}

    private final Map<String, Binding> agents;

    public static KeelHooks discover(String defaultAgent, Hook<?>... hooks) {
        return new KeelHooks(defaultAgent, List.of(hooks));
    }

    @SuppressWarnings("deprecation")
    KeelHooks(String defaultAgent, List<Hook<?>> beans) {
        var implementations = new ArrayList<>(beans);
        ServiceLoader.load(OnRunFinishHook.class).forEach(implementations::add);
        var index = new Index(defaultAgent, implementations);
        if (defaultAgent != null && !defaultAgent.isBlank()) index.agents.put(defaultAgent, new Handlers());
        index.add(OnRunStartHook.class, ON_RUN_START, HookRequest::getOnRunStart);
        index.add(BeforeRecallHook.class, BEFORE_RECALL, HookRequest::getBeforeRecall);
        index.add(AfterRecallHook.class, AFTER_RECALL, HookRequest::getAfterRecall);
        index.add(BuildContextHook.class, BUILD_CONTEXT, HookRequest::getBuildContext);
        index.add(BeforeLLMHook.class, BEFORE_LLM, HookRequest::getBeforeLlm);
        index.add(AfterLLMHook.class, AFTER_LLM, HookRequest::getAfterLlm);
        index.add(BeforeToolHook.class, BEFORE_TOOL, HookRequest::getBeforeTool);
        index.add(ExecuteToolHook.class, EXECUTE_TOOL, HookRequest::getExecuteTool);
        index.add(AfterToolHook.class, AFTER_TOOL, HookRequest::getAfterTool);
        index.add(FinalizeAnswerHook.class, ON_RUN_FINISH, HookRequest::getOnRunFinish);
        index.add(BeforeMemoryWriteHook.class, BEFORE_MEMORY_WRITE, HookRequest::getBeforeMemoryWrite);
        var bindings = new HashMap<String,Binding>();
        index.agents.forEach((id, handlers) -> bindings.put(id, handlers.bind()));
        agents = Map.copyOf(bindings);
    }

    public Binding find(String agentId) { return agents.get(agentId); }

    private record Index(String defaultAgent, List<Hook<?>> beans, Map<String,Handlers> agents) {
        Index(String defaultAgent, List<Hook<?>> beans) { this(defaultAgent, beans, new HashMap<>()); }

        <T, H extends Hook<T>> void add(Class<H> type, InputCase stage, Function<HookRequest,T> read) {
            var spring = beans.stream().filter(type::isInstance).map(type::cast);
            var spi = ServiceLoader.load(type).stream().map(ServiceLoader.Provider::get);
            Stream.concat(spring, spi).forEach(hook -> {
                String id = hook.agentId().isBlank() ? defaultAgent : hook.agentId();
                if (id == null || id.isBlank()) throw new IllegalArgumentException("Missing agentId for " + type.getName());
                var handlers = agents.computeIfAbsent(id, key -> new Handlers());
                Invoker fn = req -> hook.execute(req.getContext(), read.apply(req));
                if (hook instanceof ExecuteToolHook tool && stage == EXECUTE_TOOL) {
                    if (tool.name() == null || tool.name().isBlank() || handlers.tools.putIfAbsent(tool.name(), fn) != null)
                        throw new IllegalArgumentException("Invalid or duplicate tool for " + id);
                } else if (handlers.stages.putIfAbsent(stage, fn) != null) {
                    throw new IllegalArgumentException("Duplicate " + stage + " for " + id);
                }
            });
        }
    }

    private static final class Handlers {
        final Map<InputCase,Invoker> stages = new EnumMap<>(InputCase.class);
        final Map<String,Invoker> tools = new TreeMap<>();

        Binding bind() {
            if (!tools.isEmpty()) stages.put(EXECUTE_TOOL, req -> tools.get(req.getExecuteTool().getName()).invoke(req));
            var capabilities = Capabilities.newBuilder().setContractVersion("v1").addAllTools(tools.keySet());
            for (var stage : stages.keySet())
                capabilities.addHooks(HookRequest.getDescriptor().findFieldByNumber(stage.getNumber()).getJsonName());
            return new Binding(capabilities.build(), req -> {
                var handler = stages.get(req.getInputCase());
                if (handler == null || req.hasExecuteTool() && !tools.containsKey(req.getExecuteTool().getName()))
                    throw new IllegalArgumentException("Unknown hook or tool");
                return handler.invoke(req);
            });
        }
    }

    /** Supplies instructions and tools for this run only. */
    public static HookReply start(String instruction, Tool... tools) {
        var reply = HookReply.newBuilder().setAction(Action.MODIFY).addAllTools(List.of(tools));
        if (!instruction.isBlank()) reply.setInstruction(instruction);
        return tools.length == 0 && instruction.isBlank() ? proceed() : reply.build();
    }

    public static Tool builtin(String name) {
        return Tool.newBuilder().setName(name).build();
    }

    public static Tool tool(String name, String description, String schemaJson) {
        return Tool.newBuilder().setName(name).setDescription(description).setSchemaJson(schemaJson).build();
    }

    /** Only for independent, thread-safe department tools, including repeated calls of the same name. */
    public static Tool parallelTool(String name, String description, String schemaJson) {
        return tool(name,description,schemaJson).toBuilder().setParallelSafe(true).build();
    }

    public static HookReply proceed() { return HookReply.newBuilder().setAction(Action.CONTINUE).build(); }
    public static HookReply model(ModelResult result) {
        return HookReply.newBuilder().setAction(Action.SKIP).setModel(result).build();
    }
    public static HookReply answer(String text) { return model(ModelResult.newBuilder().setContent(text).build()); }
    public static HookReply toolResult(String text) {
        return HookReply.newBuilder().setAction(Action.SKIP).setToolResult(text).build();
    }
}
