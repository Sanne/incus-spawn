package dev.incusspawn.proxy;

import dev.incusspawn.Environment;
import dev.incusspawn.util.RollingLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The proxy daemon's one gate for what it says (#1703): a diagnostic with advice keeps every
 * line in the lifecycle log, each at its level, and a request's trace never reaches that log.
 */
class ProxyLogTest {

    @TempDir
    Path home;
    private String savedHome;
    private boolean savedSuppress;

    @BeforeEach
    void isolate() {
        savedHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        // The lifecycle log is what is asserted; stderr stays quiet
        savedSuppress = ProxyLog.setSuppressStderr(true);
    }

    @AfterEach
    void restore() {
        ProxyLog.lifecycleMaxBytes = ProxyLog.LIFECYCLE_MAX_BYTES;
        ProxyLog.consoleMaxBytes = ProxyLog.CONSOLE_MAX_BYTES;
        ProxyLog.setSuppressStderr(savedSuppress);
        System.setProperty("user.home", savedHome);
    }

    @Test
    void anErrorWithAdviceKeepsEveryLineInTheLifecycleLog() throws Exception {
        ProxyLog.error("Failed to start: port in use", "Is another proxy already running?", "Re-run 'isx init'.");
        ProxyLog.warn("Could not read the Incus bridge address", "Is Incus running?");

        var lines = Files.readAllLines(Environment.proxyLifecycleLogFile());
        assertEquals(5, lines.size(), lines::toString);
        assertTrue(lines.get(0).endsWith("[ERROR] Failed to start: port in use"), lines.get(0));
        assertTrue(lines.get(1).endsWith("[ERROR] Is another proxy already running?"), lines.get(1));
        assertTrue(lines.get(4).endsWith("[WARN] Is Incus running?"), lines.get(4));
    }

    @Test
    void aRequestsTraceStaysOutOfTheLifecycleLog() {
        // Printed, so the trace runs all the way: only the lifecycle log is asserted
        ProxyLog.setSuppressStderr(false);
        ProxyLog.trace("Upstream connect error (example.com): refused", new IllegalStateException("refused"));
        ProxyLog.trace("Cached: org/example/1.0/x.jar (sha1 verified)");

        assertTrue(Files.notExists(Environment.proxyLifecycleLogFile()), "a trace line reached the lifecycle log");
    }

    @Test
    void asyncFileWritesPreserveOrderAndFlushToDisk() throws Exception {
        ProxyLog.enableAsyncFileWrites();
        try {
            for (int i = 0; i < 20; i++) {
                ProxyLog.info("entry-" + i);
            }
            ProxyLog.flushAsyncFileWrites();
        } finally {
            ProxyLog.disableAsyncFileWrites();
        }

        var lines = Files.readAllLines(Environment.proxyLifecycleLogFile());
        assertEquals(20, lines.size(), lines::toString);
        for (int i = 0; i < 20; i++) {
            assertTrue(lines.get(i).endsWith("[INFO] entry-" + i), lines.get(i));
        }
    }

    /**
     * A line or a console write the full queue refused is counted until a notice says so in the
     * file it was meant for, even when the next batch holds nothing for that file.
     */
    @Test
    void whatAFullQueueDropsIsNoticedInTheFileItWasFor() throws Exception {
        var writer = new ProxyLog.AsyncWriter(1, false);
        var lifecycle = home.resolve("lifecycle.log");
        var console = new java.io.ByteArrayOutputStream();
        var tee = writer.asyncOutputStream(console);

        // A batch of console output alone, while a lifecycle line is refused
        tee.write("console-1\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        writer.enqueueLifecycle(lifecycle, "lost line");
        tee.write("lost write\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        writer.drainOnce();

        var lines = Files.readAllLines(lifecycle);
        assertEquals(1, lines.size(), lines::toString);
        assertTrue(lines.get(0).endsWith("[WARN] Dropped 1 log lines while the log writer's queue was full"), lines.get(0));
        var out = console.toString(java.nio.charset.StandardCharsets.UTF_8).lines().toList();
        assertEquals(2, out.size(), out::toString);
        assertEquals("console-1", out.get(0));
        assertTrue(out.get(1).endsWith("[WARN] Dropped 1 writes of console output while the log writer's queue was full"),
                out.get(1));

        // Each notice is written once
        writer.enqueueLifecycle(lifecycle, "kept line");
        writer.drainOnce();
        lines = Files.readAllLines(lifecycle);
        assertEquals(2, lines.size(), lines::toString);
        assertEquals("kept line", lines.get(1));
        assertEquals(2, console.toString(java.nio.charset.StandardCharsets.UTF_8).lines().count());
    }

    /** A console write the file refused, as with no free file descriptor, is said there once a write succeeds. */
    @Test
    void aConsoleWriteThatFailedIsNoticedOnceTheFileTakesOne() throws Exception {
        var writer = new ProxyLog.AsyncWriter(8, false);
        var refuses = new boolean[]{true};
        var console = new java.io.ByteArrayOutputStream();
        var tee = writer.asyncOutputStream(new OutputStream() {
            @Override
            public void write(int b) throws java.io.IOException {
                if (refuses[0]) throw new java.io.IOException("Too many open files");
                console.write(b);
            }
        });

        tee.write("lost\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        writer.drainOnce();
        refuses[0] = false;
        tee.write("kept\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        writer.drainOnce();
        writer.drainOnce();

        var out = console.toString(java.nio.charset.StandardCharsets.UTF_8).lines().toList();
        assertEquals(2, out.size(), out::toString);
        assertEquals("kept", out.get(0));
        assertTrue(out.get(1).endsWith("[WARN] Dropped 1 writes of console output that could not be written to this file"), out.get(1));
    }

    /** Console output leaves a quarter of the queue to lifecycle lines, so a burst of it drops no warning. */
    @Test
    void consoleOutputLeavesRoomForLifecycleLines() throws Exception {
        var writer = new ProxyLog.AsyncWriter(8, false);
        var lifecycle = home.resolve("lifecycle.log");
        var console = new java.io.ByteArrayOutputStream();
        var tee = writer.asyncOutputStream(console);

        for (int i = 0; i < 8; i++) {
            tee.write(("console-" + i + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        writer.enqueueLifecycle(lifecycle, "warning-1");
        writer.enqueueLifecycle(lifecycle, "warning-2");
        writer.drainOnce();

        assertEquals(List.of("warning-1", "warning-2"), Files.readAllLines(lifecycle));
        var out = console.toString(java.nio.charset.StandardCharsets.UTF_8).lines().toList();
        assertEquals(List.of("console-0", "console-1", "console-2", "console-3", "console-4", "console-5"),
                out.subList(0, 6));
        assertTrue(out.get(6).endsWith("[WARN] Dropped 2 writes of console output while the log writer's queue was full"),
                out.get(6));
    }

    @Test
    void aCredentialInALineIsNotWritten() throws Exception {
        ProxyLog.warn("cannot fetch https://bob:hunter2secret@git.example/x", "from https://bob:hunter2secret@git.example/y");
        var written = Files.readString(Environment.proxyLifecycleLogFile());
        assertTrue(written.contains("https://bob:<isx:redacted:url-credentials>@git.example/x"), written);
        assertTrue(!written.contains("hunter2secret"), written);
    }

    @Test
    void theLifecycleLogRollsOverAtItsSize() throws Exception {
        ProxyLog.lifecycleMaxBytes = 120;
        for (int i = 0; i < 20; i++) ProxyLog.info("entry-" + i + "-" + "x".repeat(40));
        assertRolled(Environment.proxyLifecycleLogFile(), ProxyLog.LIFECYCLE_KEPT, "entry-19-");
    }

    @Test
    void theConsoleCopyRollsOverAtItsSize() throws Exception {
        ProxyLog.consoleMaxBytes = 120;
        withConsoleCopied(() -> {
            for (int i = 0; i < 20; i++) System.out.println("line-" + i + "-" + "y".repeat(60));
        });
        assertRolled(Environment.proxyLogFile(), ProxyLog.CONSOLE_KEPT, "line-19-");
    }

    /** A second proxy, one that then finds its ports taken, rolls the file the running one writes to. */
    @Test
    void theConsoleCopyFollowsAFileAnotherProcessRolled() throws Exception {
        var log = Environment.proxyLogFile();
        withConsoleCopied(() -> {
            System.out.println("before");
            Files.move(log, RollingLog.older(log, 1));
            System.out.println("after");
        });
        assertEquals(List.of("before"), Files.readAllLines(RollingLog.older(log, 1)));
        assertEquals(List.of("after"), Files.readAllLines(log));
    }

    /** A write that fails, as with no free file descriptor, costs that write and no later one. */
    @Test
    void theConsoleCopyGoesOnAfterAWriteThatFailed() throws Exception {
        var log = Environment.proxyLogFile();
        var aside = log.resolveSibling("aside.log");
        withConsoleCopied(() -> {
            System.out.println("before");
            Files.move(log, aside);
            Files.createDirectory(log); // a directory cannot be opened to write
            System.out.println("lost");
            Files.delete(log);
            Files.move(aside, log);
            System.out.println("after");
        });
        assertEquals(List.of("before", "after"), Files.readAllLines(log));
    }

    private static void assertRolled(Path log, int kept, String last) throws Exception {
        assertTrue(Files.readString(log).contains(last), "the newest line is in the file itself");
        for (int n = 1; n <= kept; n++) assertTrue(Files.exists(RollingLog.older(log, n)), "older file " + n);
        assertTrue(Files.notExists(RollingLog.older(log, kept + 1)), "more older files than are kept");
    }

    @FunctionalInterface
    private interface Printing {
        void run() throws Exception;
    }

    /** Runs {@code printing} with the console copied to {@code proxy.log}, as the daemon's is, and quiet itself. */
    private static void withConsoleCopied(Printing printing) throws Exception {
        var out = System.out;
        var err = System.err;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        System.setErr(new PrintStream(OutputStream.nullOutputStream()));
        try {
            ProxyLog.teeConsoleTo(Environment.proxyLogFile());
            printing.run();
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
    }
}
