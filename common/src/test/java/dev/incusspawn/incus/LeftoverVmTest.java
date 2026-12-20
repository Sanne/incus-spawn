package dev.incusspawn.incus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** The QEMU process and device mounts Incus left behind for an instance it does not run (#3438). */
class LeftoverVmTest {

    private static final String CONFIG_MOUNT = "/var/lib/incus/devices/tpl-agent-rebuilding/config.mount";

    private static void process(Path proc, long pid, String... argv) throws Exception {
        var dir = Files.createDirectories(proc.resolve(Long.toString(pid)));
        Files.write(dir.resolve("cmdline"), (String.join("\0", argv) + "\0").getBytes());
    }

    @Test
    void readsQemuProcessesAndDeviceMountsFromProc(@TempDir Path proc) throws Exception {
        Files.createDirectories(proc.resolve("self"));
        Files.writeString(proc.resolve("self/mountinfo"), String.join("\n",
                "22 1 0:21 / / rw,relatime shared:1 - btrfs /dev/nvme0n1p3 rw",
                "901 22 0:44 /root/var/lib/incus/storage-pools/cow2/virtual-machines/tpl-agent-failed-build/config "
                        + CONFIG_MOUNT + " ro,relatime shared:5 - btrfs /dev/nvme0n1p3 rw",
                "902 22 0:45 / /var/lib/incus/devices/my-box/disk.home rw - virtiofs x rw",
                "903 22 0:46 / /var/lib/incus/storage-pools/cow rw - btrfs /dev/nvme0n1p3 rw") + "\n");
        process(proc, 1557979, "/usr/bin/qemu-system-x86_64", "-S", "-name", "tpl-agent-rebuilding", "-daemonize",
                "-readconfig", "/run/incus/tpl-agent-rebuilding/qemu.conf", "-run-with", "user=nobody");
        process(proc, 4242, "/usr/bin/qemu-system-aarch64", "-name", "my-box",
                "-readconfig", "/run/incus/my-box/qemu.conf");
        // libvirt's: Incus did not start it, whatever it is named
        process(proc, 4343, "/usr/bin/qemu-system-x86_64", "-name", "guest=win11,debug-threads=on",
                "-readconfig", "/var/lib/libvirt/qemu/win11.conf");
        process(proc, 7, "/usr/bin/bash", "-readconfig", "/run/incus/not-a-vm/qemu.conf");
        Files.createDirectories(proc.resolve("sys"));

        var host = LeftoverVm.Host.read(proc);

        assertEquals(Map.of("tpl-agent-rebuilding", List.of(CONFIG_MOUNT),
                "my-box", List.of("/var/lib/incus/devices/my-box/disk.home")), host.mounts());
        assertEquals(Map.of("tpl-agent-rebuilding", List.of(1557979L), "my-box", List.of(4242L)), host.qemus());
    }

    @Test
    void namesOnlyWhatIncusDoesNotRun() {
        var host = new LeftoverVm.Host(Map.of("tpl-agent-rebuilding", List.of(CONFIG_MOUNT),
                "my-box", List.of("/var/lib/incus/devices/my-box/disk.home")),
                Map.of("tpl-agent-rebuilding", List.of(1557979L), "my-box", List.of(4242L)));
        Set<String> running = Set.of("my-box");

        var leftovers = host.leftovers(name -> !running.contains(name));

        assertEquals(List.of(new LeftoverVm("tpl-agent-rebuilding", List.of(1557979L), List.of(CONFIG_MOUNT))), leftovers);
        assertEquals("sudo kill 1557979", leftovers.getFirst().killCommand());
    }

    @Test
    void aProcessWhoseProgramHasNoFileNameIsSkipped(@TempDir Path proc) throws Exception {
        process(proc, 1557979, "/usr/bin/qemu-system-x86_64", "-readconfig", "/run/incus/tpl-agent-rebuilding/qemu.conf");
        // A process may set its argv[0] to "/" or ""; it must not hide every other one
        process(proc, 9, "/", "-readconfig", "/run/incus/tpl-agent-rebuilding/qemu.conf");
        process(proc, 10, "", "-readconfig", "/run/incus/tpl-agent-rebuilding/qemu.conf");

        assertEquals(Map.of("tpl-agent-rebuilding", List.of(1557979L)), LeftoverVm.Host.read(proc).qemus());
        assertNull(LeftoverVm.qemuInstance(List.of("/", "-readconfig", "/run/incus/x/qemu.conf")));
    }

    @Test
    void aMountPointThatIsNotUtf8HidesNothing(@TempDir Path proc) throws Exception {
        Files.createDirectories(proc.resolve("self"));
        var latin1 = "23 1 0:22 / /run/media/u/\u00e9t\u00e9 rw - vfat /dev/sdb1 rw\n"
                .getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        var incus = ("901 22 0:44 / " + CONFIG_MOUNT + " ro - btrfs /dev/nvme0n1p3 rw\n").getBytes();
        Files.write(proc.resolve("self/mountinfo"), latin1);
        Files.write(proc.resolve("self/mountinfo"), incus, java.nio.file.StandardOpenOption.APPEND);
        process(proc, 1557979, "/usr/bin/qemu-system-x86_64", "-readconfig", "/run/incus/tpl-agent-rebuilding/qemu.conf");

        var host = LeftoverVm.Host.read(proc);

        assertEquals(Map.of("tpl-agent-rebuilding", List.of(CONFIG_MOUNT)), host.mounts());
        assertEquals(Map.of("tpl-agent-rebuilding", List.of(1557979L)), host.qemus());
    }

    @Test
    void leavesInstancesOfOtherIncusProjectsAlone() {
        var host = new LeftoverVm.Host(Map.of("personal_win11", List.of("/var/lib/incus/devices/personal_win11/config.mount")),
                Map.of("personal_win11", List.of(55L)));

        assertEquals(List.of(), host.leftovers(name -> fail("asked about " + name)));
    }

    @Test
    void recognisesIncusSayingTheDeviceDirectoryIsBusy() {
        var incus = "Failed cleaning config drive mount path \"" + CONFIG_MOUNT + "\": Failed unmounting \""
                + CONFIG_MOUNT + "\": Failed to unmount \"" + CONFIG_MOUNT + "\": device or resource busy";

        assertTrue(LeftoverVm.busyDeviceMount(incus, "tpl-agent-rebuilding"));
        assertFalse(LeftoverVm.busyDeviceMount(incus, "tpl-agent"));
        assertFalse(LeftoverVm.busyDeviceMount("Failed to start: no such file", "tpl-agent-rebuilding"));
    }
}
