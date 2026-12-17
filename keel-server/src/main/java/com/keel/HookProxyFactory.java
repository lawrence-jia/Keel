package com.keel;

import com.keel.client.HookService;
import com.keel.client.KeelHooks;
import com.keel.hook.ExecutionContext;
import com.keel.hook.HooksGrpc;
import com.keel.hook.Probe;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.stub.MetadataUtils;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeoutException;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

final class HookProxyFactory {
    private HookProxyFactory() {}

    static HookInvoker connect(InetSocketAddress target, String token, ExecutionContext ctx, long deadline)
            throws TimeoutException {
        var builder = ManagedChannelBuilder.forAddress(target.getHostString(), target.getPort()).disableRetry();
        if ("127.0.0.1".equals(target.getHostString())) builder.usePlaintext();
        var headers = new Metadata();
        headers.put(HookService.AUTH, "Bearer " + token);
        headers.put(HookService.AGENT, ctx.getAgentId());
        headers.put(HookService.VERSION, ctx.getServiceVersion());
        var channel = builder.build();
        try {
            var stub = HooksGrpc.newBlockingStub(channel).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) throw new TimeoutException();
            var capabilities = stub.withDeadlineAfter(Math.min(remaining, 3000), MILLISECONDS)
                    .describe(Probe.getDefaultInstance());
            return new HookInvoker(new KeelHooks.Binding(capabilities, request ->
                    stub.withDeadlineAfter(request.getContext().getRemainingMs(), MILLISECONDS).invoke(request)), channel);
        } catch (Exception e) {
            channel.shutdownNow();
            throw e;
        }
    }
}
