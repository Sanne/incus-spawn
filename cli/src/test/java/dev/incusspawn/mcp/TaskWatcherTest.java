package dev.incusspawn.mcp;

import dev.incusspawn.util.Eventually;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What {@link TaskWatcher} reports, whatever order readings of a task arrive in. */
class TaskWatcherTest {

    private final List<String> sent = new ArrayList<>();
    private final TaskWatcher watcher = new TaskWatcher(slow -> { }, millis -> false);

    TaskWatcherTest() {
        watcher.autoPoll = false;
        watcher.sendTo((method, params) -> sent.add(params.path("state").asText() + " " + params.path("run").asInt(0)));
        watcher.start();
    }

    @Test
    void aReadingOfAnEarlierRunIsStale() {
        watcher.observe("t1", "i", 1, "finished", 0);
        watcher.observe("t1", "i", 2, "running", null); // send_message launched run 2
        watcher.observe("t1", "i", 1, "finished", 0);   // a poll that read run 1 before the launch
        watcher.observe("t1", "i", 2, "finished", 0);
        assertEquals(List.of("finished 1", "running 2", "finished 2"), sent);
    }

    @Test
    void aRunThatEndedNeverRunsAgain() {
        watcher.observe("t1", "i", 1, "running", null);
        watcher.observe("t1", "i", 1, "finished", 0);   // task_status saw it end
        watcher.observe("t1", "i", 1, "running", null); // a poll that read it just before
        watcher.observe("t1", "i", 1, "attached", 0);
        watcher.observe("t1", "i", 1, "finished", 0);
        assertEquals(List.of("running 1", "finished 1", "attached 1", "finished 1"), sent);
    }

    @Test
    void aReadingThatArrivesAfterTheTaskWasForgottenIsDropped() {
        watcher.observe("t1", "i", 1, "running", null);
        watcher.forget("t1", "i", TaskWatcher.RELEASED);  // another session adopted it
        watcher.observe("t1", "i", 1, "finished", 0);     // a status read taken just before
        watcher.observe("t1", "i", 1, "running", null);
        assertEquals(List.of("running 1", "released 1"), sent, "released is the last word");

        watcher.revive("t1"); // this session adopted it back
        watcher.observe("t1", "i", 1, "finished", 0);
        assertEquals(List.of("running 1", "released 1", "finished 1"), sent);
    }

    @Test
    void aTaskTakenBackStillDropsReadingsOfEarlierRuns() {
        watcher.observe("t1", "i", 2, "running", null);
        watcher.forget("t1", "i", TaskWatcher.RELEASED);
        watcher.revive("t1");                            // adopted back
        watcher.observe("t1", "i", 1, "finished", 0);   // a poll that read run 1 long before
        watcher.observe("t1", "i", 2, "finished", 0);
        assertEquals(List.of("running 2", "released 2", "finished 2"), sent);
    }

    @Test
    void aTaskTakenBackWhileRunningIsReportedRunningAndPolled() {
        watcher.observe("t1", "i", 2, "running", null);
        watcher.forget("t1", "i", TaskWatcher.RELEASED);
        watcher.revive("t1");
        assertEquals(null, watcher.lastState("t1"), "never reported since: the poller asks again");
        watcher.observe("t1", "i", 2, "running", null);
        assertEquals(List.of("running 2", "released 2", "running 2"), sent);
    }

    @Test
    void aRunThatWasLostIsNotATombstone() {
        watcher.observe("t1", "i", 1, "running", null);
        watcher.observe("t1", "i", 1, "lost", null);    // the instance restarted under it
        watcher.observe("t1", "i", 2, "running", null); // send_message started run 2
        assertEquals(List.of("running 1", "lost 1", "running 2"), sent);
    }

    @Test
    void aWatcherNobodyStartedKeepsNothing() {
        var quiet = new TaskWatcher(slow -> { }, millis -> false);
        quiet.forget("t1", "i", TaskWatcher.RELEASED);
        assertEquals(null, quiet.lastState("t1"), "no tombstones for a client that did not ask");
    }

    @Test
    void nothingIsReportedBeforeStartOrAfterStop() {
        var quiet = new TaskWatcher(slow -> { }, millis -> false);
        quiet.sendTo((method, params) -> sent.add("x"));
        quiet.observe("t1", "i", 1, "running", null);
        watcher.stop();
        watcher.observe("t1", "i", 1, "running", null);
        assertEquals(List.of(), sent);
    }

    @Test
    void forgottenTombstonesAreBoundedWithoutEvictingActiveTasks() {
        watcher.observe("active", "i", 1, "running", null);
        for (int i = 0; i < TaskWatcher.MAX_TOMBSTONES + 30; i++) {
            watcher.forget("gone-" + i, "i", TaskWatcher.LOST);
        }
        assertEquals("running", watcher.lastState("active"), "active task must never be evicted");
        assertEquals(TaskWatcher.MAX_TOMBSTONES + 1, watcher.trackedCount());
    }

    @Test
    void aTaskThatEndedGetsItsRoundAtOnceAndNotASlowOne() throws Exception {
        var ended = new LinkedBlockingQueue<Boolean>();
        var rounds = new LinkedBlockingQueue<Boolean>();
        var live = new TaskWatcher(rounds::add, millis -> ended.take());
        live.start();
        try {
            ended.add(true);
            assertEquals(false, rounds.poll(TaskWatcher.INTERVAL_MS / 2, TimeUnit.MILLISECONDS));
        } finally {
            live.stop();
        }
    }

    /** Two workers finishing together: the second is not made to wait for the first one's interval. */
    @Test
    void aSecondTaskThatEndsRightAfterAReportedOneGetsItsRoundAtOnceToo() throws Exception {
        var ended = new LinkedBlockingQueue<Boolean>();
        var rounds = new LinkedBlockingQueue<Boolean>();
        var watchers = new TaskWatcher[1];
        var run = new AtomicInteger();
        watchers[0] = new TaskWatcher(slow -> {
            watchers[0].observe("t" + run.incrementAndGet(), "i", 1, "finished", 0);
            rounds.add(slow);
        }, millis -> ended.take());
        watchers[0].start();
        try {
            for (int i = 0; i < 2; i++) {
                ended.add(true);
                assertEquals(false, rounds.poll(TaskWatcher.INTERVAL_MS / 2, TimeUnit.MILLISECONDS), "round " + i);
            }
        } finally {
            watchers[0].stop();
        }
    }

    @Test
    void aTaskThatEndedAndCannotBeReportedDoesNotSpin() throws Exception {
        var rounds = new LinkedBlockingQueue<Boolean>();
        var poller = new AtomicReference<Thread>();
        var live = new TaskWatcher(rounds::add, millis -> {
            poller.set(Thread.currentThread());
            return true;
        });
        live.start();
        try {
            assertEquals(false, rounds.poll(TaskWatcher.INTERVAL_MS / 2, TimeUnit.MILLISECONDS));
            // Its only timed wait here is the pause after a round that changed nothing.
            Eventually.await("the watcher to pause, or to go round again",
                    () -> poller.get().getState() == Thread.State.TIMED_WAITING || !rounds.isEmpty());
            assertEquals(List.of(), List.copyOf(rounds), "a second round at once");
        } finally {
            live.stop();
        }
    }

    /** Else a round that waits out a silent instance is followed by another at once, without end. */
    @Test
    void theNextSlowRoundIsCountedFromTheEndOfTheLast() throws Exception {
        var now = new AtomicLong();
        var waits = new LinkedBlockingQueue<Long>();
        var never = new LinkedBlockingQueue<Boolean>();
        var live = new TaskWatcher(slow -> now.addAndGet(TimeUnit.SECONDS.toNanos(1)), millis -> {
            waits.add(millis);
            if (waits.size() == 2) return never.take();
            now.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
            return false;
        });
        live.clock = now::get;
        live.start();
        try {
            Eventually.await("the wait after the first slow round", () -> waits.size() == 2);
            assertEquals(List.of(TaskWatcher.INTERVAL_MS, TaskWatcher.SLOW_EVERY * TaskWatcher.INTERVAL_MS),
                    List.copyOf(waits));
        } finally {
            live.stop();
        }
    }
}
