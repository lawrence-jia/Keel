package com.keel;

import com.keel.api.ToolDescriptor;
import com.keel.api.AgentMessage;
import com.keel.api.AgentMessage.ToolCall;

import java.time.Duration;
import java.util.List;

/**
 * Abstraction over OpenAI-compatible Chat Completions models supporting tool calls.
 */
public interface LlmClient {
    default boolean configured() { return true; }
    record LlmReply(String content, List<ToolCall> toolCalls, long inputTokens, long outputTokens) {
        public LlmReply(String content, List<ToolCall> toolCalls) { this(content, toolCalls, 0, 0); }
    }

    LlmReply complete(List<AgentMessage> messages, List<ToolDescriptor> tools, Duration timeout) throws Exception;
}
