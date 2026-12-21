package com.keel;

import com.keel.api.ToolDescriptor;
import com.keel.api.AgentMessage;
import com.keel.api.AgentMessage.ToolCall;

import java.util.List;
import java.util.function.Consumer;

/**
 * Abstraction over OpenAI-compatible Chat Completions models supporting tool calls.
 */
public interface LlmClient {
    default boolean configured() { return true; }
    record LlmReply(String content, List<ToolCall> toolCalls, long inputTokens, long outputTokens) {
        public LlmReply(String content, List<ToolCall> toolCalls) { this(content, toolCalls, 0, 0); }
    }

    LlmReply complete(List<AgentMessage> messages, List<ToolDescriptor> tools) throws Exception;

    /** Only provisional text. The returned value still goes through the Run's normal commit path. */
    default LlmReply stream(List<AgentMessage> messages, List<ToolDescriptor> tools,
                            Consumer<String> preview) throws Exception {
        return complete(messages,tools);
    }
}
