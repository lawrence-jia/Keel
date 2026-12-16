package com.keel.sdk;

import com.keel.protocol.ToolDescriptor;
import java.util.List;

@FunctionalInterface
public interface AgentModel {
    AgentMessage complete(AgentTurnContext ctx, List<AgentMessage> input, List<ToolDescriptor> tools) throws Exception;
}
