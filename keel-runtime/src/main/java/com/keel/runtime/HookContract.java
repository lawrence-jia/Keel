package com.keel.runtime;

import com.keel.hook.*;
import java.util.Set;
import java.util.stream.Collectors;
import static com.keel.hook.HookReply.ResultCase.*;

public final class HookContract {
    private HookContract() {}

    public static final Set<String> NAMES = HookRequest.getDescriptor().getOneofs().get(0).getFields()
            .stream().map(f -> f.getJsonName()).collect(Collectors.toUnmodifiableSet());

    public static String name(HookRequest request) {
        return HookRequest.getDescriptor().findFieldByNumber(request.getInputCase().getNumber()).getJsonName();
    }

    public static void validate(HookRequest request, HookReply reply) {
        var stage = request.getInputCase();
        var result = reply.getResultCase();
        if (reply.getToolsCount() > 0 && (stage != HookRequest.InputCase.ON_RUN_START
                || reply.getAction() != Action.MODIFY)) throw new IllegalArgumentException("只有 onRunStart 可提供工具");
        boolean valid = switch (reply.getAction()) {
            case CONTINUE -> result == RESULT_NOT_SET && stage != HookRequest.InputCase.EXECUTE_TOOL;
            case TERMINATE -> result == ANSWER && !reply.getAnswer().isBlank() && switch (stage) {
                case ON_RUN_START, BEFORE_RECALL, AFTER_RECALL, BUILD_CONTEXT, BEFORE_LLM, AFTER_LLM -> true;
                default -> false;
            };
            case MODIFY -> switch (stage) {
                case ON_RUN_START -> result == INSTRUCTION && !reply.getInstruction().isBlank()
                        || result == RESULT_NOT_SET && reply.getToolsCount() > 0;
                case AFTER_RECALL -> result == FACTS;
                case BUILD_CONTEXT, BEFORE_LLM -> result == MESSAGES && reply.getMessages().getItemsCount() > 0;
                case AFTER_LLM -> result == MODEL;
                case BEFORE_TOOL -> result == CALL && request.getBeforeTool().getId().equals(reply.getCall().getId());
                case AFTER_TOOL -> result == TOOL_RESULT;
                case BEFORE_MEMORY_WRITE -> result == PROPOSAL;
                case ON_RUN_FINISH -> result == ANSWER && !reply.getAnswer().isBlank();
                default -> false;
            };
            case SKIP -> switch (stage) {
                case BEFORE_RECALL -> result == FACTS;
                case BEFORE_LLM -> result == MODEL;
                case EXECUTE_TOOL -> result == TOOL_RESULT;
                case BEFORE_MEMORY_WRITE -> result == DISCARD_PROPOSAL && reply.getDiscardProposal();
                default -> false;
            };
            default -> false;
        };
        if (!valid) throw new IllegalArgumentException("非法 Hook 动作或结果");
        if (result == MODEL) validateModel(reply.getModel());
    }

    public static void validateModel(ModelResult model) {
        if (model.getContent().isBlank() && model.getToolCallsCount() == 0 ||
                model.getUsage().getInputTokens() < 0 || model.getUsage().getOutputTokens() < 0 ||
                model.getToolCallsCount() > 64) throw new IllegalArgumentException("无效模型结果");
        var ids = new java.util.HashSet<String>();
        for (var call : model.getToolCallsList()) {
            if (call.getId().isBlank() || call.getIdBytes().size() > 256 || call.getId().indexOf(0) >= 0
                    || call.getName().isBlank() || call.getArgumentsJson().isBlank()
                    || !ids.add(call.getId())) throw new IllegalArgumentException("工具请求不完整或重复");
        }
    }
}
