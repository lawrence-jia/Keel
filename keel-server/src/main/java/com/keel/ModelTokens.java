package com.keel;

import com.knuddels.jtokkit.Encodings;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

/** Only the configured default gateway uses this budget. Zero keeps byte-only deployments unchanged. */
@Component
final class ModelTokens {
    private final ModelTokenCounter counter;
    private final String model;
    private final int input;

    ModelTokens(@Value("${keel.model}") String model,
                @Value("${keel.context-tokens}") int context,
                @Value("${keel.token-encoding}") String encoding,
                RunLimits limits, Optional<ModelTokenCounter> custom) {
        this.model = model.strip();
        if (context < 0 || context > 0 && context <= limits.maxOutputTokens())
            throw new IllegalArgumentException("上下文 Token 总量必须大于输出预算，或设为 0 关闭");
        this.input = context == 0 ? 0 : context - limits.maxOutputTokens();
        this.counter = input == 0 ? null : custom.orElseGet(() -> {
            var registry = Encodings.newLazyEncodingRegistry();
            var selected = encoding.isBlank() ? registry.getEncodingForModel(this.model) : registry.getEncoding(encoding.strip());
            var tokenizer = selected.orElseThrow(() ->
                    new IllegalArgumentException("没有匹配的分词器，请指定 KEEL_TOKEN_ENCODING 或提供 ModelTokenCounter"));
            return (name, json) -> tokenizer.countTokensOrdinary(json);
        });
    }

    boolean fits(byte[] payload) {
        if (counter == null) return true;
        int n = counter.count(model,new String(payload,StandardCharsets.UTF_8));
        if (n < 0) throw new IllegalStateException("分词器返回非法 Token 数量");
        return n <= input;
    }
}
