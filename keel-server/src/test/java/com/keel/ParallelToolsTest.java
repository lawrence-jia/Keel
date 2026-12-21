package com.keel;

import com.keel.hook.Call;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class ParallelToolsTest {
    @Test void cancellingAnEntirelyQueuedBatchReleasesToolSlotsImmediately() throws Exception {
        var runs = new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new LinkedBlockingQueue<>());
        var tools = new ParallelTools(1,runs);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = List.of(Call.getDefaultInstance(),Call.getDefaultInstance());
        var busy = new FutureTask<>(() -> tools.execute(calls,call -> {
            entered.countDown();
            assertTrue(release.await(5,TimeUnit.SECONDS));
            return "ok";
        }));
        new Thread(busy).start();
        try {
            assertTrue(entered.await(2,TimeUnit.SECONDS));
            // With one tool worker and one queue slot, a second cancellation will fail
            // with rejection if the first cancelled batch still occupies the queue.
            for (int i=0;i<2;i++) {
                var pending = new FutureTask<>(() -> tools.execute(calls,call -> fail("cancelled tool ran")));
                var caller = new Thread(pending);
                caller.start();
                long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
                while (!pending.isDone() && caller.getState() != Thread.State.WAITING && System.nanoTime()<deadline)
                    Thread.sleep(1);
                caller.interrupt();
                var error = assertThrows(ExecutionException.class,() -> pending.get(2,TimeUnit.SECONDS));
                assertInstanceOf(InterruptedException.class,error.getCause());
            }
            release.countDown();
            assertEquals(List.of("ok","ok"),busy.get(2,TimeUnit.SECONDS));
        } finally {
            release.countDown();
            tools.close();
            runs.shutdownNow();
        }
    }
}
