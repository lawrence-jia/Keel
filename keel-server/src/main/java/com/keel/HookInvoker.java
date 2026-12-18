package com.keel;

import com.keel.client.KeelHooks;
import com.keel.hook.*;
import com.keel.runtime.HookContract;

import java.util.Set;
import java.util.concurrent.TimeoutException;

/** One immutable binding per run. Local calls and RPC replies follow the same contract. */
record HookInvoker(KeelHooks.Binding binding) {
    static final io.grpc.Context.Key<ExecutionContext> CURRENT = io.grpc.Context.key("keel-hook");
    private static final int MAX_HOOK_BYTES = 4 * 1024 * 1024;

    static HookInvoker empty() {
        return new HookInvoker(new KeelHooks.Binding(Capabilities.getDefaultInstance(),
                input -> { throw new IllegalStateException("No Hook configured"); }));
    }

    Set<String> stages() { return Set.copyOf(binding.capabilities().getHooksList()); }

    HookReply invoke(ExecutionContext context, HookRequest request, Telemetry.Run trace)
            throws TimeoutException {
        String name = request.hasOnRunFinish() ? "finalizeAnswer" : HookContract.name(request);
        long start = System.nanoTime();
        var input = request.toBuilder().setContext(context).build();
        try {
            return trace.call("agent.hook." + name, () -> {
                if (input.getSerializedSize() > MAX_HOOK_BYTES) throw new IllegalArgumentException("Hook 输入过大");
                var reply = io.grpc.Context.current().withValue(CURRENT,context)
                        .call(() -> binding.invoker().invoke(input));
                if (reply.getSerializedSize() > MAX_HOOK_BYTES) throw new IllegalArgumentException("Hook 输出过大");
                HookContract.validate(input, reply);
                trace.hook(name, context.getServiceVersion(), reply.getAction().name(), start);
                return reply;
            });
        } catch (Exception e) {
            throw HookFinder.failure(name, context, trace, start, e);
        }
    }
}
