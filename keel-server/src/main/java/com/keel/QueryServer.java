package com.keel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.protocol.*;
import io.grpc.*;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;
import java.net.InetSocketAddress;
import java.io.IOException;

@Component
final class QueryServer extends KeelGrpc.KeelImplBase implements ServerInterceptor {
    private static final Context.Key<ServiceAccess.Caller> CALLER = Context.key("caller");
    private static final Context.Key<String> REQUEST = Context.key("request");
    private final AgentStreamService streams;
    private final ServiceAccess access;
    private final ObjectMapper json;

    QueryServer(AgentStreamService streams, ServiceAccess access, ObjectMapper json) {
        this.streams = streams;
        this.access = access;
        this.json = json;
    }

    @Bean(destroyMethod = "shutdownNow")
    Server queryRpc(@Value("${keel.grpc-port}") int port,
                    @Value("${keel.grpc-bind}") String host, @Value("${keel.grpc-cert}") String cert,
                    @Value("${keel.grpc-key}") String key) throws IOException {
        var address = new InetSocketAddress(host, port);
        var builder = NettyServerBuilder.forAddress(address);
        if (!cert.isBlank() && !key.isBlank())
            builder.useTransportSecurity(new java.io.File(cert), new java.io.File(key));
        else if (!cert.isBlank() || !key.isBlank() || !"127.0.0.1".equals(host))
            throw new IllegalArgumentException("非本机 gRPC 必须配置 TLS 证书和私钥");
        return builder.addService(ServerInterceptors.intercept(this, this))
                .build().start();
    }

    @Override public <I,O> ServerCall.Listener<I> interceptCall(ServerCall<I,O> call, Metadata headers,
                                                               ServerCallHandler<I,O> next) {
        var token = headers.get(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER));
        var request = headers.get(Metadata.Key.of("x-request-id", Metadata.ASCII_STRING_MARSHALLER));
        try {
            var ctx = Context.current().withValues(CALLER, access.authenticate(token), REQUEST, request);
            return Contexts.interceptCall(ctx, call, headers, next);
        } catch (GlobalErrors.UnauthorizedException ex) {
            call.close(Status.UNAUTHENTICATED, new Metadata());
            return new ServerCall.Listener<>() {};
        }
    }

    @Override public void createSession(CreateSessionRequest req, StreamObserver<CreateSessionReply> output) {
        try {
            String id = streams.createSession(CALLER.get(), req.getUserId(), req.getAgentId());
            output.onNext(CreateSessionReply.newBuilder().setSessionId(id).build());
            output.onCompleted();
        } catch (RuntimeException e) {
            reject(output, e);
        }
    }

    @Override public void clearHistory(ClearHistoryRequest req, StreamObserver<ClearHistoryReply> output) {
        try {
            streams.clearHistory(CALLER.get(),req.getUserId(),req.getAgentId(),req.getSessionId());
            output.onNext(ClearHistoryReply.getDefaultInstance());
            output.onCompleted();
        } catch (RuntimeException e) {
            reject(output,e);
        }
    }

    @Override public void cancel(CancelRequest req, StreamObserver<CancelReply> output) {
        try {
            streams.stop(CALLER.get(),req.getRunId());
            output.onNext(CancelReply.getDefaultInstance());
            output.onCompleted();
        } catch (RuntimeException e) {
            reject(output,e);
        }
    }

    @Override public void query(QueryRequest req, StreamObserver<QueryEvent> output) {
        var input = new AgentStreamService.AskInput(req.getUserId(), req.getQuery(), req.getAgentId(), REQUEST.get(), req.getSessionId());
        try {
            streams.startAsk(CALLER.get(), input, new AgentStreamService.Events() {
                boolean closed;
                public synchronized void send(String type, Object data, RunResult result) {
                    if (closed) return;
                    try {
                        var event = QueryEvent.newBuilder().setType(type).setDataJson(json.writeValueAsString(data));
                        if (result != null) event.setResult(result);
                        output.onNext(event.build());
                    } catch (Exception e) {
                        closed = true;
                        output.onError(Status.INTERNAL.asRuntimeException());
                    }
                }
                public synchronized void complete() {
                    if (!closed) {
                        closed = true;
                        output.onCompleted();
                    }
                }
                public void onDisconnect(Runnable action) {
                    ((ServerCallStreamObserver<QueryEvent>)output).setOnCancelHandler(action);
                }
            });
        } catch (RuntimeException e) {
            reject(output, e);
        }
    }

    private static void reject(StreamObserver<?> output, RuntimeException err) {
        if (err instanceof StatusRuntimeException) output.onError(err);
        else if (err instanceof GlobalErrors.ForbiddenException) output.onError(Status.PERMISSION_DENIED.asRuntimeException());
        else if (err instanceof GlobalErrors.BizException e) {
            Status status = switch (e.status().value()) {
                case 403 -> Status.PERMISSION_DENIED;
                case 404 -> Status.NOT_FOUND;
                case 409 -> Status.ALREADY_EXISTS;
                case 429 -> Status.RESOURCE_EXHAUSTED;
                case 503 -> Status.UNAVAILABLE;
                default -> Status.INVALID_ARGUMENT;
            };
            output.onError(status.withDescription(e.getMessage()).asRuntimeException());
        } else output.onError(Status.INTERNAL.asRuntimeException());
    }
}
