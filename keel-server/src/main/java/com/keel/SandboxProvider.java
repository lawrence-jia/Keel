package com.keel;

import com.keel.api.ToolDescriptor;

interface SandboxProvider {
    ToolDescriptor SHELL = new ToolDescriptor("sandbox_shell", "在无网络的临时容器中运行 shell 脚本", """
            {"type":"object","properties":{"script":{"type":"string"}},"required":["script"]}
            """);

    Lease acquire(long deadline) throws Exception;

    interface Lease extends AutoCloseable {
        String run(String script) throws Exception;
        @Override void close() throws Exception;
    }
}
