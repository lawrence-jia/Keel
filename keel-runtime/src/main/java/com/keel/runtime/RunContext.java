package com.keel.runtime;

import com.keel.hook.ExecutionContext;

import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/** Cancellation signal for the whole run. Only the snapshot crosses the RPC boundary. */
public record RunContext(ExecutionContext ids, BooleanSupplier cancelled) {
    public long remainingMs() throws TimeoutException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new CancellationException();
        return Long.MAX_VALUE;
    }

    public ExecutionContext atStep(int step) throws TimeoutException {
        return ids.toBuilder().setStep(step).setRemainingMs(remainingMs()).build();
    }
}
