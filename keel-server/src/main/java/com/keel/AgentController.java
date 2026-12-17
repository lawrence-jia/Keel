package com.keel;

import com.keel.AgentStreamService.AskInput;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

@RestController
@RequestMapping("/api/keel/agent")
public record AgentController(ServiceAccess auth, AgentStreamService streams) {
    @PostMapping(value = "/ask", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter ask(@RequestBody AskInput input, HttpServletRequest req, HttpServletResponse res) {
        res.setHeader("Cache-Control", "no-cache, no-store, no-transform");
        res.setHeader("X-Accel-Buffering", "no");
        var stream = new HttpStream();
        streams.startAsk(auth.requireService(req), input, stream);
        return stream.emitter;
    }

    @PostMapping("/stop")
    public ApiResult<Void> stop(@RequestParam String taskId, HttpServletRequest req) {
        streams.stop(auth.requireService(req), taskId);
        return ApiResult.ok(null);
    }

    @GetMapping("/runs/{taskId}/events")
    public ApiResult<List<java.util.Map<String,Object>>> events(@PathVariable String taskId, HttpServletRequest req) {
        return ApiResult.ok(streams.events(auth.requireService(req),taskId));
    }

    private static final class HttpStream implements AgentStreamService.Events {
        final SseEmitter emitter = new SseEmitter(55_000L);
        public void send(String type, Object data, com.keel.protocol.RunResult result) {
            try { emitter.send(SseEmitter.event().name(type).data(data)); }
            catch (java.io.IOException | IllegalStateException ignored) {}
        }
        public void complete() { emitter.complete(); }
        public void onDisconnect(Runnable action) {
            emitter.onCompletion(action);
            emitter.onTimeout(action);
            emitter.onError(e -> action.run());
        }
    }
}
