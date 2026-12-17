package com.keel.client;

import com.keel.protocol.*;
import io.grpc.*;
import io.grpc.stub.MetadataUtils;
import java.util.Iterator;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Reuse one channel. The caller owns channels supplied via the public constructor. */
public final class KeelClient implements AutoCloseable {
    private final Channel channel;
    private final String token;
    private final boolean owned;

    public KeelClient(Channel channel, String token) { this(channel, token, false); }

    public static KeelClient local(int port, String token) {
        return new KeelClient(ManagedChannelBuilder.forAddress("127.0.0.1", port).usePlaintext().build(), token, true);
    }

    private KeelClient(Channel channel, String token, boolean owned) {
        this.channel = channel;
        this.token = token;
        this.owned = owned;
    }

    public Iterator<QueryEvent> query(String userId, String agentId, String sessionId, String query) {
        return query(userId, agentId, sessionId, query, UUID.randomUUID().toString());
    }

    /** Pass the same request ID only when retrying the same logical submission. */
    public Iterator<QueryEvent> query(String userId, String agentId, String sessionId, String query, String requestId) {
        return stub(requestId).withDeadlineAfter(55, TimeUnit.SECONDS)
                .query(QueryRequest.newBuilder().setUserId(userId).setAgentId(agentId)
                        .setSessionId(sessionId).setQuery(query).build());
    }

    public String createSession(String userId, String agentId) {
        return stub(null).withDeadlineAfter(5, TimeUnit.SECONDS)
                .createSession(CreateSessionRequest.newBuilder().setUserId(userId).setAgentId(agentId).build())
                .getSessionId();
    }

    private KeelGrpc.KeelBlockingStub stub(String requestId) {
        Metadata headers = new Metadata();
        headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + token);
        if (requestId != null) headers.put(Metadata.Key.of("x-request-id", Metadata.ASCII_STRING_MARSHALLER), requestId);
        return KeelGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    @Override public void close() {
        if (owned) ((ManagedChannel) channel).shutdownNow();
    }
}
