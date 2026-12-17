package com.keel.client;

import com.keel.hook.ExecutionContext;
import com.keel.hook.HookReply;

/** Override agentId for multi-agent applications. Otherwise the SDK uses keel.hooks.agent-id. */
@FunctionalInterface
public interface Hook<T> {
    HookReply execute(ExecutionContext context, T input) throws Exception;

    default String agentId() { return ""; }
}
