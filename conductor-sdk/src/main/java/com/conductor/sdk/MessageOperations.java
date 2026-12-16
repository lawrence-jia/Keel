package com.conductor.sdk;

import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * White-box manipulation contract for an Agent's live {@code messages} buffer and artifacts.
 * Business services invoke these operations inside lifecycle hooks or proactively via {@link ConductorAgentWorker}.
 */
public interface MessageOperations {
    List<AgentMessage> snapshot();

    int size();

    AgentMessage get(int index);

    void prependSystem(String content);

    void appendSystem(String content);

    void append(AgentMessage message);

    void insert(int index, AgentMessage message);

    void replace(int index, AgentMessage message);

    void transform(UnaryOperator<AgentMessage> transformer);

    void removeIf(Predicate<AgentMessage> predicate);

    void retainLastNonSystem(int maxNonSystem);

    String artifact(String key);

    Map<String, String> artifacts();

    void putArtifact(String key, String value);

    List<String> mutations();

    void recordNote(String description);
}
