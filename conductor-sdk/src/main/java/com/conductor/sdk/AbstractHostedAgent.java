package com.conductor.sdk;

import java.util.List;

/**
 * Abstract Serverless Agent base class extended by business services.
 * Conductor hosts the ReAct execution loop while delegating {@code messages} customization,
 * local tools, and MCP declarations to concrete subclasses.
 */
public abstract class AbstractHostedAgent {
    public abstract String agentId();

    public abstract String name();

    public String description() {
        return "";
    }

    public abstract String systemPrompt();

    public int maxToolSteps() {
        return 4;
    }

    public boolean enableMemoryProposals() {
        return true;
    }

    public List<AgentTool> tools() {
        return List.of();
    }

    public List<McpSubscription> mcpSubscriptions() {
        return List.of();
    }

    /** Override independently. Storage, authorization and resource limits remain with the host. */
    public MemoryPolicy memory() { return MemoryPolicy.DEFAULT; }

    public List<Skill> skills() { return List.of(); }

    /** The returned view is sent to this model call only. */
    public List<AgentMessage> context(AgentTurnContext ctx, List<AgentMessage> messages) {
        return messages;
    }

    /** Return a tool request or a final answer to skip inference on this step. */
    public java.util.Optional<AgentMessage> nextStep(AgentTurnContext ctx, List<AgentMessage> messages) {
        return java.util.Optional.empty();
    }

    public java.util.Optional<AgentModel> model() { return java.util.Optional.empty(); }

    public AgentMessage afterModel(AgentTurnContext ctx, AgentMessage decision) { return decision; }

    public void onSessionStart(AgentTurnContext ctx, MessageOperations messages) {}

    public void beforeModel(AgentTurnContext ctx, MessageOperations messages) {}

    public void afterTool(AgentTurnContext ctx, MessageOperations messages) {}

    public void onFinish(AgentTurnContext ctx, MessageOperations messages) {}
}
