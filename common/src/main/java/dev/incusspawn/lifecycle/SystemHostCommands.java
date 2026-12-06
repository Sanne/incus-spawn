package dev.incusspawn.lifecycle;

import dev.incusspawn.util.OwnSession;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** {@link HostCommands#SYSTEM}: the commands run on the real host. */
class SystemHostCommands implements HostCommands {

    @Override
    public boolean onPath(String command) {
        return dev.incusspawn.util.HostPath.isOnPath(command);
    }

    @Override
    public Result run(Duration timeout, List<String> command, java.nio.file.Path directory) {
        Process started = null;
        try {
            var builder = new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")));
            if (directory != null) builder.directory(directory.toFile());
            builder.environment().put(dev.incusspawn.ssh.SshKeyManager.NO_START_ENV, "1");
            var process = builder.start();
            started = process;
            // Read while it runs, so a chatty command cannot fill the pipe and stall
            var output = new StringBuilder();
            var reader = Thread.ofVirtual().start(() -> {
                // Appended as it is read, so what came before a daemon kept the pipe open is kept
                try (var in = new java.io.InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)) {
                    var chunk = new char[4096];
                    for (int n; (n = in.read(chunk)) >= 0; ) {
                        synchronized (output) {
                            output.append(chunk, 0, n);
                        }
                    }
                } catch (IOException ignored) {
                    // The exit status says what happened
                }
            });
            var deadline = System.nanoTime() + timeout.toNanos();
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                // What it said before it hung says why, often; taken before the kill, so nothing the
                // kill makes it print, such as the shell's report of its killed child, stands in for it
                String said;
                synchronized (output) {
                    var lines = output.toString().strip().lines().toList();
                    said = lines.isEmpty() ? "" : lines.getLast();
                }
                kill(process);
                return new Result(-1, said + (said.isEmpty() ? "" : "\n") + "timed out after " + timeout.toSeconds() + " seconds");
            }
            // A daemon it left behind may hold the pipe open: the output is read within the same time
            if (!reader.join(Duration.ofNanos(Math.max(deadline - System.nanoTime(), 0)).plusSeconds(1))) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
            }
            synchronized (output) {
                return new Result(process.exitValue(), output.toString());
            }
        } catch (IOException e) {
            return new Result(-1, e.getMessage());
        } catch (InterruptedException e) {
            // Its caller stops waiting: so does the command, with whatever it started
            if (started != null) OwnSession.stop(List.of(started));
            Thread.currentThread().interrupt();
            return new Result(-1, "interrupted");
        }
    }

    /**
     * Stops a command past its time, its descendants included, through {@link OwnSession#stop}, the
     * tree-kill isx shares; a seam, so a test can hold the moment open.
     */
    void kill(Process process) {
        if (OwnSession.stop(List.of(process))) Thread.currentThread().interrupt();
    }
}
