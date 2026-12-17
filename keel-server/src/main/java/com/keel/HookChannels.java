package com.keel;

import io.grpc.Channel;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

/** Share only the transport. Keys are unresolved service names, never backend instances. */
@Component
final class HookChannels {
    private static final class Entry {
        final ManagedChannel channel;
        int inFlight;
        long idleSince;

        Entry(InetSocketAddress service) {
            String host = service.getHostString();
            var builder = ManagedChannelBuilder.forTarget("dns:///" + host + ":" + service.getPort()).disableRetry();
            if ("127.0.0.1".equals(host)) builder.usePlaintext();
            channel = builder.build();
        }
    }

    private final Map<InetSocketAddress,Entry> entries = new HashMap<>();
    private final long idleNanos;
    private boolean closed;

    HookChannels(@Value("${keel.hook-channel-idle}") Duration idle) {
        if (idle.isNegative()) throw new IllegalArgumentException("Channel 空闲时间不能为负数");
        idleNanos = idle.toNanos();
    }

    <T> T use(InetSocketAddress service, Function<Channel,T> rpc) {
        Entry entry;
        synchronized (this) {
            if (closed) throw new IllegalStateException("Hook channels closed");
            entry = entries.computeIfAbsent(service, Entry::new);
            entry.inFlight++;
        }
        try {
            return rpc.apply(entry.channel);
        } finally {
            synchronized (this) {
                if (--entry.inFlight == 0) entry.idleSince = System.nanoTime();
            }
        }
    }

    @Scheduled(fixedDelay = 60_000)
    synchronized void evictIdle() {
        long now = System.nanoTime();
        entries.values().removeIf(entry -> {
            if (entry.inFlight != 0 || now - entry.idleSince < idleNanos) return false;
            entry.channel.shutdown();
            return true;
        });
    }

    @PreDestroy synchronized void close() {
        closed = true;
        entries.values().forEach(entry -> entry.channel.shutdownNow());
        entries.clear();
    }
}
