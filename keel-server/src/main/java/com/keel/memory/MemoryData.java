package com.keel.memory;

import com.keel.memory.MemoryStore.*;
import com.keel.protocol.Episode;
import com.keel.protocol.MemoryPage;
import com.keel.protocol.MemoryRead;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.*;

/** PostgreSQL is authoritative. All cache and embedding I/O runs outside its transactions. */
@Component
public class MemoryData {
    private static final Logger log = LoggerFactory.getLogger(MemoryData.class);
    private final MemoryStore store;
    private final Optional<HistoryCache> cache;
    private final Optional<EpisodeIndex> episodes;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(1,2,30,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128), task -> new Thread(task,"keel-memory"),
            (task,pool) -> log.warn("Memory update skipped, queue full or closing"));

    MemoryData(MemoryStore store, Optional<HistoryCache> cache, Optional<EpisodeIndex> episodes) {
        this.store = store;
        this.cache = cache;
        this.episodes = episodes;
    }

    @PreDestroy void close() { workers.shutdownNow(); }

    public Context load(Request request, int limit) {
        var cached = cache.map(c -> attempt("history read", () -> c.get(request), null)).orElse(null);
        return store.loadContext(request.scope(),request.session(),limit,cached);
    }

    public Basis emptyBasis(Request request) {
        return new Basis(store.memory(request.scope()).revision(), Set.of());
    }

    public MemoryPage read(Request request, MemoryRead options) {
        int limit = options.getHistoryLimit(), topK = options.getTopK();
        if (limit < 0 || limit > 20 || options.getBefore() < 0 || topK < 0 || topK > 10
                || request.query().length() > 4000 || (topK > 0 && request.query().isBlank()))
            throw new IllegalArgumentException("记忆查询参数无效");
        var page = store.page(request,limit,options.getBefore());
        var snapshot = page.snapshot();
        if (!request.runId().isEmpty()) store.pin(request,snapshot.revision());
        return MemoryPage.newBuilder().setRevision(snapshot.revision()).putAllFacts(snapshot.values().facts())
                .addAllHistory(page.history()).setNextBefore(page.next())
                .addAllEpisodes(search(request,snapshot,topK)).build();
    }

    List<Episode> search(Request request, Snapshot snapshot, int limit) {
        if (limit == 0 || episodes.isEmpty()) return List.of();
        return attempt("episode recall", () -> episodes.orElseThrow().find(request,snapshot,limit), List.of());
    }

    public void commit(Request request, Context context, Basis basis, Turn answer, boolean index) {
        var turn = store.recordTurn(request,basis,answer);
        boolean embed = index && episodes.isPresent() && !turn.dependencies().contains(MemoryStore.EXACT_REVISION);
        if (context == null || (!embed && cache.isEmpty())) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                workers.execute(() -> {
                    cache.ifPresent(c -> attempt("history update", () -> {
                        c.put(request,context,turn);
                        return null;
                    }, null));
                    if (embed) attempt("episode indexing", () -> episodes.orElseThrow().index(turn), 0);
                });
            }
        });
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
