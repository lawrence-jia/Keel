package com.keel;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Prefer an idle worker, then grow the pool, then buffer a bounded number of Runs. */
final class RunQueue extends LinkedBlockingQueue<Runnable> {
    private final ThreadPoolExecutor workers;
    private final AtomicInteger outstanding = new AtomicInteger();
    private final int backlog;

    static ThreadPoolExecutor createExecutor(int core, int max, int capacity) {
        var queue = new RunQueue(core,max,capacity);
        queue.workers.prestartAllCoreThreads();
        return queue.workers;
    }

    private RunQueue(int core, int max, int capacity) {
        // Prestarted workers also receive their next task through this queue. Reserve
        // space for those handoffs and enforce the admission limit before dispatch.
        super(Math.addExact(max,capacity));
        this.backlog = capacity;
        workers = new ThreadPoolExecutor(core,max,60,TimeUnit.SECONDS,this,this::retryOffer) {
            @Override public void execute(Runnable task) {
                int count = outstanding.incrementAndGet();
                try {
                    if (count > getMaximumPoolSize() + backlog) throw new RejectedExecutionException();
                    super.execute(task);
                } catch (RuntimeException | Error ex) {
                    outstanding.decrementAndGet();
                    throw ex;
                }
            }

            @Override protected void afterExecute(Runnable task, Throwable failure) {
                outstanding.decrementAndGet();
            }

            @Override public boolean remove(Runnable task) {
                if (!super.remove(task)) return false;
                // During shutdown execute() itself can remove and reject a just-enqueued task.
                if (!isShutdown()) outstanding.decrementAndGet();
                return true;
            }
        };
    }

    @Override public int remainingCapacity() {
        int waiting = Math.max(0,outstanding.get() - workers.getMaximumPoolSize());
        return Math.max(0,backlog - waiting);
    }

    @Override public boolean offer(Runnable task) {
        int poolSize = workers.getPoolSize();
        // A worker can have taken a task but not yet be counted as active. Include
        // these handoffs when asking ThreadPoolExecutor to start another worker.
        if (poolSize < workers.getMaximumPoolSize() && outstanding.get() > poolSize) return false;
        return super.offer(task);
    }

    private void retryOffer(Runnable task, ThreadPoolExecutor pool) {
        // A concurrent submission may have taken the last worker slot after offer().
        // Retry the real queue once, retaining the executor's shutdown check.
        if (pool.isShutdown() || !super.offer(task) || (pool.isShutdown() && pool.remove(task)))
            throw new RejectedExecutionException();
    }
}
