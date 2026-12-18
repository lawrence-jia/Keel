package com.keel.client;

import com.keel.hook.ExecutionContext;
import com.keel.protocol.MemoryPage;
import com.keel.protocol.MemoryRead;

/** Run-scoped reads. Implemented by the local runtime and by the remote KeelClient. */
@FunctionalInterface
public interface MemoryAccess {
    MemoryPage readMemory(ExecutionContext context, MemoryRead options);

    default MemoryPage readMemory(ExecutionContext context) {
        return readMemory(context, MemoryRead.getDefaultInstance());
    }
}
