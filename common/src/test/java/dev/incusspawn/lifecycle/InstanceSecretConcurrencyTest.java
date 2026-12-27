package dev.incusspawn.lifecycle;

import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.proxy.InstanceSecret;
import dev.incusspawn.util.Eventually;
import dev.incusspawn.util.HostLockWaiter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/**
 * Two isx processes acting on one instance in the same boot -- two {@code isx shell}s, a shell and
 * the TUI, MCP's {@code start_instance} -- must leave the guest holding the secret whose hash the
 * host records (#1065). Each rotates the hash and then delivers the secret, so without a lock over
 * the pair the one delivering last can be the one whose hash was overwritten, and the boot is
 * stamped as holding its secret, so nothing repairs it before the next isx start.
 *
 * <p>Each test forces the interleaving: the first process holds its delivery back until the second
 * is done, or, as rotate and deliver are serialized, until the second is queued on their lock.
 */
@ExtendWith({TempHome.class, LinuxBranching.class})
class InstanceSecretConcurrencyTest {

    private static final String NAME = "box";
    private static final String BOOTED = "2026-10-05T07:30:00.987654321Z";

    /** What the guest was handed: the secret it holds, and how many deliveries it took. */
    private static final class Guest {
        final AtomicReference<String> secret = new AtomicReference<>();
        final AtomicInteger deliveries = new AtomicInteger();

        void take(Map<String, String> env) {
            secret.set(env.get(InstanceSecret.DELIVERY_ENV));
            deliveries.incrementAndGet();
        }
    }

    /**
     * One isx process: its own client over the shared daemon, whose guest takes what it is
     * handed. {@code afterStart} runs once its start returns, {@code beforeDelivery} before it
     * hands the guest a secret.
     */
    private static IncusClient process(FakeIncusDaemon daemon, Guest guest, Runnable afterStart, Runnable beforeDelivery) {
        var incus = spy(daemon.client());
        doAnswer(call -> {
            call.callRealMethod();
            afterStart.run();
            return null;
        }).when(incus).start(NAME);
        doAnswer(call -> {
            beforeDelivery.run();
            guest.take(call.getArgument(3));
            return null;
        }).when(incus).waitForReady(eq(NAME), any(MachineType.class), any(), anyMap());
        doAnswer(call -> {
            beforeDelivery.run();
            guest.take(call.getArgument(1));
            return new IncusClient.ExecResult(0, "", "");
        }).when(incus).shellExecWithin(eq(NAME), anyMap(), any(java.time.Duration.class), anyInt(), any(String[].class));
        return incus;
    }

    private static final Runnable NOTHING = () -> {};

    private static Runnable signalThenHoldBack(CountDownLatch signal, CountDownLatch until) {
        return () -> {
            signal.countDown();
            try {
                Eventually.await("the second process to end or queue on the lock", () -> until.getCount() == 0
                        || HostLockWaiter.isWaiting(InstanceLifecycle.secretLockFile(NAME)));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
    }

    private static void runBoth(ThrowingRunnable first, ThrowingRunnable second, CountDownLatch secondDone) throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { first.run(); return null; });
            var b = pool.submit(() -> {
                try {
                    second.run();
                } finally {
                    secondDone.countDown();
                }
                return null;
            });
            b.get(30, TimeUnit.SECONDS);
            a.get(30, TimeUnit.SECONDS);
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void assertGuestHoldsTheRecordedSecret(FakeIncusDaemon daemon, Guest guest) {
        var config = daemon.instance(NAME).path("config");
        assertNotNull(guest.secret.get(), "the guest was given no secret");
        assertEquals(config.pathText(Metadata.INSTANCE_SECRET_SHA256, ""), InstanceSecret.sha256(guest.secret.get()),
                "the guest holds one secret and the host records another, for the rest of this boot");
    }

    /** A shell reaching a running container while another isx is still waiting for the start it made. */
    @Test
    void aShellDuringAnotherProcesssStartLeavesTheStartsSecretInPlace() throws Exception {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of()).ipFiltering(NAME, "true");
        var guest = new Guest();
        var started = new CountDownLatch(1);
        var secondDone = new CountDownLatch(1);
        var a = process(daemon, guest, signalThenHoldBack(started, secondDone), NOTHING);
        var b = process(daemon, guest, NOTHING, NOTHING);

        runBoth(() -> InstanceLifecycle.startForUse(a, InstanceName.of(NAME), daemon.instance(NAME), MachineType.CONTAINER, RecordingOutput.QUIET),
                () -> {
                    assertTrue(started.await(10, TimeUnit.SECONDS));
                    InstanceLifecycle.ensureReady(b, InstanceName.of(NAME), daemon.instance(NAME), MachineType.CONTAINER, RecordingOutput.QUIET);
                }, secondDone);

        assertGuestHoldsTheRecordedSecret(daemon, guest);
    }

    /**
     * Two shells reaching a container rebooted outside isx, both from a listing taken before either
     * acted. The second waits for the first, then finds the boot holding its secret instead of
     * rotating the hash again behind a delivery it did not see.
     */
    @Test
    void twoShellsAfterARebootGiveItOneSecret() throws Exception {
        var config = new HashMap<String, String>();
        config.put(Metadata.INSTANCE_SECRET_SHA256, InstanceSecret.sha256(InstanceSecret.generate()));
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Running", config).lastUsedAt(NAME, BOOTED);
        var listing = daemon.instance(NAME);
        var guest = new Guest();
        var rotated = new CountDownLatch(1);
        var secondDone = new CountDownLatch(1);
        var a = process(daemon, guest, NOTHING, signalThenHoldBack(rotated, secondDone));
        var b = process(daemon, guest, NOTHING, NOTHING);

        runBoth(() -> InstanceLifecycle.ensureReady(a, InstanceName.of(NAME), listing, MachineType.CONTAINER, RecordingOutput.QUIET),
                () -> {
                    assertTrue(rotated.await(10, TimeUnit.SECONDS));
                    InstanceLifecycle.ensureReady(b, InstanceName.of(NAME), listing, MachineType.CONTAINER, RecordingOutput.QUIET);
                }, secondDone);

        assertGuestHoldsTheRecordedSecret(daemon, guest);
        assertEquals(1, guest.deliveries.get(), "the second finds the boot already holding the first's secret");
    }

    /**
     * Two shells on a stopped container, both from a listing that says it is stopped: the second
     * must not rotate the hash of a box the first is starting, nor fail on a start already made.
     */
    @Test
    void twoShellsOnAStoppedContainerBothOpenOnOneSecret() throws Exception {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of()).ipFiltering(NAME, "true");
        var listing = daemon.instance(NAME);
        var guest = new Guest();
        var started = new CountDownLatch(1);
        var secondDone = new CountDownLatch(1);
        var a = process(daemon, guest, NOTHING, signalThenHoldBack(started, secondDone));
        var b = process(daemon, guest, NOTHING, NOTHING);

        runBoth(() -> InstanceLifecycle.ensureReady(a, InstanceName.of(NAME), listing, MachineType.CONTAINER, RecordingOutput.QUIET),
                () -> {
                    assertTrue(started.await(10, TimeUnit.SECONDS));
                    InstanceLifecycle.ensureReady(b, InstanceName.of(NAME), listing, MachineType.CONTAINER, RecordingOutput.QUIET);
                }, secondDone);

        assertGuestHoldsTheRecordedSecret(daemon, guest);
    }

    /** The holder's guest never answered, so it delivered nothing: the waiter finds the box running without a secret and gives it one. */
    @Test
    void aWaiterGivesTheSecretAFailedHolderDidNot() throws Exception {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of()).ipFiltering(NAME, "true");
        var listing = daemon.instance(NAME);
        var guest = new Guest();
        var started = new CountDownLatch(1);
        var secondDone = new CountDownLatch(1);
        var a = process(daemon, guest, NOTHING, NOTHING);
        doAnswer(call -> {
            signalThenHoldBack(started, secondDone).run();
            throw new IncusException("box did not answer");
        }).when(a).waitForReady(eq(NAME), any(MachineType.class), any(), anyMap());
        var b = process(daemon, guest, NOTHING, NOTHING);

        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> InstanceLifecycle.ensureReady(a, InstanceName.of(NAME), listing, MachineType.CONTAINER, RecordingOutput.QUIET));
            var second = pool.submit(() -> {
                try {
                    assertTrue(started.await(10, TimeUnit.SECONDS));
                    InstanceLifecycle.ensureReady(b, InstanceName.of(NAME), listing, MachineType.CONTAINER, RecordingOutput.QUIET);
                } finally {
                    secondDone.countDown();
                }
                return null;
            });
            second.get(30, TimeUnit.SECONDS);
            assertThrows(ExecutionException.class, () -> first.get(30, TimeUnit.SECONDS));
        }

        assertGuestHoldsTheRecordedSecret(daemon, guest);
    }

    /**
     * A listing read before another isx made a whole start, handed on after it let go: the lock
     * was free, so nothing waited. The second start fails on the running box, whose hash it has
     * replaced, so it gives the box a secret and its shell opens. A VM most of all: its probe only
     * asks whether a secret is there, so nothing later would tell.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(MachineType.class)
    void aStartFromAListingOlderThanAnotherStartGivesTheBoxASecret(MachineType type) {
        var daemon = new FakeIncusDaemon().instance(NAME, type == MachineType.VM ? "virtual-machine" : "container",
                "Stopped", Map.of()).ipFiltering(NAME, "true");
        var listing = daemon.instance(NAME);
        var guest = new Guest();
        var a = process(daemon, guest, NOTHING, NOTHING);
        var b = process(daemon, guest, NOTHING, NOTHING);

        InstanceLifecycle.ensureReady(a, InstanceName.of(NAME), listing, type, RecordingOutput.QUIET);
        InstanceLifecycle.ensureReady(b, InstanceName.of(NAME), listing, type, RecordingOutput.QUIET);

        assertGuestHoldsTheRecordedSecret(daemon, guest);
        assertEquals(2, guest.deliveries.get(), "the second start's hash went to the guest too");
    }

    /** Incus started it but its answer was lost: still waited for, given its secret and recorded. */
    @Test
    void aStartWhoseAnswerWasLostStillWaitsAndDelivers() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of()).ipFiltering(NAME, "true");
        var guest = new Guest();
        var incus = process(daemon, guest, () -> { throw new IncusException("Operation wait failed"); }, NOTHING);

        InstanceLifecycle.ensureReady(incus, InstanceName.of(NAME), daemon.instance(NAME), MachineType.CONTAINER, RecordingOutput.QUIET);

        assertGuestHoldsTheRecordedSecret(daemon, guest);
        assertEquals(1, guest.deliveries.get(), "delivered by the readiness probe, with no second rotation");
        var bootedAt = daemon.instance(NAME).pathText("last_used_at", "");
        assertEquals(InstanceLifecycle.secretBootStamp(bootedAt, daemon.instance(NAME).path("config").pathText(Metadata.INSTANCE_PROOF_ID, "")),
                daemon.instance(NAME).path("config").pathText(Metadata.INSTANCE_SECRET_BOOT, ""));
    }

    private static FakeIncusDaemon template(String type) {
        return new FakeIncusDaemon().instance("tpl-dev", type, "Stopped",
                Map.of(Metadata.TYPE, Metadata.TYPE_BASE, Metadata.PROFILE, "tpl-dev"));
    }

    /** As {@link #process}, for the isx that branches {@link #NAME}: its setup script delivers the secret. */
    private static IncusClient branching(FakeIncusDaemon daemon, Guest guest, Runnable beforeDelivery) {
        var incus = spy(daemon.client());
        doAnswer(call -> {
            beforeDelivery.run();
            guest.take(call.getArgument(3));
            return "";
        }).when(incus).pollUntilReadyOutput(eq(NAME), anyInt(), any(), anyMap(), any(String[].class));
        return incus;
    }

    private static BranchFlow.Created branch(IncusClient incus, Runnable copied) {
        var request = new BranchFlow.Request("tpl-dev", NAME, false, false, NetworkMode.AIRGAP,
                null, null, null, null, List.of(), true, Map.of());
        return BranchFlow.createHoldingIntegrations(incus, BranchFlow.preflight(incus, request, Map.of()), copied);
    }

    /**
     * A shell on a VM another isx is still branching (#3617): the agent of a VM that is booting does
     * not answer, which must not be taken for a wedged one and restarted under the branch.
     */
    @Test
    void aShellOnAVmStillBranchingWaitsForItsAgentRatherThanRestartItsBoot() throws Exception {
        var daemon = template("virtual-machine");
        var guest = new Guest();
        var agentUp = new java.util.concurrent.atomic.AtomicBoolean();
        var booting = new CountDownLatch(1);
        var secondDone = new CountDownLatch(1);
        var a = branching(daemon, guest, NOTHING);
        doAnswer(call -> {
            signalThenHoldBack(booting, secondDone).run();
            agentUp.set(true);
            return null;
        }).when(a).waitForReady(NAME, MachineType.VM);
        var b = process(daemon, guest, NOTHING, NOTHING);
        doAnswer(call -> {
            if (!agentUp.get()) throw new IncusException("VM agent isn't currently running");
            return new IncusClient.ExecResult(0, "", "");
        }).when(b).shellExecWithin(eq(NAME), anyMap(), any(java.time.Duration.class), anyInt(), any(String[].class));

        RecordingOutput.during(() -> {
            try {
                runBoth(() -> branch(a, NOTHING), () -> {
                    assertTrue(booting.await(10, TimeUnit.SECONDS));
                    InstanceLifecycle.ensureReady(b, InstanceName.of(NAME), daemon.instance(NAME), MachineType.VM, RecordingOutput.QUIET);
                }, secondDone);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });

        assertEquals(List.of(NAME + " start"), daemon.stateActions(), "the branch's boot is the only one");
        assertGuestHoldsTheRecordedSecret(daemon, guest);
    }

    /**
     * A shell on a container another isx is still branching (#3617): as soon as its copy is
     * listed, or between its start and its secret's delivery.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void aShellDuringABranchsStartLeavesTheBranchsSecretInPlace(boolean onceCopied) throws Exception {
        var daemon = template("container");
        var guest = new Guest();
        var started = new CountDownLatch(1);
        var secondDone = new CountDownLatch(1);
        var holdBack = signalThenHoldBack(started, secondDone);
        var a = branching(daemon, guest, onceCopied ? NOTHING : holdBack);
        var b = process(daemon, guest, NOTHING, NOTHING);

        RecordingOutput.during(() -> {
            try {
                runBoth(() -> branch(a, onceCopied ? holdBack : NOTHING), () -> {
                    assertTrue(started.await(10, TimeUnit.SECONDS));
                    InstanceLifecycle.ensureReady(b, InstanceName.of(NAME), daemon.instance(NAME), MachineType.CONTAINER, RecordingOutput.QUIET);
                }, secondDone);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });

        assertEquals(List.of(NAME + " start"), daemon.stateActions());
        assertGuestHoldsTheRecordedSecret(daemon, guest);
        assertEquals(1, guest.deliveries.get(), "the shell finds the boot already holding the branch's secret");
    }

    /**
     * The branch returns, for its shell to open, while its boot is still being recorded (#3750). A
     * second shell then waits for the record rather than take the boot for one isx did not make and
     * replace the secret under the first shell's agent.
     */
    @Test
    void aShellWhileABranchsBootIsBeingRecordedWaitsForTheRecord() throws Exception {
        var daemon = template("container");
        var guest = new Guest();
        var recording = new CountDownLatch(1);
        var record = new CountDownLatch(1);
        var a = branching(daemon, guest, NOTHING);
        doAnswer(call -> {
            recording.countDown();
            assertTrue(record.await(10, TimeUnit.SECONDS), "the branch waited for its boot's record");
            return call.callRealMethod();
        }).when(a).configSet(eq(NAME), eq(Metadata.INSTANCE_SECRET_BOOT), any());
        var b = process(daemon, guest, NOTHING, NOTHING);

        RecordingOutput.during(() -> {
            try (var pool = Executors.newSingleThreadExecutor()) {
                var created = branch(a, NOTHING);
                assertTrue(recording.await(10, TimeUnit.SECONDS));
                assertFalse(created.integrations().isDone());
                var shell = pool.submit(() -> InstanceLifecycle.ensureReady(b, InstanceName.of(NAME), daemon.instance(NAME),
                        MachineType.CONTAINER, RecordingOutput.QUIET));
                HostLockWaiter.await(InstanceLifecycle.secretLockFile(NAME));
                assertFalse(shell.isDone());
                record.countDown();
                shell.get(10, TimeUnit.SECONDS);
                created.integrations().finish(RecordingOutput.QUIET);
            } catch (Exception e) {
                throw new AssertionError(e);
            } finally {
                record.countDown();
            }
        });

        assertEquals(1, guest.deliveries.get(), "the second shell replaced the secret of the first");
        assertTrue(InstanceLifecycle.readyForThisBoot(daemon.instance(NAME)));
    }

    /** A failed proxy-only branch removes its copy with the lock held: a shell that waited for it says so. */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"container, Stopped", "container, Running", "virtual-machine, Running"})
    void aShellThatWaitedForAnInstanceSinceRemovedSaysItIsGone(String type, String status) throws Exception {
        // With its boot, whose secret no stamp records yet: without one it passes for holding it
        var daemon = new FakeIncusDaemon().instance(NAME, type, status, Map.of()).lastUsedAt(NAME, BOOTED);
        var listing = daemon.instance(NAME);
        var machineType = IncusClient.machineType(listing);
        var held = new CountDownLatch(1);
        var secondDone = new CountDownLatch(1);
        var a = daemon.client();
        var b = process(daemon, new Guest(), NOTHING, NOTHING);
        doAnswer(call -> {
            throw new IncusException("VM agent isn't currently running");
        }).when(b).shellExecWithin(eq(NAME), anyMap(), any(java.time.Duration.class), anyInt(), any(String[].class));

        var failure = assertThrows(ExecutionException.class, () -> runBoth(() -> {
            try (var lock = InstanceLifecycle.secretLock(a, NAME, machineType, "branching " + NAME, RecordingOutput.QUIET)) {
                signalThenHoldBack(held, secondDone).run();
                a.delete(NAME, true);
            }
        }, () -> {
            assertTrue(held.await(10, TimeUnit.SECONDS));
            InstanceLifecycle.ensureReady(b, InstanceName.of(NAME), listing, machineType, RecordingOutput.QUIET);
        }, secondDone));

        var cause = assertInstanceOf(IncusException.class, failure.getCause());
        assertTrue(cause.getMessage().contains("no longer exists"), cause.getMessage());
    }

    @Test
    void aStartThatLeavesItStoppedStillFails() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of()).ipFiltering(NAME, "true");
        var incus = process(daemon, new Guest(), NOTHING, NOTHING);
        doThrow(new IncusException("refused")).when(incus).start(NAME);

        var e = assertThrows(IncusException.class, () -> InstanceLifecycle.ensureReady(
                incus, InstanceName.of(NAME), daemon.instance(NAME), MachineType.CONTAINER, RecordingOutput.QUIET));
        assertEquals("refused", e.getMessage());
    }
}
