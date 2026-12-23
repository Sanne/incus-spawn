package dev.incusspawn.incus;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A guest command run within a limit is killed at it and ends in {@link GuestExec.Outcome.TimedOut},
 * which has no exit code to read, whichever output it was given; one that exits ends in
 * {@link GuestExec.Outcome.Exited}. The daemon's commands here never end until they are killed,
 * and the client cuts every limit to {@link #CAP}, so the test does not wait out the real one.
 */
class GuestExecTest {

    private static final String NAME = "box";
    private static final Duration CAP = Duration.ofMillis(300);
    private static final Duration LIMIT = Duration.ofMinutes(5);
    /** Far above the cap and the kill's grace, far below forever: a caller still waiting has no limit. */
    private static final Duration HELD = Duration.ofSeconds(30);

    private static FakeIncusDaemon hanging() {
        return new FakeIncusDaemon().instance(NAME, "container", "Running", Map.of()).execHangs("stall");
    }

    @Test
    void aCaptureKilledAtItsLimitTimesOutAndHasNoExitCode() {
        var daemon = hanging();
        var outcome = assertTimeoutPreemptively(HELD, () -> GuestExec.in(daemon.clientWithBoundedExecsCappedAt(CAP), NAME)
                .within(LIMIT).root("sh", "-c", "stall").capture(1024));

        var timedOut = assertInstanceOf(GuestExec.Outcome.TimedOut.class, outcome);
        assertEquals(LIMIT, timedOut.after(), "the caller's limit, which the outcome reports");
        assertEquals(1, daemon.killedExecs(), "the guest's command is killed, never left running");
        assertThrows(ExecTimeLimitException.class, outcome::orThrow, "a killed command has no result to read");
    }

    @Test
    void everyOutputOfABoundedExecIsKilledAtTheLimit() {
        // The outputs no older entry point bounds run through the one exec, which takes the limit too
        var daemon = hanging();
        var client = daemon.clientWithBoundedExecsCappedAt(CAP);
        var outcomes = assertTimeoutPreemptively(HELD, () -> List.of(
                GuestExec.in(client, NAME).within(LIMIT).root("stall").captureEnds(),
                GuestExec.in(client, NAME).within(LIMIT).root("stall").stream(new ByteArrayOutputStream(), null),
                GuestExec.in(client, NAME).within(LIMIT).loginShell("agentuser", "stall")
                        .piped(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(), null),
                GuestExec.in(client, NAME).within(LIMIT).as(1000, 1000, "/home/agentuser", "stall")
                        .stream(new ByteArrayOutputStream(), null)));

        outcomes.forEach(outcome -> assertInstanceOf(GuestExec.Outcome.TimedOut.class, outcome, outcome::toString));
        assertEquals(4, daemon.killedExecs());
    }

    @Test
    void aCommandThatExitsCarriesItsCodeAndOutput() {
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Running", Map.of())
                .execOutput("hello", "hi\n").execExit("fails", 3);
        var client = daemon.client();

        var bounded = GuestExec.in(client, NAME).within(LIMIT).root("echo", "hello").capture(1024);
        var exited = assertInstanceOf(GuestExec.Outcome.Exited.class, bounded);
        assertTrue(exited.success());
        assertEquals("hi\n", exited.stdout().forParsing());

        var failed = GuestExec.in(client, NAME).unbounded("a test's command").root("fails").captureEnds();
        assertEquals(3, failed.orThrow().exitCode());

        var streamed = new ByteArrayOutputStream();
        var login = GuestExec.in(client, NAME).within(LIMIT).loginShell("agentuser", "echo hello").stream(streamed, null);
        assertEquals(0, login.orThrow().exitCode());
        assertEquals("hi\n", streamed.toString(StandardCharsets.UTF_8));
        assertEquals(List.of("su", "-", "agentuser", "-c", IncusClient.LOGIN_PATH_PREFIX + "echo hello"),
                daemon.execs().getLast().command(), "a login shell, with isx's PATH, as the older entry points run it");
    }

    @Test
    void anUnboundedExecSaysWhyAndALimitIsPositive() {
        var stage = GuestExec.in(new FakeIncusDaemon().client(), NAME);
        assertThrows(IllegalArgumentException.class, () -> stage.unbounded(" "));
        assertThrows(IllegalArgumentException.class, () -> stage.within(Duration.ZERO));
    }
}
