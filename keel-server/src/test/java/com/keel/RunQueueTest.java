package com.keel;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RunQueueTest {
    private final KeelApplication app = new KeelApplication();

    @Test void growsBeforeQueuingAndRejectsOnlyWhenBothLimitsAreReached() throws Exception {
        var pool = app.keelExecutor(1,3,2);
        var busy = new CountDownLatch(3);
        var release = new CountDownLatch(1);
        var completed = new AtomicInteger();
        try {
            for (int i=0;i<3;i++) pool.execute(() -> {
                busy.countDown();
                await(release);
            });
            assertTrue(busy.await(3,TimeUnit.SECONDS));
            assertEquals(3,pool.getPoolSize());
            assertTrue(pool.getQueue().isEmpty());
            Runnable queued = completed::incrementAndGet;
            pool.execute(queued);
            pool.execute(queued);
            assertThrows(RejectedExecutionException.class,() -> pool.execute(queued));
            assertTrue(pool.remove(queued));
            pool.execute(queued);
            assertEquals(0,completed.get());
        } finally {
            release.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(3,TimeUnit.SECONDS));
        }
        assertEquals(2,completed.get());
        assertThrows(RejectedExecutionException.class,() -> pool.execute(() -> {}));
        assertTrue(pool.getQueue().isEmpty());
    }

    @Test void aBurstBeyondThePrestartedWorkersDoesNotWaitForQueueSaturation() throws Exception {
        var pool = app.keelExecutor(16,32,32);
        var busy = new CountDownLatch(24);
        var release = new CountDownLatch(1);
        try {
            for (int i=0;i<24;i++) pool.execute(() -> {
                busy.countDown();
                await(release);
            });
            assertTrue(busy.await(3,TimeUnit.SECONDS));
            assertEquals(24,pool.getPoolSize());
            assertTrue(pool.getQueue().isEmpty());
        } finally {
            release.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(3,TimeUnit.SECONDS));
        }
    }

    @Test void concurrentSubmissionsCanUseEveryWorkerAndQueueSlot() throws Exception {
        var pool = app.keelExecutor(1,8,8);
        var clients = Executors.newFixedThreadPool(16);
        var start = new CyclicBarrier(16);
        var busy = new CountDownLatch(8);
        var release = new CountDownLatch(1);
        var completed = new AtomicInteger();
        try {
            var submissions = new ArrayList<Future<Void>>();
            for (int i=0;i<16;i++) submissions.add(clients.submit(() -> {
                start.await(3,TimeUnit.SECONDS);
                pool.execute(() -> {
                    busy.countDown();
                    await(release);
                    completed.incrementAndGet();
                });
                return null;
            }));
            for (var submission : submissions) submission.get(4,TimeUnit.SECONDS);
            assertTrue(busy.await(3,TimeUnit.SECONDS));
            assertEquals(8,pool.getQueue().size());
        } finally {
            release.countDown();
            clients.shutdownNow();
            pool.shutdown();
            assertTrue(pool.awaitTermination(3,TimeUnit.SECONDS));
        }
        assertEquals(16,completed.get());
    }

    @Test void rejectsInvalidSettingsBeforeStartingWorkers() {
        assertThrows(IllegalArgumentException.class,() -> app.keelExecutor(0,2,2));
        assertThrows(IllegalArgumentException.class,() -> app.keelExecutor(2,1,2));
        assertThrows(IllegalArgumentException.class,() -> app.keelExecutor(1,2,0));
    }

    private static void await(CountDownLatch latch) {
        try { latch.await(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
