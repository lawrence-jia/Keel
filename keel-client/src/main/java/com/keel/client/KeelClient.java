package com.keel.client;

import com.keel.hook.ExecutionContext;
import com.keel.protocol.*;
import io.grpc.*;
import io.grpc.stub.MetadataUtils;
import java.util.Iterator;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Reuse one channel. The caller owns channels supplied via the public constructor. */
public final class KeelClient implements AutoCloseable, MemoryAccess {
    private final KeelGrpc.KeelBlockingStub stub;
    private final ManagedChannel owned;

    public KeelClient(Channel channel, String token) { this(channel, token, false); }

    public static KeelClient local(int port, String token) {
        return new KeelClient(ManagedChannelBuilder.forAddress("127.0.0.1", port).usePlaintext().build(), token, true);
    }

    private KeelClient(Channel channel, String token, boolean owned) {
        this.owned = owned ? (ManagedChannel) channel : null;
        this.stub = KeelGrpc.newBlockingStub(channel).withInterceptors(header("authorization","Bearer " + token));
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

    private static MemoryTarget target(String userId, String agentId, String sessionId) {
        return MemoryTarget.newBuilder().setUserId(userId).setAgentId(agentId).setSessionId(sessionId).build();
    }

    @Override public MemoryPage readMemory(ExecutionContext ctx, MemoryRead options) {
        if (ctx.getRunId().isBlank()) throw new IllegalArgumentException("Missing Run context");
        return stub.withDeadlineAfter(Math.min(5000,ctx.getRemainingMs()),TimeUnit.MILLISECONDS)
                .readMemory(ReadMemoryRequest.newBuilder().setRunId(ctx.getRunId()).setOptions(options)
                        .setTarget(target(ctx.getUserId(),ctx.getAgentId(),ctx.getSessionId())).build());
    }

    public MemoryPage readMemory(String userId, String agentId, String sessionId, MemoryRead options) {
        return unary().readMemory(ReadMemoryRequest.newBuilder()
                .setTarget(target(userId,agentId,sessionId)).setOptions(options).build());
    }

    public MemoryPage putFact(String userId, String agentId, String sessionId, long revision, String key, String value) {
        return unary().changeFact(ChangeFactRequest.newBuilder()
                .setTarget(target(userId,agentId,sessionId)).setExpectedRevision(revision)
                .setKey(key).setValue(value).build());
    }

    public MemoryPage deleteFact(String userId, String agentId, String sessionId, long revision, String key) {
        return unary().changeFact(ChangeFactRequest.newBuilder()
                .setTarget(target(userId,agentId,sessionId)).setExpectedRevision(revision)
                .setKey(key).setDelete(true).build());
    }

    /** Version zero creates a new key. A replacement must carry the current item version. */
    public MemoryPage putItem(String userId, String agentId, String sessionId, MemoryItem item) {
        return changeItem(userId,agentId,sessionId,item,false);
    }

    public MemoryPage deleteItem(String userId, String agentId, String sessionId, ItemKind kind, String key, long version) {
        var item = MemoryItem.newBuilder().setKind(kind).setKey(key).setVersion(version).build();
        return changeItem(userId,agentId,sessionId,item,true);
    }

    private MemoryPage changeItem(String user, String agent, String session, MemoryItem item, boolean delete) {
        return unary().changeItem(ChangeItemRequest.newBuilder()
                .setTarget(target(user,agent,session)).setItem(item).setDelete(delete).build());
    }

    /** Forget short-term context while preserving the transcript and long-term memory. */
    public void clearHistory(String userId, String agentId, String sessionId) {
        unary().clearHistory(ClearHistoryRequest.newBuilder()
                .setUserId(userId).setAgentId(agentId).setSessionId(sessionId).build());
    }

    public void cancel(String runId) {
        unary().cancel(CancelRequest.newBuilder().setRunId(runId).build());
    }

    public Iterator<QueryEvent> query(String userId, String agentId, String sessionId, String query) {
        return query(userId, agentId, sessionId, query, UUID.randomUUID().toString());
    }

    /** Pass the same request ID only when retrying the same logical submission. */
    public Iterator<QueryEvent> query(String userId, String agentId, String sessionId, String query, String requestId) {
        var call = requestId == null ? stub : stub.withInterceptors(header("x-request-id",requestId));
        return call.withDeadlineAfter(55, TimeUnit.SECONDS)
                .query(QueryRequest.newBuilder().setUserId(userId).setAgentId(agentId)
                        .setSessionId(sessionId).setQuery(query).build());
    }

    public String createSession(String userId, String agentId) {
        return unary()
                .createSession(CreateSessionRequest.newBuilder().setUserId(userId).setAgentId(agentId).build())
                .getSessionId();
    }

    private KeelGrpc.KeelBlockingStub unary() {
        return stub.withDeadlineAfter(5,TimeUnit.SECONDS);
    }

    private static ClientInterceptor header(String name, String value) {
        var headers = new Metadata();
        headers.put(Metadata.Key.of(name,Metadata.ASCII_STRING_MARSHALLER),value);
        return MetadataUtils.newAttachHeadersInterceptor(headers);
    }

    @Override public void close() {
        if (owned != null) owned.shutdownNow();
    }
}
