package dev.incusspawn.command;

import dev.incusspawn.incus.LeftoverVm;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Doctor names a QEMU process or a device mount Incus left for an instance it does not run, with
 * the command that clears it, and leaves running instances and running builds alone (#3438).
 */
class DoctorLeftoverVmTest {

    private static final String MOUNT = "/var/lib/incus/devices/tpl-agent-vm-rebuilding/config.mount";

    private static final LeftoverVm.Host HOST = new LeftoverVm.Host(Map.of(
            "tpl-agent-vm-rebuilding", List.of(MOUNT),
            "tpl-java-rebuilding", List.of("/var/lib/incus/devices/tpl-java-rebuilding/config.mount"),
            "my-vm", List.of("/var/lib/incus/devices/my-vm/config.mount"),
            "old-box", List.of("/var/lib/incus/devices/old-box/disk.home")),
            Map.of("tpl-agent-vm-rebuilding", List.of(1557979L),
                    "tpl-java-rebuilding", List.of(77L),
                    "my-vm", List.of(4242L)));

    @Test
    void namesTheLostProcessAndTheCommandThatEndsIt() {
        // my-vm runs; tpl-java is being built right now; the failed build left tpl-agent-vm-rebuilding's QEMU
        var status = Map.of("my-vm", "Running", "old-box", "Stopped");
        var findings = DoctorCommand.leftoverVms(name -> status.getOrDefault(name, ""), () -> HOST,
                Set.of("tpl-java")::contains, 0);

        assertEquals(List.of("Devices of old-box still mounted", "VM process left running for tpl-agent-vm-rebuilding"),
                findings.stream().map(DoctorCommand.Finding::label).sorted().toList());
        var lost = findings.stream().filter(f -> f.label().startsWith("VM process")).findFirst().orElseThrow();
        assertTrue(lost.status().isProblem());
        assertTrue(lost.detail().contains("QEMU process 1557979") && lost.detail().contains("every build of tpl-agent-vm fails"),
                lost.detail());
        assertEquals("Run 'sudo kill 1557979', which needs root", lost.remediation().description());
        assertNull(lost.remediation().action(), "only root can signal it, so isx runs nothing");
        var mounted = findings.stream().filter(f -> f.label().startsWith("Devices")).findFirst().orElseThrow();
        assertTrue(mounted.detail().contains("'sudo find /proc/[0-9]*/cwd /proc/[0-9]*/fd -lname \"/var/lib/incus/devices/old-box/disk.home*\"'"), mounted.detail());
    }

    @Test
    void anInstanceThatStartedBetweenTheLooksIsNotNamed() {
        var asked = new ArrayList<String>();
        // my-vm's start was under way at the first look: Incus reports it running at the second
        var findings = DoctorCommand.leftoverVms(name -> {
            asked.add(name);
            return name.equals("my-vm") && asked.stream().filter("my-vm"::equals).count() > 1 ? "Running" : "Stopped";
        }, () -> new LeftoverVm.Host(Map.of(), Map.of("my-vm", List.of(4242L))), t -> false, 0);

        assertEquals(List.of(), findings);
    }

    @Test
    void aHostThatShowsNothingAsksIncusNothing() {
        var findings = DoctorCommand.leftoverVms(name -> fail("asked Incus about " + name), () -> LeftoverVm.Host.NONE,
                t -> false, 0);

        assertEquals(List.of(), findings);
    }
}
