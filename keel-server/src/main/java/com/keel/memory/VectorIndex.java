package com.keel.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.memory.MemoryStore.*;
import com.keel.protocol.*;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

@Component
@ConditionalOnExpression("${keel.memory.episodes} or ${keel.memory.item-vectors}")
final class VectorIndex {
    final boolean episodes;
    final boolean items;
    private final JdbcTemplate db;
    private final TransactionTemplate reads;
    private final ObjectMapper json;
    private final URI url;
    private final String model;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(300)).build();

    VectorIndex(JdbcTemplate db, PlatformTransactionManager tx, ObjectMapper json, @Value("${keel.memory.embedding-url}") URI url,
                @Value("${keel.memory.embedding-model}") String model,
                @Value("${keel.memory.episodes}") boolean episodes,
                @Value("${keel.memory.item-vectors}") boolean items) {
        this.episodes = episodes;
        this.items = items;
        if (url == null || url.getHost() == null || !Set.of("http","https").contains(url.getScheme()) || model.isBlank())
            throw new IllegalArgumentException("请配置内部向量服务地址与模型");
        this.db = db;
        this.reads = new TransactionTemplate(tx);
        this.reads.setReadOnly(true);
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

    PageSlice<MemoryItem> nearest(String scope, long revision, ItemQuery query, int bytes) throws IOException, InterruptedException {
        var args = new ArrayList<Object>(List.of(scope,revision,model));
        String sql = IndexStore.COLUMNS + """
                JOIN t_keel_item_embedding v ON v.scope=i.scope AND v.version=i.version
                JOIN t_keel_memory m ON m.scope=i.scope
                WHERE i.scope=? AND m.head=? AND v.model=?
                """ + IndexStore.filters(query,args);
        args.add(embed(query.getSemantic()));
        int limit = IndexStore.limit(query);
        args.add((long)limit+1);
        args.add(query.getSemanticOffset());
        return reads.execute(st -> PageSlice.read(db,MemoryPage.ITEMS_FIELD_NUMBER,bytes,limit,
                sql + " ORDER BY v.embedding <=> ?::vector,i.version DESC LIMIT ? OFFSET ?",IndexStore.ITEM,args.toArray()));
    }

    void indexTurn(String id) throws IOException, InterruptedException {
        var text = db.queryForList("""
                SELECT q.content || chr(10) || a.content FROM v_keel_live_episode v
                JOIN t_keel_message q ON q.id=v.user_message_id
                JOIN t_keel_message a ON a.id=v.assistant_message_id WHERE v.run_id=?
                """,String.class,id);
        if (text.isEmpty()) return;
        String vector = embed(text.get(0));
        db.update("""
                INSERT INTO t_keel_episode(run_id,generation,model,embedding)
                SELECT run_id,generation,?,?::vector FROM v_keel_live_episode WHERE run_id=?
                ON CONFLICT (run_id) DO UPDATE SET generation=excluded.generation,
                    model=excluded.model,embedding=excluded.embedding
                WHERE t_keel_episode.model<>excluded.model OR t_keel_episode.generation<>excluded.generation
                """,model,vector,id);
    }

    void indexItem(String scope, long version) throws IOException, InterruptedException {
        var text = db.queryForList("""
                SELECT item_key || ' ' || body::text FROM t_keel_memory_item i
                WHERE scope=? AND version=? AND NOT EXISTS (
                    SELECT 1 FROM t_keel_item_embedding v WHERE v.scope=i.scope AND v.version=i.version AND v.model=?)
                """,String.class,scope,version,model);
        if (text.isEmpty()) return;
        String vector = embed(text.get(0));
        // A concurrent delete or replace cannot resurrect this immutable version.
        db.update("""
                INSERT INTO t_keel_item_embedding(scope,version,model,embedding)
                SELECT scope,version,?,?::vector FROM t_keel_memory_item WHERE scope=? AND version=?
                ON CONFLICT (scope,version) DO UPDATE SET model=excluded.model,embedding=excluded.embedding
                WHERE t_keel_item_embedding.model<>excluded.model
                """,model,vector,scope,version);
    }

    // One bounded keyset scan per tick. Never occupy the cancellation scheduler or hold
    // database connections while waiting on the embedding service. Retry on the next pass.
    private static final Logger log = LoggerFactory.getLogger(VectorIndex.class);
    private static final int BATCH = 128;
    private final ScheduledExecutorService repair = Executors.newSingleThreadScheduledExecutor(
            task -> new Thread(task,"keel-index-repair"));
    private long generation, version;
    private String scope = "";

    @PostConstruct void start() {
        repair.scheduleWithFixedDelay(this::sweep,3,3,TimeUnit.SECONDS);
    }

    @PreDestroy void close() { repair.shutdownNow(); }

    void sweep() {
        try { if (items) repairItems(); }
        catch (Exception e) { log.warn("Item index repair deferred ({})",e.getClass().getSimpleName()); }
        if (repair.isShutdown()) return;
        try { if (episodes) repairTurns(); }
        catch (Exception e) { log.warn("Episode index repair deferred ({})",e.getClass().getSimpleName()); }
    }

    private void repairItems() throws IOException, InterruptedException {
        record Item(String scope, long version, boolean missing) {}
        var rows = db.query("""
                SELECT i.scope,i.version,v.model IS DISTINCT FROM ?
                FROM t_keel_memory_item i LEFT JOIN t_keel_item_embedding v USING(scope,version)
                WHERE (i.scope,i.version)>(?,?) ORDER BY i.scope,i.version LIMIT ?
                """,(rs,i) -> new Item(rs.getString(1),rs.getLong(2),rs.getBoolean(3)),model,scope,version,BATCH);
        for (var row : rows) {
            scope = row.scope();
            version = row.version();
            if (row.missing()) indexItem(scope,version);
        }
        if (rows.size() < BATCH) {
            scope = "";
            version = 0;
        }
    }

    private void repairTurns() throws IOException, InterruptedException {
        record Turn(long generation, String id, boolean live, boolean indexed) {}
        var rows = db.query("""
                SELECT c.generation,c.run_id,live.run_id IS NOT NULL,
                       e.model=? AND e.generation=c.generation
                FROM t_keel_context_turn c LEFT JOIN t_keel_episode e USING(run_id)
                LEFT JOIN v_keel_live_episode live ON live.run_id=c.run_id
                WHERE c.indexable AND c.generation>? ORDER BY c.generation LIMIT ?
                """,(rs,i) -> new Turn(rs.getLong(1),rs.getString(2),rs.getBoolean(3),rs.getBoolean(4)),
                model,generation,BATCH);
        for (var row : rows) {
            generation = row.generation();
            if (!row.live()) {
                db.update("""
                        WITH expired AS (
                            UPDATE t_keel_context_turn SET indexable=false WHERE run_id=? RETURNING run_id
                        )
                        DELETE FROM t_keel_episode WHERE run_id IN (SELECT run_id FROM expired)
                        """,row.id());
            } else if (!row.indexed()) {
                indexTurn(row.id());
            }
        }
        if (rows.size() < BATCH) generation = 0;
    }

    PageSlice<Episode> find(Request request, Snapshot snapshot, int limit, long offset, int bytes) throws IOException, InterruptedException {
        var vector = embed(request.query());
        return reads.execute(st -> PageSlice.read(db,MemoryPage.EPISODES_FIELD_NUMBER,bytes,limit,"""
                SELECT v.run_id,left(q.content,300),left(a.content,300),e.embedding <=> ?::vector AS distance
                FROM v_keel_live_episode v JOIN t_keel_episode e USING(run_id,generation)
                JOIN t_keel_message q ON q.id=v.user_message_id
                JOIN t_keel_message a ON a.id=v.assistant_message_id
                LEFT JOIN t_keel_memory m ON m.scope=v.scope
                WHERE v.scope=? AND v.conversation_id<>? AND coalesce(m.head,0)=? AND e.model=?
                ORDER BY distance,v.generation DESC LIMIT ? OFFSET ?
                """, (rs,i) -> Episode.newBuilder().setTurn(MemoryTurn.newBuilder().setRunId(rs.getString(1))
                        .setQuestion(rs.getString(2)).setAnswer(rs.getString(3))).setDistance(rs.getDouble(4)).build(),
                vector,request.scope(),request.session(),snapshot.revision(),model,(long)limit+1,offset));
    }
}
