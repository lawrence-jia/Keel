package com.keel;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named="keel.docker.tests", matches="true")
class DockerSandboxTest {
    private final SandboxProvider sandbox = new DockerSandbox();

    @Test void isolatedAndDisposable() throws Exception {
        try (var lease = sandbox.acquire()) {
            assertEquals("65534\n", lease.run("touch /tmp/marker; id -u"));
        }
        try (var lease = sandbox.acquire()) {
            assertEquals("fresh", lease.run("test ! -f /tmp/marker && printf fresh"));
        }
    }

    @Test void nonzeroExitFailsClosed() throws Exception {
        try (var lease = sandbox.acquire()) {
            assertThrows(IOException.class, () -> lease.run("exit 9"));
        }
    }

    @Test void cancellationClosesLiveContainer() throws Exception {
        var started = new CountDownLatch(1);
        var result = new FutureTask<Void>(() -> {
            try (var lease = sandbox.acquire()) {
                started.countDown();
                lease.run("sleep 20");
            }
            return null;
        });
        var thread = new Thread(result);
        thread.start();
        assertTrue(started.await(5,TimeUnit.SECONDS));
        Thread.sleep(500);
        thread.interrupt();
        var error = assertThrows(ExecutionException.class, () -> result.get(7,TimeUnit.SECONDS));
        assertInstanceOf(InterruptedException.class,error.getCause());
        assertEquals(0,error.getCause().getSuppressed().length);
    }
}
