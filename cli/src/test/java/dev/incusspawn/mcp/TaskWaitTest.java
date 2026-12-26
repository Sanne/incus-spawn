package dev.incusspawn.mcp;

import dev.incusspawn.util.Eventually;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** How a wait shares itself out over instances whose guests block until a task ends. */
class TaskWaitTest {

    /** Far less than the wait, or a poll's pause: what ends in this time was told, not polled. */
    private static final Duration AT_ONCE = Duration.ofMillis(1500);

    /** Guests with one task each, named as their instance, which block until {@link #end} or the hold's end. */
    private static final class Guests implements TaskWait.Guest {
        final Set<String> ended = ConcurrentHashMap.newKeySet();
        final Set<String> blocked = ConcurrentHashMap.newKeySet();
        final Set<String> polled = ConcurrentHashMap.newKeySet();
        final Map<String, TaskWait.Hold> holds = new ConcurrentHashMap<>();
        volatile RuntimeException failure;

        void end(String instance) {
            ended.add(instance);
            holds.get(instance).release();
        }

        private Map<String, String> read(String instance) {
            if (failure != null) throw failure;
            return Map.of(instance, ended.contains(instance) ? TaskWait.DONE : TaskWatcher.RUNNING);
        }

        @Override
        public void untilOneEnds(String instance, List<String> ids, int seconds, TaskWait.Hold hold,
                                 Consumer<Map<String, String>> reading) {
            reading.accept(read(instance));
            holds.put(instance, hold);
            blocked.add(instance);
            hold.read();
            blocked.remove(instance);
            reading.accept(read(instance));
        }

        @Override
        public Map<String, String> states(String instance, List<String> ids) {
            polled.add(instance);
            return read(instance);
        }

        @Override
        public String failed(String instance, RuntimeException e) {
            throw e;
        }
    }

    private final Guests guests = new Guests();
    private final Semaphore slots = new Semaphore(2);

    private TaskWait wait(String... instances) {
        var byInstance = new LinkedHashMap<String, List<String>>();
        for (var i : instances) byInstance.put(i, List.of(i));
        return new TaskWait(guests, byInstance, slots, 60_000);
    }

    private static CompletableFuture<Map<String, String>> start(TaskWait wait) {
        var result = new CompletableFuture<Map<String, String>>();
        Thread.ofVirtual().start(() -> {
            try {
                result.complete(wait.await(() -> { }));
            } catch (Throwable e) {
                result.completeExceptionally(e);
            }
        });
        return result;
    }

    private static Map<String, String> atOnce(CompletableFuture<Map<String, String>> waiting) throws Exception {
        return waiting.get(AT_ONCE.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Test
    void theFirstTaskToEndEndsTheOthersBlockedExecs() throws Exception {
        var waiting = start(wait("a", "b"));
        Eventually.await("both to block", () -> guests.blocked.size() == 2);
        guests.end("b");
        assertEquals(Map.of("a", TaskWatcher.RUNNING, "b", TaskWait.DONE), atOnce(waiting));
        assertEquals(Set.of(), guests.polled, "one exec per instance");
        Eventually.await("the slots to be free", () -> guests.blocked.isEmpty() && slots.availablePermits() == 2);
    }

    @Test
    void anInstanceWithoutASlotIsPolled() throws Exception {
        var wait = wait("a", "b", "c");
        var waiting = start(wait);
        Eventually.await("two to block and one to be polled", () -> guests.blocked.size() == 2 && guests.polled.size() == 1);
        guests.ended.addAll(guests.polled);
        assertTrue(waiting.get(10, TimeUnit.SECONDS).get(guests.polled.iterator().next()).equals(TaskWait.DONE));
    }

    @Test
    void aCancelEndsTheWaitAndItsBlockedExecs() throws Exception {
        var wait = wait("a", "b");
        var waiting = start(wait);
        Eventually.await("both to block", () -> guests.blocked.size() == 2);
        wait.cancel();
        atOnce(waiting);
        Eventually.await("the slots to be free", () -> guests.blocked.isEmpty() && slots.availablePermits() == 2);
    }

    @Test
    void withNoTimeToWaitEveryInstanceIsStillRead() throws Exception {
        guests.ended.add("b");
        var wait = new TaskWait(guests, Map.of("a", List.of("a"), "b", List.of("b")), slots, 0);
        assertEquals(Map.of("a", TaskWatcher.RUNNING, "b", TaskWait.DONE), atOnce(start(wait)));
    }

    @Test
    void aFailureTheCallerDoesNotCopeWithEndsTheWait() {
        guests.failure = new IllegalStateException("cannot be asked");
        var thrown = assertThrows(ExecutionException.class, () -> atOnce(start(wait("a", "b"))));
        assertSame(guests.failure, thrown.getCause());
    }
}
