package com.keel;

import com.keel.GlobalErrors.BizException;
import com.keel.client.KeelHooks;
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
    InetSocketAddress address(String target) {
        return address(target, env);
    }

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

    private String alias(String dept, String target) {
        return ServiceAccess.hash(String.join("\n",env,dept,target));
    }

    void setToken(String dept, String target, String token) {
        address(target);
        if (token == null || !token.matches("[!-~]{32,512}")) throw new BizException("回调凭证无效");
        credentials.put("admin","hooks",alias(dept,target),token);
    }

    HookInvoker find(String target, RunContext run, Telemetry.Run trace) throws TimeoutException {
        run.remainingMs();
        var ctx = run.ids();
        if (target == null) {
            var binding = local.find(ctx.getAgentId());
            return binding == null ? HookInvoker.empty() : new HookInvoker(binding);
        }
        long start = System.nanoTime();
        try {
            var token = credentials.resolve("hooks",alias(ctx.getDepartmentId(),target));
            var binding = trace.call("agent.hook.describe", () -> proxies.connect(address(target),token,run));
            var caps = binding.capabilities();
            if (!"v1".equals(caps.getContractVersion()) || !HookContract.NAMES.containsAll(caps.getHooksList()))
                throw new BizException("Hook 契约不兼容");
            trace.hook("describe","OK",start);
            return new HookInvoker(binding);
        } catch (Exception e) {
            throw failure("describe", trace, start, e);
        }
    }

    static BizException failure(String stage, Telemetry.Run trace, long start, Exception e)
            throws TimeoutException {
        String reason = e instanceof StatusRuntimeException rpc ? rpc.getStatus().getCode().name()
                : e instanceof TimeoutException ? Status.Code.DEADLINE_EXCEEDED.name() : "INVALID_OR_UNAVAILABLE";
        trace.hookFailed(stage,reason,start);
        if ("DEADLINE_EXCEEDED".equals(reason)) throw new TimeoutException();
        return new BizException(org.springframework.http.HttpStatus.BAD_GATEWAY,"HOOK_FAILED",
                "Hook 执行失败 " + stage + " " + reason);
    }
}
