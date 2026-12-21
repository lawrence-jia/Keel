package com.keel;

import org.springframework.stereotype.Component;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** One disposable container per authorized operation. No host mounts or inherited application environment. */
@Component
final class DockerSandbox implements SandboxProvider {
    @Override public Lease acquire() {
        return new Container("keel-op-" + UUID.randomUUID());
    }

    private static final class Container implements Lease {
        private final String name;
        private boolean running;

        Container(String name) {
            this.name = name;
        }

        public String run(String script) throws Exception {
            running = true;
            var result = command(script, "docker", "run", "--rm", "--init", "--pull=never", "--name", name, "-i",
                    "--network=none", "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges",
                    "--user=65534:65534", "--tmpfs=/tmp:rw,noexec,nosuid,nodev,size=8m", "--workdir=/tmp",
                    "--memory=64m", "--memory-swap=64m", "--cpus=0.5", "--pids-limit=32", "--log-driver=none",
                    "alpine:3.21", "/bin/sh", "-es");
            running = false;
            return result;
        }

        public void close() throws Exception {
            if (!running) return;
            boolean interrupted = Thread.interrupted();
            try {
                command(null, "docker", "rm", "--force", name);
            } catch (IOException ex) {
                // --rm may have won the race after a non-zero process exit.
                if (!command(null, "docker", "ps", "-aq",
                        "--filter", "name=^/" + name + "$").isBlank()) throw ex;
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    private static String command(String input, String... args) throws Exception {
        if (input != null && Thread.interrupted()) throw new InterruptedException();
        var process = new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        // Bound only Docker cleanup commands. A stalled daemon must not keep a
        // cancelled worker forever, even if it is interrupted again during cleanup.
        long cleanupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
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
            boolean interrupted = false;
            try {
                for (;;) {
                    try {
                        String text;
                        if (input != null) {
                            text = output.get();
                            process.waitFor();
                        } else {
                            text = output.get(cleanupDeadline-System.nanoTime(),TimeUnit.NANOSECONDS);
                            if (!process.waitFor(cleanupDeadline-System.nanoTime(),TimeUnit.NANOSECONDS))
                                throw new TimeoutException("Docker 清理命令超时");
                        }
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
