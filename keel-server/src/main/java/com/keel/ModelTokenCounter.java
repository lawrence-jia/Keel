package com.keel;

/** Optional thread-safe Spring bean for a gateway's native tokenizer and chat template. */
@FunctionalInterface
public interface ModelTokenCounter {
    int count(String model, String messagesAndToolsJson);
}
