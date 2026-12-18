package com.keel.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.memory.MemoryStore.*;
import com.keel.protocol.Episode;
import com.keel.protocol.MemoryTurn;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

@Component
@ConditionalOnProperty(name = "keel.memory.episodes", havingValue = "true")
final class EpisodeIndex {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final URI url;
    private final String model;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(300)).build();

    EpisodeIndex(JdbcTemplate db, ObjectMapper json, @Value("${keel.memory.embedding-url}") URI url,
                 @Value("${keel.memory.embedding-model}") String model) {
        if (url == null || url.getHost() == null || !Set.of("http","https").contains(url.getScheme()) || model.isBlank())
            throw new IllegalArgumentException("请配置内部向量服务地址与模型");
        this.db = db;
        this.json = json;
        this.url = url;
        this.model = model;
    }

    private String embed(String text) throws IOException, InterruptedException {
        var body = json.writeValueAsString(Map.of("input",text,"model",model));
        var request = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(1))
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        var response = http.send(request,HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IOException("embedding unavailable");
        var vector = json.readTree(response.body()).at("/data/0/embedding");
        if (!vector.isArray() || vector.isEmpty() || vector.size() > 16000) throw new IOException("invalid embedding");
        for (var n : vector) if (!n.isNumber() || !Float.isFinite(n.floatValue())) throw new IOException("invalid element");
        return vector.toString();
    }

    int index(History turn) throws IOException, InterruptedException {
        var vector = embed(turn.pair().question() + "\n" + turn.pair().answer());
        // Recheck after the network call. A clear or a concurrent edit can invalidate the source.
        return db.update("""
                INSERT INTO t_keel_episode(run_id,generation,model,embedding)
                SELECT r.id,c.generation,?,?::vector
                FROM t_keel_run r JOIN t_keel_context_turn c ON c.run_id=r.id
                JOIN t_keel_session s ON s.conversation_id=r.conversation_id
                LEFT JOIN t_keel_memory m ON m.scope=r.scope
                WHERE r.id=? AND r.status='SUCCESS' AND c.generation>s.context_cutoff
                  AND (c.expires_at IS NULL OR c.expires_at>now())
                  AND c.revision=coalesce(m.head,0) AND c.revision=? AND NOT (0=ANY(c.dependencies))
                ON CONFLICT (run_id) DO NOTHING
                """,model,vector,turn.runId(),turn.revision());
    }

    List<Episode> find(Request request, Snapshot snapshot, int limit) throws IOException, InterruptedException {
        var vector = embed(request.query());
        return db.query("""
                SELECT r.id,left(q.content,300),left(a.content,300),e.embedding <=> ?::vector AS distance
                FROM t_keel_run r JOIN t_keel_context_turn c ON c.run_id=r.id
                JOIN t_keel_episode e ON e.run_id=c.run_id AND e.generation=c.generation
                JOIN t_keel_session s ON s.conversation_id=r.conversation_id
                JOIN t_keel_message q ON q.id=r.user_message_id
                JOIN t_keel_message a ON a.id=r.assistant_message_id
                LEFT JOIN t_keel_memory m ON m.scope=r.scope
                WHERE r.scope=? AND r.conversation_id<>? AND r.status='SUCCESS' AND c.generation>s.context_cutoff
                  AND (c.expires_at IS NULL OR c.expires_at>now())
                  AND coalesce(m.head,0)=? AND c.dependencies <@ ?::bigint[] AND e.model=?
                ORDER BY distance,c.generation DESC LIMIT ?
                """, (rs,i) -> Episode.newBuilder().setTurn(MemoryTurn.newBuilder().setRunId(rs.getString(1))
                        .setQuestion(rs.getString(2)).setAnswer(rs.getString(3))).setDistance(rs.getDouble(4)).build(),
                vector,request.scope(),request.session(),snapshot.revision(),
                snapshot.versions().toArray(Long[]::new),model,limit);
    }
}
