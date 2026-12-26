package dev.incusspawn.lifecycle;

import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.proxy.InstanceSecret;
import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.util.Subprocess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/**
 * A stopped container started by {@code isx shell} or {@code isx run} has its static address
 * before the shell is handed over, as a branch does (#801). Its readiness probe waited for exec
 * alone, so a shell could come up before networkd had configured eth0, with no way out.
 */
@ExtendWith(TempHome.class)
class StaticAddressOnStartTest {

    private static final String NAME = "t-addr";

    @Test
    void aContainerStartAppliesItsAddressFirstInTheReadinessProbe() {
        var script = probe(new FakeIncusDaemon().container(NAME, Map.of()), MachineType.CONTAINER);
        // First, so a secret delivery waiting for /run or an MCP registration does not delay it
        assertTrue(script.startsWith(InstanceNetwork.APPLY_STATIC_ADDRESS + "\n"), script);
    }

    @Test
    void aVmOrAnAirgappedContainerIsLeftAlone() {
        // A VM's NIC is not eth0 (#997), and DHCP gives it the address before its agent answers
        var vm = probe(new FakeIncusDaemon().instance(NAME, "virtual-machine", "Stopped", Map.of()), MachineType.VM);
        assertFalse(vm.contains(InstanceNetwork.APPLY_STATIC_ADDRESS), vm);
        var airgapped = probe(new FakeIncusDaemon().container(NAME,
                Map.of(Metadata.NETWORK_MODE, NetworkMode.AIRGAP.name())), MachineType.CONTAINER);
        assertFalse(airgapped.contains(InstanceNetwork.APPLY_STATIC_ADDRESS), airgapped);
    }

    /**
     * An airgapped branch of an instance keeps its source's static file, whose address no device
     * can hold, and the base images' watchdog kept restarting networkd for it. Its start and
     * its branch's setup drop it; an instance with network keeps its own.
     */
    @Test
    void anAirgappedInstanceDropsItsCopiedStaticFile() {
        var airgapped = probe(new FakeIncusDaemon().container(NAME,
                Map.of(Metadata.NETWORK_MODE, NetworkMode.AIRGAP.name())), MachineType.CONTAINER);
        assertTrue(airgapped.contains(InstanceNetwork.DROP_STATIC_ADDRESS), airgapped);
        var full = probe(new FakeIncusDaemon().container(NAME, Map.of()), MachineType.CONTAINER);
        assertFalse(full.contains(InstanceNetwork.DROP_STATIC_ADDRESS), full);
        var proxyOnly = probe(new FakeIncusDaemon().container(NAME,
                Map.of(Metadata.NETWORK_MODE, NetworkMode.PROXY_ONLY.name())), MachineType.CONTAINER);
        assertFalse(proxyOnly.contains(InstanceNetwork.DROP_STATIC_ADDRESS), proxyOnly);
        // A VM copies the file the same way, so its start drops it too
        var airgappedVm = probe(new FakeIncusDaemon().instance(NAME, "virtual-machine", "Stopped",
                Map.of(Metadata.NETWORK_MODE, NetworkMode.AIRGAP.name())), MachineType.VM);
        assertTrue(airgappedVm.contains(InstanceNetwork.DROP_STATIC_ADDRESS), airgappedVm);

        assertTrue(RuntimeSetup.buildSetupScript(null, null, NetworkMode.AIRGAP, List.of())
                .contains(InstanceNetwork.DROP_STATIC_ADDRESS));
        for (var mode : new NetworkMode[] {NetworkMode.FULL, NetworkMode.PROXY_ONLY}) {
            assertFalse(RuntimeSetup.buildSetupScript(null, null, mode, List.of())
                    .contains(InstanceNetwork.DROP_STATIC_ADDRESS), mode.name());
        }
    }

    /** A VM restarted because its agent stopped answering is a start too, and drops the file the same way. */
    @Test
    void anAirgappedVmRestartedForItsAgentDropsItsCopiedStaticFile() {
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Running",
                Map.of(Metadata.NETWORK_MODE, NetworkMode.AIRGAP.name()));
        // FakeIncusDaemon serves no exec, so the wait times out; the probe it sent is what matters
        assertThrows(IncusException.class,
                () -> VmAgentRecovery.restartForAgent(daemon.clientWithShortReadyWait(), InstanceName.of(NAME), RecordingOutput.QUIET));
        var probes = daemon.execs().stream().map(e -> String.join(" ", e.command()))
                .filter(c -> c.contains(InstanceSecret.GUEST_SCRIPT)).toList();
        assertFalse(probes.isEmpty(), "the restart's readiness probe ran");
        assertTrue(probes.stream().allMatch(c -> c.contains(InstanceNetwork.DROP_STATIC_ADDRESS)), probes.toString());
    }

    /**
     * A box Incus started without isx, such as one it restored after a host reboot, gets its
     * secret from the first shell or {@code isx mcp} call, and the same exec drops the file.
     */
    @Test
    void anAirgappedBoxGivenItsSecretLateDropsItsCopiedStaticFile() {
        for (var mode : new NetworkMode[] {NetworkMode.AIRGAP, NetworkMode.FULL}) {
            var daemon = new FakeIncusDaemon().container(NAME, Map.of(Metadata.NETWORK_MODE, mode.name()));
            try (var lock = HeldSecretLock.take(daemon.client(), NAME)) {
                InstanceLifecycle.giveSecretHeld(lock, daemon.client(), InstanceName.of(NAME), daemon.instance(NAME), null,
                        false, HostReads.forStart(), RecordingOutput.QUIET);
            }
            var deliveries = daemon.execs().stream().map(e -> String.join(" ", e.command()))
                    .filter(c -> c.contains(InstanceSecret.GUEST_SCRIPT)).toList();
            assertFalse(deliveries.isEmpty(), "the secret's exec ran");
            assertEquals(mode == NetworkMode.AIRGAP,
                    deliveries.stream().allMatch(c -> c.contains(InstanceNetwork.DROP_STATIC_ADDRESS)), mode.name());
        }
    }

    /** The script itself, in a real shell: a static file goes, a template's DHCP file and a missing one stay as they are. */
    @Test
    void onlyAStaticFileIsDropped(@TempDir Path dir) throws Exception {
        var file = dir.resolve("10-eth0.network");
        var script = InstanceNetwork.DROP_STATIC_ADDRESS.replace(InstanceNetwork.NETWORK_FILE, file.toString());

        Files.writeString(file, "[Match]\nName=eth0\n\n[Network]\nAddress=10.1.0.5/24\nGateway=10.1.0.1\n");
        assertEquals(0, sh(script));
        assertFalse(Files.exists(file), "a static file names an address no device holds");

        var dhcp = "[Match]\nName=eth0\n\n[Network]\nDHCP=ipv4\n\n[DHCPv4]\nUseDNS=no\n";
        Files.writeString(file, dhcp);
        assertEquals(0, sh(script));
        assertEquals(dhcp, Files.readString(file));

        Files.delete(file);
        assertEquals(0, sh(script), "a guest with no file is left as it is");
    }

    /**
     * The readiness exec's resolv.conf step, in a real shell: a FIFO in the file's place, which
     * root in the guest may leave there, would hold every later start's readiness exec, which
     * has no time limit, so its read gives up and the file is replaced. A right file is left alone.
     */
    @Test
    void theResolvConfStepGivesUpOnAFifoAndReplacesIt(@TempDir Path dir) throws Exception {
        // The step runs in a Linux guest, whose coreutils have timeout; a Mac host has none, and
        // without it the step rewrites every file, a right one included
        org.junit.jupiter.api.Assumptions.assumeTrue(sh("command -v timeout >/dev/null") == 0,
                "this host has no timeout command, which the guest's step relies on");
        var file = dir.resolve("resolv.conf");
        var script = RuntimeSetup.resolvConfFix("10.166.11.1").replace("/etc/resolv.conf", file.toString());

        Subprocess.command(List.of("mkfifo", file.toString())).timeout(Duration.ofSeconds(10)).noInput()
                .capture(1024, 1024).run().orThrow(IllegalStateException::new);
        // Only here: a loaded host could take longer than this to read the right file below
        assertEquals(0, sh(script.replace("timeout 5 ", "timeout 0.2 ")), "a FIFO's read is cut short, then the file is written");
        assertEquals("nameserver 10.166.11.1\n", Files.readString(file));

        var right = "search lan\nnameserver 10.166.11.1\n";
        Files.writeString(file, right);
        assertEquals(0, sh(script));
        assertEquals(right, Files.readString(file), "a file that names the gateway is left as it is");

        Files.writeString(file, "nameserver 10.99.0.1\n");
        assertEquals(0, sh(script));
        assertEquals("nameserver 10.166.11.1\n", Files.readString(file));
    }

    private static int sh(String script) throws Exception {
        // sh, as the readiness probe and the setup script run it
        return Subprocess.command(List.of("sh", "-c", script))
                .timeout(Duration.ofSeconds(30)).noInput().capture(1024, 1024).run()
                .orThrow(IllegalStateException::new).code();
    }

    /**
     * A start reports the gateway its readiness exec wrote resolv.conf from, so the shell skips its
     * own check; an instance found running ran no exec, so it reports none and the shell checks.
     */
    @Test
    void aStartReportsTheNameserverItsReadinessExecWrote() {
        var stopped = spy(new FakeIncusDaemon().container(NAME, Map.of(Metadata.STATIC_GATEWAY, "10.166.11.1"))
                .ipFiltering(NAME, "true").client());
        doReturn("").when(stopped).waitForReady(eq(NAME), eq(MachineType.CONTAINER), anyString(), anyMap());
        assertEquals("10.166.11.1", InstanceLifecycle.startForUseReporting(stopped, InstanceName.of(NAME), MachineType.CONTAINER,
                HostReads.forStart(), RecordingOutput.QUIET).nameserver());

        var stamps = new java.util.HashMap<String, String>(Map.of(Metadata.STATIC_GATEWAY, "10.166.11.1"));
        dev.incusspawn.proxy.InstanceSecret.stampInto(stamps);
        var running = new FakeIncusDaemon().instance(NAME, "container", "Running", stamps);
        var reported = InstanceLifecycle.startForUseReporting(running.ipFiltering(NAME, "true").client(), InstanceName.of(NAME),
                MachineType.CONTAINER, HostReads.forStart(), RecordingOutput.QUIET);
        assertNull(reported.nameserver());
    }

    /** Start {@code daemon}'s instance for use, and return the script its readiness probe ran. */
    private static String probe(FakeIncusDaemon daemon, MachineType machineType) {
        var incus = spy(daemon.ipFiltering(NAME, "true").client());
        var script = ArgumentCaptor.forClass(String.class);
        doReturn("").when(incus).waitForReady(eq(NAME), eq(machineType), script.capture(), anyMap());
        InstanceLifecycle.startForUse(incus, InstanceName.of(NAME), machineType, RecordingOutput.QUIET);
        return script.getValue();
    }
}
