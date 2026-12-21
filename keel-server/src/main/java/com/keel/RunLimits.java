package com.keel;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Capacity settings only. Byte limits use UTF-8. */
@ConfigurationProperties("keel")
public record RunLimits(int maxQueryChars, int maxInputBytes, int maxOutputTokens, int maxAnswerChars,
                        int historyBytes) {
    public RunLimits {
        if (maxQueryChars < 1 || maxInputBytes < 1 || maxOutputTokens < 1 || maxAnswerChars < 1
                || historyBytes < 1)
            throw new IllegalArgumentException("Keel 运行容量必须为正数");
    }
}
