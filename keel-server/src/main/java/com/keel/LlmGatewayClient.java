package com.keel;

import com.keel.GlobalErrors.BizException;
import com.keel.api.ToolDescriptor;
import com.keel.api.AgentMessage;
import com.keel.api.AgentMessage.ToolCall;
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
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;

/**
 * OpenAI-compatible Chat Completions gateway with native function {@code tools} support.
 */
@Component
public class LlmGatewayClient implements LlmClient {
    @Override public boolean configured() { return !endpoint.isBlank() && !modelName.isBlank(); }

    private static final System.Logger LOG = System.getLogger(LlmGatewayClient.class.getName());
    private final String endpoint;
    private final String apiKey;
    private final String alias;
    private final CredentialStore credentials;
    private final String modelName;
    private final String reasoningEffort;
    private final double temperature;
    private final RunLimits limits;
    private final boolean streaming;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newHttpClient();

    LlmGatewayClient(
            String endpoint, String apiKey, String modelName, String alias,
            String reasoningEffort, boolean streaming,
            CredentialStore credentials, ObjectMapper mapper, RunLimits limits
    ) {
        this(endpoint, apiKey, modelName, alias, reasoningEffort, 0.0, streaming, credentials, mapper, limits);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public LlmGatewayClient(
            @Value("${keel.model-url:}") String endpoint,
            @Value("${keel.model-key:}") String apiKey,
            @Value("${keel.model:}") String modelName,
            @Value("${KEEL_MODEL_CREDENTIAL:}") String alias,
            @Value("${keel.reasoning-effort:}") String reasoningEffort,
            @Value("${keel.temperature:0}") double temperature,
            @Value("${keel.model-stream}") boolean streaming,
            CredentialStore credentials, ObjectMapper mapper, RunLimits limits
    ) {
        this.streaming = streaming;
        this.limits = limits;
        this.reasoningEffort = reasoningEffort.trim();
        this.temperature = temperature;
        this.credentials = credentials;
        this.alias = alias;
        this.endpoint = endpoint == null ? "" : endpoint.trim();
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.modelName = modelName == null ? "" : modelName.trim();
        this.mapper = mapper;
    }

    @Override
    public LlmReply complete(List<AgentMessage> messages, List<ToolDescriptor> tools) throws Exception {
        return request(messages,tools,null);
    }

    @Override public LlmReply stream(List<AgentMessage> messages, List<ToolDescriptor> tools,
                                     Consumer<String> preview) throws Exception {
        return request(messages,tools,streaming ? preview : null);
    }

    private LlmReply request(List<AgentMessage> messages, List<ToolDescriptor> tools,
                             Consumer<String> preview) throws Exception {
        if (endpoint.isEmpty() || modelName.isEmpty()) {
            throw new BizException(HttpStatus.BAD_GATEWAY, "B000502", "Keel 未配置大模型网关参数");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", modelName);
        body.put("temperature", temperature);
        body.put("max_tokens", limits.maxOutputTokens());
        if (preview != null) {
            body.put("stream",true);
            body.put("stream_options",Map.of("include_usage",true));
        }
        if (!reasoningEffort.isEmpty()) body.put("reasoning_effort", reasoningEffort);
        body.putAll(ModelBudget.payload(mapper, messages, tools));

        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(endpoint))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        String key = alias.isBlank() ? apiKey : credentials.resolve("model",alias);
        if (!key.isEmpty()) {
            req.header("Authorization", "Bearer " + key);
        }

        var resp = http.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
        JsonNode root;
        // On JDK 17 the HTTP body stream can ignore interrupt while waiting for another chunk.
        // An interruptible channel closes the subscription when the Run worker is cancelled.
        try (var input = Channels.newInputStream(Channels.newChannel(resp.body()))) {
            if (resp.statusCode() != 200) {
                byte[] err = input.readNBytes(512);
                String snippet = new String(err, StandardCharsets.UTF_8).replaceAll("\\s+", " ").trim();
                LOG.log(System.Logger.Level.WARNING, "LLM gateway HTTP " + resp.statusCode()
                        + (snippet.isEmpty() ? "" : ": " + snippet));
                throw new IOException("LLM gateway HTTP " + resp.statusCode());
            }
            String type = resp.headers().firstValue("Content-Type").orElse("");
            if (preview != null && type.toLowerCase(Locale.ROOT).startsWith("text/event-stream"))
                return new ChatStream(mapper,preview,limits.maxAnswerChars()).read(input);
            // Some gateways ignore stream=true and return one JSON result. Never resubmit a request.
            root = mapper.readTree(input);
        }
        if (root == null || root.hasNonNull("error")) throw incomplete();
        var choice = root.at("/choices/0");
        var msg = choice.path("message");
        var tcNode = msg.path("tool_calls");
        if (msg.hasNonNull("tool_calls") && !tcNode.isArray()) throw incomplete();
        // Some older JSON gateways omit finish_reason. An explicit null is not a completed choice.
        if (choice.has("finish_reason")) checkFinish(choice.get("finish_reason"),!tcNode.isEmpty());
        String content = Objects.toString(msg.path("content").textValue(),"");
        if (content.isBlank() && tcNode.isEmpty()) throw incomplete();
        List<ToolCall> calls = new ArrayList<>();
        for (var tc : tcNode) {
            String id = tc.path("id").textValue();
            String name = tc.at("/function/name").textValue();
            String args = tc.at("/function/arguments").textValue();
            if (id == null || id.isBlank() || name == null || name.isBlank() || args == null || args.isBlank())
                throw incomplete();
            calls.add(new ToolCall(id,name,args));
        }
        return new LlmReply(content, List.copyOf(calls), root.path("usage").path("prompt_tokens").asLong(),
                root.path("usage").path("completion_tokens").asLong());
    }

    static void checkFinish(JsonNode reason, boolean hasCalls) {
        if ("length".equals(reason.textValue()))
            throw new BizException(HttpStatus.BAD_GATEWAY,"INCOMPLETE_OUTPUT","模型达到输出上限，回答未完整生成，本轮未提交");
        if (!(hasCalls ? "tool_calls" : "stop").equals(reason.textValue())) throw incomplete();
    }

    static BizException incomplete() {
        return new BizException(HttpStatus.BAD_GATEWAY,"INCOMPLETE_OUTPUT","模型未完整返回，本轮未提交");
    }
}
