package com.keel;

import com.keel.hook.Call;
import io.opentelemetry.context.Context;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.*;

/** A separate pool prevents a full set of Runs waiting on their own executor. */
@Component
final class ParallelTools {
    @FunctionalInterface interface Execution { String run(Call call) throws Exception; }
    private record Result(int index, String text) {}
    private final ThreadPoolExecutor pool;

    ParallelTools(@Value("${keel.tool-parallelism}") int size, ThreadPoolExecutor runs) {
        if (size < 1) throw new IllegalArgumentException("工具并发数必须为正数");
        pool = new ThreadPoolExecutor(size,size,0,TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(Math.multiplyExact(size,runs.getMaximumPoolSize())),
                task -> new Thread(task,"keel-tool"));
    }

    List<String> execute(List<Call> calls, Execution action) throws Exception {
        var context = Context.current();
        var results = new String[calls.size()];
        var completed = new LinkedBlockingQueue<Future<Result>>();
        var jobs = new ArrayList<FutureTask<Result>>();
        try {
            for (int done = 0; done < calls.size(); done++) {
                while (jobs.size() < calls.size() && jobs.size()-done < pool.getMaximumPoolSize()) {
                    int i = jobs.size();
                    // Queue the same object we cancel. ExecutorCompletionService wraps
                    // its future, leaving a cancelled wrapper in the bounded work queue.
                    var job = new FutureTask<Result>(context.wrap(() -> new Result(i,action.run(calls.get(i))))) {
                        @Override protected void done() { completed.add(this); }
                    };
                    pool.execute(job);
                    jobs.add(job);
                }
                var result = completed.take().get();
                results[result.index()] = result.text();
            }
            return List.of(results);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception cause) throw cause;
            throw e;
        } finally {
            for (var job : jobs) if (job.cancel(true)) pool.remove(job);
        }
    }

    @PreDestroy void close() {
        for (var pending : pool.shutdownNow()) {
            if (pending instanceof Future<?> job) job.cancel(false);
        }
    }
}
