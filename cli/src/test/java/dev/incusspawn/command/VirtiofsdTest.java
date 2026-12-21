package dev.incusspawn.command;

import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A Linux host that can run VMs needs virtiofsd, or Incus cannot give a VM its disks and every VM
 * build fails (#3480): {@code isx init} installs it and restarts Incus, and {@code isx doctor} says
 * when it is missing.
 */
@ExtendWith(IsolatedHome.class)
class VirtiofsdTest {

    /** A {@link InitPlanTest.PlanInit} whose installs put {@code virtiofsd} where each package does. */
    static final class Host extends InitPlanTest.PlanInit {
        final Map<String, String> installs = new HashMap<>(Map.of(
                "sudo dnf install -y virtiofsd", "/usr/libexec/virtiofsd",
                "sudo apt install -y virtiofsd", "/usr/libexec/virtiofsd",
                "sudo apt install -y qemu-system-common", "/usr/lib/qemu/virtiofsd"));

        @Override
        int runShown(String... command) {
            int exit = super.runShown(command);
            var path = installs.get(String.join(" ", command));
            if (exit == 0 && path != null) create(this, path);
            return exit;
        }
    }

    private static void create(InitPlanTest.PlanInit init, String path) {
        try {
            var file = init.hostFile(path);
            Files.createDirectories(file.getParent());
            Files.createFile(file);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** A host whose Incus is installed and running, with the files {@code present} under {@code root}. */
    private static Host host(Path root, Set<String> commands, String... present) throws Exception {
        var init = new Host();
        init.root = root;
        init.commands = commands;
        init.captured = "wheel incus-admin";
        for (var path : present) create(init, path);
        return init;
    }

    private static final Set<String> FEDORA = Set.of("dnf", "incus", "openssl", "ssh-keygen", "btrfs");

    @Test
    void initInstallsVirtiofsdOnAHostWithKvmAndRestartsIncus(@TempDir Path root) throws Exception {
        var init = host(root, FEDORA, HostSetup.KVM_DEVICE);
        RecordingOutput.during(() -> init.host().checkIncusInstalled());
        assertEquals(List.of("systemctl is-active --quiet incus", "sudo dnf install -y virtiofsd",
                "sudo systemctl try-restart incus", "id -nG " + System.getProperty("user.name")), init.ran);
    }

    @Test
    void initInstallsNothingWhereIncusFindsVirtiofsdOrNoKvm(@TempDir Path root) throws Exception {
        var installed = host(root.resolve("installed"), FEDORA, HostSetup.KVM_DEVICE, "/usr/libexec/virtiofsd");
        RecordingOutput.during(() -> installed.host().checkIncusInstalled());
        assertTrue(installed.ran.stream().noneMatch(c -> c.contains("virtiofsd")), installed.ran.toString());

        var noKvm = host(root.resolve("no-kvm"), FEDORA);
        RecordingOutput.during(() -> noKvm.host().checkIncusInstalled());
        assertTrue(noKvm.ran.stream().noneMatch(c -> c.contains("virtiofsd")), noKvm.ran.toString());
    }

    /** An apt host older than the standalone package has it in qemu-system-common. */
    @Test
    void aptFallsBackToQemuSystemCommon(@TempDir Path root) throws Exception {
        var init = host(root, Set.of("apt", "incus"), HostSetup.KVM_DEVICE);
        init.exits.put("sudo apt install -y virtiofsd", 100);
        RecordingOutput.during(() -> init.host().checkIncusInstalled());
        assertEquals(List.of("systemctl is-active --quiet incus", "sudo apt-get update", "sudo apt install -y virtiofsd",
                "sudo apt install -y qemu-system-common", "sudo systemctl try-restart incus",
                "id -nG " + System.getProperty("user.name")), init.ran);
    }

    /** A fallback package that holds no virtiofsd on this release is not taken for it. */
    @Test
    void aFallbackWithoutVirtiofsdWarns(@TempDir Path root) throws Exception {
        var init = host(root, Set.of("apt", "incus"), HostSetup.KVM_DEVICE);
        init.exits.put("sudo apt install -y virtiofsd", 100);
        init.installs.remove("sudo apt install -y qemu-system-common");
        var recorded = RecordingOutput.during(() -> init.host().checkIncusInstalled());
        assertTrue(init.ran.contains("sudo apt install -y qemu-system-common"), init.ran.toString());
        assertFalse(init.ran.contains("sudo systemctl try-restart incus"), init.ran.toString());
        assertTrue(recorded.events(RecordingOutput.Kind.WARN).stream().anyMatch(e -> e.msg().contains("virtiofsd")),
                recorded.lines().toString());
    }

    /** A failed install warns and restarts nothing: containers still work. */
    @Test
    void aFailedInstallWarns(@TempDir Path root) throws Exception {
        var init = host(root, FEDORA, HostSetup.KVM_DEVICE);
        init.exits.put("sudo dnf install -y virtiofsd", 1);
        var recorded = RecordingOutput.during(() -> init.host().checkIncusInstalled());
        assertFalse(init.ran.contains("sudo systemctl try-restart incus"), init.ran.toString());
        assertTrue(recorded.events(RecordingOutput.Kind.WARN).stream().anyMatch(e -> e.msg().contains("virtiofsd")),
                recorded.lines().toString());
    }

    /** The plan and the --no-sudo script make the same change as the run. */
    @Test
    void thePlanInstallsAndRestarts(@TempDir Path root) throws Exception {
        var fedora = host(root.resolve("fedora"), FEDORA, HostSetup.KVM_DEVICE);
        var change = fedora.host().planIncusInstallation().changes().stream()
                .filter(c -> c.what().contains("virtiofsd")).findFirst().orElseThrow();
        assertEquals("sudo dnf install -y virtiofsd", change.command());
        assertEquals(List.of("dnf install -y virtiofsd || echo \"" + HostSetup.VIRTIOFSD_NOT_INSTALLED + "\" >&2",
                "systemctl try-restart incus"), change.script());

        var debian = host(root.resolve("debian"), Set.of("apt", "incus"), HostSetup.KVM_DEVICE);
        var aptChange = debian.host().planIncusInstallation().changes().stream()
                .filter(c -> c.what().contains("virtiofsd")).findFirst().orElseThrow();
        assertEquals(List.of(HostSetup.APT_REFRESH, "apt install -y virtiofsd || apt install -y qemu-system-common || echo \"" + HostSetup.VIRTIOFSD_NOT_INSTALLED + "\" >&2",
                "systemctl try-restart incus"), aptChange.script());

        var installed = host(root.resolve("installed"), FEDORA, HostSetup.KVM_DEVICE, "/usr/libexec/virtiofsd");
        assertTrue(installed.host().planIncusInstallation().changes().stream().noneMatch(c -> c.what().contains("virtiofsd")));
    }

    /**
     * Without a package manager the run only warns, so the plan notes the package rather than add a
     * change no script can make: under --no-sudo that change would be handed over on every run.
     */
    @Test
    void withoutAPackageManagerThePlanOnlyNotesIt(@TempDir Path root) throws Exception {
        var init = host(root, Set.of("incus"), HostSetup.KVM_DEVICE);
        init.noSudo = true;
        init.answers.put("id -nG " + System.getProperty("user.name"), new InitCommand.Query(0, "wheel incus-admin"));
        init.answers.put("systemctl is-active --quiet incus", new InitCommand.Query(0, ""));
        var plan = init.host().planIncusInstallation();
        assertEquals(List.of(), plan.changes());
        assertTrue(plan.note().contains("virtiofsd"), plan.note());
        var entries = InitCommand.planEntries(List.of(init.linuxSetup().getFirst()));
        assertEquals(List.of(), InitPlan.privileged(entries, Set.of()), "nothing for root's script");
    }

    @Test
    void doctorWarnsOnlyWhereKvmIsAndVirtiofsdIsNot() {
        Set<String> kvm = Set.of(HostSetup.KVM_DEVICE);
        var missing = DoctorCommand.virtiofsdFinding(Set.of("dnf")::contains, kvm::contains);
        assertEquals(DoctorCommand.Status.WARN, missing.status());
        assertTrue(missing.remediation().description().contains("sudo dnf install -y virtiofsd"), missing.toString());

        Set<String> both = Set.of(HostSetup.KVM_DEVICE, "/usr/libexec/virtiofsd");
        assertEquals(DoctorCommand.Status.OK, DoctorCommand.virtiofsdFinding(Set.of("dnf")::contains, both::contains).status());
        assertNull(DoctorCommand.virtiofsdFinding(Set.of("dnf")::contains, Set.<String>of()::contains));
    }
}
