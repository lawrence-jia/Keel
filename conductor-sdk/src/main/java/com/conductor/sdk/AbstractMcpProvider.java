package com.conductor.sdk;

import java.util.List;

/**
 * Abstract contract for business backends publishing reusable MCP tool providers onto Conductor.
 */
public abstract class AbstractMcpProvider {
    public abstract String mcpCode();

    public abstract String name();

    public String description() {
        return "";
    }

    public abstract List<AgentTool> tools();

    /**
     * Center-side per-call authorization hook executed before any tool in this MCP runs.
     * Subclasses should verify {@code ctx.agentId()} and {@code ctx.userId()} / {@code ctx.userToken()}.
     */
    public void verifyCaller(ToolContext ctx) throws SecurityException {
        if (ctx.agentId() == null || ctx.agentId().isBlank()) {
            throw new SecurityException("Missing caller agentId");
        }
    }
}
