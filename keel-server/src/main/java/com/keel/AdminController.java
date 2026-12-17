package com.keel;

import com.keel.memory.MemoryStore;
import com.keel.ServerlessRegistryService.RegistryView;
import com.keel.ServerlessRegistryService.SessionTraceView;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api/keel")
public class AdminController {
    public record PutMemoryBody(String scope, long expected, String key, String value) {}
    public record ConfirmBody(String scope, String conversationId, String requestId) {}
    public record AgentStatusBody(String status) {}
    public record GovernanceBody(List<String> grantedMcps) {}
    public record McpStatusBody(boolean enabled) {}

    public record FactView(String key, String value) {}
    public record ProposalView(String conversationId, String requestId, String key, String value, long revision) {}
    public record MemoryView(String scope, String label, long revision, long applied,
                             List<FactView> facts, List<ProposalView> pendingProposals) {}
    public record ScopeView(String scope, String label, long revision, long applied, int factCount, int runCount) {}
    public record RunView(long generation, String scope, String label, String conversationId, String requestId,
                          String question, String answer, long revision, long applied,
                          int inputBytes, int dropped, int toolCalls, ProposalView proposal) {}
    public record OverviewView(List<ScopeView> scopes, List<RunView> runs) {}

    private final ServiceAccess auth;
    private final MemoryStore memory;
    private final ServerlessRegistryService registry;
    private final CredentialStore credentials;
    private final int serverPort;
    private final int grpcPort;
    public AdminController(ServiceAccess auth, MemoryStore memory, ServerlessRegistryService registry, CredentialStore credentials,
                               @Value("${server.port:8088}") int serverPort,
                               @Value("${keel.grpc-port:9095}") int grpcPort) {
        this.auth = auth;
        this.credentials = credentials;
        this.memory = memory;
        this.registry = registry;
        this.serverPort = serverPort;
        this.grpcPort = grpcPort;
    }

    public record Credential(String value) {}

    @PutMapping("/admin/credentials/{namespace}/{alias}")
    public ApiResult<Void> credential(@PathVariable String namespace, @PathVariable String alias,
                                      @RequestBody Credential body, HttpServletRequest request) {
        auth.requireAdmin(request);
        credentials.put("admin",namespace,alias,body.value());
        return ApiResult.ok(null);
    }

    @GetMapping("/health")
    public ApiResult<Map<String, Object>> health() {
        String memoryStatus = memory.healthy() ? "UP" : "DOWN";
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("status", memoryStatus);
        info.put("keelPort", serverPort);
        info.put("grpcPort", grpcPort);
        info.put("memoryStatus", memoryStatus);
        info.put("onlineAgents", registry.onlineAgentCount());
        return ApiResult.ok(info);
    }

    @GetMapping("/admin/overview")
    public ApiResult<OverviewView> overview(@RequestParam(required = false) String scope,
                                            @RequestParam(defaultValue = "50") int limit,
                                            HttpServletRequest req) {
        auth.requireAdmin(req);
        Map<String, String> labels = registry.buildScopeLabelMap();
        List<ScopeView> scopes = memory.listScopes(200).stream()
                .map(s -> new ScopeView(s.scope(), labels.getOrDefault(s.scope(), s.scope()),
                        s.revision(), s.applied(), s.factCount(), s.runCount()))
                .toList();
        List<RunView> runs = memory.listRuns(scope, limit).stream()
                .map(r -> toRunView(r, labels))
                .toList();
        return ApiResult.ok(new OverviewView(scopes, runs));
    }

    @GetMapping("/admin/memory")
    public ApiResult<MemoryView> getMemory(@RequestParam String scope, HttpServletRequest req) {
        auth.requireAdmin(req);
        return ApiResult.ok(toMemoryView(scope, memory.memory(scope)));
    }

    @PutMapping("/admin/memory")
    public ApiResult<MemoryView> putMemory(@RequestBody PutMemoryBody body, HttpServletRequest req) {
        auth.requireAdmin(req);
        if (body.value() == null) throw new IllegalArgumentException();
        var updated = memory.change(body.scope(), new MemoryStore.Change(body.expected(), body.key(), body.value()));
        return ApiResult.ok(toMemoryView(body.scope(), updated));
    }

    @PostMapping("/admin/memory/confirm")
    public ApiResult<MemoryView> confirmMemory(@RequestBody ConfirmBody body, HttpServletRequest req) {
        auth.requireAdmin(req);
        var updated = memory.confirm(body.scope(), new MemoryStore.Confirmation(body.conversationId(), body.requestId()));
        return ApiResult.ok(toMemoryView(body.scope(), updated));
    }

    @DeleteMapping("/admin/memory")
    public ApiResult<MemoryView> deleteMemory(@RequestParam String scope, @RequestParam String key,
                                              @RequestParam long expected, HttpServletRequest req) {
        auth.requireAdmin(req);
        var updated = memory.change(scope, new MemoryStore.Change(expected, key, null));
        return ApiResult.ok(toMemoryView(scope, updated));
    }

    @GetMapping("/admin/registry")
    public ApiResult<RegistryView> getRegistry(HttpServletRequest req) {
        auth.requireAdmin(req);
        return ApiResult.ok(registry.getAdminRegistryView());
    }

    @PatchMapping("/admin/agents/{agentId}/status")
    public ApiResult<RegistryView> setAgentStatus(@PathVariable String agentId,
                                                  @RequestBody AgentStatusBody body,
                                                  HttpServletRequest req) {
        auth.requireAdmin(req);
        return ApiResult.ok(registry.setAgentStatus(agentId, body.status(), "admin"));
    }

    @PutMapping("/admin/agents/{agentId}/governance")
    public ApiResult<RegistryView> updateGovernance(@PathVariable String agentId,
                                                    @RequestBody GovernanceBody body,
                                                    HttpServletRequest req) {
        auth.requireAdmin(req);
        return ApiResult.ok(registry.updateMcpGrants(agentId, body.grantedMcps(), "admin"));
    }

    @PatchMapping("/admin/mcps/{mcpCode}/status")
    public ApiResult<RegistryView> setMcpStatus(@PathVariable String mcpCode,
                                                @RequestBody McpStatusBody body,
                                                HttpServletRequest req) {
        auth.requireAdmin(req);
        return ApiResult.ok(registry.setMcpEnabled(mcpCode, body.enabled(), "admin"));
    }

    @GetMapping("/admin/sessions/{conversationId}/messages")
    public ApiResult<SessionTraceView> sessionMessages(@PathVariable String conversationId, HttpServletRequest req) {
        auth.requireAdmin(req);
        return ApiResult.ok(registry.getSessionTrace(conversationId));
    }

    private MemoryView toMemoryView(String scope, MemoryStore.Memory state) {
        var facts = state.facts().entrySet().stream().map(f -> new FactView(f.getKey(), f.getValue())).toList();
        var pending = memory.listRuns(scope, 20).stream()
                .filter(r -> r.result().revision() == state.revision() && r.result().proposal() != null)
                .map(this::proposal).toList();
        return new MemoryView(scope, registry.buildScopeLabelMap().getOrDefault(scope, scope),
                state.revision(), state.applied(), facts, pending);
    }

    private ProposalView proposal(MemoryStore.RunRow row) {
        var candidate = row.result().proposal();
        return candidate == null ? null : new ProposalView(row.conversation(), row.requestId(),
                candidate.key(), candidate.value(), row.result().revision());
    }

    private RunView toRunView(MemoryStore.RunRow row, Map<String, String> labels) {
        var result = row.result();
        return new RunView(row.generation(), row.scope(), labels.getOrDefault(row.scope(), row.scope()),
                row.conversation(), row.requestId(), row.question(), result.answer(), result.revision(),
                result.applied(), result.inputBytes(), result.dropped(), result.toolCalls(), proposal(row));
    }
}
