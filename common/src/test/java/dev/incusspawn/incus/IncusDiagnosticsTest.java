package dev.incusspawn.incus;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The diagnostics read the first running instance, any user's box, whose root can block what isx
 * runs there: {@code isx doctor}, {@code isx vm status} and a failed build's report must not wait
 * on it for good. Each read here never ends until it is killed; the client cuts every limit short.
 */
class IncusDiagnosticsTest {

    private static final Duration CAP = Duration.ofMillis(300);
    /** Far above the cap and the kill's grace: a caller still waiting has no limit. */
    private static final Duration HELD = Duration.ofSeconds(30);

    private static IncusDiagnostics diagnostics(FakeIncusDaemon daemon) {
        return new IncusDiagnostics(daemon.clientWithBoundedExecsCappedAt(CAP));
    }

    @Test
    void anInotifyReadThatNeverEndsIsKilledAndReadsAsUnknown() {
        var daemon = new FakeIncusDaemon().instance("box", "container", "Running", Map.of()).execHangs("max_user_instances");

        int limit = assertTimeoutPreemptively(HELD, () -> diagnostics(daemon).getInotifyMaxInstances());

        assertEquals(-1, limit);
        assertEquals(1, daemon.killedExecs(), "the guest's command is killed, never left running");
    }

    @Test
    void everyStatusReadThatNeverEndsIsKilledAndTheReportStillComes() {
        // isx vm status: memory, uptime and the kernel log each run in the guest
        var daemon = new FakeIncusDaemon().instance("box", "container", "Running", Map.of())
                .execHangs("meminfo").execHangs("/proc/uptime").execHangs("dmesg");

        var report = assertTimeoutPreemptively(HELD, () -> diagnostics(daemon).getSystemDiagnostics("default"));

        assertEquals(3, daemon.killedExecs(), "each guest command is killed, never left running");
        assertTrue(report.contains("Uptime: (did not finish within " + IncusDiagnostics.READ_LIMIT.toSeconds() + " s)"), report);
        assertTrue(report.contains("(dmesg did not finish within " + IncusDiagnostics.READ_LIMIT.toSeconds() + " s)"), report);
    }
}
