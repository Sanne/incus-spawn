package dev.incusspawn.command;

import dev.incusspawn.util.Eventually;
import dev.incusspawn.util.RollingLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** How following a log ends decides the exit code of {@code isx proxy logs} and {@code isx vm console}. */
class LogFollowerTest {

    @Test
    void aFollowerStoppedByASignalIsASuccess() {
        assertEquals(0, LogFollower.followed(0));
        // `isx proxy logs | head`: tail gets SIGPIPE
        assertEquals(0, LogFollower.followed(128 + 13));
        assertEquals(0, LogFollower.followed(128 + 15));
    }

    @Test
    void aFollowerThatCouldNotReadTheLogIsAFailure() {
        assertEquals(1, LogFollower.followed(1));
        assertEquals(1, LogFollower.followed(2));
    }

    /** {@code isx proxy logs} goes on with the new file once proxy.log rolls over. */
    @Test
    void theProxyLogIsFollowedAcrossARollover(@TempDir Path dir) throws Exception {
        var log = dir.resolve("proxy.log");
        var seen = dir.resolve("seen");
        RollingLog.append(log, "before", 1, 1);
        var tail = new ProcessBuilder(ProxyCommand.Logs.follower(log))
                .redirectOutput(seen.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            Eventually.await("the first line", () -> Files.readString(seen).contains("before"));
            RollingLog.append(log, "after", 1, 1); // rolls: the file is past its size
            Eventually.await("the line after the rollover", () -> Files.readString(seen).contains("after"));
        } finally {
            tail.destroyForcibly().waitFor();
        }
    }
}
