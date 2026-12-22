package dev.incusspawn.command;

import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** A build's package installs skip the guest's flushes, and no template keeps the preload (#2861). */
class GuestFlushesTest {

    private static final IncusClient.ExecResult OK = new IncusClient.ExecResult(0, "", "");

    private static Container guest(String installAnswer) {
        var container = mock(Container.class);
        when(container.name()).thenReturn("build");
        when(container.sh(GuestFlushes.INSTALL)).thenReturn(new IncusClient.ExecResult(0, installAnswer, ""));
        when(container.sh(argThatIsNot(GuestFlushes.INSTALL))).thenReturn(OK);
        return container;
    }

    private static String argThatIsNot(String script) {
        return org.mockito.ArgumentMatchers.argThat(s -> s != null && !s.equals(script));
    }

    @Test
    void theFirstTransactionPreloadsTheLibraryOnceAndTheEndTakesItOff() {
        var incus = mock(IncusClient.class);
        var container = guest("installed\n");
        var flushes = new GuestFlushes(incus, container, MachineType.CONTAINER);

        RecordingOutput.during(() -> {
            flushes.beforeTransaction();
            flushes.beforeTransaction();
        });
        verify(container, times(1)).sh(GuestFlushes.INSTALL);
        verify(incus).configSet("build", GuestFlushes.PRELOAD_KEY, GuestFlushes.LIBRARY);

        RecordingOutput.during(() -> flushes.restore(java.util.Set.of()));
        var order = inOrder(incus, container);
        order.verify(incus).configUnset("build", GuestFlushes.PRELOAD_KEY);
        // After the unset, so its own exec runs without the preload; the package this build added goes too
        order.verify(container).sh("rpm -e --quiet libeatmydata 2>/dev/null; mountpoint -q /var/cache/libdnf5 || rm -f /var/cache/libdnf5/*/packages/libeatmydata-*.rpm; sync -f /");
    }

    @Test
    void aPackageTheGuestAlreadyHadStaysAndAVmSyncsItsWholeKernel() {
        var incus = mock(IncusClient.class);
        var container = guest("present\n");
        var flushes = new GuestFlushes(incus, container, MachineType.VM);
        RecordingOutput.during(() -> {
            flushes.beforeTransaction();
            flushes.restore(java.util.Set.of());
        });
        verify(container).sh("sync");
    }

    @Test
    void withoutTheLibraryTheBuildKeepsItsFlushesAndSaysSo() {
        var incus = mock(IncusClient.class);
        var container = guest("");
        var flushes = new GuestFlushes(incus, container, MachineType.CONTAINER);
        var said = RecordingOutput.during(() -> {
            flushes.beforeTransaction();
            flushes.restore(java.util.Set.of());
        });
        verify(incus, never()).configSet(anyString(), anyString(), anyString());
        verify(incus, never()).configUnset(anyString(), anyString());
        verify(container, times(1)).sh(anyString());
        assertTrue(said.events().stream().anyMatch(e -> e.kind() == RecordingOutput.Kind.NOTE
                && e.text().contains("flush to disk as usual")), said.events().toString());
    }

    @Test
    void aPackageTheTemplateAsksForStaysThoughThisBuildInstalledItFirst() {
        var incus = mock(IncusClient.class);
        var container = guest("installed\n");
        var flushes = new GuestFlushes(incus, container, MachineType.CONTAINER);
        RecordingOutput.during(() -> {
            flushes.beforeTransaction();
            flushes.restore(java.util.Set.of("git", GuestFlushes.PACKAGE));
        });
        verify(container).sh("sync -f /");
    }

    @Test
    void aPackageTheTemplateAsksForInAnyFormStaysToo() {
        for (var spec : java.util.List.of("libeatmydata.x86_64", "libeatmydata-131-4.fc45", "eatmydata",
                "libeatmydata*", "/usr/lib64/libeatmydata.so")) {
            assertTrue(GuestFlushes.asksForLibrary(java.util.Set.of("git", spec)), spec);
        }
        assertFalse(GuestFlushes.asksForLibrary(java.util.Set.of("git", "podman")));
    }

    @Test
    void aFailedInstallSaysWhyDnfFailed() {
        var incus = mock(IncusClient.class);
        var container = guest(GuestFlushes.DNF_FAILED + "\nUpdating repositories\n"
                + "Curl error (6): Couldn't resolve host name for https://mirrors.fedoraproject.org/\n");
        var said = RecordingOutput.during(() -> new GuestFlushes(incus, container, MachineType.CONTAINER).beforeTransaction());
        verify(incus, never()).configSet(anyString(), anyString(), anyString());
        assertTrue(said.events().stream().anyMatch(e -> e.kind() == RecordingOutput.Kind.NOTE
                && e.text().contains("libeatmydata could not be installed (Curl error (6)")), said.events().toString());
    }

    @Test
    void theNoteSaysDnfsReasonInItsOwnSentence() {
        var container = guest(GuestFlushes.DNF_FAILED + "\nError: Unable to find a match: libeatmydata.\n");
        var said = RecordingOutput.during(() -> new GuestFlushes(mock(IncusClient.class), container, MachineType.CONTAINER)
                .beforeTransaction());
        assertTrue(said.events().stream().anyMatch(e -> e.kind() == RecordingOutput.Kind.NOTE && e.text().equals(
                "Package installs flush to disk as usual: libeatmydata could not be installed"
                        + " (Unable to find a match: libeatmydata).")), said.events().toString());
    }

    /**
     * The build has no fake guest to run (BuildCommandAccountsWiringTest), so the order that keeps
     * the preload off every template is pinned in the source, as GuestProvisioningTest pins others.
     */
    @Test
    void bothBuildPathsGiveTheFlushesBackAsTheirLastCommandInTheGuest() throws Exception {
        var src = Files.readString(Path.of("src/main/java/dev/incusspawn/command/BuildCommand.java"));
        for (var method : java.util.List.of("void buildFromParent(", "void buildFromScratch(")) {
            int start = src.indexOf(method);
            assertTrue(start >= 0, method);
            var body = src.substring(start, src.indexOf("\n    }\n", start));
            int clean = body.indexOf("cleanCaches(buildName.value())");
            int restore = body.indexOf("flushes.restore(");
            int tag = body.indexOf("tagTemplateMetadata(");
            assertTrue(clean >= 0 && restore > clean, method + ": flushes.restore must follow cleanCaches");
            assertTrue(tag > restore, method + ": flushes.restore must come before tagTemplateMetadata");
            assertEquals(restore, body.lastIndexOf("flushes.restore("), method + ": restore once");
        }
    }

    @Test
    void aBuildWhoseFlushFailsDoesNotCountAsBuilt() {
        var incus = mock(IncusClient.class);
        var container = guest("present\n");
        when(container.sh("sync -f /")).thenReturn(new IncusClient.ExecResult(1, "", "sync: Input/output error"));
        var flushes = new GuestFlushes(incus, container, MachineType.CONTAINER);
        RecordingOutput.during(flushes::beforeTransaction);
        assertThrows(IncusException.class, () -> RecordingOutput.during(() -> flushes.restore(java.util.Set.of())));
        verify(incus).configUnset("build", GuestFlushes.PRELOAD_KEY);
    }

    /** The probe's own logic, with rpm, dnf and the loader stood in: a library the loader cannot preload is never named. */
    @Test
    void aLibraryTheLoaderCannotPreloadIsRemovedAgainAndNotUsed(@TempDir Path dir) throws Exception {
        var log = dir.resolve("log");
        stub(dir, "rpm", "echo rpm \"$@\" >> '" + log + "'; [ \"$1\" = -q ] && exit 1; exit 0");
        stub(dir, "dnf", "echo dnf >> '" + log + "'; exit 0");
        // The loader refuses it, as it would a broken install
        stub(dir, "loader", "echo \"ERROR: ld.so: object '" + GuestFlushes.LIBRARY + "' cannot be preloaded: ignored.\" >&2");
        var script = probeWithLoader();
        var shell = new ProcessBuilder("sh", "-c", script).redirectErrorStream(true);
        shell.environment().put("PATH", dir + ":/usr/bin:/bin");
        var run = shell.start();
        var out = new String(run.getInputStream().readAllBytes());
        assertTrue(run.waitFor(30, TimeUnit.SECONDS));
        assertEquals("", out.strip());
        var calls = Files.readString(log);
        assertTrue(calls.contains("dnf"), calls);
        assertTrue(calls.contains("rpm -e --quiet libeatmydata"), calls);
    }

    /** A failed install prints the marker and what dnf said, and loads nothing. */
    @Test
    void aFailedInstallPrintsWhatDnfSaid(@TempDir Path dir) throws Exception {
        stub(dir, "rpm", "exit 1");
        stub(dir, "dnf", "echo 'Error: Unable to find a match: libeatmydata' >&2; exit 1");
        stub(dir, "loader", "exit 0");
        var shell = new ProcessBuilder("sh", "-c", probeWithLoader()).redirectErrorStream(true);
        shell.environment().put("PATH", dir + ":/usr/bin:/bin");
        var run = shell.start();
        var out = new String(run.getInputStream().readAllBytes());
        assertTrue(run.waitFor(30, TimeUnit.SECONDS));
        assertEquals(GuestFlushes.DNF_FAILED + "\nError: Unable to find a match: libeatmydata", out.strip());
    }

    /** A library the loader takes is kept and named, never removed straight after its install. */
    @Test
    void aLibraryTheLoaderTakesIsKept(@TempDir Path dir) throws Exception {
        var log = dir.resolve("log");
        stub(dir, "rpm", "echo rpm \"$@\" >> '" + log + "'; [ \"$1\" = -q ] && exit 1; exit 0");
        stub(dir, "dnf", "echo dnf \"$@\" >> '" + log + "'; exit 0");
        // The loader takes it, so prints nothing
        stub(dir, "loader", "exit 0");
        var script = probeWithLoader();
        var shell = new ProcessBuilder("sh", "-c", script).redirectErrorStream(true);
        shell.environment().put("PATH", dir + ":/usr/bin:/bin");
        var run = shell.start();
        var out = new String(run.getInputStream().readAllBytes());
        assertTrue(run.waitFor(30, TimeUnit.SECONDS));
        assertEquals("installed", out.strip());
        var calls = Files.readString(log);
        assertFalse(calls.contains("rpm -e"), calls);
        assertTrue(calls.contains("install_weak_deps=False"), calls);
    }

    /**
     * The loader check itself, on a glibc host like the Fedora guest: the loader prints its error for
     * a library it cannot preload, and nothing for one it takes. The stubs above rely on exactly this.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void theLoaderCheckPrintsOnlyForALibraryTheLoaderCannotPreload() throws Exception {
        assertFalse(loaderCheckOutput("libisx-absent.so").isEmpty());
        assertEquals("", loaderCheckOutput("libc.so.6"));
    }

    private static String loaderCheckOutput(String library) throws Exception {
        assertTrue(GuestFlushes.LOAD_CHECK.contains(GuestFlushes.LIBRARY));
        var check = GuestFlushes.LOAD_CHECK.replace(GuestFlushes.LIBRARY, library);
        var run = new ProcessBuilder("sh", "-c", check).redirectErrorStream(true).start();
        var out = new String(run.getInputStream().readAllBytes());
        assertTrue(run.waitFor(30, TimeUnit.SECONDS));
        return out.strip();
    }

    /**
     * The probe with its loader check run by the {@code loader} stub: the guest is always Fedora,
     * and a test host's own loader differs (macOS has no {@code /bin/true} and ignores LD_PRELOAD).
     */
    private static String probeWithLoader() {
        assertTrue(GuestFlushes.INSTALL.contains(GuestFlushes.LOAD_CHECK));
        return GuestFlushes.INSTALL.replace(GuestFlushes.LOAD_CHECK, "loader");
    }

    private static void stub(Path dir, String name, String body) throws Exception {
        var file = dir.resolve(name);
        Files.writeString(file, "#!/bin/sh\n" + body + "\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
    }
}
