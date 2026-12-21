package com.keel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.api.AgentMessage.ToolCall;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;

import static com.keel.LlmGatewayClient.incomplete;

/** Decoder for one Chat Completions choice. Only content deltas may leave the gateway. */
final class ChatStream {
    private final ObjectMapper json;
    private final Consumer<String> preview;
    private final int maxChars;
    private final StringBuilder text = new StringBuilder();
    private final Map<Integer,Parts> calls = new TreeMap<>();
    private boolean finished;
    private long in, out;

    ChatStream(ObjectMapper json, Consumer<String> preview, int maxChars) {
        this.json = json;
        this.preview = preview;
        this.maxChars = maxChars;
    }

    LlmClient.LlmReply read(InputStream input) throws IOException {
        var reader = new BufferedReader(new InputStreamReader(input,StandardCharsets.UTF_8));
        var data = new StringBuilder();
        for (String line; (line = reader.readLine()) != null;) {
            if (line.startsWith("data:")) {
                if (!data.isEmpty()) data.append('\n');
                data.append(line.substring(5).stripLeading());
            } else if (line.isEmpty() && !data.isEmpty()) {
                if ("[DONE]".contentEquals(data)) return finish();
                accept(json.readTree(data.toString()));
                data.setLength(0);
            }
        }
        if ("[DONE]".contentEquals(data)) return finish();
        throw incomplete();
    }

    private void accept(JsonNode chunk) throws IOException {
        if (chunk == null || chunk.hasNonNull("error")) throw incomplete();
        if (chunk.hasNonNull("usage")) {
            in = chunk.at("/usage/prompt_tokens").asLong();
            out = chunk.at("/usage/completion_tokens").asLong();
        }
        for (var choice : chunk.path("choices")) {
            if (choice.path("index").asInt() != 0) continue;
            var delta = choice.path("delta");
            if (delta.hasNonNull("tool_calls") && !delta.get("tool_calls").isArray()) throw incomplete();
            if (delta.hasNonNull("content") && !delta.get("content").isTextual()) throw incomplete();
            String content = delta.path("content").asText("");
            var toolCalls = delta.path("tool_calls");
            if (finished) {
                // Some OpenAI-compatible gateways include an empty choices[0] on the trailing usage frame.
                if (!content.isEmpty() || !toolCalls.isEmpty()) throw incomplete();
                if (choice.hasNonNull("finish_reason")) {
                    LlmGatewayClient.checkFinish(choice.get("finish_reason"), !calls.isEmpty());
                }
                continue;
            }
            for (var part : toolCalls) {
                int index = part.path("index").asInt(-1);
                if (index < 0 || index >= 64) throw incomplete();
                calls.computeIfAbsent(index,k -> new Parts()).add(part);
            }
            // Validate the last frame before exposing any text supplied alongside a rejection.
            if (choice.hasNonNull("finish_reason")) {
                LlmGatewayClient.checkFinish(choice.get("finish_reason"),!calls.isEmpty());
                finished = true;
            }
            if (!content.isEmpty()) {
                if ((long)text.length()+content.length() > maxChars) throw incomplete();
                text.append(content);
                if (calls.isEmpty()) preview.accept(content);
            }
        }
    }

    private LlmClient.LlmReply finish() {
        String content = text.toString();
        if (!finished || (calls.isEmpty() && content.isBlank())) throw incomplete();
        var tools = new ArrayList<ToolCall>();
        for (var entry : calls.entrySet()) {
            if (entry.getKey() != tools.size()) throw incomplete();
            tools.add(entry.getValue().build());
        }
        return new LlmClient.LlmReply(content,List.copyOf(tools),in,out);
    }

    private static final class Parts {
        private final StringBuilder id = new StringBuilder(), name = new StringBuilder(), args = new StringBuilder();

        void add(JsonNode part) {
            id.append(part.path("id").asText(""));
            name.append(part.at("/function/name").asText(""));
            args.append(part.at("/function/arguments").asText(""));
            if (id.length()>256 || name.length()>64 || args.length()>16384) throw incomplete();
        }

        ToolCall build() {
            if (id.isEmpty() || name.isEmpty() || args.isEmpty()) throw incomplete();
            return new ToolCall(id.toString(),name.toString(),args.toString());
        }
    }
}
