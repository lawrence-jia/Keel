package com.conductor;

import com.conductor.AgentStreamService.AskInput;
import com.conductor.AuthGuard.AuthUser;
import com.conductor.ServerlessRegistryService.CatalogAgentView;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

@RestController
@RequestMapping("/api/conductor/agent")
public class AgentController {
    private final AuthGuard auth;
    private final AgentStreamService streams;
    private final ServerlessRegistryService registry;

    public AgentController(AuthGuard auth, AgentStreamService streams, ServerlessRegistryService registry) {
        this.auth = auth;
        this.streams = streams;
        this.registry = registry;
    }

    @GetMapping("/catalog")
    public ApiResult<List<CatalogAgentView>> catalog(HttpServletRequest req) {
        AuthUser user = auth.requireUser(req);
        return ApiResult.ok(registry.listCatalogForUser(user.userId()));
    }

    @PostMapping(value = "/ask", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter ask(@RequestBody AskInput input, HttpServletRequest req, HttpServletResponse res) {
        AuthUser user = auth.requireUser(req);
        res.setHeader("Cache-Control", "no-cache, no-store, no-transform");
        res.setHeader("X-Accel-Buffering", "no");
        return streams.startAsk(user, input);
    }

    @PostMapping("/stop")
    public ApiResult<Void> stop(@RequestParam String taskId, HttpServletRequest req) {
        AuthUser user = auth.requireUser(req);
        streams.stop(user, taskId);
        return ApiResult.ok(null);
    }

    @GetMapping(value = "/resume", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter resume(@RequestParam String taskId, HttpServletRequest req, HttpServletResponse res) {
        AuthUser user = auth.requireUser(req);
        res.setHeader("Cache-Control", "no-cache, no-store, no-transform");
        res.setHeader("X-Accel-Buffering", "no");
        return streams.resume(user, taskId);
    }
}
