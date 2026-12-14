package dev.incusspawn.command;

import dev.incusspawn.incus.ExecTimeLimitException;
import dev.incusspawn.incus.FakeIncusDaemon;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * A failed build's guest whose root holds the copy of the failure report isx writes there cannot
 * keep the build from being kept and stopped: the write is killed at its limit (#3193), in the
 * style of common's {@code GuestExecDeadlineTest}, whose cap keeps the test from waiting it out.
 */
class BuildFailureInboxDeadlineTest {

    private static final String NAME = "tpl-x-build";
    private static final Duration CAP = Duration.ofMillis(300);
    /** Far above the cap and the kill's grace, far below forever: a caller still waiting has no limit. */
    private static final Duration HELD = Duration.ofSeconds(30);

    @Test
    void aFailureReportWriteThatNeverEndsIsKilledSoTheBuildCanEnd() {
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Running", Map.of())
                .execHangs("BUILD_FAILURE.txt");

        assertTimeoutPreemptively(HELD, () -> assertThrows(ExecTimeLimitException.class,
                () -> BuildCommand.writeFailureInbox(daemon.clientWithBoundedExecsCappedAt(CAP), NAME, "the report")));

        assertEquals(1, daemon.killedExecs(), "the guest's command is killed, never left running");
    }
}
