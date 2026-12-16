package com.conductor.sdk;

import com.conductor.sdk.AgentMessage.Role;

import java.util.*;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * Default mutable implementation of {@link MessageOperations} recording every structural change.
 */
public final class MutableMessageBuffer implements MessageOperations {
    private final List<AgentMessage> messages;
    private final Map<String, String> artifacts;
    private final List<String> mutationLogs = new ArrayList<>();

    public MutableMessageBuffer(List<AgentMessage> initialMessages, Map<String, String> initialArtifacts) {
        this.messages = new ArrayList<>(initialMessages == null ? List.of() : initialMessages);
        this.artifacts = new LinkedHashMap<>(initialArtifacts == null ? Map.of() : initialArtifacts);
    }

    @Override
    public List<AgentMessage> snapshot() {
        return List.copyOf(messages);
    }

    @Override
    public int size() {
        return messages.size();
    }

    @Override
    public AgentMessage get(int index) {
        return messages.get(index);
    }

    @Override
    public void prependSystem(String content) {
        if (content == null || content.isBlank()) return;
        messages.add(0, AgentMessage.system(content));
        mutationLogs.add("prependSystem(len=" + content.length() + ")");
    }

    @Override
    public void appendSystem(String content) {
        if (content == null || content.isBlank()) return;
        int insertAt = 0;
        while (insertAt < messages.size() && messages.get(insertAt).role() == Role.SYSTEM) {
            insertAt++;
        }
        messages.add(insertAt, AgentMessage.system(content));
        mutationLogs.add("appendSystem(index=" + insertAt + ", len=" + content.length() + ")");
    }

    @Override
    public void append(AgentMessage message) {
        if (message == null) return;
        messages.add(message);
        mutationLogs.add("append(" + message.role() + ", len=" + message.content().length() + ")");
    }

    @Override
    public void insert(int index, AgentMessage message) {
        if (message == null) return;
        int clamped = Math.max(0, Math.min(index, messages.size()));
        messages.add(clamped, message);
        mutationLogs.add("insert(index=" + clamped + ", role=" + message.role() + ")");
    }

    @Override
    public void replace(int index, AgentMessage message) {
        if (message == null || index < 0 || index >= messages.size()) return;
        messages.set(index, message);
        mutationLogs.add("replace(index=" + index + ", role=" + message.role() + ")");
    }

    @Override
    public void transform(UnaryOperator<AgentMessage> transformer) {
        if (transformer == null) return;
        int changed = 0;
        for (int i = 0; i < messages.size(); i++) {
            AgentMessage prev = messages.get(i);
            AgentMessage next = transformer.apply(prev);
            if (next != null && !next.equals(prev)) {
                messages.set(i, next);
                changed++;
            }
        }
        if (changed > 0) mutationLogs.add("transform(changed=" + changed + ")");
    }

    @Override
    public void removeIf(Predicate<AgentMessage> predicate) {
        if (predicate == null) return;
        int before = messages.size();
        messages.removeIf(predicate);
        int removed = before - messages.size();
        if (removed > 0) mutationLogs.add("removeIf(removed=" + removed + ")");
    }

    @Override
    public void retainLastNonSystem(int maxNonSystem) {
        if (maxNonSystem <= 0) return;
        List<AgentMessage> systemMsgs = new ArrayList<>();
        List<AgentMessage> nonSystem = new ArrayList<>();
        for (AgentMessage m : messages) {
            if (m.role() == Role.SYSTEM) systemMsgs.add(m);
            else nonSystem.add(m);
        }
        if (nonSystem.size() <= maxNonSystem) return;
        int cut = nonSystem.size() - maxNonSystem;
        // Never orphan a TOOL result from its preceding ASSISTANT(toolCalls) message.
        while (cut < nonSystem.size() && nonSystem.get(cut).role() == Role.TOOL) {
            cut++;
        }
        List<AgentMessage> kept = nonSystem.subList(cut, nonSystem.size());
        int prevCount = nonSystem.size();
        messages.clear();
        messages.addAll(systemMsgs);
        messages.addAll(kept);
        mutationLogs.add("retainLastNonSystem(" + maxNonSystem + "): " + prevCount + " -> " + kept.size());
    }

    @Override
    public String artifact(String key) {
        return key == null ? null : artifacts.get(key);
    }

    @Override
    public Map<String, String> artifacts() {
        return Collections.unmodifiableMap(artifacts);
    }

    @Override
    public void putArtifact(String key, String value) {
        if (key == null || key.isBlank()) return;
        if (value == null) {
            artifacts.remove(key);
            mutationLogs.add("removeArtifact(" + key + ")");
        } else {
            artifacts.put(key, value);
            mutationLogs.add("putArtifact(" + key + ", len=" + value.length() + ")");
        }
    }

    @Override
    public List<String> mutations() {
        return List.copyOf(mutationLogs);
    }

    @Override
    public void recordNote(String description) {
        if (description != null && !description.isBlank()) {
            mutationLogs.add(description.trim());
        }
    }
}
