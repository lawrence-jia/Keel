package com.keel;

import com.keel.GlobalErrors.BizException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.HexFormat;
import java.util.Map;

@RestController
@RequestMapping("/api/keel")
public record RegistrationController(JdbcTemplate db, AgentRegistry registry, ServiceAccess auth, HookFinder finder) {
    public record Create(String departmentId, String name, String description, String hookAddress) {
        @com.fasterxml.jackson.annotation.JsonAnySetter
        void unknown(String key, Object ignored) { throw new IllegalArgumentException("未知注册字段"); }
    }
    public record Created(String agentId) {}

    private static boolean valid(String value) {
        return value != null && value.matches("[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,63}");
    }

    @PutMapping("/admin/departments/{department}/token")
    public ApiResult<Map<String,String>> issue(@PathVariable String department,
            @RequestParam(defaultValue="false") boolean register, HttpServletRequest req) {
        auth.requireAdmin(req);
        if (!valid(department)) throw new BizException("部门无效");
        byte[] bytes = new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        String token = "ks_" + HexFormat.of().formatHex(bytes);
        db.update("""
                INSERT INTO t_keel_service_access(department_id,token_hash,can_register) VALUES(?,?,?)
                ON CONFLICT(department_id) DO UPDATE SET token_hash=excluded.token_hash,can_register=excluded.can_register
                """,department,ServiceAccess.hash(token),register);
        registry.recordAudit("admin","ISSUE","SERVICE",department,"register=" + register);
        return ApiResult.ok(Map.of("token",token));
    }

    @DeleteMapping("/admin/departments/{department}/token")
    public ApiResult<Void> revoke(@PathVariable String department, HttpServletRequest req) {
        auth.requireAdmin(req);
        db.update("DELETE FROM t_keel_service_access WHERE department_id=?",department);
        registry.recordAudit("admin","REVOKE","SERVICE",department,"");
        return ApiResult.ok(null);
    }

    record Callback(String departmentId, String hookAddress, String token) {}

    @PutMapping("/admin/hook-services")
    public ApiResult<Void> callback(@RequestBody Callback body, HttpServletRequest req) {
        auth.requireAdmin(req);
        if (!valid(body.departmentId)) throw new BizException("部门无效");
        finder.setToken(body.departmentId, body.hookAddress, body.token);
        return ApiResult.ok(null);
    }

    @PostMapping("/agents")
    public ApiResult<Created> create(@RequestBody Create body, HttpServletRequest req) {
        var caller = auth.requireService(req);
        if (!valid(body.departmentId) || body.name != null && (body.name.isBlank() || body.name.length() > 128)
                || body.description != null && body.description.length() > 500)
            throw new BizException("部门或 Agent 信息无效");
        caller.requireRegistration(body.departmentId);
        if (body.hookAddress != null) finder.address(body.hookAddress);
        String id = registry.register(body.departmentId, body.name, body.description, body.hookAddress, caller.actor());
        return ApiResult.ok(new Created(id));
    }
}
