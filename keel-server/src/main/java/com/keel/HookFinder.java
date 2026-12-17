package com.keel;

import com.keel.GlobalErrors.BizException;
import com.keel.ReleaseController.Manifest;
import com.keel.client.KeelHooks;
import com.keel.hook.*;
import com.keel.runtime.HookContract;
import com.keel.runtime.RunContext;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Locale;
import java.util.concurrent.TimeoutException;

@Component
record HookFinder(KeelHooks local, HookProxyFactory proxies, CredentialStore credentials,
                  @Value("${keel.environment}") String env) {
    static InetSocketAddress address(String target, String env) {
        if (target == null || !target.matches("[a-zA-Z0-9.-]{1,253}:[0-9]{1,5}"))
            throw new BizException("请提供 Hook 服务名和端口");
        var uri = URI.create("https://" + target);
        if (uri.getHost() == null || uri.getPort() < 1 || uri.getPort() > 65535) throw new BizException("服务地址无效");
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (host.matches("[0-9.]+") && !("local".equals(env) && "127.0.0.1".equals(host)))
            throw new BizException("请使用稳定的 Hook 服务名，不能绑定实例 IP");
        return InetSocketAddress.createUnresolved(host, uri.getPort());
    }

    private String alias(String dept, String target, String version) {
        return ServiceAccess.hash(String.join("\n",env,dept,target,version));
    }

    void setToken(String dept, String target, String version, String token) {
        address(target,env);
        if (token == null || !token.matches("[!-~]{32,512}")) throw new BizException("回调凭证无效");
        credentials.put("admin","hooks",alias(dept,target,version),token);
    }

    String requireToken(String dept, Manifest m) {
        return credentials.resolve("hooks",alias(dept,m.hookAddress(),m.serviceVersion()));
    }

    void requireLocal(Manifest m) {
        validate(local.find(m.agentId()),m);
    }

    private static void validate(KeelHooks.Binding binding, Manifest m) {
        if (binding == null || m.localHooks() && binding.capabilities().getHooksCount() == 0)
            throw new BizException("没有匹配的本地实现");
        var tools = m.toolNames();
        var caps = binding.capabilities();
        if (!"v1".equals(caps.getContractVersion()) || !HookContract.NAMES.containsAll(caps.getHooksList())
                || !caps.getToolsList().containsAll(tools)
                || !tools.isEmpty() && !caps.getHooksList().contains("executeTool"))
            throw new BizException("Hook 契约不兼容或缺少所需工具");
    }

    HookInvoker find(Manifest m, RunContext run, Telemetry.Run trace)
            throws TimeoutException {
        run.remainingMs();
        var ctx = run.ids();
        if (!m.localHooks() && m.hookAddress() == null) return HookInvoker.empty();
        long start = System.nanoTime();
        String stage = m.localHooks() ? "localLookup" : "describe";
        try {
            var binding = m.localHooks() ? local.find(ctx.getAgentId())
                    : trace.call("agent.hook.describe", () -> proxies.connect(
                            address(m.hookAddress(),env), requireToken(ctx.getDepartmentId(),m), run));
            validate(binding,m);
            trace.hook(stage,ctx.getServiceVersion(),"OK",start);
            return new HookInvoker(binding);
        } catch (Exception e) {
            throw failure(stage, ctx, trace, start, e);
        }
    }

    static BizException failure(String stage, ExecutionContext ctx, Telemetry.Run trace, long start, Exception e)
            throws TimeoutException {
        String reason = e instanceof StatusRuntimeException rpc ? rpc.getStatus().getCode().name()
                : e instanceof TimeoutException ? Status.Code.DEADLINE_EXCEEDED.name() : "INVALID_OR_UNAVAILABLE";
        trace.hookFailed(stage,ctx.getServiceVersion(),reason,start);
        if ("DEADLINE_EXCEEDED".equals(reason)) throw new TimeoutException();
        return new BizException(org.springframework.http.HttpStatus.BAD_GATEWAY,"HOOK_FAILED",
                "Hook 执行失败 " + stage + " " + reason);
    }
}
