package dev.incusspawn.mcp;

import dev.incusspawn.config.McpConfig;
import dev.incusspawn.util.Eventually;
import dev.incusspawn.util.ShellGate;
import dev.incusspawn.util.ThreadStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HostToolRunnerTest {

    private final HostToolRunner runner = new HostToolRunner();

    private static McpConfig.HostTool tool(String command) {
        return new McpConfig.HostTool("test-tool", command, "A test tool",
                60, 0);
    }

    private static McpConfig.HostTool tool(String command, int timeout) {
        return new McpConfig.HostTool("test-tool", command, "A test tool",
                timeout, 0);
    }

    @Test
    void exitZeroWithStdout() {
        var result = runner.run(tool("echo hello"), new ToolContext(null));
        assertEquals(0, result.exitCode());
        assertEquals("hello\n", result.stdout());
        assertEquals("", result.stderr());
        assertFalse(result.timedOut());
        assertFalse(result.truncated());
        assertTrue(result.durationMs() >= 0);
    }

    @Test
    void exitNonZero() {
        var result = runner.run(tool("exit 42"), new ToolContext(null));
        assertEquals(42, result.exitCode());
    }

    @Test
    void stderrIsCaptured() {
        var result = runner.run(tool("echo err >&2"), new ToolContext(null));
        assertEquals("err\n", result.stderr());
        assertEquals("", result.stdout());
    }

    @Test
    void timeout() {
        var result = runner.run(tool("sleep 60", 1), new ToolContext(null));
        assertTrue(result.timedOut());
    }

    @Test
    void concurrencyGuardRefusesOverlapWhenRateLimited(@TempDir Path dir) throws Exception {
        var running = dir.resolve("running");
        var slow = new McpConfig.HostTool("slow", "touch '" + running + "'; sleep 60", "Slow",
                60, 10);
        var thread = Thread.startVirtualThread(() -> {
            try {
                runner.run(slow, new ToolContext(null));
            } catch (ToolError expected) {
                // the interrupt below ends it
            }
        });
        Eventually.await("the first call runs its command", () -> Files.exists(running));
        var error = assertThrows(ToolError.class, () -> runner.run(slow, new ToolContext(null)));
        assertTrue(error.getMessage().contains("already running"), error.getMessage());
        thread.interrupt();
    }

    @Test
    void concurrencyBlocksWhenNotRateLimited(@TempDir Path dir) throws Exception {
        var log = dir.resolve("log");
        try (var gate = new ShellGate(dir.resolve("gate"))) {
            var held = new McpConfig.HostTool("held", "echo start >> '" + log + "'; " + gate.await()
                    + "; echo end >> '" + log + "'", "Held", 60, 0);
            Thread.startVirtualThread(() -> runner.run(held, new ToolContext(null)));
            Eventually.await("the first call runs its command", () -> Files.exists(log) && Files.size(log) > 0);
            var result = new CompletableFuture<HostToolRunner.Result>();
            var second = Thread.startVirtualThread(() -> {
                try {
                    result.complete(runner.run(held, new ToolContext(null)));
                } catch (Throwable e) {
                    result.completeExceptionally(e);
                }
            });
            Eventually.await("the second call to wait its turn, or run beside the first", () -> Files.readAllLines(log).size() > 1
                    || second.getState() == Thread.State.WAITING && ThreadStack.isIn(second, HostToolRunner.class, "acquireSlot"));
            assertEquals(List.of("start"), Files.readAllLines(log), "one call at a time");
            gate.open();
            gate.open();
            assertEquals(0, result.get(10, TimeUnit.SECONDS).exitCode(), "second call should succeed after first finishes");
            assertEquals(List.of("start", "end", "start", "end"), Files.readAllLines(log), "one call at a time");
        }
    }

    @Test
    void minIntervalRefusesTooSoon() {
        var limited = new McpConfig.HostTool("limited", "echo ok", "Limited",
                60, 10);
        runner.run(limited, new ToolContext(null));
        var error = assertThrows(ToolError.class, () -> runner.run(limited, new ToolContext(null)));
        assertTrue(error.getMessage().contains("wait"), error.getMessage());
    }

    @Test
    void tildeExpansionWorksThroughBash() {
        var result = runner.run(tool("echo ~"), new ToolContext(null));
        assertFalse(result.stdout().strip().equals("~"), "bash should expand ~");
    }

    @Test
    void isxHostToolEnvIsSet() {
        var result = runner.run(tool("echo $ISX_HOST_TOOL"), new ToolContext(null));
        assertEquals("test-tool\n", result.stdout());
    }

    @Test
    void interruptKillsTheChildAndKeepsTheInterruptFlag(@TempDir Path dir) throws Exception {
        var pidFile = dir.resolve("pid");
        var error = new AtomicReference<Throwable>();
        var flagSet = new AtomicBoolean();
        var thread = Thread.startVirtualThread(() -> {
            try {
                runner.run(tool("echo $$ > " + pidFile + "; exec sleep 60"), new ToolContext(null));
            } catch (Throwable e) {
                error.set(e);
            }
            flagSet.set(Thread.currentThread().isInterrupted());
        });
        var pid = Eventually.poll("the tool writes its pid", () -> {
            if (!Files.exists(pidFile)) return null;
            var text = Files.readString(pidFile).strip();
            return text.isEmpty() ? null : Long.parseLong(text);
        });
        thread.interrupt();
        thread.join(Duration.ofSeconds(10));
        assertFalse(thread.isAlive(), "run() should return once interrupted");
        assertTrue(error.get() instanceof ToolError, "expected a ToolError, got " + error.get());
        assertTrue(flagSet.get(), "the interrupt flag should be restored");
        Eventually.await("the child exits",
                () -> ProcessHandle.of(pid).map(h -> !h.isAlive()).orElse(true));
    }

    @Test
    void timeoutKillsTheToolsChildrenToo(@TempDir Path dir) throws Exception {
        var pidFile = dir.resolve("pid");
        var result = runner.run(tool("sleep 60 & echo $! > " + pidFile + "; wait", 1), new ToolContext(null));
        assertTrue(result.timedOut());
        var pid = Long.parseLong(Files.readString(pidFile).strip());
        Eventually.await("the tool's child exits",
                () -> ProcessHandle.of(pid).map(h -> !h.isAlive()).orElse(true));
    }

    @Test
    void cancelKillsTheToolsProcessTree(@TempDir Path dir) throws Exception {
        var pidFile = dir.resolve("pid");
        var ctx = new ToolContext(null);
        var result = new AtomicReference<HostToolRunner.Result>();
        var thread = Thread.startVirtualThread(() -> result.set(
                runner.run(tool("sleep 60 & echo $! > " + pidFile + "; wait"), ctx)));
        var pid = Eventually.poll("the tool writes its child's pid", () -> {
            if (!Files.exists(pidFile)) return null;
            var text = Files.readString(pidFile).strip();
            return text.isEmpty() ? null : Long.parseLong(text);
        });
        ctx.cancel();
        thread.join(Duration.ofSeconds(10));
        assertFalse(thread.isAlive(), "run() should return once the call is cancelled");
        assertTrue(result.get() != null && result.get().exitCode() != 0, "the killed tool did not exit 0");
        Eventually.await("the tool's child exits",
                () -> ProcessHandle.of(pid).map(h -> !h.isAlive()).orElse(true));
    }

    @Test
    void aCallCancelledBeforeItStartsDoesNotRunTheTool(@TempDir Path dir) {
        var marker = dir.resolve("ran");
        var ctx = new ToolContext(null);
        ctx.cancel();
        assertThrows(ToolError.class, () -> runner.run(tool("touch " + marker), ctx));
        assertFalse(Files.exists(marker), "a cancelled call must not start the tool");
    }

    @Test
    void cancellingACallBlockedOnItsSlotEndsItWithTheCancelError(@TempDir Path dir) throws Exception {
        var started = dir.resolve("started");
        var holder = new McpConfig.HostTool("blocked-slot", "touch " + started + "; exec sleep 60", "Holds the slot",
                60, 0);
        var holding = new ToolContext(null);
        var first = Thread.startVirtualThread(() -> runner.run(holder, holding));
        try {
            Eventually.await("the first call to start its tool", () -> Files.exists(started));
            var waiting = new ToolContext(null);
            var error = new AtomicReference<Throwable>();
            var second = Thread.startVirtualThread(() -> {
                try {
                    runner.run(holder, waiting);
                } catch (Throwable e) {
                    error.set(e);
                }
            });
            Eventually.await("the second call to wait for the slot",
                    () -> second.getState() == Thread.State.WAITING);
            waiting.cancel();
            second.join(Duration.ofSeconds(5));
            assertFalse(second.isAlive(), "the cancelled call should not wait for the slot");
            var thrown = assertInstanceOf(ToolError.class, error.get());
            assertEquals(ToolError.Code.UNAVAILABLE, thrown.code);
            assertTrue(thrown.getMessage().contains("was cancelled before it started"), thrown.getMessage());
        } finally {
            holding.cancel();
            first.join(Duration.ofSeconds(10));
        }
    }

    @Test
    void aCallCancelledBeforeItStartsDoesNotImposeMinIntervalCooldown() {
        var limited = new McpConfig.HostTool("cancel-cooldown", "echo ok", "Limited", 60, 10);
        var cancelled = new ToolContext(null);
        cancelled.cancel();
        var error = assertThrows(ToolError.class, () -> runner.run(limited, cancelled));
        assertEquals(ToolError.Code.UNAVAILABLE, error.code);

        var result = runner.run(limited, new ToolContext(null));
        assertEquals(0, result.exitCode());
        assertEquals("ok\n", result.stdout());
    }

    @Test
    void concurrentCallersCannotBypassMinIntervalAtSlotRelease() throws Exception {
        var limited = new McpConfig.HostTool("race-limited", "echo ok", "Limited", 60, 10);
        var threads = 8;
        var gate = new java.util.concurrent.CountDownLatch(1);
        var successes = new java.util.concurrent.atomic.AtomicInteger();
        var refused = new java.util.concurrent.atomic.AtomicInteger();
        var workers = new java.util.ArrayList<Thread>();
        for (int i = 0; i < threads; i++) {
            workers.add(Thread.startVirtualThread(() -> {
                try {
                    gate.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                try {
                    runner.run(limited, new ToolContext(null));
                    successes.incrementAndGet();
                } catch (ToolError e) {
                    if (e.code == ToolError.Code.REFUSED) refused.incrementAndGet();
                }
            }));
        }
        gate.countDown();
        for (var w : workers) w.join(Duration.ofSeconds(10));
        assertEquals(1, successes.get(), "only one call may succeed within min-interval");
        assertEquals(threads - 1, refused.get(), "every other racing call must be refused");
    }
}
