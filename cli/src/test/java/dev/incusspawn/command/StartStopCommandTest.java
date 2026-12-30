package dev.incusspawn.command;

import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.InstanceDestroyer;
import dev.incusspawn.tui.InstanceLockManager;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code isx start} and {@code isx stop} (#1720): what a script or an orchestrator uses to resume and
 * suspend an instance without a shell. A start is {@code isx shell}'s preparation under the
 * instance's lock; a stop is marked, so another isx process sees it, and repeating one is harmless.
 */
class StartStopCommandTest {

    /** Locks held in memory: a name already held is refused, as another process's lock would be. */
    static final class Locks implements InstanceLockManager {
        private final Set<String> held = new HashSet<>();
        final List<String> taken = new ArrayList<>();
        private final CountDownLatch contended = new CountDownLatch(1);

        /** Holds the name as another isx process would, until {@link #release}. */
        synchronized void hold(String instanceName) {
            held.add(instanceName);
        }

        /**
         * Waits until a caller of {@link #acquire} has found the name held and waits for it. Gives up after a
         * while, so a caller that never asks for the lock fails its test's assertions rather than hanging it.
         */
        void awaitContended() throws InterruptedException {
            contended.await(10, TimeUnit.SECONDS);
        }

        /** Frees the name and wakes whoever waits for it in {@link #acquire}. */
        synchronized void release(String instanceName) {
            held.remove(instanceName);
            notifyAll();
        }

        @Override
        public synchronized Optional<LockHandle> tryAcquire(String instanceName, String operation) {
            if (!held.add(instanceName)) return Optional.empty();
            taken.add(instanceName + ":" + operation);
            return Optional.of(() -> release(instanceName));
        }

        @Override
        public synchronized Optional<LockHandle> acquire(String instanceName, String operation, Duration timeout,
                                                         Runnable onContended) throws InterruptedException {
            var deadline = System.nanoTime() + timeout.toNanos();
            var lock = tryAcquire(instanceName, operation);
            if (lock.isPresent() || timeout.isZero()) return lock;
            onContended.run();
            contended.countDown();
            while (lock.isEmpty()) {
                var remaining = deadline - System.nanoTime();
                if (remaining <= 0) return lock;
                wait(remaining / 1_000_000 + 1);
                lock = tryAcquire(instanceName, operation);
            }
            return lock;
        }

        @Override
        public synchronized boolean isHeldByOther(String instanceName) {
            return held.contains(instanceName);
        }
    }

    @Test
    void startPreparesTheInstanceUnderItsStartingLock() throws Exception {
        var daemon = new FakeIncusDaemon().container("dev", Map.of());
        var locks = new Locks();
        var prepared = new ArrayList<String>();
        var command = new StartCommand();
        command.name = "dev";
        command.preparer = (incus, name, out) -> {
            assertTrue(locks.isHeldByOther(name.value()), "prepared under the lock");
            // Shared start code opens the same header when called standalone; StartCommand suppresses the duplicate
            try (var ignored = out.header("Starting " + name, null)) {
                prepared.add(name.value());
            }
        };

        var recorded = RecordingOutput.during(() -> assertEquals(0,
                assertDoesNotThrow(() -> command.start(daemon.client(), locks)).getResultValue()));

        assertEquals(List.of("dev"), prepared);
        assertEquals(List.of("dev:starting"), locks.taken);
        assertFalse(locks.isHeldByOther("dev"), "released after");
        assertEquals(List.of("Starting dev"), recorded.events(RecordingOutput.Kind.HEADER).stream()
                .map(RecordingOutput.Event::msg).toList(), "header printed once even when shared code opens the same one");
        assertEquals(List.of("dev ready"), recorded.events(RecordingOutput.Kind.SUCCESS).stream()
                .map(RecordingOutput.Event::msg).toList());
    }

    /** A name Incus could never have is an instance that is not there, not a failure of isx's own (#3163). */
    @Test
    void startSaysANameIncusWouldNotAcceptIsNoInstance() throws Exception {
        var command = new StartCommand();
        command.name = "no_\u001b[2Jsuch";
        var recorded = RecordingOutput.during(() -> assertEquals(1,
                assertDoesNotThrow(() -> command.start(new FakeIncusDaemon().client(), new Locks())).getResultValue()));
        assertEquals(List.of("no instance named 'no_ [2Jsuch' found."), recorded.events(RecordingOutput.Kind.ERROR).stream()
                .map(RecordingOutput.Event::msg).toList());
    }

    @Test
    void aRefusedStartFailsWithTheRefusalAsItsError() {
        var daemon = new FakeIncusDaemon();
        var command = new StartCommand();
        command.name = "gone";
        command.preparer = InstanceStart.Preparer.FOR_USE;

        var recorded = RecordingOutput.during(() -> assertEquals(1,
                assertDoesNotThrow(() -> command.start(daemon.client(), new Locks())).getResultValue()));

        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.ERROR,
                "no instance named 'gone' found.", "Run 'isx list' to see available instances.")),
                recorded.events(RecordingOutput.Kind.ERROR));
    }

    @Test
    void aStartWaitsForAnotherHolderAndGivesUpOnlyAfterItsWait() {
        var daemon = new FakeIncusDaemon().container("dev", Map.of());
        var locks = new Locks();
        locks.hold("dev");
        var recorded = RecordingOutput.during(() -> {
            var refused = assertThrows(InstancePrep.Refused.class, () -> InstanceStart.start(daemon.client(), locks, InstanceName.of("dev"),
                    dev.incusspawn.util.BuildOutput.bound(), (i, n, o) -> fail("never prepared without the lock"),
                    Duration.ofMillis(300)));
            assertEquals("'dev' is still in use by another isx process after 0 seconds.\n" + InstanceStart.BUSY_ADVICE, refused.getMessage());
        });
        assertEquals(List.of("Waiting for another isx process using dev"),
                recorded.events(RecordingOutput.Kind.STEP_START).stream().map(RecordingOutput.Event::msg).toList(),
                "said once, however long it waits");
    }

    @org.junit.jupiter.api.io.TempDir
    java.nio.file.Path dir;

    @Test
    void stopStopsARunningInstanceUnderItsMarkAndClearsTheMark() {
        var daemon = new FakeIncusDaemon().instance("dev", "container", "Running", Map.of())
                .createdAt("dev", "2026-11-01T00:00:00Z").servesExecs();
        var locks = new Locks();
        var command = new StopCommand();
        command.name = "dev";
        command.kept = () -> new KeptReads(dir);

        var recorded = RecordingOutput.during(() -> assertEquals(0, assertDoesNotThrow(() -> command.stop(daemon.client(), locks)).getResultValue()));

        assertEquals(List.of("Stopping dev"), recorded.events(RecordingOutput.Kind.HEADER).stream()
                .map(RecordingOutput.Event::msg).toList());
        assertEquals(List.of("Shutting down instance"), recorded.events(RecordingOutput.Kind.STEP_START).stream()
                .map(RecordingOutput.Event::msg).toList());
        assertEquals(List.of("Stopped dev"), recorded.events(RecordingOutput.Kind.SUCCESS).stream()
                .map(RecordingOutput.Event::msg).toList());
        assertEquals("Stopped", daemon.instance("dev").path("status").asText());
        assertEquals(List.of("dev:" + Metadata.OP_STOPPING), locks.taken);
        assertFalse(daemon.instance("dev").path("config").has(Metadata.PENDING_OP), "the mark is cleared");
        // Marked, read back, stopped, unmarked: the mark is on while the stop runs.
        var requests = daemon.requests().stream().filter(r -> !r.startsWith("GET /1.0/operations")).toList();
        // The guest is read just before it stops (#2752), with no request of its own besides the exec
        var asked = requests.stream().filter(r -> !r.startsWith("GET /1.0/instances/dev/logs") && !r.contains("/websocket")).toList();
        assertEquals(List.of("GET /1.0/instances/dev", "PATCH /1.0/instances/dev", "GET /1.0/instances/dev",
                "POST /1.0/instances/dev/exec", "PUT /1.0/instances/dev/state", "PATCH /1.0/instances/dev"), asked);
    }

    @Test
    void aStopKeepsTheGuestsLastReadingForTheOverview() {
        var daemon = new FakeIncusDaemon().instance("dev", "container", "Running", Map.of())
                .createdAt("dev", "2026-11-01T00:00:00Z")
                .execOutput(WorkState.HEADER, WorkState.HEADER + "\nrepo 4 0 0 app\nend\n");
        var command = new StopCommand();
        command.name = "dev";
        command.kept = () -> new KeptReads(dir);

        RecordingOutput.during(() -> assertEquals(0, assertDoesNotThrow(() -> command.stop(daemon.client(), new Locks())).getResultValue()));

        assertEquals("Stopped", daemon.instance("dev").path("status").asText());
        var kept = new KeptReads(dir).get("dev", "2026-11-01T00:00:00Z");
        assertNotNull(kept, "read before the stop");
        assertEquals(4, kept.work().uncommitted());
        assertTrue(kept.atStop(), "recorded as the read before a stop, the one that is exact");
        assertEquals(daemon.instance("dev").path("last_used_at").asText(), kept.lastUsed(), "with the start it was read in");
    }

    @Test
    void stoppingAStoppedInstanceSucceedsWithoutAStop() {
        var daemon = new FakeIncusDaemon().container("dev", Map.of());
        var command = new StopCommand();
        command.name = "dev";

        var recorded = RecordingOutput.during(() -> assertEquals(0, assertDoesNotThrow(() -> command.stop(daemon.client(), new Locks())).getResultValue()));

        assertEquals(List.of(), daemon.stateActions());
        assertFalse(daemon.instance("dev").path("config").has(Metadata.PENDING_OP));
        assertEquals(List.of(), recorded.events(RecordingOutput.Kind.STEP_START),
                "no shutdown step when the instance is already stopped");
        assertEquals(List.of("dev is already stopped"), recorded.events(RecordingOutput.Kind.SUCCESS).stream()
                .map(RecordingOutput.Event::msg).toList());
    }

    @Test
    void aStopRefusesAMissingOrLockedInstance() {
        var daemon = new FakeIncusDaemon().instance("dev", "container", "Running", Map.of());
        var locks = new Locks();
        locks.hold("dev");
        var busy = new StopCommand();
        busy.name = "dev";
        busy.wait = Duration.ofMillis(100);
        var gone = new StopCommand();
        gone.name = "gone";

        var recorded = RecordingOutput.during(() -> {
            assertEquals(1, assertDoesNotThrow(() -> busy.stop(daemon.client(), locks)).getResultValue());
            assertEquals(1, assertDoesNotThrow(() -> gone.stop(daemon.client(), locks)).getResultValue());
        });

        assertEquals("Running", daemon.instance("dev").path("status").asText());
        assertEquals(List.of("'dev' is still in use by another isx process after 0 seconds.", "no instance named 'gone' found."),
                recorded.events(RecordingOutput.Kind.ERROR).stream().map(RecordingOutput.Event::msg).toList());
    }

    /** Ready is a running guest that said so over /dev/incus, so it shuts down (#3878). */
    @Test
    void aReadyInstanceIsStopped() {
        var daemon = new FakeIncusDaemon().instance("dev", "container", "Ready", Map.of());
        var command = new StopCommand();
        command.name = "dev";
        command.kept = () -> new KeptReads(dir);

        RecordingOutput.during(() -> assertEquals(0,
                assertDoesNotThrow(() -> command.stop(daemon.client(), new Locks())).getResultValue()));

        assertEquals(List.of("dev stop"), daemon.stateActions());
    }

    /** A frozen instance cannot shut down: an error that says so, never "already stopped". */
    @Test
    void aFrozenInstanceIsAnErrorNotTakenForStopped() {
        var daemon = new FakeIncusDaemon().instance("dev", "container", "Frozen", Map.of());
        var command = new StopCommand();
        command.name = "dev";

        var recorded = RecordingOutput.during(() -> assertEquals(1,
                assertDoesNotThrow(() -> command.stop(daemon.client(), new Locks())).getResultValue()));

        assertEquals("Frozen", daemon.instance("dev").path("status").asText());
        assertFalse(daemon.instance("dev").path("config").has(Metadata.PENDING_OP));
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.ERROR,
                "dev is frozen, not running, so it cannot shut down.", "Resume it first, then stop it.", FORCE_ADVICE)),
                recorded.events(RecordingOutput.Kind.ERROR));
    }

    private static final String FORCE_ADVICE =
            "'isx stop --force dev' stops it at once: it keeps its disk, but unsaved work in its memory is lost,"
                    + " and in a VM also files saved moments earlier.";

    /** An instance too overloaded to shut down: the stop fails, forces nothing, and names what works (#3902). */
    @Test
    void aStopThatFailsNamesTheForcedOneWhichThenWorks() {
        var daemon = new FakeIncusDaemon().instance("dev", "container", "Running", Map.of()).ignoreShutdown("dev");
        var command = new StopCommand();
        command.name = "dev";
        command.kept = () -> new KeptReads(dir);

        var recorded = RecordingOutput.during(() -> assertEquals(1,
                assertDoesNotThrow(() -> command.stop(daemon.client(), new Locks())).getResultValue()));

        assertEquals(List.of("dev stop"), daemon.stateActions(), "isx never forces a stop by itself");
        var errors = recorded.events(RecordingOutput.Kind.ERROR);
        assertEquals(1, errors.size());
        assertEquals(List.of(FORCE_ADVICE), errors.getFirst().details());

        // Incus still refuses to mark it, and the first stop's mark could not be taken back
        assertEquals(Metadata.OP_STOPPING, daemon.instance("dev").path("config").path(Metadata.PENDING_OP).asText());
        var again = RecordingOutput.during(() -> assertEquals(1,
                assertDoesNotThrow(() -> command.stop(daemon.client(), new Locks())).getResultValue()));
        assertEquals(List.of(FORCE_ADVICE), again.events(RecordingOutput.Kind.ERROR).getFirst().details());

        command.force = true;
        RecordingOutput.during(() -> assertEquals(0,
                assertDoesNotThrow(() -> command.stop(daemon.client(), new Locks())).getResultValue()));
        assertEquals(List.of("dev stop", "dev stop force"), daemon.stateActions());
        assertFalse(daemon.instance("dev").path("config").has(Metadata.PENDING_OP), "the mark left behind is cleared");
    }

    @Test
    void aForcedStopNeedsNothingFromTheGuest() {
        // Error is what Incus reports of an instance whose state it cannot read
        for (var status : List.of("Running", "Frozen", "Error")) {
            var daemon = new FakeIncusDaemon().instance("dev", "container", status, Map.of())
                    .createdAt("dev", "2026-11-01T00:00:00Z").ignoreShutdown("dev");
            var command = new StopCommand();
            command.name = "dev";
            command.force = true;
            command.kept = () -> new KeptReads(dir);
            var locks = new Locks();

            RecordingOutput.during(() -> assertEquals(0,
                    assertDoesNotThrow(() -> command.stop(daemon.client(), locks)).getResultValue()));

            assertEquals(List.of("dev stop force"), daemon.stateActions(), status);
            assertTrue(daemon.requests().stream().noneMatch(r -> r.contains("/exec")),
                    "the guest is not read: it may be too overloaded to answer");
            assertEquals("Stopped", daemon.instance("dev").path("status").asText(), status);
            assertEquals(List.of("dev:" + Metadata.OP_STOPPING), locks.taken, "still one operation at a time");
            assertFalse(daemon.instance("dev").path("config").has(Metadata.PENDING_OP), "the mark is cleared");
        }
    }

    /** A stop waits for another isx process, which may be destroying the instance. */
    @Test
    void aForcedStopOfAnInstanceGoneMeanwhileSaysSo() {
        var daemon = new FakeIncusDaemon().instance("dev", "container", "Running", Map.of());
        var command = new StopCommand();
        command.name = "dev";
        command.force = true;
        var locks = new InstanceLockManager() {
            @Override
            public Optional<LockHandle> tryAcquire(String instanceName, String operation) {
                daemon.client().delete(instanceName, true);
                return Optional.of(() -> { });
            }

            @Override
            public Optional<LockHandle> acquire(String instanceName, String operation, Duration timeout, Runnable onContended) {
                return tryAcquire(instanceName, operation);
            }

            @Override
            public boolean isHeldByOther(String instanceName) {
                return false;
            }
        };

        var recorded = RecordingOutput.during(() -> assertEquals(1,
                assertDoesNotThrow(() -> command.stop(daemon.client(), locks)).getResultValue()));

        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.ERROR, "could not stop dev: it no longer exists")),
                recorded.events(RecordingOutput.Kind.ERROR));
    }

    /** The shutdown an earlier stop asked for may end just before the forced stop does. */
    @Test
    void aForcedStopOfAnInstanceThatJustStoppedSucceeds() {
        var daemon = new FakeIncusDaemon().instance("dev", "container", "Running", Map.of());

        assertTrue(InstanceDestroyer.forceStopIf(daemon.client(), "dev", instance -> true,
                () -> daemon.instance("dev", "container", "Stopped", Map.of()),
                () -> fail("nothing to undo: it stopped")));

        assertEquals(List.of("dev stop force"), daemon.stateActions());
    }

    /** An earlier stop's mark that stays would leave the instance busy for isx mcp, so it is said. */
    @Test
    void aForcedStopThatCannotClearTheMarkSaysSo() {
        var daemon = new FakeIncusDaemon().instance("dev", "container", "Running", Map.of()).ignoreShutdown("dev");
        assertThrows(RuntimeException.class, () -> daemon.client().stop("dev"));

        var recorded = RecordingOutput.during(() -> assertTrue(InstanceDestroyer.forceStopIf(daemon.client(), "dev",
                instance -> true,
                // The earlier shutdown ends by itself, and Incus still has it open
                () -> daemon.instance("dev", "container", "Stopped", Map.of(Metadata.PENDING_OP, Metadata.OP_STOPPING)).keepStopOpen("dev"),
                () -> fail("nothing to undo: it stopped"))));

        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.WARN,
                "dev stopped, but isx still has it marked as stopping",
                "Run 'isx stop --force dev' again to clear the mark.")),
                recorded.events(RecordingOutput.Kind.WARN));
    }

    /** The guest ran on after the read the failed stop made, so that read is not exact any more. */
    @Test
    void aForcedStopDoesNotPassOffAFailedStopsReadingAsItsOwn() {
        var created = "2026-11-01T00:00:00Z";
        var daemon = new FakeIncusDaemon().instance("dev", "container", "Running", Map.of())
                .createdAt("dev", created).ignoreShutdown("dev")
                .execOutput(WorkState.HEADER, WorkState.HEADER + "\nrepo 4 0 0 app\nend\n");
        var command = new StopCommand();
        command.name = "dev";
        command.kept = () -> new KeptReads(dir);
        RecordingOutput.during(() -> assertEquals(1,
                assertDoesNotThrow(() -> command.stop(daemon.client(), new Locks())).getResultValue()));
        assertTrue(new KeptReads(dir).get("dev", created).atStop());

        command.force = true;
        RecordingOutput.during(() -> assertEquals(0,
                assertDoesNotThrow(() -> command.stop(daemon.client(), new Locks())).getResultValue()));

        var kept = new KeptReads(dir).get("dev", created);
        assertEquals(4, kept.work().uncommitted(), "the reading itself stays");
        assertFalse(kept.atStop(), "the guest may have worked after it");
    }
}
