package com.keel.runtime;

import com.keel.hook.ExecutionContext;

import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/** One deadline and cancellation signal for the whole run. Only the snapshot crosses the RPC boundary. */
public record RunContext(ExecutionContext ids, long deadline, BooleanSupplier cancelled) {
    public long remainingMs() throws TimeoutException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new CancellationException();
        long remaining = deadline - System.currentTimeMillis();
        if (remaining <= 0) throw new TimeoutException();
        return remaining;
    }

    public ExecutionContext atStep(int step) throws TimeoutException {
        return ids.toBuilder().setStep(step).setRemainingMs(remainingMs()).build();
    }
}
