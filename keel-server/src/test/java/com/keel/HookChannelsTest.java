package com.keel;

import io.grpc.ManagedChannel;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class HookChannelsTest {
    @Test void serviceNamesStayUnresolvedAndPlaintextIsLocalOnly() {
        var service = HookFinder.address("Finance-Hooks.finance.svc:9443","prod");
        assertTrue(service.isUnresolved());
        assertEquals("finance-hooks.finance.svc",service.getHostString());
        assertThrows(GlobalErrors.BizException.class, () -> HookFinder.address("127.0.0.1:9443","prod"));
        assertThrows(GlobalErrors.BizException.class, () -> HookFinder.address("192.168.1.1:9443","local"));
    }

    @Test void overlappingCallsShareOneChannelAndKeepItAlive() throws Exception {
        var channels = new HookChannels(Duration.ZERO);
        var address = HookFinder.address("127.0.0.1:9443","local");
        var started = new CompletableFuture<ManagedChannel>();
        var release = new CompletableFuture<Void>();
        var worker = CompletableFuture.runAsync(() -> channels.use(address, channel -> {
            started.complete((ManagedChannel)channel);
            return release.orTimeout(3,TimeUnit.SECONDS).join();
        }));
        try {
            var first = started.get(2,TimeUnit.SECONDS);
            assertSame(first,channels.use(address,channel -> channel));
            channels.evictIdle();
            assertFalse(first.isShutdown());
            release.complete(null);
            worker.get(1,TimeUnit.SECONDS);
            channels.evictIdle();
            assertTrue(first.isShutdown());
        } finally {
            release.complete(null);
            channels.close();
        }
    }

    @Test void failedCallsReleaseChannelsAndShutdownClosesAllAddresses() {
        var channels = new HookChannels(Duration.ZERO);
        var address = HookFinder.address("127.0.0.1:9443","local");
        ManagedChannel first = channels.use(address, ManagedChannel.class::cast);
        try {
            assertThrows(IllegalStateException.class, () -> channels.use(address, channel -> {
                assertSame(first,channel);
                throw new IllegalStateException("RPC failed");
            }));
            channels.evictIdle();
            assertTrue(first.isShutdown());
            var next = channels.use(address, ManagedChannel.class::cast);
            assertNotSame(first,next);
            var other = HookFinder.address("127.0.0.1:9444","local");
            var separate = channels.use(other, ManagedChannel.class::cast);
            assertNotSame(next,separate);
            channels.close();
            assertTrue(next.isShutdown());
            assertTrue(separate.isShutdown());
            assertThrows(IllegalStateException.class, () -> channels.use(address, channel -> channel));
        } finally { channels.close(); }
    }
}
