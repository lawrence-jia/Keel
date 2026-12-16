package com.conductor.sdk;

import com.conductor.protocol.*;
import io.grpc.*;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * Runtime client embedded in business backends.
 * Hosts a local callback gRPC server for {@link AbstractHostedAgent} hooks and {@link AgentTool} execution,
 * registers agents and {@link AbstractMcpProvider} descriptors with Conductor, maintains heartbeats,
 * and allows business code to proactively inspect or mutate an Agent's session {@code messages}.
 */
public final class ConductorAgentWorker implements AutoCloseable {
    private static final Metadata.Key<String> SECRET_HEADER =
            Metadata.Key.of("x-worker-secret", Metadata.ASCII_STRING_MARSHALLER);

    private final String workerId;
    private final String callbackHost;
    private final int requestedCallbackPort;
    private final byte[] secretBytes;
    private final Map<String, AbstractHostedAgent> agents = new LinkedHashMap<>();
    private final Map<String, AbstractMcpProvider> mcpProviders = new LinkedHashMap<>();
    private final ManagedChannel hostChannel;
    private final ConductorHostServiceGrpc.ConductorHostServiceBlockingStub hostStub;
    private final ScheduledExecutorService heartbeatExecutor;
    private volatile Server callbackServer;
    private volatile int boundPort;

    public ConductorAgentWorker(
            String workerId,
            String conductorHost,
            int conductorPort,
            String workerSecret,
            String callbackHost,
            int callbackPort,
            List<AbstractHostedAgent> agentList,
            List<AbstractMcpProvider> providerList
    ) {
        if (workerId == null || !workerId.matches("[a-z0-9][a-z0-9_-]{1,63}")) {
            throw new IllegalArgumentException("workerId must match [a-z0-9][a-z0-9_-]{1,63}");
        }
        if (workerSecret == null || workerSecret.length() < 16) {
            throw new IllegalArgumentException("workerSecret length must be >= 16");
        }
        this.workerId = workerId;
        this.callbackHost = (callbackHost == null || callbackHost.isBlank()) ? "127.0.0.1" : callbackHost.trim();
        this.requestedCallbackPort = Math.max(0, callbackPort);
        this.secretBytes = workerSecret.getBytes(StandardCharsets.UTF_8);
        if (agentList != null) {
            for (AbstractHostedAgent a : agentList) {
                agents.put(a.agentId(), a);
            }
        }
        if (providerList != null) {
            for (AbstractMcpProvider p : providerList) {
                mcpProviders.put(p.mcpCode(), p);
            }
        }
        this.hostChannel = ManagedChannelBuilder
                .forAddress((conductorHost == null || conductorHost.isBlank()) ? "127.0.0.1" : conductorHost.trim(), conductorPort)
                .usePlaintext()
                .disableRetry()
                .build();
        var headers = new Metadata();
        headers.put(SECRET_HEADER, workerSecret);
        headers.put(Metadata.Key.of("x-worker-id", Metadata.ASCII_STRING_MARSHALLER), workerId);
        this.hostStub = ConductorHostServiceGrpc.newBlockingStub(hostChannel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
        this.heartbeatExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "conductor-worker-" + workerId);
            t.setDaemon(true);
            return t;
        });
    }

    public synchronized void start() throws IOException {
        if (callbackServer != null) return;
        CallbackImpl impl = new CallbackImpl();
        ServerInterceptor authInterceptor = new SecretInterceptor(secretBytes);
        callbackServer = NettyServerBuilder.forAddress(new InetSocketAddress(callbackHost, requestedCallbackPort))
                .maxInboundMessageSize(4 * 1024 * 1024)
                .intercept(authInterceptor)
                .addService(impl)
                .build()
                .start();
        boundPort = callbackServer.getPort();
        registerQuietly();
        heartbeatExecutor.scheduleWithFixedDelay(this::tickHeartbeat, 5, 5, TimeUnit.SECONDS);
    }

    public int callbackPort() {
        return boundPort;
    }

    public String workerId() {
        return workerId;
    }

    public boolean registerNow() {
        if (callbackServer == null) {
            throw new IllegalStateException("Worker not started");
        }
        var req = RegisterWorkerRequest.newBuilder()
                .setWorkerId(workerId)
                .setCallbackHost(callbackHost)
                .setCallbackPort(boundPort);
        for (AbstractHostedAgent agent : agents.values()) {
            var ad = HostedAgentDescriptor.newBuilder()
                    .setAgentId(agent.agentId())
                    .setName(agent.name())
                    .setDescription(nullToEmpty(agent.description()))
                    .setSystemPrompt(nullToEmpty(agent.systemPrompt()))
                    .setMaxToolSteps(Math.max(1, agent.maxToolSteps()))
                    .setEnableMemoryProposals(agent.enableMemoryProposals());
            for (AgentTool tool : agent.tools()) {
                ad.addTools(toDescriptor(tool));
            }
            for (McpSubscription sub : agent.mcpSubscriptions()) {
                ad.addMcpSubscriptions(McpSubscriptionProto.newBuilder()
                        .setMcpCode(sub.mcpCode())
                        .setReason(sub.reason()));
            }
            req.addAgents(ad);
        }
        for (AbstractMcpProvider mcp : mcpProviders.values()) {
            var md = McpProviderDescriptor.newBuilder()
                    .setMcpCode(mcp.mcpCode())
                    .setName(mcp.name())
                    .setDescription(nullToEmpty(mcp.description()));
            for (AgentTool tool : mcp.tools()) {
                md.addTools(toDescriptor(tool));
            }
            req.addMcpProviders(md);
        }
        RegisterWorkerReply reply = hostStub.withDeadlineAfter(5, TimeUnit.SECONDS).registerWorker(req.build());
        return reply.getAccepted();
    }

    public List<AgentMessage> getSessionMessages(String conversationId, String agentId) {
        return ProtoMapper.fromProtoList(readSession(conversationId, agentId).getMessagesList());
    }

    private SessionMessagesReply readSession(String conversationId, String agentId) {
        return hostStub.withDeadlineAfter(5, TimeUnit.SECONDS)
                .getSessionMessages(SessionMessagesRequest.newBuilder()
                        .setConversationId(nullToEmpty(conversationId))
                        .setAgentId(nullToEmpty(agentId))
                        .build());
    }

    public List<AgentMessage> mutateSessionMessages(String conversationId, String agentId, String reason,
                                                    Consumer<MessageOperations> mutator) {
        var version = readSession(conversationId, agentId);
        var current = ProtoMapper.fromProtoList(version.getMessagesList());
        MutableMessageBuffer buffer = new MutableMessageBuffer(current, Map.of());
        if (mutator != null) {
            mutator.accept(buffer);
        }
        SessionMessagesReply updated = hostStub.withDeadlineAfter(5, TimeUnit.SECONDS)
                .mutateSessionMessages(MutateSessionMessagesRequest.newBuilder().setExpectedVersion(version.getVersion())
                        .setConversationId(nullToEmpty(conversationId))
                        .setAgentId(nullToEmpty(agentId))
                        .addAllMessages(ProtoMapper.toProtoList(buffer.snapshot()))
                        .setReason(nullToEmpty(reason))
                        .build());
        return ProtoMapper.fromProtoList(updated.getMessagesList());
    }

    private void registerQuietly() {
        try {
            registerNow();
        } catch (RuntimeException ignored) {
        }
    }

    private void tickHeartbeat() {
        try {
            HeartbeatReply reply = hostStub.withDeadlineAfter(3, TimeUnit.SECONDS)
                    .heartbeat(HeartbeatRequest.newBuilder().setWorkerId(workerId).build());
            if (!reply.getKnown()) {
                registerNow();
            }
        } catch (RuntimeException ignored) {
        }
    }

    private static ToolDescriptor toDescriptor(AgentTool tool) {
        return ToolDescriptor.newBuilder()
                .setName(tool.name())
                .setDescription(nullToEmpty(tool.description()))
                .setParametersJsonSchema(nullToEmpty(tool.parametersJsonSchema()))
                .build();
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    @Override
    public synchronized void close() {
        heartbeatExecutor.shutdownNow();
        if (callbackServer != null) {
            callbackServer.shutdownNow();
            callbackServer = null;
        }
        hostChannel.shutdownNow();
    }

    private static final class SecretInterceptor implements ServerInterceptor {
        private final byte[] secret;

        SecretInterceptor(byte[] secret) {
            this.secret = secret;
        }

        @Override
        public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
                                                           ServerCallHandler<Q, R> next) {
            String key = headers.get(SECRET_HEADER);
            if (key == null || !MessageDigest.isEqual(secret, key.getBytes(StandardCharsets.UTF_8))) {
                call.close(Status.UNAUTHENTICATED, new Metadata());
                return new ServerCall.Listener<>() {};
            }
            return next.startCall(call, headers);
        }
    }

    private final class CallbackImpl extends BusinessWorkerCallbackServiceGrpc.BusinessWorkerCallbackServiceImplBase {
        @Override
        public void invokeLifecycleHook(HookRequest req, StreamObserver<HookReply> out) {
            AbstractHostedAgent agent = agents.get(req.getAgentId());
            if (agent == null) {
                out.onError(Status.NOT_FOUND.withDescription("Unknown agentId: " + req.getAgentId()).asRuntimeException());
                return;
            }
            try {
                MutableMessageBuffer buffer = new MutableMessageBuffer(
                        ProtoMapper.fromProtoList(req.getMessagesList()),
                        req.getArtifactsMap());
                AgentTurnContext ctx = new HookTurnContext(req);
                var result = HookReply.newBuilder();
                switch (req.getPhase()) {
                    case ON_SESSION_START -> {
                        var memory = agent.memory();
                        if (memory != MemoryPolicy.DEFAULT) {
                            result.setCustomMemory(true).putAllFacts(memory.recall(ctx, req.getFactsMap()));
                        }
                        for (var skill : agent.skills()) {
                            if (skill.applies(ctx)) skill.apply(ctx, buffer);
                        }
                        agent.onSessionStart(ctx, buffer);
                    }
                    case BEFORE_MODEL -> {
                        agent.beforeModel(ctx, buffer);
                        var messages = buffer.snapshot();
                        var decision = agent.nextStep(ctx, messages);
                        if (decision.isPresent()) {
                            result.setDecision(ProtoMapper.toProto(decision.get()));
                        } else {
                            var input = agent.context(ctx, messages);
                            if (input.isEmpty()) throw new IllegalArgumentException("empty model input");
                            if (!input.equals(messages)) result.addAllModelInput(ProtoMapper.toProtoList(input));
                            result.setWorkerModel(agent.model().isPresent());
                        }
                    }
                    case MODEL -> {
                        var answer = agent.model().orElseThrow().complete(ctx, buffer.snapshot(), req.getToolsList());
                        result.setDecision(ProtoMapper.toProto(answer));
                    }
                    case AFTER_MODEL -> result.setDecision(ProtoMapper.toProto(
                            agent.afterModel(ctx, ProtoMapper.fromProto(req.getDecision()))));
                    case AFTER_TOOL -> agent.afterTool(ctx, buffer);
                    case ON_FINISH -> {
                        agent.onFinish(ctx, buffer);
                        var memory = agent.memory();
                        if (memory != MemoryPolicy.DEFAULT) {
                            result.setCustomMemory(true);
                            var proposed = req.hasProposal() ? Optional.of(new MemoryContextEngine.MemoryProposal(
                                    req.getProposal().getKey(), req.getProposal().getValue())) : Optional.<MemoryContextEngine.MemoryProposal>empty();
                            memory.propose(ctx, buffer.snapshot(), proposed).ifPresent(p ->
                                    result.setProposal(MemoryCandidate.newBuilder().setKey(p.key()).setValue(p.value())));
                        }
                    }
                    case UNRECOGNIZED -> throw new IllegalArgumentException("unknown phase");
                }
                if (req.getPhase() != HookPhase.MODEL && req.getPhase() != HookPhase.AFTER_MODEL) {
                    result.addAllMessages(ProtoMapper.toProtoList(buffer.snapshot()))
                            .putAllArtifacts(buffer.artifacts()).addAllMutationLogs(buffer.mutations());
                }
                HookReply reply = result.build();
                out.onNext(reply);
                out.onCompleted();
            } catch (Exception ex) {
                out.onError(Status.INTERNAL.withDescription(ex.getMessage() == null ? "Hook error" : ex.getMessage())
                        .asRuntimeException());
            }
        }

        @Override
        public void executeTool(ExecuteToolRequest req, StreamObserver<ExecuteToolReply> out) {
            ToolContext toolCtx = new WorkerToolContext(req);
            AgentTool targetTool;
            if (!req.getMcpCode().isBlank()) {
                AbstractMcpProvider mcp = mcpProviders.get(req.getMcpCode());
                if (mcp == null) {
                    out.onError(Status.NOT_FOUND.withDescription("Unknown MCP: " + req.getMcpCode()).asRuntimeException());
                    return;
                }
                try {
                    mcp.verifyCaller(toolCtx);
                } catch (SecurityException denied) {
                    out.onError(Status.PERMISSION_DENIED.withDescription(denied.getMessage()).asRuntimeException());
                    return;
                }
                targetTool = findTool(mcp.tools(), req.getToolName());
            } else {
                AbstractHostedAgent agent = agents.get(req.getAgentId());
                if (agent == null) {
                    out.onError(Status.NOT_FOUND.withDescription("Unknown agentId: " + req.getAgentId()).asRuntimeException());
                    return;
                }
                targetTool = findTool(agent.tools(), req.getToolName());
            }
            if (targetTool == null) {
                out.onError(Status.NOT_FOUND.withDescription("Unknown tool: " + req.getToolName()).asRuntimeException());
                return;
            }
            try {
                String result = targetTool.execute(toolCtx, req.getArgumentsJson());
                out.onNext(ExecuteToolReply.newBuilder()
                        .setContent(result == null ? "" : result)
                        .setIsError(false)
                        .build());
                out.onCompleted();
            } catch (SecurityException denied) {
                out.onError(Status.PERMISSION_DENIED.withDescription(denied.getMessage()).asRuntimeException());
            } catch (Exception ex) {
                String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                out.onNext(ExecuteToolReply.newBuilder()
                        .setContent("工具执行失败: " + msg)
                        .setIsError(true)
                        .build());
                out.onCompleted();
            }
        }

        private AgentTool findTool(List<AgentTool> tools, String name) {
            for (AgentTool t : tools) {
                if (t.name().equals(name)) return t;
            }
            return null;
        }
    }

    private record HookTurnContext(HookRequest req) implements AgentTurnContext {
        @Override public String question() { return req.getQuestion(); }
        @Override public String agentId() { return req.getAgentId(); }
        @Override public String userId() { return req.getUserId(); }
        @Override public String conversationId() { return req.getConversationId(); }
        @Override public String requestId() { return req.getRequestId(); }
        @Override public int step() { return req.getStep(); }
        @Override public String toolName() { return req.getToolName(); }
        @Override public String toolContent() { return req.getToolContent(); }
        @Override public boolean isToolError() { return req.getToolError(); }
        @Override public Map<String, String> attributes() { return req.getAttributesMap(); }
    }

    private record WorkerToolContext(ExecuteToolRequest req) implements ToolContext {
        @Override public String agentId() { return req.getAgentId(); }
        @Override public String mcpCode() { return req.getMcpCode(); }
        @Override public String toolName() { return req.getToolName(); }
        @Override public String userId() { return req.getUserId(); }
        @Override public String userToken() { return req.getUserToken(); }
        @Override public String conversationId() { return req.getConversationId(); }
        @Override public String requestId() { return req.getRequestId(); }
        @Override public Map<String, String> attributes() { return req.getAttributesMap(); }
    }
}
