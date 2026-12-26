package dev.incusspawn.mcp;

import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.config.McpConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cancelling {@code wait} or {@code wait_any} ends the call at once, not at the end of the
 * two-second pause between probes that it was in.
 */
@ExtendWith(IsolatedHome.class)
class TasksWaitCancelTest {

    /** Well under the pause between probes, which a cancel used to sit out. */
    private static final Duration PROMPTLY = Duration.ofMillis(1000);

    private final FakeBackend backend = new FakeBackend();
    private final McpConfig config = new McpConfig();
    private final Tasks tasks = new Tasks(
            new McpSession(new SessionId(7, 1), "alice", 1, "/work", backend, () -> config, s -> false),
            backend, () -> config);
    private final Tasks.Task task = new Tasks.Task("t1-x", "box", Tasks.COMMAND, "/work", null, 1,
            TaskWatcher.RUNNING, false, null);

    {
        backend.instances.put("box", new java.util.concurrent.ConcurrentHashMap<>());
        // Every state probe finds the task still running, so only the cancel can end the wait.
        backend.responder = script -> script.contains("; id=" + task.id() + "; ") ? task.id() + " running\n" : "";
    }

    @Test
    void cancellingWaitEndsItAtOnce() throws Exception {
        assertEndsPromptlyOnCancel(ctx -> tasks.await(task, 60, ctx));
    }

    @Test
    void cancellingWaitAnyEndsItAtOnce() throws Exception {
        assertEndsPromptlyOnCancel(ctx -> tasks.awaitAny(List.of(task), 60, ctx));
    }

    @Test
    void aGuestThatPrintsALotFirstDoesNotEndTheWait() throws Exception {
        backend.responder = script -> "noise\n".repeat(5000) + task.id() + " running 1\n";
        assertEquals(Map.of(task.id(), TaskWatcher.RUNNING), tasks.awaitAny(List.of(task), 1, new ToolContext(null)));
    }

    private interface Waiting {
        void run(ToolContext ctx) throws Exception;
    }

    private static void assertEndsPromptlyOnCancel(Waiting waiting) throws Exception {
        // Progress is reported just before each pause, so the first one means the call is pausing.
        var pausing = new CountDownLatch(1);
        var ctx = new ToolContext(message -> pausing.countDown());
        var failure = new AtomicReference<Throwable>();
        var call = Thread.ofVirtual().start(() -> {
            try {
                waiting.run(ctx);
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        assertTrue(pausing.await(10, TimeUnit.SECONDS), "the call never reached its pause");
        var cancelledAt = System.nanoTime();
        ctx.cancel();
        call.join(Duration.ofSeconds(10));
        var tookMs = (System.nanoTime() - cancelledAt) / 1_000_000L;
        assertFalse(call.isAlive(), "the call should end once cancelled");
        assertNull(failure.get(), "a cancelled wait returns what it read, it does not fail");
        assertTrue(tookMs < PROMPTLY.toMillis(), "the call ended " + tookMs + " ms after its cancel");
    }
}
