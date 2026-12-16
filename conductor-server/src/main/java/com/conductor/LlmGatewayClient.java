package com.conductor;

import com.conductor.GlobalErrors.BizException;
import com.conductor.protocol.ToolDescriptor;
import com.conductor.sdk.AgentMessage;
import com.conductor.sdk.AgentMessage.Role;
import com.conductor.sdk.AgentMessage.ToolCall;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

/**
 * OpenAI-compatible Chat Completions gateway with native function {@code tools} support.
 */
@Component
public class LlmGatewayClient implements LlmClient {

    private final String endpoint;
    private final String apiKey;
    private final String modelName;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public LlmGatewayClient(
            @Value("${conductor.model-url:}") String endpoint,
            @Value("${conductor.model-key:}") String apiKey,
            @Value("${conductor.model:}") String modelName,
            ObjectMapper mapper
    ) {
        this.endpoint = endpoint == null ? "" : endpoint.trim();
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.modelName = modelName == null ? "" : modelName.trim();
        this.mapper = mapper;
    }

    @Override
    public LlmReply complete(List<AgentMessage> messages, List<ToolDescriptor> tools, Duration timeout) throws Exception {
        if (endpoint.isEmpty() || modelName.isEmpty()) {
            throw new BizException(HttpStatus.BAD_GATEWAY, "B000502", "Conductor 未配置大模型网关参数");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", modelName);
        body.put("temperature", 0);
        body.put("max_tokens", 1500);
        body.putAll(ModelInput.payload(mapper, messages, tools));

        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(endpoint))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        if (!apiKey.isEmpty()) {
            req.header("Authorization", "Bearer " + apiKey);
        }

        HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new IOException("LLM gateway HTTP " + resp.statusCode());
        }
        JsonNode root = mapper.readTree(resp.body());
        JsonNode msg = root.path("choices").path(0).path("message");
        String content = msg.path("content").isNull() ? "" : msg.path("content").asText("");
        List<ToolCall> calls = new ArrayList<>();
        JsonNode tcNode = msg.path("tool_calls");
        if (tcNode.isArray()) {
            for (JsonNode tc : tcNode) {
                String id = tc.path("id").asText("");
                String name = tc.path("function").path("name").asText("");
                String args = tc.path("function").path("arguments").asText("{}");
                if (!name.isBlank()) {
                    calls.add(new ToolCall(id.isBlank() ? UUID.randomUUID().toString() : id, name, args));
                }
            }
        }
        return new LlmReply(content, List.copyOf(calls));
    }

}
