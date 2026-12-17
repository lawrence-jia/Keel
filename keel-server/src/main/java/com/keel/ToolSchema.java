package com.keel;

import com.fasterxml.jackson.databind.*;
import java.util.Set;

/** The supported subset is a closed object with scalar properties. Reject unsupported constraints at publication. */
final class ToolSchema {
    private ToolSchema() {}

    static void check(JsonNode schema) {
        if (schema == null || !"object".equals(schema.path("type").asText()) || !schema.path("properties").isObject()
                || schema.has("required") && !schema.get("required").isArray()
                || schema.has("additionalProperties") && !schema.get("additionalProperties").isBoolean()
                || schema.path("additionalProperties").asBoolean(false)) throw invalid();
        keys(schema, Set.of("type","description","properties","required","additionalProperties"));
        for (var field : schema.get("properties")) {
            if (!Set.of("string","integer","number","boolean").contains(field.path("type").asText())) throw invalid();
            keys(field, Set.of("type","description"));
        }
        for (var key : schema.path("required"))
            if (!key.isTextual() || !schema.get("properties").has(key.asText())) throw invalid();
    }

    static JsonNode arguments(ObjectMapper json, JsonNode schema, String raw) throws Exception {
        if (raw.length() > 16384) throw invalid();
        var args = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(raw);
        if (!args.isObject()) throw invalid();
        for (var key : schema.path("required")) if (!args.has(key.asText())) throw invalid();
        for (var entry : args.properties()) {
            var value = entry.getValue();
            boolean ok = switch (schema.path("properties").path(entry.getKey()).path("type").asText()) {
                case "string" -> value.isTextual();
                case "integer" -> value.isIntegralNumber();
                case "number" -> value.isNumber();
                case "boolean" -> value.isBoolean();
                default -> false;
            };
            if (!ok) throw invalid();
        }
        return args;
    }

    private static void keys(JsonNode object, Set<String> allowed) {
        object.fieldNames().forEachRemaining(key -> { if (!allowed.contains(key)) throw invalid(); });
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("工具参数或 Schema 无效"); }
}
