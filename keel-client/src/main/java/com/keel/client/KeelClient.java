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

    public String ask(String userId, String agentId, String sessionId, String query) {
        var result = execute(userId,agentId,sessionId,query);
        if (result.getStatus() != RunStatus.SUCCESS) throw new RunException(result);
        return result.getAnswer();
    }

    public RunResult execute(String userId, String agentId, String sessionId, String query) {
        return execute(userId,agentId,sessionId,query,UUID.randomUUID().toString());
    }

    public RunResult execute(String userId, String agentId, String sessionId, String query, String requestId) {
        var events = query(userId,agentId,sessionId,query,requestId);
        RunResult result = RunResult.getDefaultInstance();
        while (events.hasNext()) result = events.next().getResult();
        return switch (result.getStatus()) {
            case SUCCESS, FAILED, TIMEOUT, CANCELLED -> result;
            default -> throw Status.DATA_LOSS.withDescription("缺少 Keel 运行结果").asRuntimeException();
        };
    }

    public static final class RunException extends RuntimeException {
        private final RunResult result;

        private RunException(RunResult result) {
            super(result.getStatus() + " " + result.getErrorCode() + " " + result.getErrorMessage());
            this.result = result;
        }

        public RunResult result() { return result; }
    }

    /** Forget short-term context while preserving the original transcript and long-term facts. */
    public void clearHistory(String userId, String agentId, String sessionId) {
        stub(null).withDeadlineAfter(5,TimeUnit.SECONDS).clearHistory(ClearHistoryRequest.newBuilder()
                .setUserId(userId).setAgentId(agentId).setSessionId(sessionId).build());
    }

    public void cancel(String runId) {
        stub(null).withDeadlineAfter(5,TimeUnit.SECONDS).cancel(CancelRequest.newBuilder().setRunId(runId).build());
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
