package com.keel.memory;

import com.keel.api.MemoryContextEngine.*;
import com.keel.memory.MemoryStore.*;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.*;

/** L1. PostgreSQL is authoritative. All cache and embedding I/O runs outside its transactions. */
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

    boolean hasEpisodes() { return episodes.isPresent(); }

    Context load(Request request, int limit) {
        var cached = cache.map(c -> attempt("history read", () -> c.get(request), null)).orElse(null);
        return store.loadContext(request.scope(),request.ids().getSessionId(),limit,cached);
    }

    Basis emptyBasis(Request request) {
        return new Basis(store.memory(request.scope()).revision(), Set.of());
    }

    Map<String,String> recallEpisodes(Request request, Context context) {
        return attempt("episode recall", () -> episodes.orElseThrow().find(request,context.snapshot()), Map.of());
    }

    void commit(Request request, Context context, Basis basis, Answer answer, MemoryProposal proposal, boolean index) {
        var turn = store.recordTurn(request,basis,answer,proposal);
        boolean embed = index && episodes.isPresent() && !turn.dependencies().contains(MemoryStore.PENDING);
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
