package com.keel;

import com.keel.client.KeelHooks;
import com.keel.hook.*;
import com.keel.runtime.HookContract;
import io.grpc.ManagedChannel;

import java.util.Set;
import java.util.concurrent.TimeoutException;

/** One immutable binding per run. Local calls and RPC replies follow the same contract. */
record HookInvoker(KeelHooks.Binding binding, ManagedChannel channel) implements AutoCloseable {
    static HookInvoker empty() {
        return new HookInvoker(new KeelHooks.Binding(Capabilities.getDefaultInstance(),
                input -> { throw new IllegalStateException("No Hook configured"); }), null);
    }

    Set<String> stages() { return Set.copyOf(binding.capabilities().getHooksList()); }

    HookReply invoke(ExecutionContext context, HookRequest request, long deadline, Telemetry.Run trace)
            throws TimeoutException {
        String name = HookContract.name(request);
        long start = System.nanoTime();
        long remaining = deadline - System.currentTimeMillis();
        if (remaining <= 0 || Thread.currentThread().isInterrupted()) throw new TimeoutException();
        var input = request.toBuilder().setContext(context.toBuilder().setRemainingMs(remaining)).build();
        try {
            var reply = binding.invoker().invoke(input);
            HookContract.validate(input, reply);
            trace.hook(name, context.getServiceVersion(), reply.getAction().name(), start);
            return reply;
        } catch (Exception e) {
            throw HookFinder.failure(name, context, trace, start, e);
        }
    }

    @Override public void close() {
        if (channel != null) channel.shutdownNow();
    }
}
