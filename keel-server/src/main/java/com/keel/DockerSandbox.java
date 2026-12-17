package com.keel;

import org.springframework.stereotype.Component;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

/** One disposable container per authorized operation. No host mounts or inherited application environment. */
@Component
final class DockerSandbox implements SandboxProvider {
    @Override public Lease acquire(long deadline) {
        return new Container("keel-op-" + UUID.randomUUID(), deadline);
    }

    private static final class Container implements Lease {
        private final String name;
        private final long deadline;
        private boolean running;

        Container(String name, long deadline) {
            this.name = name;
            this.deadline = deadline;
        }

        public String run(String script) throws Exception {
            // The internal timeout and --rm also apply if the hosting JVM dies.
            long seconds = Math.max(1,(deadline - System.currentTimeMillis()) / 1000 + 2);
            running = true;
            var result = command(script, deadline, "docker", "run", "--rm", "--init", "--pull=never", "--name", name, "-i",
                    "--network=none", "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges",
                    "--user=65534:65534", "--tmpfs=/tmp:rw,noexec,nosuid,nodev,size=8m", "--workdir=/tmp",
                    "--memory=64m", "--memory-swap=64m", "--cpus=0.5", "--pids-limit=32", "--log-driver=none",
                    "alpine:3.21", "/bin/busybox", "timeout", "-s", "KILL", Long.toString(seconds), "/bin/sh", "-es");
            running = false;
            return result;
        }

        public void close() throws Exception {
            if (!running) return;
            boolean interrupted = Thread.interrupted();
            try {
                command(null, System.currentTimeMillis() + 5000, "docker", "rm", "--force", name);
            } catch (IOException ex) {
                // --rm may have won the race after a non-zero process exit.
                if (!command(null, System.currentTimeMillis() + 5000, "docker", "ps", "-aq",
                        "--filter", "name=^/" + name + "$").isBlank()) throw ex;
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    private static String command(String input, long deadline, String... args) throws Exception {
        if (input != null && Thread.interrupted()) throw new InterruptedException();
        if (System.currentTimeMillis() >= deadline) throw new TimeoutException();
        var process = new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        var output = new FutureTask<String>(() -> {
            try (var stdin = process.getOutputStream()) {
                if (input != null) stdin.write(input.getBytes(UTF_8));
            }
            try (var stdout = process.getInputStream()) {
                byte[] data = stdout.readNBytes(16385);
                if (data.length > 16384) throw new IOException("沙箱输出超限");
                return new String(data, UTF_8);
            }
        });
        var reader = new Thread(output, "keel-sandbox-io");
        reader.setDaemon(true);
        reader.start();
        try {
            // Cleanup must settle before cancellation can hand control back to the caller.
            boolean interrupted = false;
            try {
                for (;;) {
                    try {
                        var text = output.get(deadline - System.currentTimeMillis(), MILLISECONDS);
                        if (!process.waitFor(deadline - System.currentTimeMillis(), MILLISECONDS)) throw new TimeoutException();
                        if (process.exitValue() != 0) throw new IOException("沙箱操作失败");
                        return text;
                    } catch (InterruptedException ex) {
                        if (input != null) throw ex;
                        interrupted = true;
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
