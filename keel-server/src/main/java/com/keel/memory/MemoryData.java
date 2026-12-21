package com.keel.memory;

import com.keel.memory.MemoryStore.*;
import com.keel.protocol.Episode;
import com.keel.protocol.MemoryPage;
import com.keel.protocol.MemoryRead;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.*;

/** PostgreSQL is authoritative. All cache and embedding I/O runs outside its transactions. */
@Component
public class MemoryData {
    private static final Logger log = LoggerFactory.getLogger(MemoryData.class);
    private final ShortTermStore store;
    private final LongTermStore items;
    private final IndexStore index;
    private final TransactionTemplate reads;
    private final Optional<HistoryCache> cache;
    private final Optional<VectorIndex> episodes;
    private final Optional<VectorIndex> itemVectors;
    private final ApplicationEventPublisher events;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(1,2,30,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128), task -> new Thread(task,"keel-memory"),
            (task,pool) -> log.warn("Memory update skipped, queue full or closing"));

    MemoryData(ShortTermStore store, LongTermStore items, IndexStore index, PlatformTransactionManager tx,
               Optional<HistoryCache> cache, Optional<VectorIndex> vectors, ApplicationEventPublisher events) {
        this.store = store;
        this.items = items;
        this.index = index;
        this.reads = new TransactionTemplate(tx);
        reads.setReadOnly(true);
        reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.cache = cache;
        this.episodes = vectors.filter(v -> v.episodes);
        this.itemVectors = vectors.filter(v -> v.items);
        this.events = events;
    }

    @PreDestroy void close() { workers.shutdownNow(); }

    public Context load(Request request, int limit) {
        var cached = cache.map(c -> attempt("history read", () -> c.get(request), null)).orElse(null);
        return store.loadContext(request.scope(),request.session(),limit,cached);
    }

    public Basis emptyBasis(Request request) {
        return new Basis(items.snapshot(request.scope()).revision(), Set.of());
    }

    public MemoryPage read(Request request, MemoryRead options) {
        int limit = options.getHistoryLimit(), topK = options.getTopK();
        if (limit < 0 || options.getBefore() < 0 || topK < 0 || options.getEpisodeOffset() < 0
                || (topK > 0 && request.query().isBlank()) || (topK == 0 && options.getEpisodeOffset() != 0))
            throw new IllegalArgumentException("记忆查询参数无效");
        var result = MemoryPage.newBuilder();
        var query = options.getItems();
        int reserve = topK > 0 && episodes.isPresent() ? 256 * 1024 : 0;
        if (options.hasItems()) index.validate(query);
        var snapshot = reads.execute(status -> {
            var current = items.snapshot(request.scope());
            result.setRevision(current.revision()).putAllFacts(current.values().facts());
            if (limit > 0) store.history(request,current,limit,options.getBefore(),result);
            if (options.hasItems() && !query.hasSemantic())
                index.lookup(request.scope(),query,result,PageSlice.remaining(result)-reserve);
            return current;
        });
        if (!request.runId().isEmpty()) store.pin(request,snapshot.revision());
        if (query.hasSemantic()) itemVectors.ifPresent(v -> {
            var slice = attempt("semantic recall", () -> v.nearest(request.scope(),snapshot.revision(),query,
                    PageSlice.remaining(result)-reserve), null);
            if (slice == null) return;
            result.addAllItems(slice.rows());
            if (slice.more()) result.setNextSemanticOffset(query.getSemanticOffset()+slice.rows().size());
        });
        if (topK > 0) episodes.ifPresent(v -> {
            var slice = attempt("episode recall", () -> v.find(request,snapshot,topK,
                    options.getEpisodeOffset(),PageSlice.remaining(result)),null);
            if (slice == null) return;
            result.addAllEpisodes(slice.rows());
            if (slice.more()) result.setNextEpisodeOffset(options.getEpisodeOffset()+slice.rows().size());
        });
        return result.build();
    }

    List<Episode> search(Request request, Snapshot snapshot, int limit) {
        if (limit == 0 || episodes.isEmpty()) return List.of();
        return attempt("episode recall", () -> episodes.get().find(request,snapshot,limit,0,PageSlice.HISTORY).rows(), List.of());
    }

    record TurnWritten(Request request, Context context, History turn, boolean embed) {}

    public void commit(Request request, Context context, Basis basis, Turn answer, boolean eligible) {
        boolean indexable = eligible && episodes.isPresent();
        var turn = store.recordTurn(request,basis,answer,indexable);
        boolean embed = indexable && !turn.dependencies().contains(MemoryStore.EXACT_REVISION);
        if (context != null && (embed || cache.isPresent()))
            events.publishEvent(new TurnWritten(request,context,turn,embed));
    }

    @TransactionalEventListener
    void onTurn(TurnWritten e) {
        cache.ifPresent(c -> submit("history update", () -> c.put(e.request(),e.context(),e.turn())));
        if (e.embed()) episodes.ifPresent(v -> submit("episode indexing", () -> v.indexTurn(e.turn().runId())));
    }

    @TransactionalEventListener
    void onItem(LongTermStore.Written e) {
        itemVectors.ifPresent(v -> submit("item indexing", () -> v.indexItem(e.scope(),e.version())));
    }

    private interface Update { void run() throws Exception; }

    private void submit(String name, Update update) {
        workers.execute(() -> attempt(name, () -> { update.run(); return null; }, null));
    }

    private static <T> T attempt(String operation, Callable<T> task, T fallback) {
        try {
            return task.call();
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("Skipped {} ({})", operation, failure.getClass().getSimpleName());
            return fallback;
        }
    }
}
