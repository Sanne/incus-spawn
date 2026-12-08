package dev.incusspawn.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/** {@link RollingLog}: a log that keeps to its size by rolling over into numbered files. */
class RollingLogTest {

    @TempDir
    Path dir;

    private Path log() {
        return dir.resolve("state/x.log");
    }

    private List<String> lines(Path file) throws Exception {
        return Files.readAllLines(file);
    }

    @Test
    void linesAreAppendedUntilTheFileReachesItsSize() throws Exception {
        RollingLog.append(log(), "one", 100, 2);
        RollingLog.append(log(), "two", 100, 2);
        assertEquals(List.of("one", "two"), lines(log()));
        assertFalse(Files.exists(RollingLog.older(log(), 1)));
    }

    @Test
    void aFullFileRollsOverBeforeTheNextLine() throws Exception {
        RollingLog.append(log(), "a".repeat(10), 10, 2); // 11 bytes with its line break: full
        RollingLog.append(log(), "next", 10, 2);
        assertEquals(List.of("next"), lines(log()));
        assertEquals(List.of("a".repeat(10)), lines(RollingLog.older(log(), 1)));
    }

    @Test
    void onlyTheNewestFilesAreKept() throws Exception {
        for (var line : List.of("first-line", "second-line", "third-line", "fourth-line", "now")) {
            RollingLog.append(log(), line, 5, 2);
        }
        assertEquals(List.of("now"), lines(log()));
        assertEquals(List.of("fourth-line"), lines(RollingLog.older(log(), 1)));
        assertEquals(List.of("third-line"), lines(RollingLog.older(log(), 2)));
        assertFalse(Files.exists(RollingLog.older(log(), 3)), "the oldest went: the log stays near its size");
    }

    @Test
    void aRolloverRetriedAfterItFailedHalfwayRemovesNothingMore() throws Exception {
        // What a rollover leaves when it moved .2 to .3 and then failed to move .1: a gap at .2
        RollingLog.append(log(), "full-line", 5, 3);
        Files.writeString(RollingLog.older(log(), 1), "was-1\n");
        Files.writeString(RollingLog.older(log(), 3), "was-2\n");
        RollingLog.append(log(), "next", 5, 3);
        assertEquals(List.of("full-line"), lines(RollingLog.older(log(), 1)));
        assertEquals(List.of("was-1"), lines(RollingLog.older(log(), 2)));
        assertTrue(Files.exists(RollingLog.older(log(), 3)), "the retry removed an older file");
        assertEquals(List.of("was-2"), lines(RollingLog.older(log(), 3)));
        assertEquals(List.of("next"), lines(log()));
    }

    @Test
    void aRolloverRetriedAfterItFailedOnItsLastMoveRemovesNothingMore() throws Exception {
        // What a rollover leaves when it moved .2 to .3 and .1 to .2, then failed to move the file: a gap at .1
        RollingLog.append(log(), "full-line", 5, 3);
        Files.writeString(RollingLog.older(log(), 2), "was-1\n");
        Files.writeString(RollingLog.older(log(), 3), "was-2\n");
        RollingLog.append(log(), "next", 5, 3);
        assertEquals(List.of("full-line"), lines(RollingLog.older(log(), 1)));
        assertTrue(Files.exists(RollingLog.older(log(), 2)), "the retry moved an older file away");
        assertEquals(List.of("was-1"), lines(RollingLog.older(log(), 2)));
        assertEquals(List.of("was-2"), lines(RollingLog.older(log(), 3)), "the retry removed an older file");
        assertEquals(List.of("next"), lines(log()));
    }

    @Test
    void appendersThatFindTheFileFullTogetherLoseNoLine() throws Exception {
        int threads = 8, each = 300;
        try (var pool = Executors.newFixedThreadPool(threads)) {
            var start = new CountDownLatch(1);
            var done = new ArrayList<Future<?>>();
            for (int t = 0; t < threads; t++) {
                int id = t;
                done.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < each; i++) RollingLog.append(log(), id + "-" + i, 200, 1000);
                    return null;
                }));
            }
            start.countDown();
            for (var f : done) f.get();
        }
        var all = new HashSet<String>(lines(log()));
        for (int n = 1; Files.exists(RollingLog.older(log(), n)); n++) all.addAll(lines(RollingLog.older(log(), n)));
        assertEquals(threads * each, all.size(), "a rollover replaced a file another one had just rolled");
    }

    @Test
    void aRolloverAnotherProcessHoldsCostsNoWaitAndNoLine() throws Exception {
        // The fcntl half: a child holds the rollover lock, as a process rolling the log does
        RollingLog.append(log(), "full-line", 5, 2);
        var out = new RecordingOutput();
        try (var holder = new LockHolder(dir); var bound = BuildOutput.bind(out)) {
            long start = System.nanoTime();
            RollingLog.append(log(), "next", 5, 2);
            assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(3)) < 0,
                    "waited for the holder");
        }
        assertEquals(List.of("full-line", "next"), lines(log()), "appended to the full file, one line over");
        assertFalse(Files.exists(RollingLog.older(log(), 1)), "rolled while another process held the lock");
        assertEquals(List.of(), out.warnings(), "another process rolling is no fault");
    }

    @Test
    void aFileAnotherProcessRolledSinceItWasFoundFullIsNotRolledAgain() throws Exception {
        // As if this process found x.log full, then another rolled it and wrote a line first
        Files.createDirectories(log().getParent());
        Files.writeString(RollingLog.older(log(), 1), "full-line\n");
        Files.writeString(log(), "a\n");
        RollingLog.rollUnlessRolled(log(), 5, 2);
        assertEquals(List.of("full-line"), lines(RollingLog.older(log(), 1)), "the rolled file was replaced");
        assertEquals(List.of("a"), lines(log()));
    }

    @Test
    void anInterruptedCallerRollsUnderTheLockAndKeepsItsInterrupt() throws Exception {
        RollingLog.append(log(), "full-line", 5, 2);
        var out = new RecordingOutput();
        try (var bound = BuildOutput.bind(out)) {
            Thread.currentThread().interrupt();
            RollingLog.append(log(), "next", 5, 2);
            assertTrue(Thread.interrupted(), "the caller's interrupt was lost");
        }
        assertEquals(List.of("full-line"), lines(RollingLog.older(log(), 1)));
        assertEquals(List.of("next"), lines(log()));
        assertEquals(List.of(), out.warnings(), "an interrupt is not a file that cannot be locked");
    }

    @Test
    void aRolloverThatFailsCostsTheRolloverNotTheLine() throws Exception {
        RollingLog.append(log(), "full-line", 5, 1);
        Files.createDirectories(RollingLog.older(log(), 1).resolve("in-the-way")); // cannot be deleted
        RollingLog.append(log(), "next", 5, 1);
        assertEquals(List.of("full-line", "next"), lines(log()));
    }

    /** Another process holding {@code state/x.log.lock} until closed. */
    private static final class LockHolder implements AutoCloseable {
        private final Process child;

        LockHolder(Path dir) throws Exception {
            var holder = dir.resolve("Holder.java");
            Files.writeString(holder, """
                    import java.io.*;
                    import java.nio.channels.FileChannel;
                    import java.nio.file.*;
                    public class Holder {
                        public static void main(String[] a) throws Exception {
                            var p = Path.of(a[0]);
                            try (var c = FileChannel.open(p, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                                 var l = c.lock()) {
                                System.out.println("locked");
                                System.out.flush();
                                new BufferedReader(new InputStreamReader(System.in)).readLine();
                            }
                        }
                    }
                    """);
            var java = Path.of(System.getProperty("java.home"), "bin/java").toString();
            child = new ProcessBuilder(java, holder.toString(), dir.resolve("state/x.log.lock").toString())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            var out = new BufferedReader(new InputStreamReader(child.getInputStream()));
            assertEquals("locked", out.readLine());
        }

        @Override
        public void close() {
            child.destroyForcibly();
        }
    }

    @Test
    void keepingNoOlderFileIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> RollingLog.append(log(), "x", 10, 0));
    }
}
