package dev.incusspawn.vm;

import dev.incusspawn.util.Output;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.MemorySize;
import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.Environment;
import dev.incusspawn.Platform;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class VmManagerTest {

    @TempDir Path tempHome;
    private String originalHome;

    @BeforeEach
    void isolateEnvironment() {
        originalHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());
    }

    @AfterEach
    void restoreEnvironment() {
        System.setProperty("user.home", originalHome);
    }

    /** A missing isx-vm is installed the way isx was (#2552): Homebrew, install.sh, or the release. */
    @Test
    void aMissingLauncherIsInstalledTheWayIsxWas() {
        var localBin = Path.of("/Users/u/.local/bin");
        var release = new dev.incusspawn.BuildInfo("0.6.0", "abc", "native");

        var brew = VmManager.launcherMissing("/opt/homebrew/Cellar/incus-spawn-dev/0.6.0-dev.1/bin/isx", localBin, false, release);
        assertTrue(brew.contains("brew reinstall Sanne/tap/incus-spawn-dev"), brew);

        var script = VmManager.launcherMissing("/Users/u/.local/bin/isx", localBin, true, release);
        assertTrue(script.contains("./install.sh"), script);
        assertFalse(script.contains("brew"), script);

        var jbang = VmManager.launcherMissing("/Users/u/.jbang/bin/isx", localBin, true, release);
        assertFalse(jbang.contains("brew"), jbang);
        assertTrue(jbang.contains("JBang"), jbang);
        // One && chain, so a failed download or checksum check installs nothing
        assertTrue(jbang.contains("""
                  cd "$(mktemp -d)" &&
                  curl -fL -O https://github.com/Sanne/incus-spawn/releases/download/v0.6.0/isx-vm-macos-aarch64 \
                -O https://github.com/Sanne/incus-spawn/releases/download/v0.6.0/SHA256SUMS &&
                  grep ' isx-vm-macos-aarch64$' SHA256SUMS | shasum -a 256 -c &&
                  mkdir -p "/Users/u/.local/bin" && install -m 755 isx-vm-macos-aarch64 "/Users/u/.local/bin/isx-vm\""""), jbang);

        var dev = VmManager.launcherMissing(null, localBin, true, new dev.incusspawn.BuildInfo("0.0.0-SNAPSHOT", "abc", "jvm"));
        assertTrue(dev.contains("launcher/build-isx-vm.sh"), dev);
        assertFalse(dev.contains("curl"), dev);

        // An older isx-vm found at a start is replaced the same way, without saying it is missing
        var update = VmManager.launcherInstall("/Users/u/.jbang/bin/isx", localBin, localBin, true, release, false);
        assertTrue(update.startsWith("Download it from release v0.6.0"), update);
        assertFalse(update.contains("did not include"), update);
        // ...in the directory it was found in, and install.sh is named only for ~/.local/bin
        var usrLocal = Path.of("/usr/local/bin");
        var beside = VmManager.launcherInstall("/usr/local/bin/isx", localBin, usrLocal, false, release, false);
        assertFalse(beside.contains("install.sh"), beside);
        assertTrue(beside.contains("install -m 755 isx-vm-macos-aarch64 \"/usr/local/bin/isx-vm\""), beside);
        var script2 = VmManager.launcherInstall("/Users/u/.local/bin/isx", localBin, usrLocal, true, release, false);
        assertFalse(script2.contains("install.sh"), script2);
    }

    @Test
    void aDataDiskResetIsRememberedWithItsDate() {
        // #1393: 'isx list' names the reset when the list is empty because of it.
        assertNull(VmManager.dataDiskResetOn(), "never reset");
        VmManager.markDataDiskReset(java.time.LocalDate.of(2026, 10, 12));
        assertEquals(java.time.LocalDate.of(2026, 10, 12), VmManager.dataDiskResetOn());
    }

    /**
     * The launcher's own arguments (launcher/Sources/IsxVmCore/VmSpec.swift reads them, and
     * VmSpecTests holds this same line): the disks in the guest's order, the home shared, both
     * vsock sockets and the control socket in the state directory (#2031).
     */
    @Test
    void theLauncherIsGivenTheMachineInItsOwnArguments() {
        var cmd = VmManager.launcherCommand("isx-vm", 2, 2048, true);
        var state = Environment.vmStateDir();

        assertEquals(List.of("--disk", state.resolve("disk.img").toString(), "--disk-nosync", state.resolve("swap.img").toString(),
                "--disk", state.resolve("data.img").toString()), cmd.subList(cmd.indexOf("--disk"), cmd.indexOf("--disk") + 6));
        // An isx-vm before --disk-nosync gets the swap disk as one more --disk
        var older = VmManager.launcherCommand("isx-vm", 2, 2048, false);
        assertEquals(List.of("--disk", state.resolve("disk.img").toString(), "--disk", state.resolve("swap.img").toString(),
                "--disk", state.resolve("data.img").toString()), older.subList(older.indexOf("--disk"), older.indexOf("--disk") + 6));
        assertEquals("hostfs=" + System.getProperty("user.home"), cmd.get(cmd.indexOf("--share") + 1));
        assertEquals("8443=" + state.resolve("vm.incus.sock"), cmd.get(cmd.indexOf("--vsock") + 1));
        assertEquals("1025=" + state.resolve("vm.agent.sock"), cmd.get(cmd.lastIndexOf("--vsock") + 1));
        assertEquals(state.resolve("vm.control.sock").toString(), cmd.get(cmd.indexOf("--control") + 1));
        assertTrue(cmd.stream().noneMatch(arg -> arg.startsWith("--device") || arg.contains("initrd")), cmd.toString());
    }

    /**
     * An isx-vm older than this isx, one a JBang install downloaded once, refuses --disk-nosync by
     * name and exits 64: the VM must still start, with the swap disk as a plain --disk.
     */
    @Test
    void anOlderLauncherIsToldFromOneThatReadsNosync(@TempDir Path dir) throws Exception {
        var older = fakeLauncher(dir.resolve("older"), "isx-vm: " + VmManager.NOSYNC_UNKNOWN);
        var current = fakeLauncher(dir.resolve("current"), "isx-vm: --cpus is required");

        assertEquals(VmManager.Nosync.REFUSED, VmManager.launcherNosync(older));
        assertEquals(VmManager.Nosync.READ, VmManager.launcherNosync(current));
        assertEquals(VmManager.Nosync.UNANSWERED, VmManager.launcherNosync(dir.resolve("absent")),
                "a launcher that cannot be asked gets a plain --disk, which every one reads");
    }

    /** A launcher that does not answer in time gets a plain --disk, which every launcher reads. */
    @Test
    void aLauncherThatDoesNotAnswerIsGivenAPlainDisk(@TempDir Path dir) throws Exception {
        var silent = dir.resolve("silent");
        Files.writeString(silent, "#!/bin/sh\nexec sleep 30\n");
        silent.toFile().setExecutable(true);

        assertEquals(VmManager.Nosync.UNANSWERED, VmManager.launcherNosync(silent, java.time.Duration.ofMillis(300)));
    }

    private static Path fakeLauncher(Path file, String says) throws IOException {
        Files.writeString(file, "#!/bin/sh\necho \"" + says + "\" >&2\nexit 64\n");
        file.toFile().setExecutable(true);
        return file;
    }

    @Test
    void theLaunchersPidIsReadFromItsState() {
        assertEquals(java.util.Optional.of(new VmControl.State(false, 4242)), VmControl.state("running 4242\n"));
        assertEquals(java.util.Optional.of(new VmControl.State(true, 7)), VmControl.state("stopping 7"));
        assertTrue(VmControl.state("running").isEmpty());
        assertTrue(VmControl.state("unknown verb").isEmpty());
    }

    @Test
    void theRelaysCountIsReadForThePortAsked() {
        var reply = "8443 waiting 0 held 3 total 40 refused 1\n1025 waiting 0 held 1 total 9 refused 0";
        assertEquals(java.util.OptionalInt.of(3), VmControl.held(reply, 8443));
        assertEquals(java.util.OptionalInt.of(1), VmControl.held(reply, 1025));
        assertTrue(VmControl.held(reply, 8444).isEmpty());
        assertTrue(VmControl.held("unknown verb", 8443).isEmpty());
    }

    @Test
    void detectCpusReturnsAtLeastOne() {
        assertTrue(VmManager.detectCpus() >= 1);
    }

    /** #3568: the VM's size for each setting, on computers of 8, 16, 32 and 64 GiB. */
    @Test
    void theVmsMemoryIsTheSettingOrTheDefaultShare() {
        int[][] expected = {{8, 4915, 4096}, {16, 9830, 8192}, {32, 19660, 16384}, {64, 39321, 32768}};
        for (var host : expected) {
            long ram = host[0] * MemorySize.GIB;
            assertEquals(host[1], memoryWithoutWarning(null, ram), "the default on " + host[0] + " GiB");
            assertEquals(host[2], memoryWithoutWarning("50%", ram), "half of " + host[0] + " GiB");
            assertEquals(6144, memoryWithoutWarning("6GiB", ram), "a size on " + host[0] + " GiB");
            assertEquals(host[0] * 1024, memoryWithoutWarning("100%", ram), "all of " + host[0] + " GiB");
        }
        assertEquals(VmManager.MIN_MEMORY_MIB, memoryWithoutWarning(null, 2 * MemorySize.GIB));
        assertEquals(4096, memoryWithoutWarning(null, -1), "the RAM is not known");
        assertEquals(6144, memoryWithoutWarning("6GiB", -1), "a size needs no RAM to be known");
    }

    @Test
    void aVmMemoryOutOfRangeIsMovedIntoItWithAWarningThatNamesIt() {
        for (int gib : new int[] {8, 16, 32, 64}) {
            assertEquals(VmManager.MIN_MEMORY_MIB, memoryWarningOf("1GiB", gib * MemorySize.GIB));
            assertEquals(gib * 1024, memoryWarningOf("65GiB", gib * MemorySize.GIB));
            assertEquals(gib * 1024, memoryWarningOf("150%", gib * MemorySize.GIB));
        }
        assertEquals(4096, memoryWarningOf("50%", -1));
    }

    private static int memoryWithoutWarning(String setting, long hostBytes) {
        return VmManager.memoryMiB(setting, hostBytes, w -> fail(w.toString()));
    }

    private static int memoryWarningOf(String setting, long hostBytes) {
        var warnings = new java.util.ArrayList<String>();
        int mib = VmManager.memoryMiB(setting, hostBytes, w -> warnings.add(w.toString()));
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("vm.memory: " + setting + " in config.yaml"), warnings.toString());
        return mib;
    }

    /** {@code isx vm status --format=plain|json} reads the size, so a wrong setting must be said on stderr alone. */
    @Test
    void aWrongVmMemoryWarnsOnStderrAlone() throws Exception {
        var file = dev.incusspawn.config.SpawnConfig.file();
        Files.createDirectories(file.getParent());
        var before = Files.exists(file) ? Files.readString(file) : null;
        try {
            // Out of range, and not a size: the two warnings
            for (var size : List.of("1GiB", "8192")) {
                Files.writeString(file, "vm: {memory: " + size + "}\n");
                var out = new java.io.ByteArrayOutputStream();
                var err = new java.io.ByteArrayOutputStream();
                try (var bound = BuildOutput.bind(dev.incusspawn.util.TerminalOutput.to(
                        new java.io.PrintStream(out, true), new java.io.PrintStream(err, true)))) {
                    VmManager.configuredMemoryMiB();
                }
                assertTrue(err.toString().contains("vm.memory: " + size), err.toString());
                assertEquals("", out.toString(), size);
            }
        } finally {
            if (before == null) Files.deleteIfExists(file);
            else Files.writeString(file, before);
        }
    }

    @Test
    void theRunningVmsMemoryIsReadFromItsLaunchersArguments() {
        var command = VmManager.launcherCommand("/x/isx-vm", 4, 13107, true);
        assertEquals(13107, VmManager.memoryArgument(command.toArray(String[]::new)));
        assertEquals(-1, VmManager.memoryArgument());
        assertEquals(-1, VmManager.memoryArgument("-m", "4G"));
        assertEquals(-1, VmManager.memoryArgument("--memory"));
        assertEquals(-1, VmManager.memoryArgument("--memory", "lots"));
    }

    @Test
    void diskSizeDefaultIs60G() {
        if (System.getenv("ISX_VM_DISK") == null) {
            assertEquals("60G", VmManager.diskSize());
        }
    }

    @Test
    void isRunningReturnsFalseWhenNoPidFile() {
        assertFalse(VmManager.isRunning());
    }

    /**
     * #1695: the appliance runs only under isx-vm on macOS. On Linux isx uses the host's Incus, and
     * a start is refused before it creates a disk or launches anything.
     */
    @Test
    void theApplianceIsNeverStartedOnLinux() {
        assumeTrue(Platform.isLinux());
        var started = new boolean[1];
        var out = RecordingOutput.during(() -> started[0] = VmManager.start());

        assertFalse(started[0]);
        assertTrue(out.events().stream().anyMatch(e -> e.kind() == RecordingOutput.Kind.ERROR
                && e.msg().contains("only on macOS")), out.events().toString());
        assertFalse(Files.exists(Environment.vmPidFile()));
        assertFalse(Files.exists(Environment.vmDiskImage()));
    }

    @Test
    void gatewayIpDefaultIs10_166_11_1() {
        if (System.getenv("ISX_GATEWAY") == null) {
            assertEquals("10.166.11.1", VmManager.gatewayIp());
        }
    }

    @Test
    void mitmPortDefaultIs18443() {
        if (System.getenv("ISX_MITM_PORT") == null) {
            assertEquals("18443", VmManager.mitmPort());
        }
    }

    @Test
    void checkArtifactsThrowsWhenNoKernel() {
        var ex = assertThrows(VmException.class, VmManager::checkArtifacts);
        assertTrue(ex.getMessage().contains("vmlinuz"));
    }

    @Test
    void checkArtifactsAllowsStaleOrUntrackedDiskWithoutCompressedImage() throws Exception {
        Files.createDirectories(Environment.applianceDir());
        Files.createDirectories(Environment.vmStateDir());
        Files.writeString(Environment.applianceKernel(), "kernel");
        Files.writeString(Environment.vmDiskImage(), "existing root disk");

        // Untracked disk (no disk.version, no disk.img.gz): ensureDisk() handles download/fallback.
        assertDoesNotThrow(VmManager::checkArtifacts);

        // Stale disk.version without disk.img.gz: still allowed so ensureDisk() can download or fall back offline.
        Files.writeString(Environment.vmDiskVersion(), "0.0.1-old");
        assertDoesNotThrow(VmManager::checkArtifacts);

        // Neither disk.img nor disk.img.gz: must still refuse before launch.
        Files.delete(Environment.vmDiskImage());
        var ex = assertThrows(VmException.class, VmManager::checkArtifacts);
        assertTrue(ex.getMessage().contains("No disk image found"), ex.getMessage());
    }

    @Test
    void statusReportsNotRunningWhenVmIsStopped() {
        assertEquals("VM not running", VmManager.status());
    }

    @Test
    void parseDiskSizeGigabytes() {
        assertEquals(60L * 1024 * 1024 * 1024, VmManager.parseDiskSize("60G"));
    }

    @Test
    void parseDiskSizeMegabytes() {
        assertEquals(512L * 1024 * 1024, VmManager.parseDiskSize("512M"));
    }

    @Test
    void parseDiskSizeTerabytes() {
        assertEquals(1024L * 1024 * 1024 * 1024, VmManager.parseDiskSize("1T"));
    }

    @Test
    void parseDiskSizeCaseInsensitive() {
        assertEquals(60L * 1024 * 1024 * 1024, VmManager.parseDiskSize("60g"));
    }

    @Test
    void parseDiskSizeRejectsZeroNegativeNullAndOverflow() {
        for (String bad : new String[]{null, "", "   ", "0", "0G", "-1", "-10G", "999999999999999T", "9000000000G"}) {
            assertThrows(VmException.class, () -> VmManager.parseDiskSize(bad), "expected rejection for: " + bad);
        }
    }

    @Test
    void ensureDiskThrowsWhenNoCompressedImage() {
        var ex = assertThrows(VmException.class, VmManager::ensureDisk);
        assertTrue(ex.getMessage().contains("disk.img.gz"));
    }

    /**
     * A new release's appliance that cannot be downloaded leaves the old one to boot (#2552):
     * the root disk, its stamp, the kernel and the compressed image all stay, and the old image
     * is never extracted under the new version's stamp.
     */
    @Test
    void aFailedApplianceDownloadKeepsTheOldDisk() throws IOException {
        // The appliance files below are written where ISX_APPLIANCE_DIR points, outside the test's home
        assumeTrue(System.getenv("ISX_APPLIANCE_DIR") == null || System.getenv("ISX_APPLIANCE_DIR").isBlank(),
                "ISX_APPLIANCE_DIR names a real appliance directory");
        var version = VmManager.resolvedApplianceVersion;
        var downloads = VmManager.releaseDownloads;
        VmManager.resolvedApplianceVersion = "0.6.0";
        // A loopback host, which DownloadCache refuses before it connects: no DNS lookup, no network
        VmManager.releaseDownloads = "https://127.0.0.1/download";
        try {
            Files.createDirectories(Environment.vmStateDir());
            Files.createDirectories(Environment.applianceDir());
            Files.writeString(Environment.vmDiskImage(), "old root disk");
            Files.writeString(Environment.vmDiskVersion(), "0.5.3");
            Files.writeString(Environment.applianceDir().resolve("version"), "0.5.3");
            Files.writeString(Environment.applianceKernel(), "old kernel");
            Files.writeString(Environment.applianceDiskImage(), "old image");

            var out = RecordingOutput.during(VmManager::ensureDisk);

            var warnings = out.events(RecordingOutput.Kind.WARN);
            assertTrue(warnings.stream().anyMatch(w -> w.msg().contains("Could not download appliance 0.6.0")), warnings.toString());
            assertTrue(out.events(RecordingOutput.Kind.STEP).stream().noneMatch(e -> e.msg().contains("Replacing appliance root disk")),
                    "a failed download must not claim the disk is replaced: " + out.events());
            assertEquals("old root disk", Files.readString(Environment.vmDiskImage()));
            assertEquals("0.5.3", Files.readString(Environment.vmDiskVersion()));
            assertEquals("0.5.3", Files.readString(Environment.applianceDir().resolve("version")));
            assertEquals("old kernel", Files.readString(Environment.applianceKernel()));
            assertEquals("old image", Files.readString(Environment.applianceDiskImage()));
        } finally {
            VmManager.resolvedApplianceVersion = version;
            VmManager.releaseDownloads = downloads;
        }
    }

    /** A replacement disk that fails to extract leaves the old root disk in place, never a missing one. */
    @Test
    void aFailedRootDiskReplacementKeepsTheOldDisk() throws IOException {
        assumeTrue(System.getenv("ISX_APPLIANCE_DIR") == null || System.getenv("ISX_APPLIANCE_DIR").isBlank(),
                "ISX_APPLIANCE_DIR names a real appliance directory");
        var version = VmManager.resolvedApplianceVersion;
        VmManager.resolvedApplianceVersion = "0.6.0";
        try {
            Files.createDirectories(Environment.vmStateDir());
            Files.createDirectories(Environment.applianceDir());
            // The appliance files are already the new version's, so nothing is downloaded
            Files.writeString(Environment.applianceDir().resolve("version"), "0.6.0");
            Files.writeString(Environment.applianceKernel(), "new kernel");
            Files.writeString(Environment.applianceDiskImage(), "not gzip");
            Files.writeString(Environment.vmDiskImage(), "old root disk");
            Files.writeString(Environment.vmDiskVersion(), "0.5.3");

            assertThrows(VmException.class, () -> RecordingOutput.during(VmManager::ensureDisk));

            assertEquals("old root disk", Files.readString(Environment.vmDiskImage()));
            assertEquals("0.5.3", Files.readString(Environment.vmDiskVersion()));
            assertFalse(Files.exists(Environment.vmDiskImage().resolveSibling("disk.img.tmp")));
        } finally {
            VmManager.resolvedApplianceVersion = version;
        }
    }

    /** A root disk whose version stamp cannot be read still boots, with a warning. */
    @Test
    void anUnreadableDiskVersionBootsTheCurrentDisk() throws IOException {
        Files.createDirectories(Environment.vmStateDir());
        Files.writeString(Environment.vmDiskImage(), "root disk");
        // A directory in place of the stamp: Files.readString fails with an IOException
        Files.createDirectories(Environment.vmDiskVersion());

        var out = RecordingOutput.during(VmManager::ensureDisk);

        var warnings = out.events(RecordingOutput.Kind.WARN);
        assertTrue(warnings.stream().anyMatch(w -> w.msg().contains("Could not read the appliance disk's version")),
                warnings.toString());
        assertEquals("root disk", Files.readString(Environment.vmDiskImage()));
    }

    @Test
    void swapSizeDefaultIs12G() {
        if (System.getenv("ISX_VM_SWAP") == null) {
            assertEquals("12G", VmManager.swapSize());
        }
    }

    @Test
    void ensureSwapCreatesSparseFile() {
        VmManager.ensureSwap();

        var swapImage = Environment.vmSwapImage();
        assertTrue(Files.exists(swapImage));
        assertEquals(12L * 1024 * 1024 * 1024, swapImage.toFile().length());
    }

    @Test
    void ensureSwapIsIdempotent() throws Exception {
        VmManager.ensureSwap();
        var swapImage = Environment.vmSwapImage();
        // Long ago, so any write would show
        Files.setLastModifiedTime(swapImage, java.nio.file.attribute.FileTime.fromMillis(1_000_000_000_000L));
        var modifiedFirst = Files.getLastModifiedTime(swapImage);

        VmManager.ensureSwap();
        var modifiedSecond = Files.getLastModifiedTime(swapImage);

        assertEquals(modifiedFirst, modifiedSecond);
    }

    // --- data disk resize (grow-only) ---

    @Test
    void dataDiskSizeBytesIsMinusOneWhenAbsent() {
        assertEquals(-1, VmManager.dataDiskSizeBytes());
    }

    @Test
    void dataDiskSizeBytesReflectsCreatedDisk() {
        VmManager.ensureDataDisk();
        assertEquals(VmManager.parseDiskSize(VmManager.diskSize()), VmManager.dataDiskSizeBytes());
    }

    @Test
    void resizeDataDiskGrowsTheImage() {
        VmManager.ensureDataDisk();
        long current = VmManager.dataDiskSizeBytes();
        long target = current * 2;
        long targetGiB = target / (1024L * 1024 * 1024);
        long result = VmManager.resizeDataDisk(targetGiB + "G");
        assertEquals(targetGiB * 1024 * 1024 * 1024, result);
        assertEquals(result, VmManager.dataDiskSizeBytes());
    }

    @Test
    void resetDataDiskKeepsAGrownSizeButNotTheContents() throws Exception {
        // No appliance artifacts here, so the VM cannot start: the reset still has to leave a
        // blank disk of the same size behind.
        assumeFalse(Files.exists(Environment.applianceKernel()), "appliance artifacts present");
        VmManager.ensureDataDisk();
        long grown = VmManager.dataDiskSizeBytes() * 2;
        VmManager.resizeDataDisk(grown / (1024L * 1024 * 1024) + "G");
        try (var raf = new RandomAccessFile(Environment.vmDataImage().toFile(), "rw")) {
            raf.write("_BHRfS_M".getBytes(StandardCharsets.US_ASCII));
        }

        assertEquals(VmManager.ResetResult.VM_DOWN, VmManager.resetDataDisk(),
                "the disk is replaced even though the VM cannot start without artifacts");

        assertEquals(grown, VmManager.dataDiskSizeBytes());
        try (var in = Files.newInputStream(Environment.vmDataImage())) {
            assertArrayEquals(new byte[8], in.readNBytes(8), "the old contents must be gone");
        }
    }

    @Test
    void resetDataDiskThatCannotDeleteTheDiskReportsNothingWasReset() throws Exception {
        // Callers clean up after the instances on a reset disk, so a reset that never happened
        // must not look like one whose VM failed to come back.
        var disk = Environment.vmDataImage();
        Files.createDirectories(disk);
        Files.writeString(disk.resolve("keep"), "x");

        assertEquals(VmManager.ResetResult.NOT_RESET, VmManager.resetDataDisk());

        assertTrue(Files.exists(disk.resolve("keep")));
    }

    @Test
    void resizeDataDiskThrowsWhenAbsent() {
        var ex = assertThrows(VmException.class, () -> VmManager.resizeDataDisk("100G"));
        assertTrue(ex.getMessage().contains("No data disk"));
    }

    @Test
    void resizeDataDiskRejectsShrink() {
        VmManager.ensureDataDisk();
        long currentGiB = VmManager.dataDiskSizeBytes() / (1024L * 1024 * 1024);
        long smaller = Math.max(1, currentGiB / 2);
        if (smaller >= currentGiB) return; // disk too small to express a smaller whole-GiB size
        var ex = assertThrows(VmException.class, () -> VmManager.resizeDataDisk(smaller + "G"));
        assertTrue(ex.getMessage().contains("larger"));
    }

    @Test
    void resizeDataDiskRejectsEqualSize() {
        VmManager.ensureDataDisk();
        var ex = assertThrows(VmException.class, () -> VmManager.resizeDataDisk(VmManager.diskSize()));
        assertTrue(ex.getMessage().contains("larger"));
    }

    @Test
    void resizeDataDiskAcquiresVmLock() {
        VmManager.ensureDataDisk();
        long before = VmManager.dataDiskSizeBytes();
        long targetGiB = (before * 2) / (1024L * 1024 * 1024);
        // HostLock is non-reentrant, so holding vm.lock on this thread proves resizeDataDisk acquires it
        // before inspecting or resizing the image.
        try (var ignored = dev.incusspawn.util.HostLock.acquire(
                Environment.vmStateDir().resolve("vm.lock"), "test", msg -> {})) {
            assertThrows(IllegalStateException.class, () -> VmManager.resizeDataDisk(targetGiB + "G"));
        }
        assertEquals(before, VmManager.dataDiskSizeBytes());
    }

    // --- btrfs superblock validation ---

    @Test
    void validateBtrfsMagicAcceptsValidImage() throws Exception {
        var img = tempHome.resolve("valid.img");
        try (var raf = new RandomAccessFile(img.toFile(), "rw")) {
            raf.setLength(0x10048);
            raf.seek(0x10040);
            raf.write("_BHRfS_M".getBytes(StandardCharsets.US_ASCII));
        }
        assertDoesNotThrow(() -> VmManager.validateBtrfsMagic(img));
    }

    @Test
    void validateBtrfsMagicRejectsTruncatedImage() throws Exception {
        var img = tempHome.resolve("tiny.img");
        try (var raf = new RandomAccessFile(img.toFile(), "rw")) {
            raf.setLength(1024);
        }
        var ex = assertThrows(IOException.class, () -> VmManager.validateBtrfsMagic(img));
        assertTrue(ex.getMessage().contains("too small"));
    }

    @Test
    void validateBtrfsMagicRejectsZeroedImage() throws Exception {
        var img = tempHome.resolve("zeroed.img");
        try (var raf = new RandomAccessFile(img.toFile(), "rw")) {
            raf.setLength(0x10048);
        }
        var ex = assertThrows(IOException.class, () -> VmManager.validateBtrfsMagic(img));
        assertTrue(ex.getMessage().contains("no valid btrfs superblock"));
    }

    /** A person waits for whatever is left of the pause once the VM is ready, so it stays short (#3747). */
    @Test
    void aVmThatBecomesReadyIsNoticedWellWithinASecondPerCheck() {
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        assertTimeout(java.time.Duration.ofSeconds(3),
                () -> assertTrue(VmManager.waitUntilReady(60, () -> checks.incrementAndGet() == 5)));
        assertEquals(5, checks.get());
    }

    // --- recoverReachability orchestration (grace -> layer check -> forwarder restart -> backstop) ---

    @Test
    void recoverReachabilityReturnsEarlyWhenGraceClears() {
        var restarts = new java.util.concurrent.atomic.AtomicInteger();
        boolean ok = VmManager.recoverReachability(
                secs -> true,                                       // reachable on the grace probe
                () -> { restarts.incrementAndGet(); return true; },
                java.util.Optional::empty);
        assertTrue(ok);
        assertEquals(0, restarts.get(), "must not restart the forwarder if the grace probe succeeds");
    }

    @Test
    void recoverReachabilityRestartsForwarderThenRecovers() {
        var probes = new java.util.ArrayDeque<>(java.util.List.of(false, true)); // grace fails, post-restart succeeds
        var restarts = new java.util.concurrent.atomic.AtomicInteger();
        boolean ok = VmManager.recoverReachability(
                secs -> probes.poll(),
                () -> { restarts.incrementAndGet(); return true; },
                java.util.Optional::empty);                         // unknown layer — attempt restart
        assertTrue(ok);
        assertEquals(1, restarts.get());
        assertTrue(probes.isEmpty(), "must not fall through to the backstop probe once recovery succeeds");
    }

    @Test
    void recoverReachabilityRestartsWhenLayerIsForwarder() {
        var probes = new java.util.ArrayDeque<>(java.util.List.of(false, true)); // grace fails, post-restart succeeds
        var restarts = new java.util.concurrent.atomic.AtomicInteger();
        boolean ok = VmManager.recoverReachability(
                secs -> probes.poll(),
                () -> { restarts.incrementAndGet(); return true; },
                () -> java.util.Optional.of(VmManager.LeakLayer.FORWARDER));
        assertTrue(ok);
        assertEquals(1, restarts.get(), "forwarder-layer wedge should attempt a restart");
    }

    @Test
    void recoverReachabilityFailsFastWhenLayerIsLauncher() {
        var restarts = new java.util.concurrent.atomic.AtomicInteger();
        boolean ok = VmManager.recoverReachability(
                secs -> false,                                      // grace fails
                () -> { restarts.incrementAndGet(); return true; },
                () -> java.util.Optional.of(VmManager.LeakLayer.LAUNCHER));
        assertFalse(ok, "launcher wedge cannot be fixed by a forwarder restart — must fail fast");
        assertEquals(0, restarts.get(), "must not attempt a forwarder restart for a launcher wedge");
    }

    @Test
    void recoverReachabilityFallsBackToBackstopWhenAgentDoesNotConfirm() {
        var probes = new java.util.ArrayDeque<>(java.util.List.of(false, true)); // grace fails, backstop succeeds
        boolean ok = VmManager.recoverReachability(
                secs -> probes.poll(),
                () -> false,                                        // agent unreachable or unconfirmed
                java.util.Optional::empty);
        assertTrue(ok);
        assertTrue(probes.isEmpty(), "must probe the backstop after the restart cannot be confirmed");
    }

    @Test
    void recoverReachabilityGivesUpWhenNothingRecovers() {
        boolean ok = VmManager.recoverReachability(secs -> false, () -> false, java.util.Optional::empty);
        assertFalse(ok, "must return false so the caller can surface an actionable error");
    }

    // --- leakLayer (moved from DoctorCommandTest — canonical location is VmManager) ---

    @Test
    void leakLayerLocatesLauncherWhenGuestCountStaysLow() {
        assertEquals(VmManager.LeakLayer.LAUNCHER, VmManager.leakLayer(300, 5));
        assertEquals(VmManager.LeakLayer.LAUNCHER, VmManager.leakLayer(100, 50), "boundary: guest*2 == host");
    }

    @Test
    void leakLayerLocatesForwarderWhenBothCountsClimb() {
        assertEquals(VmManager.LeakLayer.FORWARDER, VmManager.leakLayer(300, 280));
        assertEquals(VmManager.LeakLayer.FORWARDER, VmManager.leakLayer(100, 51));
    }

    @Test
    void leakLayerTreatsZeroGuestAsForwarderNotRunning() {
        assertEquals(VmManager.LeakLayer.FORWARDER, VmManager.leakLayer(0, 0),
                "both zero: forwarder not running, not a launcher wedge");
        assertEquals(VmManager.LeakLayer.FORWARDER, VmManager.leakLayer(5, 0),
                "host fds leaked but forwarder gone: restarting it is the correct fix");
    }

    @Test
    void applianceSkewReportedWhenRestartReExtractsDisk() {
        var skew = VmManager.applianceSkew("0.3.7", "0.3.8", "0.3.7");
        assertEquals(new VmManager.ApplianceSkew("0.3.7", "0.3.8"), skew);
        assertNotNull(VmManager.applianceSkew("0.3.7", "0.3.8", ""),
                "an untracked disk is re-extracted on start");
    }

    @Test
    void noApplianceSkewWhenVersionsMatch() {
        assertNull(VmManager.applianceSkew("0.3.8", "0.3.8", "0.3.8"));
    }

    @Test
    void noApplianceSkewWhenRestartKeepsTheSameDisk() {
        // A locally built appliance embeds 0.0.0-SNAPSHOT, but a dev CLI stamps the disk with
        // the latest release: restarting keeps that disk, so "restart for 0.3.8" never clears.
        assertNull(VmManager.applianceSkew("0.0.0-SNAPSHOT", "0.3.8", "0.3.8"));
    }

    @Test
    void applianceSkewIsAWarningWhoeverOwnsTheTerminalCanRoute() throws IOException {
        // Bare `isx` checks the VM before its TUI opens; printed straight to stderr, the notice
        // was drawn over and read only after quitting (#1154).
        var seen = new ArrayList<String>();
        var marker = tempHome.resolve("vm/.appliance-skew-warned");
        var skew = new VmManager.ApplianceSkew("0.3.9", "0.3.10");
        try (var ignored = BuildOutput.bind(Output.diagnosticsTo(seen::add))) {
            VmManager.warnOfSkew(skew, marker);
            VmManager.warnOfSkew(skew, marker);
        }
        assertEquals(java.util.List.of(skew.message()), seen, "once, then quiet for the interval");
        assertTrue(Files.exists(marker));
    }

    private static final long PID = 4242;

    /** #2851: an upgrade replaces isx-vm, and the launcher that runs the VM is still the old one. */
    @Test
    void aLauncherReplacedSinceTheStartIsSkew() throws IOException {
        var record = tempHome.resolve("vm.launcher");
        var cellar = tempHome.resolve("Cellar");
        var old = Files.createDirectories(cellar.resolve("0.6.0")).resolve("isx-vm");
        Files.writeString(old, "old launcher");
        VmManager.recordLauncher(record, PID, old);
        assertEquals(VmManager.LauncherState.CURRENT, VmManager.launcherCheck(record, PID, old).state(), "the binary it started from");

        // Homebrew: a new Cellar directory, and the link beside isx moved to it
        var upgraded = Files.createDirectories(cellar.resolve("0.7.0")).resolve("isx-vm");
        Files.writeString(upgraded, "new launcher");
        var link = Files.createSymbolicLink(tempHome.resolve("isx-vm"), upgraded);
        var check = VmManager.launcherCheck(record, PID, link);
        assertEquals(VmManager.LauncherState.CHANGED, check.state());
        assertEquals(new VmManager.LauncherSkew(old.toRealPath().toString(), upgraded.toRealPath().toString()), check.skew());
        assertTrue(check.skew().message().contains("'isx vm restart'"), check.skew().message());
    }

    /** install.sh copies isx-vm into place on every install: a new time alone is the same launcher. */
    @Test
    void aLauncherReinstalledWithTheSameBytesIsCurrent() throws IOException {
        var record = tempHome.resolve("vm.launcher");
        var launcher = tempHome.resolve("isx-vm");
        Files.writeString(launcher, "built once");
        VmManager.recordLauncher(record, PID, launcher);

        var later = java.nio.file.attribute.FileTime.fromMillis(Files.getLastModifiedTime(launcher).toMillis() + 60_000);
        Files.setLastModifiedTime(launcher, later);
        assertEquals(VmManager.LauncherState.CURRENT, VmManager.launcherCheck(record, PID, launcher).state(), "the same bytes");
        var refreshed = VmManager.LaunchRecord.parse(Files.readString(record));
        assertEquals(PID, refreshed.pid());
        assertEquals(later.toMillis(), refreshed.launcher().modifiedMillis(), "the record takes the new time, so the next check is cheap");

        Files.writeString(launcher, "built anew");
        Files.setLastModifiedTime(launcher, later);
        assertEquals(VmManager.LauncherState.CURRENT, VmManager.launcherCheck(record, PID, launcher).state(),
                "the same path, size and time are taken as the same binary, unread");
        Files.setLastModifiedTime(launcher, java.nio.file.attribute.FileTime.fromMillis(later.toMillis() + 60_000));
        assertEquals(VmManager.LauncherState.CHANGED, VmManager.launcherCheck(record, PID, launcher).state(),
                "other bytes of the same size");

        Files.writeString(launcher, "built again, longer");
        assertEquals(VmManager.LauncherState.CHANGED, VmManager.launcherCheck(record, PID, launcher).state(), "a new size");
    }

    /** A Homebrew isx and an install.sh one of the same build: either one's isx-vm is the VM's. */
    @Test
    void theSameBuildInstalledTwiceIsCurrentForBoth() throws IOException {
        var record = tempHome.resolve("vm.launcher");
        var brew = Files.createDirectories(tempHome.resolve("brew")).resolve("isx-vm");
        var local = Files.createDirectories(tempHome.resolve("local")).resolve("isx-vm");
        Files.writeString(brew, "one build");
        Files.writeString(local, "one build");
        VmManager.recordLauncher(record, PID, brew);
        assertEquals(VmManager.LauncherState.CURRENT, VmManager.launcherCheck(record, PID, local).state());
        var after = VmManager.LaunchRecord.parse(Files.readString(record));
        assertEquals(brew.toRealPath().toString(), after.launcher().path(), "the record keeps naming the binary the VM runs");
        assertEquals(List.of(local.toRealPath().toString()), after.sameBytes().stream().map(VmManager.LauncherIdentity::path).toList(),
                "and remembers the other install as holding its bytes");
        assertEquals(VmManager.LauncherState.CURRENT, VmManager.launcherCheck(record, PID, brew).state());

        // Other bytes at the remembered attributes: taken as known, unread, so neither install hashes again
        var time = Files.getLastModifiedTime(local);
        Files.writeString(local, "one other");
        Files.setLastModifiedTime(local, time);
        assertEquals(VmManager.LauncherState.CURRENT, VmManager.launcherCheck(record, PID, local).state());
    }

    @Test
    void aRecordKeepsAtMostFourOtherInstalls() {
        var launch = new VmManager.LaunchRecord(PID, new VmManager.LauncherIdentity("/brew/isx-vm", 1, 2, "a".repeat(64)));
        for (int i = 0; i < 6; i++) launch = launch.withSameBytes(new VmManager.LauncherIdentity("/i" + i + "/isx\tvm", 1, i, ""));
        launch = launch.withSameBytes(new VmManager.LauncherIdentity("/i5/isx\tvm", 1, 9, ""));
        assertEquals(List.of("/i5/isx\tvm", "/i4/isx\tvm", "/i3/isx\tvm", "/i2/isx\tvm"),
                launch.sameBytes().stream().map(VmManager.LauncherIdentity::path).toList(), "the latest first, one per path");
        assertEquals(launch, VmManager.LaunchRecord.parse(launch.serialize()), "a path with a tab reads back");
    }

    /**
     * The shell path checks the launcher right after isRunning() read the VM's pid and process:
     * the check takes both from its caller, and reads neither again. vm.pid names another pid
     * here and PID is no isx-vm process, so a check that read either again would not answer current.
     */
    @Test
    void theLauncherCheckTakesThePidAndProcessItIsGiven() throws IOException {
        var launcher = tempHome.resolve("isx-vm");
        Files.writeString(launcher, "launcher");
        Files.createDirectories(Environment.vmStateDir());
        VmManager.recordLauncher(Environment.vmLauncherRecord(), PID, launcher);
        Files.writeString(Environment.vmPidFile(), String.valueOf(PID + 1));
        var vm = new VmManager.RunningVm(PID, VmManager.LAUNCHER);
        assertEquals(VmManager.LauncherState.CURRENT, VmManager.launcherCheck(vm, () -> launcher).state());

        var another = new VmManager.RunningVm(PID + 1, VmManager.LAUNCHER);
        var check = VmManager.launcherCheck(another, () -> fail("the installed launcher is looked for only for this VM's record"));
        assertEquals(VmManager.LauncherState.UNKNOWN, check.state());
    }

    /** What isx cannot read is not known, never the same launcher. */
    @Test
    void whatCannotBeReadIsUnknown() throws IOException {
        var launcher = tempHome.resolve("isx-vm");
        Files.writeString(launcher, "launcher");
        var record = tempHome.resolve("vm.launcher");
        var garbled = Files.writeString(tempHome.resolve("garbled"), "not a record");
        assertEquals(VmManager.LauncherState.UNKNOWN, VmManager.launcherCheck(record, PID, launcher).state(), "no record");
        assertEquals(VmManager.LauncherState.UNKNOWN, VmManager.launcherCheck(garbled, PID, launcher).state(), "garbled");
        VmManager.recordLauncher(record, PID, launcher);
        var none = VmManager.launcherCheck(record, PID, null);
        assertEquals(VmManager.LauncherState.UNKNOWN, none.state(), "no launcher installed");
        assertTrue(none.why().contains("isx-vm"), none.why());
        assertEquals(VmManager.LauncherState.UNKNOWN, VmManager.launcherCheck(record, PID, tempHome.resolve("gone")).state(), "unreadable");
        assertNull(VmManager.launcherCheck(record, PID, null).skew());
    }

    @Test
    void aRecordReadsBackAsWritten() {
        var launch = new VmManager.LaunchRecord(PID,
                new VmManager.LauncherIdentity("/Applications/x y/isx-vm", 123, 456, "a".repeat(64)));
        assertEquals(launch, VmManager.LaunchRecord.parse(launch.serialize()));
        assertNull(VmManager.LaunchRecord.parse("42\n/a\n1\n2\n"), "a record without a digest");
        assertNull(VmManager.LaunchRecord.parse("42\n/a\n1\nx\n" + "a".repeat(64) + "\n"));
        assertNull(VmManager.LaunchRecord.parse("/a\n1\n2\n" + "a".repeat(64) + "\n"), "a record without a pid");
    }

    /** Both reasons in the TUI's one header line: the first alone hid the launcher's. */
    @Test
    void theBannerNamesEveryReason() {
        var appliance = new VmManager.ApplianceSkew("0.6.0", "0.7.0");
        var launcher = new VmManager.LauncherSkew("/old/isx-vm", "/new/isx-vm");
        assertNull(VmManager.restartBanner(List.of()));
        assertEquals(launcher.banner(), VmManager.restartBanner(List.of(launcher)));
        var both = VmManager.restartBanner(List.of(appliance, launcher));
        assertEquals("Restart VM for appliance 0.7.0 and isx-vm", both);
    }

    /** A stopped VM keeps no record, so the next start's is the only one. */
    @Test
    void theRecordGoesWithTheStoppedVmsFiles() throws IOException {
        var record = Environment.vmLauncherRecord();
        Files.createDirectories(record.getParent());
        Files.writeString(record, "42\n/a\n1\n2\n" + "a".repeat(64) + "\n");
        VmManager.cleanupStaleFiles();
        assertFalse(Files.exists(record));
        assertNull(VmManager.launcherSkew(), "no record, no skew");
    }

    /**
     * An isx that writes no record (an older one still open, or a downgrade) leaves the last
     * launch's in place: that record is another VM's, so this one is not known, never current.
     */
    @Test
    void aRecordOfAnotherLaunchIsUnknown() throws IOException {
        var record = tempHome.resolve("vm.launcher");
        var launcher = tempHome.resolve("isx-vm");
        Files.writeString(launcher, "launcher");
        VmManager.recordLauncher(record, PID, launcher);
        var check = VmManager.launcherCheck(record, PID + 1, launcher);
        assertEquals(VmManager.LauncherState.UNKNOWN, check.state());
        assertTrue(check.why().contains("did not record"), check.why());
    }

    /** A refresh still hashing when a stop removed the record, or a start replaced it, writes nothing. */
    @Test
    void aRefreshLeavesARecordThatChangedOrWentAway() throws IOException {
        var record = tempHome.resolve("vm.launcher");
        var launcher = tempHome.resolve("isx-vm");
        Files.writeString(launcher, "launcher");
        VmManager.recordLauncher(record, PID, launcher);
        var read = Files.readString(record);
        var refreshed = new VmManager.LaunchRecord(PID, new VmManager.LauncherIdentity("/x", 1, 2, "b".repeat(64)));

        Files.delete(record);
        VmManager.refreshRecord(record, read, refreshed);
        assertFalse(Files.exists(record), "a stopped VM keeps no record");

        VmManager.recordLauncher(record, PID + 1, launcher);
        var started = Files.readString(record);
        VmManager.refreshRecord(record, read, refreshed);
        assertEquals(started, Files.readString(record), "the new launch's record stays");

        VmManager.refreshRecord(record, started, refreshed);
        assertEquals(refreshed.serialize(), Files.readString(record), "an unchanged record is refreshed");
    }

    /** The usual start adds nothing to its line: an empty detail printed "Starting VM (4 CPUs, 8 GB memory) ()" (#2528). */
    @Test
    void theVmStartLineHasNoDetailWhenTheVmHasItsOwnSession() {
        assertNull(VmManager.startedDetail(true));
        assertEquals("no setsid or perl, so it stops when the command that started it exits", VmManager.startedDetail(false).text());
    }
}
