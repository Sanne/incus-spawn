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
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
        /** Instances that say nothing more, not even that their exec ended. */
        final Map<String, TaskWait.Hold> silent = new ConcurrentHashMap<>();
        /** Instances whose first reading takes until this ends. */
        final Map<String, TaskWait.Hold> slow = new ConcurrentHashMap<>();
        /** Instances whose exec fails once its hold ends, without a second reading. */
        final Set<String> broken = ConcurrentHashMap.newKeySet();
        volatile RuntimeException failure;
        /** What {@link #failed} says of the tasks; null rethrows. */
        volatile String afterFailure;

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
            holds.put(instance, hold);
            if (slow.get(instance) instanceof TaskWait.Hold slowness) slowness.read();
            reading.accept(read(instance));
            blocked.add(instance);
            hold.read();
            if (silent.get(instance) instanceof TaskWait.Hold silence) silence.read();
            blocked.remove(instance);
            if (broken.contains(instance)) throw new IllegalStateException("the exec failed");
            reading.accept(read(instance));
        }

        @Override
        public Map<String, String> states(String instance, List<String> ids) {
            polled.add(instance);
            return read(instance);
        }

        @Override
        public String failed(String instance, RuntimeException e) {
            if (afterFailure == null) throw e;
            return afterFailure;
        }
    }

    private final Guests guests = new Guests();
    private final TaskWait.Slots slots = new TaskWait.Slots(2);
    /** The thread of the last wait {@link #start}ed. */
    private Thread waiter;

    private TaskWait wait(String... instances) {
        var byInstance = new LinkedHashMap<String, List<String>>();
        for (var i : instances) byInstance.put(i, List.of(i));
        return new TaskWait(guests, byInstance, slots, 60_000);
    }

    private CompletableFuture<Map<String, String>> start(TaskWait wait) {
        var result = new CompletableFuture<Map<String, String>>();
        waiter = Thread.ofVirtual().start(() -> {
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
        Eventually.await("the slots to be free", () -> guests.blocked.isEmpty() && slots.free.availablePermits() == 2);
    }

    @Test
    void anExecThatFailsAsTheWaitEndsIsNotAnsweredByItsFirstReading() throws Exception {
        var waiting = start(wait("a", "b"));
        Eventually.await("both to block", () -> guests.blocked.size() == 2);
        guests.broken.add("a");
        guests.ended.add("a");
        guests.end("b");
        assertEquals(Map.of("a", TaskWait.DONE, "b", TaskWait.DONE), atOnce(waiting));
        assertEquals(Set.of("a"), guests.polled);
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
    void aTaskThatEndsInAPollsLastPauseIsStillSeen() throws Exception {
        slots.free.drainPermits();
        var waiting = start(new TaskWait(guests, Map.of("a", List.of("a")), slots, 1000));
        Eventually.await("the first poll", () -> guests.polled.contains("a"));
        guests.ended.add("a");
        assertEquals(Map.of("a", TaskWait.DONE), waiting.get(10, TimeUnit.SECONDS));
    }

    @Test
    void aCancelEndsTheWaitAndItsBlockedExecs() throws Exception {
        var wait = wait("a", "b");
        var waiting = start(wait);
        Eventually.await("both to block", () -> guests.blocked.size() == 2);
        wait.cancel();
        atOnce(waiting);
        Eventually.await("the slots to be free", () -> guests.blocked.isEmpty() && slots.free.availablePermits() == 2);
    }

    @Test
    void withNoTimeToWaitEveryInstanceIsStillRead() throws Exception {
        guests.ended.add("b");
        var wait = new TaskWait(guests, Map.of("a", List.of("a"), "b", List.of("b")), slots, 0);
        assertEquals(Map.of("a", TaskWatcher.RUNNING, "b", TaskWait.DONE), atOnce(start(wait)));
    }

    @Test
    void anInstanceThatFallsSilentIsNotKnownWhateverItSaidBefore() throws Exception {
        var wait = wait("a", "b");
        wait.answerGraceMs = 200;
        var waiting = start(wait);
        Eventually.await("both to block", () -> guests.blocked.size() == 2);
        guests.silent.put("a", new TaskWait.Hold());
        guests.end("b");
        assertEquals(Map.of("a", TaskWait.UNKNOWN, "b", TaskWait.DONE), atOnce(waiting));
        assertFalse(wait.answered("a"));
        assertTrue(wait.answered("b"));
        guests.silent.get("a").release();
    }

    @Test
    void aSilentInstanceKeepsOneSlotHoweverManyWaitsFollow() throws Exception {
        var shared = new TaskWait.Slots(3);
        var both = Map.of("a", List.of("a"), "b", List.of("b"));
        guests.silent.put("a", new TaskWait.Hold());
        for (int round = 1; round <= 4; round++) {
            var wait = new TaskWait(guests, both, shared, 60_000);
            wait.answerGraceMs = 200;
            guests.ended.remove("b");
            var waiting = start(wait);
            var polled = round == 1 ? Set.<String>of() : Set.of("a");
            Eventually.await("b to block, and a unless it is silent since an earlier wait",
                    () -> guests.blocked.equals(Set.of("a", "b")) && guests.polled.equals(polled));
            assertEquals(1, shared.free.availablePermits(), "round " + round);
            guests.end("b");
            atOnce(waiting);
            Eventually.await("b's slot to be free", () -> shared.free.availablePermits() == 2);
        }
        guests.silent.remove("a").release();
        Eventually.await("a's slot to be free", () -> shared.free.availablePermits() == 3);
        guests.polled.clear();
        var again = start(new TaskWait(guests, Map.of("a", List.of("a")), shared, 60_000));
        Eventually.await("a to block again once it answered", () -> guests.blocked.contains("a"));
        guests.end("a");
        assertEquals(Map.of("a", TaskWait.DONE), atOnce(again));
        assertEquals(Set.of(), guests.polled);
    }

    @Test
    void whenTheTimeRanOutASlowInstanceIsWaitedForLongerThanWhenATaskEnded() throws Exception {
        guests.silent.put("a", new TaskWait.Hold());
        var wait = new TaskWait(guests, Map.of("a", List.of("a")), slots, 300);
        wait.answerGraceMs = 0;
        var waiting = start(wait);
        Eventually.await("the instance to block", () -> guests.blocked.contains("a"));
        guests.holds.get("a").read(); // until the time is up
        // The waiting thread itself ended the hold, so its next timed wait is the one for last answers.
        Eventually.await("the wait to wait for the last answer, or to be over without it",
                () -> waiter.getState() == Thread.State.TIMED_WAITING || waiting.isDone());
        guests.silent.get("a").release();
        assertEquals(Map.of("a", TaskWatcher.RUNNING), atOnce(waiting));
        assertTrue(wait.answered("a"));
    }

    @Test
    void aFirstReadingThatComesAfterTheTimeRanOutIsTheAnswer() throws Exception {
        guests.slow.put("a", new TaskWait.Hold());
        guests.silent.put("a", new TaskWait.Hold());
        var waiting = start(new TaskWait(guests, Map.of("a", List.of("a")), slots, 300));
        Eventually.await("the instance to be asked", () -> guests.holds.containsKey("a"));
        guests.holds.get("a").read(); // until the time is up
        guests.slow.get("a").release();
        assertEquals(Map.of("a", TaskWatcher.RUNNING), atOnce(waiting));
        guests.silent.get("a").release();
    }

    @Test
    void anInstanceThatIsGoneAfterItDidNotAnswerInTimeHasItsTasksOver() throws Exception {
        guests.failure = new dev.incusspawn.incus.ExecTimeLimitException("no answer", false);
        guests.afterFailure = TaskWait.DONE;
        // Many times: the wait may read the answer before or after its instance's thread has gone on.
        for (int i = 0; i < 2000; i++) {
            assertEquals(Map.of("a", TaskWait.DONE), wait("a").await(() -> { }));
        }
    }

    @Test
    void aFailureTheCallerDoesNotCopeWithEndsTheWait() {
        guests.failure = new IllegalStateException("cannot be asked");
        var thrown = assertThrows(ExecutionException.class, () -> atOnce(start(wait("a", "b"))));
        assertSame(guests.failure, thrown.getCause());
    }
}
