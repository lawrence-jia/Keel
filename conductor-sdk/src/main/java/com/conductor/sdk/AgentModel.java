package com.conductor.sdk;

import com.conductor.protocol.ToolDescriptor;
import java.util.List;

@FunctionalInterface
public interface AgentModel {
    AgentMessage complete(AgentTurnContext ctx, List<AgentMessage> input, List<ToolDescriptor> tools) throws Exception;
}
