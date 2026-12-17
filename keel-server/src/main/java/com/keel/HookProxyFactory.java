package com.keel;

import com.keel.client.HookService;
import com.keel.client.KeelHooks;
import com.keel.hook.ExecutionContext;
import com.keel.hook.HooksGrpc;
import com.keel.hook.Probe;
import com.keel.runtime.RunContext;
import io.grpc.Channel;
import io.grpc.Deadline;
import io.grpc.Metadata;
import io.grpc.stub.MetadataUtils;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import org.springframework.stereotype.Component;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeoutException;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

@Component
record HookProxyFactory(HookChannels channels) {
    KeelHooks.Binding connect(InetSocketAddress service, String token, RunContext run) throws TimeoutException {
        var discovery = Deadline.after(Math.min(run.remainingMs(), 3000), MILLISECONDS);
        var capabilities = channels.use(service, channel -> stub(channel, token, run.ids())
                .withDeadline(discovery).describe(Probe.getDefaultInstance()));
        return new KeelHooks.Binding(capabilities, request -> {
            var deadline = Deadline.after(run.remainingMs(), MILLISECONDS);
            return channels.use(service, channel -> stub(channel, token, run.ids())
                    .withDeadline(deadline).invoke(request));
        });
    }

    private static HooksGrpc.HooksBlockingStub stub(Channel channel, String token, ExecutionContext ctx) {
        var headers = new Metadata();
        headers.put(HookService.AUTH, "Bearer " + token);
        headers.put(HookService.AGENT, ctx.getAgentId());
        headers.put(HookService.VERSION, ctx.getServiceVersion());
        W3CTraceContextPropagator.getInstance().inject(Context.current(),headers,
                (h,key,value) -> h.put(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER),value));
        return HooksGrpc.newBlockingStub(channel).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }
}
