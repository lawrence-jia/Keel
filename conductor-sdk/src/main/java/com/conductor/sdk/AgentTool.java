package com.conductor.sdk;

/**
 * Contract for business-implemented local Agent tools or MCP-provided tools.
 */
public interface AgentTool {
    String name();

    String description();

    String parametersJsonSchema();

    String execute(ToolContext ctx, String argumentsJson) throws Exception;
}
