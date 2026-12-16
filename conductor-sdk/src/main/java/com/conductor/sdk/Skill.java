package com.conductor.sdk;

/** Reusable instructions or message transformations, applied in declaration order. */
@FunctionalInterface
public interface Skill {
    default boolean applies(AgentTurnContext ctx) { return true; }
    void apply(AgentTurnContext ctx, MessageOperations messages);
}
