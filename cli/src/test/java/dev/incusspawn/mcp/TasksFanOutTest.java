package dev.incusspawn.mcp;

import dev.incusspawn.util.Eventually;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** How a probe of several instances at once behaves: as one does, and never all at once. */
class TasksFanOutTest {

    @Test
    void whatAProbeThrewAmongSeveralIsThrownAsWithOne() {
        // Dropped, wait_any read a task whose probe failed as done (its state was never recorded).
        var failure = new IllegalStateException("probe failed");
        var asked = ConcurrentHashMap.<String>newKeySet();
        var thrown = assertThrows(IllegalStateException.class, () -> Tasks.forEachInstance(
                Map.of("a", 1, "b", 2, "c", 3), (instance, value) -> {
                    asked.add(instance);
                    if (instance.equals("b")) throw failure;
                }));
        assertSame(failure, thrown);
        assertEquals(java.util.Set.of("a", "b", "c"), asked, "the others are still asked");

        var one = assertThrows(IllegalStateException.class, () -> Tasks.forEachInstance(
                Map.of("b", 2), (instance, value) -> { throw failure; }));
        assertSame(failure, one);
    }

    @Test
    void aSessionWithManyInstancesAsksOnlyAFewAtOnce() throws Exception {
        var instances = new LinkedHashMap<String, Integer>();
        for (int i = 0; i < Tasks.MAX_CONCURRENT_PROBES * 3; i++) instances.put("i" + i, i);
        var running = new AtomicInteger();
        var asked = new AtomicInteger();
        var release = new CountDownLatch(1);
        var slots = new Semaphore(Tasks.MAX_CONCURRENT_PROBES);
        var fanOut = Thread.ofVirtual().start(() -> Tasks.forEachInstance(instances, slots, (instance, value) -> {
            running.incrementAndGet();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            running.decrementAndGet();
            asked.incrementAndGet();
        }));
        try {
            Eventually.await("every instance to be asked or wait for its turn",
                    () -> running.get() + slots.getQueueLength() == instances.size());
            assertEquals(Tasks.MAX_CONCURRENT_PROBES, running.get(), "that many at once, and no more");
        } finally {
            release.countDown();
            fanOut.join();
        }
        assertEquals(instances.size(), asked.get(), "every instance is asked in the end");
    }
}
