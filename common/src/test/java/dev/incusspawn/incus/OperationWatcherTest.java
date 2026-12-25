package dev.incusspawn.incus;

import dev.incusspawn.util.Eventually;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class OperationWatcherTest {

    @Test
    void registerAfterTeardownReturnsLostWithoutAddingWaiter() throws Exception {
        var watcher = new OperationWatcher(new IncusEventStream() {
            @Override public String next() { return null; }
            @Override public void close() {}
        });
        Eventually.await("watcher marks itself lost after EOF", Duration.ofSeconds(5), watcher::lost);

        var waiter = watcher.register("op-late");
        assertSame(OperationWatcher.LOST, waiter.await(TimeUnit.SECONDS.toNanos(1)));
        assertEquals(0, watcher.waiterCount(), "a registration after teardown must not insert a waiter");
        waiter.close();
    }

    @Test
    void unclaimedTerminalEventSurvivesStreamTeardown() throws Exception {
        Queue<String> events = new ArrayDeque<>(List.of(
                "{\"type\":\"operation\",\"metadata\":{\"id\":\"op-1\",\"status\":\"Success\",\"metadata\":{\"return\":0},\"err\":\"\"}}"));
        var watcher = new OperationWatcher(new IncusEventStream() {
            @Override public String next() { return events.poll(); }
            @Override public void close() {}
        });
        Eventually.await("watcher processes the event and reaches EOF", Duration.ofSeconds(5), watcher::lost);

        try (var waiter = watcher.register("op-1")) {
            var end = waiter.await(TimeUnit.SECONDS.toNanos(1));
            assertNotNull(end);
            assertNotSame(OperationWatcher.LOST, end);
            assertEquals("Success", end.status());
        }
    }

    // Guards the locking: it fails when register() reads lost before taking the lock. It does not
    // reproduce a failure of the code before that locking, which passes it too.
    @Test
    void concurrentRegisterDuringTeardownNeverMissesLost() throws Exception {
        for (int round = 0; round < 200; round++) {
            var releaseEof = new CountDownLatch(1);
            var readerReady = new CountDownLatch(1);
            var watcher = new OperationWatcher(new IncusEventStream() {
                @Override public String next() {
                    readerReady.countDown();
                    try { releaseEof.await(); } catch (InterruptedException ignored) {}
                    return null;
                }
                @Override public void close() { releaseEof.countDown(); }
            });
            assertTrue(readerReady.await(5, TimeUnit.SECONDS));

            var go = new CountDownLatch(1);
            var result = new AtomicReference<OperationWatcher.End>();
            var t1 = Thread.ofVirtual().start(() -> {
                try { go.await(); } catch (InterruptedException ignored) {}
                releaseEof.countDown();
            });
            var t2 = Thread.ofVirtual().start(() -> {
                try { go.await(); } catch (InterruptedException ignored) {}
                try (var waiter = watcher.register("op-race")) {
                    result.set(waiter.await(TimeUnit.SECONDS.toNanos(2)));
                }
            });
            go.countDown();
            t1.join(5_000);
            t2.join(5_000);
            assertSame(OperationWatcher.LOST, result.get(), "round " + round + " missed LOST during teardown");
            assertEquals(0, watcher.waiterCount());
        }
    }
}
