package dev.incusspawn.command;

import dev.incusspawn.util.Eventually;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A signal to the isx that runs an {@code sg} continuation stops the continuation, and leaves
 * what the continued isx started to that isx's own shutdown (#2167): a process it detached, such
 * as an editor or a browser it opened, outlives it. The isx runs in a JVM of its own, as the CLI
 * does, with a stand-in continuation that starts two processes and exits on SIGTERM.
 */
@DisabledOnOs(OS.WINDOWS)
class GroupContinuationExitTest {

    private final List<ProcessHandle> spawned = new ArrayList<>();

    @AfterEach
    void killLeftovers() {
        spawned.forEach(ProcessHandle::destroyForcibly);
    }

    @Test
    void whatTheContinuationStartedOutlivesTheSignalledIsx(@TempDir Path dir) throws Exception {
        var pids = dir.resolve("pids");
        // Two children, so the chain GroupContinuation signals ends at the shell
        var continuation = "sleep 600 & a=$!; sleep 601 & echo \"$a $!\" > '" + pids + "'; trap 'exit 0' TERM; wait";
        var cli = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Cli.class.getName(), "sh", "-c", continuation)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        spawned.add(cli.toHandle());
        Eventually.await("the continuation starts its processes", () -> Files.exists(pids) && Files.readString(pids).strip().contains(" "));
        var started = new ArrayList<ProcessHandle>();
        for (var pid : Files.readString(pids).strip().split(" ")) {
            started.add(ProcessHandle.of(Long.parseLong(pid)).orElseThrow());
        }
        spawned.addAll(started);

        cli.destroy(); // SIGTERM to the isx alone, as a supervisor or a closed terminal does
        assertTrue(cli.waitFor(30, TimeUnit.SECONDS), "the isx did not exit on SIGTERM");
        for (var process : started) {
            assertTrue(process.isAlive(), "process " + process.pid() + " the continuation started was stopped with it");
        }
    }

    /** Stand-in for an isx continuing through {@code sg}: its arguments are the continuation. */
    public static final class Cli {
        public static void main(String[] args) {
            System.exit(new GroupContinuation().run(List.of(args)));
        }
    }
}
