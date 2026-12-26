package dev.incusspawn.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StandInProcessTest {

    /** The race of #2684, made certain: the copy is open for writing when its start is first tried. */
    @Test
    @DisabledOnOs(OS.MAC)
    void aCopyStillOpenForWritingStartsOnceItIsClosed(@TempDir Path dir) throws Exception {
        var copy = dir.resolve("busy-sh");
        Files.copy(Path.of("/bin/sh").toRealPath(), copy);
        var writer = FileChannel.open(copy, StandardOpenOption.WRITE);
        var began = System.nanoTime();
        var closer = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(200);
                writer.close();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        try {
            var process = StandInProcess.start(new ProcessBuilder(copy.toString(), "-c", "exit 0"));
            assertEquals(0, process.waitFor());
            assertTrue(Duration.ofNanos(System.nanoTime() - began).toMillis() >= 200,
                    "the copy must have been busy when its start was first tried");
        } finally {
            closer.join();
        }
    }
}
