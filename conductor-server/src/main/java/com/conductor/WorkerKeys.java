package com.conductor;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;

@Component
final class WorkerKeys {
    private final Map<String, String> keys = new HashMap<>();

    WorkerKeys(@Value("${conductor.worker-keys:}") String config) {
        if (config.isBlank()) return;
        for (String entry : config.split(",")) {
            String[] fields = entry.trim().split("=", 2);
            if (fields.length != 2 || !fields[0].matches("[a-z0-9][a-z0-9_-]{1,63}")
                    || fields[1].length() < 16 || keys.containsValue(fields[1])
                    || keys.putIfAbsent(fields[0], fields[1]) != null)
                throw new IllegalArgumentException("Invalid CONDUCTOR_WORKER_KEYS");
        }
    }

    String key(String worker) { return keys.get(worker); }

    boolean matches(String worker, String value) {
        var expected = keys.get(worker);
        return expected != null && value != null && MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), value.getBytes(StandardCharsets.UTF_8));
    }
}
