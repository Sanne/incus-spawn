package dev.incusspawn.incus;

import dev.incusspawn.Environment;
import dev.incusspawn.config.Printed;
import dev.incusspawn.lifecycle.TempHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(TempHome.class)
class VmAgentFailureTest {

    @Test
    void aSavedConsoleLogIsTheUsersAloneAndReplacesAnOpenOne() throws Exception {
        // An older, world-readable file is replaced by a new one, not written through and narrowed
        var file = Environment.consoleLogFile("vm1");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "old");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        Files.setPosixFilePermissions(file.getParent(), PosixFilePermissions.fromString("rwxr-xr-x"));
        var saved = VmAgentFailure.save("vm1", Printed.of("boot log\n"));

        assertEquals(file, saved);
        assertEquals("boot log\n", Files.readString(file));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));

        // And again, over its own earlier copy: a second failure of the same VM is still saved
        assertEquals(file, VmAgentFailure.save("vm1", Printed.of("second\n")));
        assertEquals("second\n", Files.readString(file));
    }

    @Test
    void aNewConsoleLogDirectoryIsCreatedPrivate() throws Exception {
        var saved = VmAgentFailure.save("vm2", Printed.of("x"));
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(saved.getParent())));
    }

    @Test
    void quotesAConsoleLineAsTextThatCannotDriveTheTerminal() {
        // Whatever runs in the guest can write the console (#1588).
        var log = "systemd[1]: Failed to start incus-agent.service\033]52;c;eA==\007\u009b2J\033[31m.\033[0m\r\n";

        assertEquals(List.of("systemd[1]: Failed to start incus-agent.service."), VmAgentFailure.matchingLines(Printed.of(log)));
    }

    @Test
    void matchesTheSelinuxDenialAndTheFailedUnitFrom842() {
        var log = """
                [    3.912345] systemd[1]: Starting incus-agent.service - Incus - agent...
                [    4.105712] audit: type=1400 audit(1758000000.123:4): avc:  denied  { listen } for  pid=1288 comm="incus-agent" scontext=system_u:system_r:init_t:s0 tcontext=system_u:system_r:init_t:s0 tclass=vsock_socket permissive=0
                [    4.110000] systemd[1]: Failed to start incus-agent.service - Incus - agent.
                [  OK  ] Reached target multi-user.target
                """;

        var lines = VmAgentFailure.matchingLines(Printed.of(log));

        assertEquals(2, lines.size(), lines.toString());
        assertTrue(lines.get(0).contains("tclass=vsock_socket"));
        assertTrue(lines.get(1).endsWith("Failed to start incus-agent.service - Incus - agent."));
    }

    @Test
    void stripsConsoleColourAndCarriageReturns() {
        var log = "\u001B[0;1;31mFAILED\u001B[0m] Failed to start \u001B[0;1;39mincus-agent.service\u001B[0m - Incus - agent.\r\n";

        assertEquals(List.of("FAILED] Failed to start incus-agent.service - Incus - agent."),
                VmAgentFailure.matchingLines(Printed.of(log)));
    }

    @Test
    void matchesTheUncolouredStatusLinesOfATermDumbConsole() {
        // TERM=dumb on the kernel command line (#1255) drops systemd's colour. From the console of
        // the base VM image's own kernel, its incus-agent-setup made to fail
        var log = """
                [  OK  ] Started dbus-broker.service - D-Bus System Message Bus.\r
                         Starting incus-agent.service - Incus - agent...\r
                [  OK  ] Started serial-getty@ttyS0.service - Serial Getty on ttyS0.\r
                [FAILED] Failed to start incus-agent.service - Incus - agent.\r
                See 'systemctl status incus-agent.service' for details.\r
                [  OK  ] Reached target multi-user.target - Multi-User System.\r
                """;

        var failure = List.of("[FAILED] Failed to start incus-agent.service - Incus - agent.");
        assertEquals(failure, VmAgentFailure.matchingLines(Printed.of(log)));
        assertEquals(failure, VmAgentFailure.unrecoveredLines(Printed.of(log)));
        assertEquals(List.of(), VmAgentFailure.unrecoveredLines(Printed.of(
                log + "[  OK  ] Started incus-agent.service - Incus - agent.\r\n")));
    }

    @Test
    void ignoresOtherUnitsAndOtherDenials() {
        var log = """
                Failed to start sshd.service - OpenSSH server daemon.
                avc:  denied  { read } for  pid=900 comm="chronyd" tclass=file permissive=0
                incus-agent: Connected to host
                """;

        assertEquals(List.of(), VmAgentFailure.matchingLines(Printed.of(log)));
    }

    @Test
    void reportsEachLineOnceAndBoundsTheCount() {
        var log = "Failed to start incus-agent.service - Incus - agent.\n".repeat(5)
                + IntStream.range(0, 20)
                        .mapToObj(i -> "avc: denied { listen } comm=\"incus-agent\" pid=" + i + "\n")
                        .collect(Collectors.joining());

        var lines = VmAgentFailure.matchingLines(Printed.of(log));

        assertEquals(VmAgentFailure.MAX_LINES, lines.size());
        assertEquals(1, lines.stream().filter(l -> l.startsWith("Failed to start")).count());
    }

    @Test
    void emptyOrMissingLogMatchesNothing() {
        assertEquals(List.of(), VmAgentFailure.matchingLines(Printed.of("")));
        assertEquals(List.of(), VmAgentFailure.matchingLines(null));
    }

    @Test
    void aFailureSystemdRecoveredFromIsNotCurrent() {
        var failed = "[FAILED] Failed to start incus-agent.service - Incus - agent.";
        var started = "[  OK  ] Started incus-agent.service - Incus - agent.";

        assertEquals(List.of(), VmAgentFailure.unrecoveredLines(Printed.of(failed + "\n" + started + "\n")));
        assertEquals(List.of(failed), VmAgentFailure.unrecoveredLines(Printed.of(failed + "\n")));
        assertEquals(List.of(failed), VmAgentFailure.unrecoveredLines(Printed.of(started + "\n" + failed + "\n")),
                "a failure after a start is current again");
        assertEquals(List.of(), VmAgentFailure.unrecoveredLines(null));
    }

    /**
     * QEMU's ring keeps a console's last 1 MiB between two reads, and Incus appends each read to one
     * file, so a log that long may hold a line that lost its start, at its own start or after what
     * an earlier read gave (#3597).
     */
    @Test
    void aConsoleLogShowsNoLineItsRingMayHaveCut() {
        var filler = "[    1.234567] a line the kernel printed\n";
        var ring = "ter2secret@git.example/x\n" + filler.repeat(IncusClient.VM_CONSOLE_RING / filler.length());
        ring = ring.substring(0, IncusClient.VM_CONSOLE_RING - 6) + "\nlast\n";
        assertEquals(IncusClient.VM_CONSOLE_RING, ring.length());
        for (var log : List.of(ring, "booting\nhttps://bob:hun" + ring)) {
            var shown = IncusClient.vmConsole(log).toString();
            assertFalse(shown.contains("secret") || shown.contains("bob:"), () -> shown.substring(0, 100));
            assertTrue(shown.startsWith(filler) && shown.endsWith("\nlast"), () -> shown.substring(0, 100));
        }
        assertEquals("booting", IncusClient.vmConsole("booting\nhttps://bob:hun").toString(), "read while the VM prints");
        assertEquals("booting\nvm1 login:", IncusClient.vmConsole("booting\nvm1 login: ").toString());
    }

    /** isx points a person at the file, so it says why it holds nothing (#3597). */
    @Test
    void aSavedLogOfOneUnfinishedLineSaysThatItWasLeftOut() throws Exception {
        var saved = VmAgentFailure.save("vm4", IncusClient.vmConsole("BdsDxe: failed to load Boot0001: Not Found"));
        assertEquals(VmAgentFailure.NOTHING_TO_SHOW, Files.readString(saved));
    }

    /** The failure decides whether isx restarts the VM, so it still counts when the VM printed more than a ring since. */
    @Test
    void anAgentFailureInTheDroppedStartOfALogStillCounts() {
        var failed = "[FAILED] Failed to start incus-agent.service - Incus - agent.\n";
        var started = "[  OK  ] Started incus-agent.service - Incus - agent.\n";
        var rest = "a line the guest printed\n".repeat(IncusClient.VM_CONSOLE_RING / 20);
        assertEquals(List.of(IncusClient.VM_CONSOLE_FAILURE_DROPPED.strip()),
                VmAgentFailure.unrecoveredLines(IncusClient.vmConsole("https://bob:hun\n" + failed + rest)));
        assertFalse(IncusClient.vmConsole("https://bob:hun\n" + failed + rest).toString().contains("bob"));
        assertEquals(List.of(), VmAgentFailure.unrecoveredLines(IncusClient.vmConsole(failed + started + rest)));
        assertEquals(List.of(), VmAgentFailure.unrecoveredLines(IncusClient.vmConsole(failed + rest + started)));
        assertEquals(List.of(failed.strip()), VmAgentFailure.unrecoveredLines(IncusClient.vmConsole(failed + rest + failed)));
    }

    @Test
    void aSavedConsoleLogHoldsNoCredential() throws Exception {
        var saved = VmAgentFailure.save("vm3", Printed.of("cloning https://bob:hunter2secret@git.example/x\n"));
        assertEquals("cloning https://bob:<isx:redacted:url-credentials>@git.example/x\n", Files.readString(saved));
    }
}
