package dev.incusspawn.proxy;

import dev.incusspawn.Environment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
}
