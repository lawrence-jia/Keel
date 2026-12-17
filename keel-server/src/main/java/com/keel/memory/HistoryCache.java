package com.keel.memory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.api.MemoryContextEngine.Request;
import com.keel.memory.MemoryStore.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;

@Component
@ConditionalOnProperty(name = "keel.memory.redis", havingValue = "true")
record HistoryCache(StringRedisTemplate redis, ObjectMapper json, @Value("${keel.environment}") String environment) {
    private String key(Request request) {
        return "keel:" + environment + ":history:v1:" + request.scope() + ":" + request.ids().getSessionId();
    }

    Window get(Request request) throws JsonProcessingException {
        var value = redis.opsForValue().get(key(request));
        if (value == null) return null;
        var window = json.readValue(value,Window.class);
        for (var h : window.turns()) {
            if (h.runId() == null || h.pair().question() == null || h.pair().answer() == null
                    || h.dependencies().contains(null)) return null;
        }
        return window;
    }

    void put(Request request, Context context, History turn) throws JsonProcessingException {
        var recent = new ArrayList<History>();
        recent.add(turn);
        context.window().turns().stream().limit(context.limit() - 1).forEach(recent::add);
        var window = new Window(turn.revision(),recent);
        redis.opsForValue().set(key(request),json.writeValueAsString(window),Duration.ofMinutes(10));
    }
}
