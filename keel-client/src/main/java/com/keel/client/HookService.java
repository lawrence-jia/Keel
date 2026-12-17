package com.keel.client;

import com.keel.hook.*;
import io.grpc.*;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.TextMapGetter;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.MessageDigest;
import static java.nio.charset.StandardCharsets.US_ASCII;

/** Passive gRPC endpoint. The SDK never connects back to a registry. */
public final class HookService extends HooksGrpc.HooksImplBase implements ServerInterceptor, AutoCloseable {
    public static final Metadata.Key<String> AUTH = key("authorization");
    public static final Metadata.Key<String> AGENT = key("x-keel-agent-id");
    public static final Metadata.Key<String> VERSION = key("x-keel-service-version");
    private static final Context.Key<String> TARGET = Context.key("agent");
    private static final Context.Key<Span> PARENT = Context.key("keel-parent");
    private static final TextMapGetter<Metadata> TRACE_HEADERS = new TextMapGetter<>() {
        public Iterable<String> keys(Metadata headers) { return headers.keys(); }
        public String get(Metadata headers, String name) { return headers.get(key(name)); }
    };
    private final KeelHooks hooks;
    private final Server server;
    private final byte[] bearer;
    private final String version;

    private static Metadata.Key<String> key(String name) {
        return Metadata.Key.of(name, Metadata.ASCII_STRING_MARSHALLER);
    }

    public HookService(KeelHooks hooks, int port, String version, String token, File cert, File key) throws IOException {
        if (token == null || !token.matches("[!-~]{32,512}") || version == null || version.isBlank())
            throw new IllegalArgumentException("Invalid service token or version");
        if ((cert == null) != (key == null)) throw new IllegalArgumentException("Incomplete TLS configuration");
        this.hooks = hooks;
        this.version = version;
        bearer = ("Bearer " + token).getBytes(US_ASCII);
        var address = new InetSocketAddress(cert == null ? "127.0.0.1" : "0.0.0.0", port);
        var listener = NettyServerBuilder.forAddress(address).addService(ServerInterceptors.intercept(this, this));
        if (cert != null) listener.useTransportSecurity(cert, key);
        server = listener.build().start();
    }

    public int port() { return server.getPort(); }
    public void awaitTermination() throws InterruptedException { server.awaitTermination(); }
    @Override public void close() { server.shutdownNow(); }

    @Override public <I,O> ServerCall.Listener<I> interceptCall(ServerCall<I,O> call, Metadata headers,
                                                               ServerCallHandler<I,O> next) {
        String header = headers.get(AUTH);
        String agent = headers.get(AGENT);
        Status status;
        if (header == null || !MessageDigest.isEqual(bearer, header.getBytes(US_ASCII))) status = Status.UNAUTHENTICATED;
        else if (!version.equals(headers.get(VERSION))) status = Status.FAILED_PRECONDITION;
        else if (agent == null || hooks.find(agent) == null) status = Status.NOT_FOUND;
        else {
            var parent = W3CTraceContextPropagator.getInstance().extract(
                    io.opentelemetry.context.Context.root(), headers, TRACE_HEADERS);
            var ctx = Context.current().withValues(TARGET, agent, PARENT, Span.fromContext(parent));
            return Contexts.interceptCall(ctx, call, headers, next);
        }
        call.close(status, new Metadata());
        return new ServerCall.Listener<>() {};
    }

    @Override public void describe(Probe probe, StreamObserver<Capabilities> out) {
        out.onNext(hooks.find(TARGET.get()).capabilities());
        out.onCompleted();
    }

    @Override public void invoke(HookRequest request, StreamObserver<HookReply> out) {
        var ctx = request.getContext();
        if (!TARGET.get().equals(ctx.getAgentId()) || !version.equals(ctx.getServiceVersion())) {
            out.onError(Status.PERMISSION_DENIED.asRuntimeException());
            return;
        }
        var parent = Span.current().getSpanContext().isValid() ? Span.current() : PARENT.get();
        try (var scope = parent.makeCurrent()) {
            out.onNext(hooks.find(TARGET.get()).invoker().invoke(request));
            out.onCompleted();
        } catch (Exception e) {
            out.onError(Status.INTERNAL.withDescription("Hook execution failed").asRuntimeException());
        }
    }
}
