package com.keel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.keel.api.ToolDescriptor;
import com.keel.memory.DefaultMemoryEngine;
import com.keel.ServerlessRegistryService.McpSubView;
import com.keel.ServiceAccess.Caller;
import com.keel.GlobalErrors.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api/keel")
public class ReleaseController {
    public record Create(String departmentId, String name, String description) {}
    public record Created(String agentId, String status) {}
    public record Config(String systemPrompt, String model, boolean enableMemoryProposals, boolean sandboxShell) {}
    public record Tool(String name, String description, JsonNode inputSchema, String mcpCode) {
        ToolDescriptor descriptor() { return new ToolDescriptor(name, description, inputSchema.toString()); }
    }
    public record Manifest(String environment, String agentId, Config config, boolean localHooks,
                           String hookAddress, String serviceVersion, List<Tool> tools) {
        public Manifest {
            if (config == null) config = new Config(null, null, false, false);
            tools = tools == null ? List.of() : List.copyOf(tools);
        }

        @com.fasterxml.jackson.annotation.JsonAnySetter
        void unknown(String name, Object value) {
            if (value != null) throw new IllegalArgumentException("不支持的发布字段");
        }

        void validate(String env) {
            if (config.model != null && !"default".equals(config.model)) throw new BizException("未知默认模型");
            if (hookAddress != null) {
                if (localHooks || !valid(serviceVersion)) throw new BizException("远程 Hook 需要独立绑定和版本");
                HookFinder.address(hookAddress,env);
            } else if (serviceVersion != null || !localHooks && (!tools.isEmpty() || config.model == null)) {
                throw new BizException("默认模式请指定 default 模型，部门工具需要绑定 Hook");
            }
            var names = new HashSet<>(Set.of(DefaultMemoryEngine.PROPOSE_TOOL_NAME, SandboxProvider.SHELL.name()));
            for (var tool : tools) {
                if (!valid(tool.name) || !names.add(tool.name) || tool.description == null || tool.description.isBlank()
                        || tool.mcpCode != null && !valid(tool.mcpCode)) throw new BizException("工具名称、描述或 MCP 无效");
                ToolSchema.check(tool.inputSchema);
            }
        }
    }
    public record Release(String releaseId, String environment, String status, String serviceVersion,
                          Set<String> agentIds, String error, boolean active) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final ServiceAccess auth;
    private final HookFinder finder;
    private final String env;
    private final LlmClient model;
    private final ServerlessRegistryService registry;

    ReleaseController(JdbcTemplate db, TransactionTemplate tx, ObjectMapper json, ServiceAccess auth,
                      HookFinder finder, @Value("${keel.environment}") String env,
                      LlmClient model, ServerlessRegistryService registry) {
        this.db = db;
        this.tx = tx;
        this.json = json;
        this.auth = auth;
        this.finder = finder;
        this.env = env;
        this.model = model;
        this.registry = registry;
    }

    private static boolean valid(String value) {
        return value != null && value.matches("[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,63}");
    }

    @PutMapping("/admin/departments/{department}/token")
    public ApiResult<Map<String,String>> issue(@PathVariable String department,
            @RequestParam(defaultValue="false") boolean publish, HttpServletRequest req) {
        auth.requireAdmin(req);
        if (!valid(department)) throw new BizException("部门无效");
        byte[] bytes = new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        String token = "ks_" + HexFormat.of().formatHex(bytes);
        db.update("""
                INSERT INTO t_keel_service_access(department_id,token_hash,can_publish) VALUES(?,?,?)
                ON CONFLICT(department_id) DO UPDATE SET token_hash=excluded.token_hash,can_publish=excluded.can_publish
                """,department,ServiceAccess.hash(token),publish);
        registry.recordAudit("admin","ISSUE","SERVICE",department,"publish=" + publish);
        return ApiResult.ok(Map.of("token",token));
    }

    @DeleteMapping("/admin/departments/{department}/token")
    public ApiResult<Void> revoke(@PathVariable String department, HttpServletRequest req) {
        auth.requireAdmin(req);
        db.update("DELETE FROM t_keel_service_access WHERE department_id=?",department);
        registry.recordAudit("admin","REVOKE","SERVICE",department,"");
        return ApiResult.ok(null);
    }

    record Callback(String departmentId, String hookAddress, String serviceVersion, String token) {}

    @PutMapping("/admin/hook-services")
    public ApiResult<Void> callback(@RequestBody Callback body, HttpServletRequest req) {
        auth.requireAdmin(req);
        if (!valid(body.departmentId) || !valid(body.serviceVersion)) throw new BizException("部门或版本无效");
        finder.setToken(body.departmentId, body.hookAddress, body.serviceVersion, body.token);
        return ApiResult.ok(null);
    }

    @PostMapping("/agents")
    public ApiResult<Created> create(@RequestBody Create body, HttpServletRequest req) {
        var caller = auth.requireService(req);
        if (!valid(body.departmentId) || body.name == null || body.name.isBlank() || body.name.length() > 128 ||
                body.description != null && body.description.length() > 500) throw new BizException("部门或 Agent 信息无效");
        caller.requirePublish(body.departmentId);
        String id = "agt_" + UUID.randomUUID().toString().replace("-", "");
        tx.executeWithoutResult(st -> {
            db.update("""
                INSERT INTO t_keel_agent(agent_id, department_id, name, description)
                VALUES(?,?,?,?)
                """, id, body.departmentId, body.name.trim(), body.description);
            registry.recordAudit(caller.actor(), "CREATE", "AGENT", id, body.departmentId);
        });
        return ApiResult.ok(new Created(id, "CREATED"));
    }

    @PostMapping("/releases")
    public ApiResult<Release> publish(@RequestBody Manifest m, HttpServletRequest req) throws Exception {
        return publish(m, auth.requireService(req));
    }

    private ApiResult<Release> publish(Manifest m, Caller caller) throws Exception {
        if (m.environment != null && !env.equals(m.environment)) throw new BizException("当前基座环境不匹配");
        var rows = db.queryForList("SELECT department_id FROM t_keel_agent WHERE agent_id=?", String.class, m.agentId);
        if (rows.isEmpty() || rows.get(0) == null) throw new ForbiddenException();
        String dept = rows.get(0);
        caller.requirePublish(dept);
        if (m.config.sandboxShell && !caller.admin()) throw new ForbiddenException();
        m.validate(env);
        String release = "rel_" + UUID.randomUUID().toString().replace("-", "");
        String manifest = encode(m);
        try {
            if (!m.localHooks && m.hookAddress == null && !model.configured())
                throw new BizException("默认模型未配置");
            if (m.hookAddress != null) finder.requireToken(dept,m);
            tx.executeWithoutResult(st -> {
                db.queryForObject("SELECT agent_id FROM t_keel_agent WHERE agent_id=? FOR UPDATE",String.class,m.agentId);
                saveRelease(release,dept,manifest,"READY",null);
                bind(release,dept,m);
                registry.recordAudit(caller.actor(),"ACTIVATE","RELEASE",release,m.agentId);
            });
        } catch (BizException | IllegalArgumentException ex) {
            saveRelease(release,dept,manifest,"FAILED",ex.getMessage());
        }
        return ApiResult.ok(read(release, caller));
    }

    @PostMapping("/agents/{id}/unpublish")
    public ApiResult<Void> unpublish(@PathVariable String id, HttpServletRequest req) {
        var actor = auth.requireService(req);
        var departments = db.queryForList("SELECT department_id FROM t_keel_agent WHERE agent_id=?",String.class,id);
        if (departments.isEmpty() || departments.get(0) == null) throw new ForbiddenException();
        actor.requirePublish(departments.get(0));
        tx.executeWithoutResult(st -> {
            db.update("UPDATE t_keel_agent SET release_id=NULL,update_time=CURRENT_TIMESTAMP WHERE agent_id=?",id);
            registry.recordAudit(actor.actor(),"UNPUBLISH","AGENT",id,"");
        });
        return ApiResult.ok(null);
    }

    @PostMapping("/releases/{id}/rollback")
    public ApiResult<Release> rollback(@PathVariable String id, HttpServletRequest req) throws Exception {
        var caller = auth.requireService(req);
        var previous = read(id, caller);
        if (previous.agentIds().isEmpty() || !"READY".equals(previous.status())) throw new BizException("只能回滚到已成功发布的版本");
        var saved = db.queryForObject("SELECT manifest FROM t_keel_release WHERE release_id=?",String.class,id);
        return publish(json.readValue(saved, Manifest.class), caller);
    }

    private void saveRelease(String id, String dept, String manifest, String status, String error) {
        db.update("""
                INSERT INTO t_keel_release(release_id,environment,department_id,manifest,status,error)
                VALUES(?,?,?,?,?,?)
                """,id,env,dept,manifest,status,error);
    }

    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    private void bind(String release, String dept, Manifest m) {
        var direct = new ArrayList<ToolDescriptor>();
        Map<String,List<ToolDescriptor>> providers = new LinkedHashMap<>();
        for (var tool : m.tools) {
            if (tool.mcpCode == null) direct.add(tool.descriptor());
            else providers.computeIfAbsent(tool.mcpCode, key -> new ArrayList<>()).add(tool.descriptor());
        }
        if (m.config.sandboxShell) direct.add(SandboxProvider.SHELL);
        providers.forEach((code, tools) -> {
            int count = db.update("""
                    INSERT INTO t_keel_mcp(mcp_code,name,department_id,release_id,tools_json) VALUES(?,?,?,?,?)
                    ON CONFLICT(mcp_code) DO UPDATE SET release_id=excluded.release_id,
                    tools_json=excluded.tools_json,update_time=now()
                    WHERE t_keel_mcp.department_id=excluded.department_id AND NOT EXISTS
                    (SELECT 1 FROM t_keel_agent a WHERE a.release_id=t_keel_mcp.release_id AND a.agent_id<>?)
                    """, code, code, dept, release, encode(tools), m.agentId);
            if (count != 1) throw new IllegalArgumentException("MCP 标识已被占用");
        });
        var subs = providers.keySet().stream().map(code -> new McpSubView(code, m.localHooks ? "local" : "remote")).toList();
        db.update("""
                UPDATE t_keel_agent SET release_id=?,system_prompt=?,enable_memory_proposals=?,
                tools_json=?,requested_mcps_json=?,update_time=now() WHERE agent_id=?
                """, release,m.config.systemPrompt,m.config.enableMemoryProposals ? 1 : 0,
                encode(direct),encode(subs),m.agentId);
    }

    @GetMapping("/releases/{id}")
    public ApiResult<Release> status(@PathVariable String id, HttpServletRequest req) throws Exception {
        return ApiResult.ok(read(id, auth.requireService(req)));
    }

    private Release read(String id, Caller caller) throws Exception {
        var rows = db.queryForList("SELECT * FROM t_keel_release WHERE release_id=? AND environment=?",id,env);
        if (rows.isEmpty()) throw new BizException("发布记录不存在");
        var row = rows.get(0);
        caller.requirePublish((String)row.get("department_id"));
        var manifest = json.readTree((String)row.get("manifest"));
        String agentId = manifest.path("agentId").asText(null);
        var ids = agentId == null ? Set.<String>of() : Set.of(agentId);
        boolean live = agentId != null && Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM t_keel_agent WHERE agent_id=? AND release_id=?)",
                Boolean.class, agentId, id));
        return new Release(id,env,(String)row.get("status"),manifest.path("serviceVersion").asText(null),
                ids,(String)row.get("error"),live);
    }
}
