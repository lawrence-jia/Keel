package com.keel;

import com.keel.client.HookService;
import com.keel.client.KeelHooks;
import com.keel.hook.ExecutionContext;
import com.keel.hook.HooksGrpc;
import com.keel.hook.Probe;
import com.keel.runtime.RunContext;
import io.grpc.Channel;
import io.grpc.Metadata;
import io.grpc.stub.MetadataUtils;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import org.springframework.stereotype.Component;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeoutException;

@Component
record HookProxyFactory(HookChannels channels) {
    KeelHooks.Binding connect(InetSocketAddress service, String token, RunContext run) throws TimeoutException {
        var capabilities = channels.use(service, channel -> stub(channel, token, run.ids())
                .describe(Probe.getDefaultInstance()));
        return new KeelHooks.Binding(capabilities, request -> {
            return channels.use(service, channel -> stub(channel, token, run.ids())
                    .invoke(request));
        });
    }

    private static HooksGrpc.HooksBlockingStub stub(Channel channel, String token, ExecutionContext ctx) {
        var headers = new Metadata();
        headers.put(HookService.AUTH, "Bearer " + token);
        headers.put(HookService.AGENT, ctx.getAgentId());
        W3CTraceContextPropagator.getInstance().inject(Context.current(),headers,
                (h,key,value) -> h.put(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER),value));
        return HooksGrpc.newBlockingStub(channel).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }
}
