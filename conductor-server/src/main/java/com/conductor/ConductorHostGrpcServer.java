package com.conductor;

import com.conductor.protocol.*;
import io.grpc.*;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.net.InetSocketAddress;

/**
 * Exposes Conductor's gRPC Worker Host server (:9095) for business SDK auto-registration,
 * heartbeats, and proactive {@code messages} inspection/mutation.
 */
@Configuration(proxyBeanMethods = false)
public class ConductorHostGrpcServer extends ConductorHostServiceGrpc.ConductorHostServiceImplBase
        implements ServerInterceptor {
    private static final Metadata.Key<String> SECRET_HEADER =
            Metadata.Key.of("x-worker-secret", Metadata.ASCII_STRING_MARSHALLER);

    private final ServerlessRegistryService registry;
    private static final Context.Key<String> WORKER = Context.key("worker");
    private final WorkerKeys keys;

    ConductorHostGrpcServer(ServerlessRegistryService registry, WorkerKeys keys) {
        this.registry = registry;
        this.keys = keys;
    }

    @Bean(destroyMethod = "shutdownNow")
    Server conductorHostRpc(@Value("${conductor.worker-port:9095}") int port) throws IOException {
        return NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", port))
                .maxInboundMessageSize(4 * 1024 * 1024)
                .intercept(this)
                .addService(this)
                .build()
                .start();
    }

    @Override
    public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
                                                       ServerCallHandler<Q, R> next) {
        var id = headers.get(Metadata.Key.of("x-worker-id", Metadata.ASCII_STRING_MARSHALLER));
        if (!keys.matches(id, headers.get(SECRET_HEADER))) {
            call.close(Status.UNAUTHENTICATED, new Metadata());
            return new ServerCall.Listener<>() {};
        }
        return Contexts.interceptCall(Context.current().withValue(WORKER, id), call, headers, next);
    }

    @Override
    public void registerWorker(RegisterWorkerRequest req, StreamObserver<RegisterWorkerReply> out) {
        if (!WORKER.get().equals(req.getWorkerId())) {
            out.onError(Status.PERMISSION_DENIED.asRuntimeException());
            return;
        }
        try {
            registry.registerWorker(req);
            out.onNext(RegisterWorkerReply.newBuilder()
                    .setAccepted(true)
                    .setServerTimeMs(System.currentTimeMillis())
                    .build());
            out.onCompleted();
        } catch (IllegalArgumentException ex) {
            out.onError(Status.INVALID_ARGUMENT.withDescription(ex.getMessage()).asRuntimeException());
        } catch (Exception ex) {
            out.onError(Status.INTERNAL.withDescription(ex.getMessage() == null ? "register error" : ex.getMessage())
                    .asRuntimeException());
        }
    }

    @Override
    public void heartbeat(HeartbeatRequest req, StreamObserver<HeartbeatReply> out) {
        if (!WORKER.get().equals(req.getWorkerId())) {
            out.onError(Status.PERMISSION_DENIED.asRuntimeException());
            return;
        }
        boolean known = registry.heartbeat(req.getWorkerId());
        out.onNext(HeartbeatReply.newBuilder().setKnown(known).build());
        out.onCompleted();
    }

    @Override
    public void getSessionMessages(SessionMessagesRequest req, StreamObserver<SessionMessagesReply> out) {
        if (!registry.ownsAgent(WORKER.get(), req.getAgentId())) {
            out.onError(Status.PERMISSION_DENIED.asRuntimeException());
            return;
        }
        try {
            out.onNext(registry.getSessionMessagesRpc(req));
            out.onCompleted();
        } catch (StatusRuntimeException ex) {
            out.onError(ex);
        } catch (Exception ex) {
            out.onError(Status.INTERNAL.withDescription(ex.getMessage() == null ? "error" : ex.getMessage())
                    .asRuntimeException());
        }
    }

    @Override
    public void mutateSessionMessages(MutateSessionMessagesRequest req, StreamObserver<SessionMessagesReply> out) {
        if (!registry.ownsAgent(WORKER.get(), req.getAgentId())) {
            out.onError(Status.PERMISSION_DENIED.asRuntimeException());
            return;
        }
        try {
            out.onNext(registry.mutateSessionMessagesRpc(req));
            out.onCompleted();
        } catch (StatusRuntimeException ex) {
            out.onError(ex);
        } catch (Exception ex) {
            out.onError(Status.INTERNAL.withDescription(ex.getMessage() == null ? "error" : ex.getMessage())
                    .asRuntimeException());
        }
    }
}
