package dev.incusspawn.incus;

import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class IncusClientTest {

    @Test
    void aVolumeHolderIsAnInstanceItsUsedByNamesNeverASnapshotOrAProfile() {
        assertEquals("tpl-x-failed-build", IncusClient.instanceOfUrl("/1.0/instances/tpl-x-failed-build"));
        assertEquals("box", IncusClient.instanceOfUrl("/1.0/instances/box?project=default"));
        assertNull(IncusClient.instanceOfUrl("/1.0/instances/box/snapshots/snap0"));
        assertNull(IncusClient.instanceOfUrl("/1.0/profiles/default"));
        assertNull(IncusClient.instanceOfUrl("/1.0/instances/"));
    }

    @Test
    void rootDiskPoolFromProfileInheritedDevice() {
        var devices = JqValues.parse("{\"root\":{\"type\":\"disk\",\"path\":\"/\",\"pool\":\"cow\"}}");

        assertEquals("cow", IncusClient.rootDiskPoolFromDevices(devices));
    }

    @Test
    void rootDiskPoolReturnsNullWhenNoRootDevice() {
        var devices = JqValues.parse("{\"eth0\":{\"type\":\"nic\",\"network\":\"incusbr0\"}}");

        assertNull(IncusClient.rootDiskPoolFromDevices(devices));
    }

    @Test
    void rootDiskPoolReturnsNullWhenPoolKeyMissing() {
        var devices = JqValues.parse("{\"root\":{\"type\":\"disk\",\"path\":\"/\"}}");

        assertNull(IncusClient.rootDiskPoolFromDevices(devices));
    }

    @Test
    void rootDiskPoolReturnsNullForMissingNode() {
        assertNull(IncusClient.rootDiskPoolFromDevices(JqNull.NULL));
    }

    @Test
    void rootDiskPoolReturnsNullForNull() {
        assertNull(IncusClient.rootDiskPoolFromDevices(null));
    }

    @Test
    void rootDiskPoolIgnoresNonRootDiskDevices() {
        var devices = JqValues.parse("{\"data\":{\"type\":\"disk\",\"path\":\"/data\",\"pool\":\"fast\"}}");

        assertNull(IncusClient.rootDiskPoolFromDevices(devices));
    }

    @Test
    void rootDiskPoolFindsRootAmongMultipleDevices() {
        var devices = JqValues.parse("{\"eth0\":{\"type\":\"nic\",\"network\":\"incusbr0\"},"
                + "\"root\":{\"type\":\"disk\",\"path\":\"/\",\"pool\":\"cow\"}}");

        assertEquals("cow", IncusClient.rootDiskPoolFromDevices(devices));
    }

    @Test
    void rootDiskDeviceNameFindsCorrectDevice() {
        var devices = JqValues.parse("{\"eth0\":{\"type\":\"nic\"},"
                + "\"my-root\":{\"type\":\"disk\",\"path\":\"/\",\"pool\":\"default\"}}");

        assertEquals("my-root", IncusClient.rootDiskDeviceNameFromDevices(devices));
    }

    @Test
    void rootDiskDeviceNameReturnsNullWhenNoRootDisk() {
        var devices = JqValues.parse("{\"data\":{\"type\":\"disk\",\"path\":\"/data\"}}");

        assertNull(IncusClient.rootDiskDeviceNameFromDevices(devices));
    }

    @Test
    void rootDiskDeviceNameReturnsNullForEmptyDevices() {
        assertNull(IncusClient.rootDiskDeviceNameFromDevices(JqValues.parse("{}")));
        assertNull(IncusClient.rootDiskDeviceNameFromDevices(null));
        assertNull(IncusClient.rootDiskDeviceNameFromDevices(JqNull.NULL));
    }

    @Test
    void isCowDriverRecognizesAllDrivers() {
        assertTrue(IncusClient.isCowDriver("btrfs"));
        assertTrue(IncusClient.isCowDriver("zfs"));
        assertTrue(IncusClient.isCowDriver("lvm"));
        assertFalse(IncusClient.isCowDriver("dir"));
        assertFalse(IncusClient.isCowDriver(null));
        assertFalse(IncusClient.isCowDriver(""));
    }

    @Test
    void hasApiExtensionReadsServerInfo() {
        var daemon = new FakeIncusDaemon().apiExtensions("storage", "storage_create_options");
        assertTrue(daemon.client().hasApiExtension("storage_create_options"));
        // Incus 6.x, as Fedora and Ubuntu package it, predates the extension (#820)
        var older = new FakeIncusDaemon().apiExtensions("storage");
        assertFalse(older.client().hasApiExtension("storage_create_options"));
        // Unreachable daemon returns false rather than throwing IncusException.
        var unreachable = new IncusClient(new IncusApi(new UnixSocketTransport("/nonexistent-incus-socket-for-test.sock")));
        assertFalse(unreachable.hasApiExtension("storage_create_options"));
    }

    @Test
    void instanceMetadataOrThrowTellsGoneFromUnreadable() {
        var daemon = new FakeIncusDaemon().container("dev", Map.of("user.incus-spawn.type", "clone"));
        assertEquals("dev", daemon.client().instanceMetadataOrThrow("dev").path("name").asText());
        assertNull(daemon.client().instanceMetadataOrThrow("missing"), "a 404 means the instance is gone");
        // A daemon that refuses or fails the read has said nothing about whether it exists (#858)
        for (var status : new int[] {403, 500}) {
            var failing = new FakeIncusDaemon().container("dev", Map.of()).failInstanceReads(status);
            assertThrows(IncusException.class, () -> failing.client().instanceMetadataOrThrow("dev"),
                    "HTTP " + status);
        }
    }

    @Test
    void aProbeRunsTheScriptWithoutALoginShell() {
        var daemon = new FakeIncusDaemon().container("dev", Map.of());
        // This daemon serves no exec: the call fails, the request is what counts.
        assertThrows(RuntimeException.class, () -> daemon.client().execProbe("dev", 1000, "/home/agentuser",
                "echo hi", java.io.OutputStream.nullOutputStream(), java.time.Duration.ofMillis(100)));
        var exec = daemon.execs().getLast();
        assertEquals(java.util.List.of("sh", "-c", IncusClient.LOGIN_PATH_PREFIX + "echo hi"), exec.command(),
                "no su -: the user's profile never runs before isx's probe");
        assertEquals("/home/agentuser", exec.environment().get("HOME"));
    }

    @Test
    void anInteractiveShellWithoutATerminalStartsNoExec() {
        // Surefire's fork has pipes, not a terminal, on stdin and stdout: the case of #1027.
        var console = System.console();
        org.junit.jupiter.api.Assumptions.assumeTrue(console == null || !console.isTerminal());
        var daemon = new FakeIncusDaemon().container("dev", Map.of());
        var prep = IncusClient.ShellPrep.fromPrefetched(null, null, null, null, true, null);

        var e = assertThrows(IncusException.class,
                () -> daemon.client().interactiveShell("dev", "agentuser", prep));

        assertTrue(e.getMessage().contains("no terminal"), e.getMessage());
        // A PTY exec is never started, so there is no session to lose and nothing to reconnect to
        assertEquals(java.util.List.of(), daemon.execs());
        assertEquals(java.util.List.of(), daemon.requests());
    }

    @Test
    void deleteImageOrThrowWaitsForTheDeleteAndReportsAFailure() {
        var daemon = new FakeIncusDaemon().image("fp");
        var client = daemon.client();

        client.deleteImageOrThrow("fp");

        assertFalse(daemon.hasImage("fp"));
        assertTrue(daemon.requests().stream().anyMatch(r -> r.contains("/wait")), daemon.requests().toString());
        assertThrows(IncusException.class, () -> client.deleteImageOrThrow("fp"));
    }

    /** #1391: the macOS appliance's Incus has no QEMU driver, and lists only containers. */
    @Test
    void virtualMachineSupportIsReadFromInstanceTypesThenDrivers() {
        assertEquals(Optional.of(false), IncusClient.supportsVirtualMachines(
                JqValues.parse("{\"driver\":\"lxc\",\"instance_types\":[\"container\"]}")));
        assertEquals(Optional.of(true), IncusClient.supportsVirtualMachines(
                JqValues.parse("{\"driver\":\"lxc | qemu\",\"instance_types\":[\"container\",\"virtual-machine\"]}")));
        assertEquals(Optional.of(true), IncusClient.supportsVirtualMachines(JqValues.parse("{\"driver\":\"lxc | qemu\"}")));
        assertEquals(Optional.of(false), IncusClient.supportsVirtualMachines(JqValues.parse("{\"driver\":\"lxc\"}")));
        assertEquals(Optional.empty(), IncusClient.supportsVirtualMachines(JqValues.parse("{}")));
        assertEquals(Optional.empty(), IncusClient.supportsVirtualMachines(JqNull.NULL));
    }
}
