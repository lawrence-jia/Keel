package com.conductor;

import com.conductor.protocol.ToolDescriptor;
import com.conductor.sdk.AgentMessage;
import com.conductor.sdk.AgentMessage.ToolCall;

import java.time.Duration;
import java.util.List;

/**
 * Abstraction over OpenAI-compatible Chat Completions models supporting tool calls.
 */
public interface LlmClient {
    record LlmReply(String content, List<ToolCall> toolCalls) {}

    LlmReply complete(List<AgentMessage> messages, List<ToolDescriptor> tools, Duration timeout) throws Exception;
}
