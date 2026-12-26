package dev.incusspawn.vm;

import dev.incusspawn.BuildInfo;
import dev.incusspawn.Environment;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.ResourceLimits;
import dev.incusspawn.tool.DownloadCache;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.util.CpuInfo;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.util.HostPath;
import dev.incusspawn.util.MemorySize;
import dev.incusspawn.util.OwnSession;
import dev.incusspawn.util.Subprocess;
import dev.incusspawn.Platform;
import dev.incusspawn.Warnings;
import dev.incusspawn.util.SystemTrust;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntPredicate;
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;
import static dev.incusspawn.util.TerminalText.literal;
import static dev.incusspawn.util.TerminalText.number;

/**
 * Manages the incus-spawn VM appliance lifecycle.
 * Ports appliance/vm.sh to Java for use from isx commands.
 */
public final class VmManager {

    private VmManager() {}

    /** Where forwarder streams are leaking, inferred from host vs in-guest connection counts. */
    public enum LeakLayer {
        FORWARDER("the in-VM forwarder holds connections whose close was lost (link 3) — the in-VM forwarder-restart clears it"),
        LAUNCHER("the VM's launcher holds connections the guest has closed (link 2) — a VM restart is required");
        public final String description;
        LeakLayer(String description) { this.description = description; }
    }

    public static LeakLayer leakLayer(int hostCount, int guestCount) {
        if (guestCount <= 0) return LeakLayer.FORWARDER;
        return guestCount * 2 <= hostCount ? LeakLayer.LAUNCHER : LeakLayer.FORWARDER;
    }

    /**
     * Determine which tunnel layer is responsible for a leak using the launcher's relay count
     * and the in-guest forwarder count. Returns empty if either count is unavailable.
     */
    public static Optional<LeakLayer> detectLeakLayer() {
        // A launcher whose Incus socket an older isx removed: no count to compare, and a restart
        // of the guest's forwarder cannot bring a host socket back.
        if (isRunning() && incusSocketRemoved()) return Optional.of(LeakLayer.LAUNCHER);
        return countedLeakLayer();
    }

    /**
     * Whether something waiting cannot cure is known to keep Incus from answering: the launcher's
     * Incus socket was removed, or the VM's disk is full. Then a VM short of memory is not the reason.
     */
    public static boolean incusNeedsMoreThanTime() {
        return incusSocketRemoved() || VmDisk.read().filter(VmDisk::isFull).isPresent();
    }

    /** {@link #detectLeakLayer()} from the two counts alone, for a caller that ruled out a restart. */
    private static Optional<LeakLayer> countedLeakLayer() {
        int host = vsockForwarderConnectionCount();
        if (host < 0) return Optional.empty();
        var guest = VmAgentClient.socatCount();
        if (guest.isEmpty()) return Optional.empty();
        return Optional.of(leakLayer(host, guest.getAsInt()));
    }

    /**
     * Whether the launcher runs but its Incus socket is gone. The launcher makes its sockets once
     * the machine has started, the control socket last, so a booting VM has neither: the socket
     * counts as removed only while the control socket answers.
     */
    private static boolean incusSocketRemoved() {
        return !Files.exists(Environment.vmVsockSocket()) && VmControl.state(Environment.vmControlSocket()).isPresent();
    }

    /**
     * What to tell a person on macOS whose Incus does not answer while the VM runs: to wait, when the
     * VM is short of memory (#3562), or {@code isx vm restart}, when the host side is at fault and
     * nothing else helps; empty otherwise, for the generic diagnosis. That one knows Linux's remedies alone ({@code systemctl}, {@code isx init}),
     * which are wrong for a VM (#2031).
     */
    public static Optional<String> unreachableAdvice() {
        if (!isRunning()) return Optional.empty();
        if (incusSocketRemoved()) {
            return Optional.of("The VM is running, but its Incus socket " + Environment.vmVsockSocket()
                    + " is gone (an isx from before the launcher, still open, removes it)."
                    + " Quit any older isx, then run 'isx vm restart' to restore connectivity.");
        }
        // Both cases above are told apart already, so only the load and the counts are left.
        return unreachableAdvice(VmManager::loadUnlessWedged, VmDisk::read, VmManager::countedLeakLayer);
    }

    /**
     * Testable core of {@link #unreachableAdvice()}. {@code load} is asked before the counts, as in
     * {@link #recoverReachability()}: an overloaded guest accepts connections late, and a few the host
     * alone holds then look like a launcher's leak. A full {@code disk} is left to the generic
     * diagnosis, which explains it, since waiting does not bring Incus back then.
     */
    static Optional<String> unreachableAdvice(Supplier<Optional<VmLoad>> load, Supplier<Optional<VmDisk>> disk,
                                              Supplier<Optional<LeakLayer>> countedLayer) {
        var overloaded = load.get().filter(VmLoad::explainsSlowIncus);
        if (overloaded.isPresent()) {
            if (disk.get().filter(VmDisk::isFull).isPresent()) return Optional.empty();
            return Optional.of(String.join("\n", overloaded.get().explanation()));
        }
        if (countedLayer.get().filter(l -> l == LeakLayer.LAUNCHER).isPresent()) {
            return Optional.of("The host-side vsock tunnel is wedged (the VM's launcher is not forwarding "
                    + "connections). Run 'isx vm restart' to restore connectivity.");
        }
        return Optional.empty();
    }

    /**
     * The VM's load, or empty when a leak is counted or the launcher's Incus socket is gone: waiting
     * cures neither, however loaded the VM is.
     */
    private static Optional<VmLoad> loadUnlessWedged() {
        return vsockForwarderConnectionCount() > VSOCK_CONN_WARN_THRESHOLD || incusSocketRemoved()
                ? Optional.empty() : VmLoad.read();
    }

    /** Overall tunnel health, for proactive detection of wedged tunnels. */
    public enum TunnelHealth {
        HEALTHY,
        LAUNCHER_WEDGED,
        FORWARDER_ISSUE,
        UNKNOWN
    }

    /**
     * Probe the vsock tunnel's health. Intended for periodic checks from the TUI or during
     * long-running operations (builds). When the Incus tunnel is dead but the agent lane answers,
     * the host-side tunnel (the launcher) is wedged and only {@code isx vm restart} can fix it.
     */
    public static TunnelHealth probeTunnelHealth() {
        if (!Platform.isMacOS()) return TunnelHealth.HEALTHY;
        if (!isRunning()) return TunnelHealth.UNKNOWN;
        if (IncusClient.isReachable()) return TunnelHealth.HEALTHY;
        // API is unreachable — try to determine which layer is at fault.
        // A result from the counts comes from the agent (socatCount), so it also confirms the
        // agent lane is healthy; LAUNCHER for a removed Incus socket asks no agent, and needs
        // the restart whatever the agent does.
        var layer = detectLeakLayer();
        if (layer.isPresent()) {
            return switch (layer.get()) {
                case LAUNCHER -> TunnelHealth.LAUNCHER_WEDGED;
                case FORWARDER -> TunnelHealth.FORWARDER_ISSUE;
            };
        }
        // Layer detection unavailable (the launcher's counts or socatCount failed); a bare ping
        // only proves the agent lane is alive — it cannot distinguish a launcher wedge from a
        // stopped Incus daemon or a crashed forwarder, so we cannot safely claim LAUNCHER_WEDGED here.
        return TunnelHealth.UNKNOWN;
    }

    private static final String DEFAULT_GATEWAY = "10.166.11.1";
    private static final String DEFAULT_MITM_PORT = "18443";
    private static final String DEFAULT_DISK_SIZE = "60G";
    private static final String DEFAULT_SWAP_SIZE = "12G";
    private static final int GA_VSOCK_PORT = 1024;
    private static final int AGENT_VSOCK_PORT = 1025;
    private static final int INCUS_VSOCK_PORT = 8443;

    private static final String LATEST_KNOWN_RELEASE = "0.2.2";
    /** Resolved once per process; package-private so a test names the version instead of asking GitHub. */
    static volatile String resolvedApplianceVersion;

    /** Where the appliance's release assets are. Not final: a test points it at a name that does not resolve. */
    static String releaseDownloads = "https://github.com/Sanne/incus-spawn/releases/download";

    // --- Resource detection ---

    public static int detectCpus() {
        var env = System.getenv("ISX_VM_CPUS");
        if (env != null && !env.isBlank()) {
            try {
                int val = Integer.parseInt(env);
                if (val < 1) {
                    BuildOutput.warn(format("ISX_VM_CPUS=%s is less than 1, so the VM gets 1 CPU.", line(env)));
                    return 1;
                }
                return val;
            } catch (NumberFormatException e) {
                BuildOutput.warn(format("ISX_VM_CPUS=%s is not a number, so isx chooses the VM's CPUs itself.", line(env)));
            }
        }
        if (Platform.isMacOS()) {
            int pcores = CpuInfo.performanceCores();
            if (pcores > 0) return pcores;
        }
        return Math.max(1, ResourceLimits.hostProcessorCount() - 2);
    }

    /** The least memory the VM is given, whatever {@code vm.memory} in config.yaml asks for. */
    public static final int MIN_MEMORY_MIB = 2048;

    /** The VM's memory when config.yaml sets none (design/macos-and-vms.md "The VM's memory"). */
    static final String DEFAULT_MEMORY = "60%";

    /** The VM's memory when config.yaml sets no size and this computer's RAM cannot be read. */
    private static final int UNKNOWN_HOST_MEMORY_MIB = 4096;

    /** The memory the VM gets at its next start: {@code vm.memory} in config.yaml, or {@link #DEFAULT_MEMORY}. */
    public static int configuredMemoryMiB() {
        // Warnings, not BuildOutput.warn, whose closing blank line goes to stdout: isx vm status has output scripts read
        var setting = SpawnConfig.load().vm(w -> Warnings.warn(lines(w))).memory();
        return memoryMiB(setting, ResourceLimits.totalMemoryBytes(), Warnings::warn);
    }

    /**
     * The MiB {@code setting}, a share or a size, gives the VM on a computer with {@code hostBytes}
     * of RAM (0 or less when unknown); {@code null} is {@link #DEFAULT_MEMORY}. A setting out of
     * range is moved into it, said through {@code warn}.
     */
    public static int memoryMiB(String setting, long hostBytes, Consumer<TerminalText> warn) {
        long bytes = MemorySize.ofLimit(setting == null ? DEFAULT_MEMORY : setting, hostBytes);
        if (bytes < 0) {
            if (setting != null) {
                warn.accept(format("isx could not read how much RAM this computer has, so vm.memory: %s in config.yaml has no effect"
                        + " and the VM gets %s MiB. A size such as 20GiB works.", line(setting), number(UNKNOWN_HOST_MEMORY_MIB)));
            }
            return UNKNOWN_HOST_MEMORY_MIB;
        }
        if (hostBytes > 0 && bytes > hostBytes) {
            warn.accept(format("vm.memory: %s in config.yaml is more than the %s of RAM this computer has, so the VM gets all of it.",
                    line(setting), line(MemorySize.shown(hostBytes))));
            bytes = hostBytes;
        }
        long mib = bytes / MemorySize.MIB;
        if (mib < MIN_MEMORY_MIB) {
            if (setting != null) {
                warn.accept(format("vm.memory: %s in config.yaml is less than the %s MiB the VM needs, so the VM gets %s MiB.",
                        line(setting), number(MIN_MEMORY_MIB), number(MIN_MEMORY_MIB)));
            }
            return MIN_MEMORY_MIB;
        }
        return (int) Math.min(Integer.MAX_VALUE, mib);
    }

    /**
     * The memory the running launcher gave its VM, in MiB, or -1 when it cannot be read. It is the
     * launcher's own argument, so it is right for a VM an older isx started too.
     */
    private static int runningMemoryMiB(long pid) {
        return memoryArgument(ProcessHandle.of(pid).flatMap(h -> h.info().arguments()).orElse(new String[0]));
    }

    /** The value of {@code --memory} in a launcher's arguments ({@link #launcherCommand}), or -1. */
    static int memoryArgument(String... args) {
        int option = List.of(args).indexOf("--memory");
        if (option < 0 || option + 1 >= args.length) return -1;
        try {
            return Integer.parseInt(args[option + 1]);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * The RAM of the VM that runs the instances, in bytes: what its launcher was started with, or
     * what a start would give it when that cannot be read.
     */
    public static long memoryBytes() {
        long pid = readPid();
        int running = pid <= 0 ? -1 : runningMemoryMiB(pid);
        return (running > 0 ? running : configuredMemoryMiB()) * MemorySize.MIB;
    }

    public static String diskSize() {
        var env = System.getenv("ISX_VM_DISK");
        if (env != null && !env.isBlank()) {
            return env;
        }
        return DEFAULT_DISK_SIZE;
    }

    static String rootDiskSize() {
        return "4G";
    }

    public static String swapSize() {
        var env = System.getenv("ISX_VM_SWAP");
        if (env != null && !env.isBlank()) {
            return env;
        }
        return DEFAULT_SWAP_SIZE;
    }

    public static String gatewayIp() {
        var env = System.getenv("ISX_GATEWAY");
        return (env != null && !env.isBlank()) ? env : DEFAULT_GATEWAY;
    }

    static String mitmPort() {
        var env = System.getenv("ISX_MITM_PORT");
        return (env != null && !env.isBlank()) ? env : DEFAULT_MITM_PORT;
    }

    // --- Appliance version resolution ---

    public static String applianceVersion() {
        var cached = resolvedApplianceVersion;
        if (cached != null) return cached;

        var build = BuildInfo.instance();
        String result;
        if (!build.isDev()) {
            result = build.version();
        } else {
            var latest = queryLatestGitHubRelease();
            if (latest != null) {
                result = latest;
            } else {
                BuildOutput.warn("Could not read the latest release from GitHub, so this development build uses the appliance of "
                        + LATEST_KNOWN_RELEASE + ".");
                result = LATEST_KNOWN_RELEASE;
            }
        }
        resolvedApplianceVersion = result;
        return result;
    }

    private static String queryLatestGitHubRelease() {
        try (var client = SystemTrust.httpClient()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build()) {
            var request = HttpRequest.newBuilder()
                    .uri(URI.create("https://github.com/Sanne/incus-spawn/releases/latest"))
                    .timeout(Duration.ofSeconds(10))
                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                    .build();
            var response = client.send(request, HttpResponse.BodyHandlers.discarding());
            var location = response.headers().firstValue("location").orElse(null);
            if (location != null && location.contains("/tag/v")) {
                var tag = location.substring(location.lastIndexOf("/tag/v") + 6);
                if (!tag.isBlank()) return tag;
            }
        } catch (Exception ignored) {}
        return null;
    }

    // --- Hypervisor ---

    /**
     * The appliance runs under isx's launcher, {@code isx-vm}, on macOS, and nowhere else: on Linux isx drives the host's
     * own Incus. The QEMU backend this once had was unreachable from every released isx and was
     * removed (#1695); design/macos-and-vms.md "A Linux appliance mode" says where to find it.
     */
    private static void requireMacOs() {
        if (!Platform.isMacOS()) {
            throw new VmException("The VM appliance runs only on macOS; on Linux isx uses the host's Incus.");
        }
    }

    /** The program name of isx's launcher, on disk and as {@link #isRunning()} recognises it. */
    static final String LAUNCHER = "isx-vm";

    /**
     * Where {@code isx-vm} is: beside this native {@code isx}, else beside the {@code isx} on the
     * {@code PATH} (Homebrew installs both in one directory, {@code install.sh} both in
     * {@code ~/.local/bin}), else in {@code ~/.local/bin}, else on the {@code PATH}. This process
     * comes first, so two installs side by side each start their own launcher.
     */
    public static Path findLauncher() {
        // java's, on a JVM: no isx-vm there. The PATH is scanned only when this isx has none beside it.
        var self = ProcessHandle.current().info().command();
        var beside = self.map(VmManager::launcherBeside).orElse(null);
        if (beside != null) return beside;
        var onPath = dev.incusspawn.proxy.ProxyService.resolveIsxPath();
        beside = onPath == null ? null : launcherBeside(onPath);
        if (beside != null) return beside;
        var local = Environment.localBinIsx().resolveSibling(LAUNCHER);
        if (Files.isExecutable(local)) return local;
        var found = HostPath.find(LAUNCHER);
        if (found != null) return Path.of(found);
        throw new VmException(launcherInstallText(null));
    }

    /** The executable {@code isx-vm} beside the real path of {@code isx}, or {@code null}. */
    private static Path launcherBeside(String isx) {
        try {
            var sibling = Path.of(isx).toRealPath().resolveSibling(LAUNCHER);
            return Files.isExecutable(sibling) ? sibling : null;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * {@link #launcherMissing} for this isx when {@code older} is null, else how to install the
     * {@code isx-vm} of its release in place of {@code older}, in its directory: one beside the
     * {@code isx} on the PATH, or elsewhere on it, comes before {@code ~/.local/bin}.
     */
    private static String launcherInstallText(Path older) {
        var self = ProcessHandle.current().info().command();
        var onPath = dev.incusspawn.proxy.ProxyService.resolveIsxPath();
        boolean onJvm = self.map(c -> Path.of(c).getFileName().toString().equals("java")).orElse(false);
        var isx = onJvm ? onPath : self.orElse(onPath);
        String realIsx = null;
        if (isx != null) {
            try {
                realIsx = Path.of(isx).toRealPath().toString();
            } catch (IOException e) {
                realIsx = isx;
            }
        }
        var localBin = Environment.localBinIsx().getParent();
        return older == null ? launcherMissing(realIsx, localBin, onJvm, BuildInfo.instance())
                : launcherInstall(realIsx, localBin, older.toAbsolutePath().getParent(), onJvm, BuildInfo.instance(), false);
    }

    /** The release asset {@code isx-vm} ships as, the only macOS arch released (#1693). */
    static final String LAUNCHER_ASSET = "isx-vm-macos-aarch64";

    /**
     * Why no VM can start without {@code isx-vm}, and {@link #launcherInstall how to install it}.
     */
    static String launcherMissing(String realIsx, Path localBin, boolean onJvm, BuildInfo build) {
        return LAUNCHER + ", the program that runs the VM, was not found beside isx or on the PATH.\n"
                + launcherInstall(realIsx, localBin, localBin, onJvm, build, true);
    }

    /**
     * How to install {@code isx-vm} the way this isx was installed (#2552): Homebrew's formula
     * ships it, {@code install.sh} builds it on a Mac, and a JBang install (the JVM, from neither)
     * downloads it from its release. {@code realIsx} is the running isx's real path, or the one on
     * the PATH on a JVM; null when neither is known. {@code localBin} is where {@code install.sh}
     * puts isx, {@code into} the directory {@code isx-vm} goes in, and {@code missing} says why the
     * install left it out.
     */
    static String launcherInstall(String realIsx, Path localBin, Path into, boolean onJvm, BuildInfo build, boolean missing) {
        if (realIsx != null) {
            var cellar = HOMEBREW_CELLAR.matcher(realIsx);
            if (cellar.find()) {
                return "Reinstall isx with Homebrew, which installs " + LAUNCHER + " beside it:"
                        + "\n  brew reinstall Sanne/tap/" + cellar.group(1);
            }
            // Only for an isx-vm in ~/.local/bin: one elsewhere is not install.sh's to replace
            if (localBin.equals(into) && Path.of(realIsx).getParent() != null && Path.of(realIsx).getParent().equals(localBin)) {
                return "Run ./install.sh again from your incus-spawn checkout: on a Mac it builds "
                        + LAUNCHER + " and installs it beside isx.";
            }
        }
        if (build.isDev()) {
            return "Build it in your incus-spawn checkout with launcher/build-isx-vm.sh,"
                    + " and copy the file it prints to " + into.resolve(LAUNCHER) + ".";
        }
        var release = "https://github.com/Sanne/incus-spawn/releases/download/v" + build.version();
        var why = !missing ? "" : (onJvm ? "This isx runs on a JVM, so its install (such as JBang's) did not include "
                        + LAUNCHER + ".\n" : "This install did not include " + LAUNCHER + ".\n");
        return why + "Download it from release v" + build.version() + ", check it against the release's SHA256SUMS,"
                + " and install it in " + into + ", where isx looks for it:"
                // One && chain: a failed download or check, an empty one included, installs nothing
                + "\n  cd \"$(mktemp -d)\" &&"
                + "\n  curl -fL -O " + release + "/" + LAUNCHER_ASSET + " -O " + release + "/SHA256SUMS &&"
                + "\n  grep ' " + LAUNCHER_ASSET + "$' SHA256SUMS | shasum -a 256 -c &&"
                + "\n  mkdir -p \"" + into + "\" && install -m 755 " + LAUNCHER_ASSET + " \"" + into.resolve(LAUNCHER) + "\"";
    }

    /** A Homebrew install's real path, {@code <prefix>/Cellar/<formula>/<version>/bin/isx}. */
    private static final java.util.regex.Pattern HOMEBREW_CELLAR = java.util.regex.Pattern.compile("/Cellar/([^/]+)/[^/]+/bin/[^/]+$");

    // --- VM lifecycle lock ---

    private static HostLock acquireVmLock() {
        try {
            return HostLock.acquire(Environment.vmStateDir().resolve("vm.lock"),
                    "managing the VM", waiting -> BuildOutput.note(line(waiting)));
        } catch (HostLock.HostLockException e) {
            throw new VmException(e.getMessage(), e);
        }
    }

    // --- Process lifecycle ---

    public static boolean isRunning() {
        return runningVm() != null;
    }

    /**
     * The running VM's launcher process as {@link #isRunning()} read it: its pid, and the program
     * {@link #launcherOf} names from its command, so a caller that goes on to check the launcher
     * reads neither again (the shell path, {@link #state()}).
     */
    record RunningVm(long pid, String launcher) {}

    /** The running VM as {@link #isRunning()} finds it, or {@code null} when none runs. */
    static RunningVm runningVm() {
        var pidFile = Environment.vmPidFile();
        if (!Files.exists(pidFile)) return adoptRunningLauncher() ? adopted() : null;
        try {
            long pid = Long.parseLong(Files.readString(pidFile).strip());
            var cmd = vmProcessCommand(pid);
            if (cmd != null) return new RunningVm(pid, launcherOf(cmd));
        } catch (IOException | NumberFormatException ignored) {}
        if (adoptRunningLauncher()) return adopted();
        // A pid file naming no VM: a hypervisor still on this user's disks is the VM, and its
        // sockets must not be removed as stale before it is found (#2031). Rare, so the listing
        // costs nothing on the path of a running or a stopped VM.
        var holders = DiskHolders.find();
        if (adopt(holders.launcher()).isPresent()) return adopted();
        // Not the VM, but its pid file and sockets are what the release that started it stops it by.
        if (holders.vfkit().isPresent()) return null;
        cleanupStaleFiles();
        return null;
    }

    /** A VM found again by its control socket or its disks, rare enough to read its recorded pid again. */
    private static RunningVm adopted() {
        long pid = readPid();
        return new RunningVm(pid, runningLauncher(pid));
    }

    private static boolean isVmProcess(long pid) {
        return vmProcessCommand(pid) != null;
    }

    /** The command of {@code pid} when it is a VM's launcher, else {@code null}. */
    private static String vmProcessCommand(long pid) {
        var handle = ProcessHandle.of(pid);
        if (handle.isEmpty() || !handle.get().isAlive()) return null;
        var cmd = handle.get().info().command().orElse("");
        // qemu: the macOS-role CI job's stand-in for the launcher (appliance/test-macos-role.sh)
        return cmd.contains(LAUNCHER) || cmd.contains("qemu") ? cmd : null;
    }

    /**
     * A launcher that still runs the VM though its pid file is gone or names another process
     * (#2031): an isx from before the launcher, still running after the upgrade (an open TUI, an
     * {@code isx mcp} session), takes an {@code isx-vm} pid for a stale one and removes the pid
     * file and the vsock sockets. Taken for "not running", the next start would put a second VM
     * on the same disks. The control socket, which that isx never removes, names the launcher's
     * pid, so it is recorded again and the VM counts as running: a restart then stops it and
     * brings the sockets back. Costs nothing when no control socket exists.
     */
    static boolean adoptRunningLauncher() {
        var control = Environment.vmControlSocket();
        if (!Files.exists(control)) return false;
        // A launcher that is stopping still holds the disks until it exits, so it counts too.
        var launcher = VmControl.state(control).map(VmControl.State::pid)
                .or(() -> launcherServing(control));
        if (launcher.isEmpty()) {
            // No launcher found, and nothing listens on the socket at all (a refused connect, not
            // a slow answer): a launcher that exited leaves it behind. Removed, or with no pid file
            // left to clean up every later command would list this user's processes again.
            if (nothingListensOn(control)) {
                HostFile.delete(control).insideOwnDirectory().quietly();
            }
            return false;
        }
        if (!isVmProcess(launcher.get())) return false;
        try {
            writePid(Environment.vmPidFile(), launcher.get());
        } catch (IOException e) {
            return false;
        }
        return true;
    }

    private static boolean nothingListensOn(Path socket) {
        try (var ch = java.nio.channels.SocketChannel.open(java.net.StandardProtocolFamily.UNIX)) {
            ch.connect(java.net.UnixDomainSocketAddress.of(socket));
            return false;
        } catch (java.net.ConnectException refused) {
            return true;
        } catch (IOException other) {
            return false;
        }
    }

    /**
     * The launcher started with {@code control} as its control socket, found among this user's
     * processes, for a control socket that exists and did not answer: a launcher whose control
     * loop is busy still holds the disks, so its sockets must not be cleaned up as stale nor a
     * second VM started. Only on that path, so no listing of processes costs an ordinary command.
     */
    private static Optional<Long> launcherServing(Path control) {
        var wanted = control.toString();
        try (var processes = ProcessHandle.allProcesses()) {
            return processes
                    .filter(h -> h.info().command().map(c -> c.contains(LAUNCHER)).orElse(false))
                    .filter(h -> h.info().arguments().map(args -> java.util.Arrays.asList(args).contains(wanted)).orElse(false))
                    .map(ProcessHandle::pid)
                    .findFirst();
        }
    }

    /**
     * Whether the VM runs, by {@code vm.pid} or, failing that, by a hypervisor holding this user's
     * disks ({@link #adoptHypervisorOnDisks()}, which records its pid). For a command about to act
     * on the VM (a restart, a start): a VM whose pid file was lost is then stopped, not taken for
     * a stopped VM (#2031). Lists processes when the pid file
     * does not name the VM, so never on the path of a running VM.
     */
    public static boolean runningOrAdopted() {
        if (isRunning()) return true;
        var holders = DiskHolders.find();
        if (adopt(holders.launcher()).isPresent()) return true;
        refuseBeside(holders.vfkit());
        return false;
    }

    /**
     * A launcher of this user whose arguments name this state directory's root disk: the VM,
     * whatever vm.pid says (#2031). The pid file can be lost while the launcher runs on (an older
     * isx still open, a crash, a cleaned state directory),
     * and the pid file is all {@link #isRunning()} reads. Recorded as the VM's pid when found, and
     * not reported when that record fails, so the next {@link #isRunning()} agrees. Lists this
     * user's processes, so it runs only before a launch and when vm.pid names no VM, never when
     * vm.pid is right.
     */
    static Optional<Long> adoptHypervisorOnDisks() {
        return adopt(DiskHolders.find().launcher());
    }

    /** Records {@code found} as the VM's pid, and reports it only when that record was written. */
    private static Optional<Long> adopt(Optional<Long> found) {
        if (found.isEmpty()) return found;
        try {
            writePid(Environment.vmPidFile(), found.get());
        } catch (IOException e) {
            return Optional.empty();
        }
        return found;
    }

    /**
     * The processes of this user whose arguments name this state directory's root disk, from one
     * listing: an {@code isx-vm} by its {@code --disk <path>}, and a vfkit by its
     * {@code virtio-blk,path=<path>[,...]}. Such a vfkit runs a VM isx 0.5.3 or earlier started,
     * still up because the Mac has not rebooted nor run {@code isx vm restart} since (#2378). isx
     * neither adopts nor stops it; it only refuses to act on the disks beside it.
     */
    record DiskHolders(Optional<Long> launcher, Optional<Long> vfkit) {
        static DiskHolders find() {
            var disk = Environment.vmDiskImage().toString();
            var vfkitArg = "virtio-blk,path=" + disk;
            Long launcher = null;
            Long vfkit = null;
            try (var processes = ProcessHandle.allProcesses()) {
                for (var h : (Iterable<ProcessHandle>) processes::iterator) {
                    var cmd = h.info().command().orElse("");
                    boolean isLauncher = cmd.contains(LAUNCHER);
                    if (!isLauncher && !cmd.contains("vfkit")) continue;
                    var args = h.info().arguments().orElse(new String[0]);
                    if (isLauncher && launcher == null && java.util.Arrays.asList(args).contains(disk)) {
                        launcher = h.pid();
                    } else if (!isLauncher && vfkit == null && java.util.Arrays.stream(args)
                            .anyMatch(a -> a.equals(vfkitArg) || a.startsWith(vfkitArg + ","))) {
                        vfkit = h.pid();
                    }
                    if (launcher != null && vfkit != null) break;
                }
            }
            return new DiskHolders(Optional.ofNullable(launcher), Optional.ofNullable(vfkit));
        }
    }

    /**
     * Throws when a vfkit VM runs on these disks ({@link DiskHolders}): no start, stop or disk
     * change may act beside it, and each asks {@link #runningOrAdopted()} first.
     */
    private static void refuseBeside(Optional<Long> vfkit) {
        if (vfkit.isEmpty()) return;
        throw new VmException("A VM an older isx started (vfkit, pid=" + vfkit.get() + ") still runs on these disks,"
                + " so isx does not start, stop or change the VM beside it."
                + "\nReboot this Mac, or stop that VM with the previous isx release ('isx vm stop'), then run this again.");
    }

    static long readPid() {
        try {
            return Long.parseLong(Files.readString(Environment.vmPidFile()).strip());
        } catch (IOException | NumberFormatException e) {
            return -1;
        }
    }

    public static boolean start() {
        try (var ignored = acquireVmLock()) {
            var result = startLocked();
            if (result == StartResult.FAILED) return false;
            if (result == StartResult.ALREADY_RUNNING) return true;
            return awaitReady();
        } catch (VmException e) {
            BuildOutput.error(lines(e.getMessage()));
            return false;
        }
    }

    private enum StartResult { LAUNCHED, ALREADY_RUNNING, FAILED }

    private static StartResult startLocked() {
        return startLocked(false);
    }

    /**
     * @param proxyChecked   the caller already restarted a drifted proxy for this start (a restart,
     *                       before its stop), so its {@code /health} is not asked twice
     */
    private static StartResult startLocked(boolean proxyChecked) {
        requireMacOs();
        if (isRunning()) {
            BuildOutput.note(format("VM already running (pid=%s).", line(readPid())));
            return StartResult.ALREADY_RUNNING;
        }
        // The last guard before a launch: a hypervisor still running on this user's disks, which
        // vm.pid does not name (removed, or naming another process), is the VM. Starting a second
        // one on the same images would corrupt them.
        var holders = DiskHolders.find();
        var holder = adopt(holders.launcher());
        if (holder.isPresent()) {
            var hypervisor = runningLauncher(holder.get());
            BuildOutput.warn(format("The VM is already running (pid=%s%s), though isx had lost track of it; it was not started a second time.",
                            number(holder.get()), hypervisor == null ? literal("") : format(", %s", line(hypervisor))),
                    "Run 'isx vm restart' if Incus does not answer.");
            return StartResult.ALREADY_RUNNING;
        }
        refuseBeside(holders.vfkit());
        try {
            checkArtifacts();
            ensureDisk();
            ensureDataDisk();
            ensureSwap();
        } catch (VmException e) {
            BuildOutput.error(lines(e.getMessage()));
            return StartResult.FAILED;
        }

        Path launcher;
        try {
            launcher = findLauncher();
        } catch (VmException e) {
            BuildOutput.error(lines(e.getMessage()));
            return StartResult.FAILED;
        }
        var nosync = launcherNosync(launcher);
        boolean swapNosync = nosync == Nosync.READ;
        if (nosync == Nosync.REFUSED) {
            BuildOutput.warn(format("%s is older than this isx, so the VM's swap disk is flushed to this Mac's disk like the others.", line(launcher)),
                    lines(launcherInstallText(launcher)), literal("Then run 'isx vm restart'."));
        }
        int cpus = detectCpus();
        int memoryMiB = configuredMemoryMiB();

        if (!Files.exists(Environment.vmLogFile())) {
            // The launcher shares the home read-only at the hypervisor, and the appliance mounts it
            // read-only too (rcS).
            BuildOutput.note("macOS may ask to allow access to your home folder and the");
            BuildOutput.note("local network. Both are safe to approve.");
            BuildOutput.note("The VM mounts your home folder read-only to share folders");
            BuildOutput.note("you choose later. Instances see only those folders,");
            BuildOutput.note("never your whole home folder.");
            BuildOutput.note("Local network access connects instances to the network.");
        }

        // Every start, the automatic one included: an older isx's proxy still running would take
        // the booting VM's sockets for stale ones and remove them (#2552).
        if (!proxyChecked) dev.incusspawn.proxy.ProxyHealthCheck.restartDriftedBeforeVmStart();

        BuildOutput.stepStart(format(cpus == 1 ? "Starting VM (%s CPU, %s memory)" : "Starting VM (%s CPUs, %s memory)",
                number(cpus), line(shownMiB(memoryMiB))));
        try {
            Files.createDirectories(Environment.vmStateDir());
            startLauncher(launcher, cpus, memoryMiB, swapNosync);
            return StartResult.LAUNCHED;
        } catch (Exception e) {
            BuildOutput.stepFail(format("Failed to start VM: %s", lines(e.getMessage())));
            return StartResult.FAILED;
        }
    }

    private static boolean awaitReady() {
        BuildOutput.stepStart("Waiting for Incus");
        if (waitUntilReady(60)) {
            BuildOutput.stepDone();
            return true;
        }
        BuildOutput.stepFail("Incus daemon did not become reachable within 60s.\nCheck 'isx vm console' for boot logs.");
        // The likeliest cause a person can act on, after the step it explains (#2555)
        VmDisk.warnIfFull(VmDisk.read());
        return false;
    }

    /**
     * Restart the VM, applying any pending appliance disk update via {@link #ensureDisk()}.
     */
    public static boolean restart() {
        try (var ignored = acquireVmLock()) {
            boolean proxyChecked = false;
            if (!runningOrAdopted()) {
                BuildOutput.note("VM not running — starting.");
            } else {
                // Before the stop: a VM stopped for a launcher that is not installed stays down (#2552).
                findLauncher();
                downloadPendingAppliance();
                // Last, once nothing can stop the restart: it cuts the instances' connections.
                dev.incusspawn.proxy.ProxyHealthCheck.restartDriftedBeforeVmStart();
                proxyChecked = true;
                stopLocked();
            }
            if (startLocked(proxyChecked) != StartResult.LAUNCHED) return false;
            return awaitReady();
        } catch (VmException e) {
            BuildOutput.error(lines(e.getMessage()));
            return false;
        }
    }

    /**
     * The appliance a restart is about to boot, downloaded while the old VM still runs (#2552):
     * the kernel and disk image of a new release are two downloads, and a stop that came first
     * left the VM down for both, and down for good when one failed. A failed download fails the
     * restart before the stop; the running VM boots from memory, so replacing its files is safe.
     */
    private static void downloadPendingAppliance() {
        if (!Files.exists(Environment.vmDiskImage()) || diskIsCurrent(applianceVersion(), readVersionFile())) return;
        try {
            downloadArtifacts();
        } catch (IOException e) {
            throw new VmException("Could not download appliance " + applianceVersion() + ": " + e.getMessage()
                    + "\nThe VM was not stopped. Run 'isx vm restart' again once github.com can be reached."
                    + "\nMeanwhile 'isx vm stop' then 'isx vm start' boots the current appliance again.", e);
        }
    }

    /**
     * How a stop ended. {@code SIGNALLED} means the guest did not shut down when asked and the
     * hypervisor was killed: its disks were cut off mid-flight, may need recovery on the next
     * boot, and can have lost the last few minutes of writes (#881). That is every stop of an
     * appliance whose agent has no {@code shutdown} verb.
     */
    public enum StopResult { NOT_RUNNING, SHUT_DOWN, SIGNALLED, FAILED }

    public static StopResult stop() {
        return stop(true);
    }

    /** {@link #stop()} for a caller about to delete the VM's disks, which has no use for the warning. */
    public static StopResult stopToDelete() {
        return stop(false);
    }

    private static StopResult stop(boolean disksKept) {
        try (var ignored = acquireVmLock()) {
            return stopLocked(disksKept);
        } catch (VmException e) {
            BuildOutput.error(lines(e.getMessage()));
            return StopResult.FAILED;
        }
    }

    private static StopResult stopLocked() {
        return stopLocked(true);
    }

    /**
     * @param disksKept ask the guest to shut down first and warn, on {@code SIGNALLED}, that the
     *                  disks cut off may need recovery; false for disks that are deleted next
     */
    private static StopResult stopLocked(boolean disksKept) {
        // runningOrAdopted: a stop and every disk change after it must see a VM vm.pid lost.
        if (!runningOrAdopted()) {
            BuildOutput.note("VM not running.");
            cleanupStaleFiles();
            return StopResult.NOT_RUNNING;
        }
        long pid = readPid();
        var handle = ProcessHandle.of(pid);
        if (handle.isEmpty()) {
            BuildOutput.note("VM not running.");
            cleanupStaleFiles();
            return StopResult.NOT_RUNNING;
        }

        BuildOutput.stepStart("Shutting down VM");

        // Ask the guest itself first (#881): the agent runs poweroff, so BusyBox init runs rcK,
        // which stops Incus and its instances and syncs the disks before the guest powers off
        // and the hypervisor exits. An appliance from before the verb answers "unknown verb".
        // Disks about to be deleted need none of that.
        boolean guestAgreed = disksKept && VmAgentClient.shutdown();
        if (guestAgreed) {
            awaitExit(handle.get(), guestShutdownWait);
        }

        // A guest that is still running is stopped by the launcher, which cuts its disks off as
        // a power cut would: asked on its control socket, or with SIGTERM, which it takes the same way.
        boolean signalled = handle.get().isAlive();
        if (signalled) {
            // Only the launcher this pid is: one answering beside it is another machine, which a
            // stop of this VM must not cut off. One already stopping its machine is given the same
            // time to finish before it is signalled.
            var control = Environment.vmControlSocket();
            var launcher = VmControl.state(control).filter(l -> l.pid() == pid);
            if (launcher.isPresent() && (launcher.get().stopping() || VmControl.stop(control))) {
                awaitExit(handle.get(), Duration.ofSeconds(5));
            }
            if (handle.get().isAlive()) {
                handle.get().destroy();
                awaitExit(handle.get(), Duration.ofSeconds(1));
            }
        }

        // SIGKILL
        if (handle.get().isAlive()) {
            handle.get().destroyForcibly();
        }

        // destroyForcibly() only sends SIGKILL; it does not wait for the process to actually
        // release the vsock socket files and disk images. A caller that starts a new VM right
        // after (restart()) would otherwise race that teardown, which fails the new launcher almost
        // immediately with no diagnostic (see resetDataDisk(), which already had to work around
        // this). Throwing here -- rather than swallowing a timeout -- means every caller gets the
        // same protection restart() needs, instead of each having to re-check isAlive() itself.
        awaitExit(handle.get(), Duration.ofSeconds(10));
        if (handle.get().isAlive()) {
            BuildOutput.stepBreak();
            throw new VmException("VM process " + pid + " did not exit after SIGKILL.");
        }

        cleanupStaleFiles();
        VmAgentClient.clearVersionCache();
        BuildOutput.stepDone();
        if (!signalled) return StopResult.SHUT_DOWN;
        if (disksKept) {
            BuildOutput.warn(format("%s, so the VM was stopped with signals; writes of its last few minutes may be lost,"
                    + " and its disks may need recovery on the next boot (#881).", guestAgreed
                    ? format("The guest did not finish shutting down within %s s", number(guestShutdownWait.toSeconds()))
                    : literal("The guest could not be asked to shut down (its appliance predates the agent's"
                            + " 'shutdown', or the agent did not answer)")));
        }
        return StopResult.SIGNALLED;
    }

    /**
     * How long a guest that agreed to shut down gets before it is signalled. {@code rcK} gives
     * the instances 10 s to stop ({@code incus admin shutdown --timeout 10}) and init then takes
     * a few more to end what is left; measured on a Mac, a guest with two running containers is
     * gone in 4-5 s. Kept under the 60 s {@code uninstall.sh} allows a whole stop. Not final:
     * tests shorten it.
     */
    static Duration guestShutdownWait = Duration.ofSeconds(30);

    private static void awaitExit(ProcessHandle process, Duration wait) {
        try {
            process.onExit().get(wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception stillRunning) {
            // ExecutionException/TimeoutException/CancellationException: the caller looks at
            // isAlive(), which is what decides
        }
    }

    public static String status() {
        return state().render();
    }

    /**
     * What {@code isx vm status} reports, read once, for its text ({@link #render}) and the fields
     * of its {@code --format=plain|json}. A fact that is not known is {@code null}, or -1 for a
     * number; a VM that is not running knows none. {@code launcherInstalled} is the installed
     * {@code isx-vm} a restart would start in place of the running one, {@code null} when it is
     * the same binary or that is not known. {@code memoryMiB} is what the running VM has, and
     * {@code configuredMemoryMiB} what its next start gives it, known for a stopped VM too.
     */
    public record State(boolean running, long pid, String launcher, String controlSocket, String log,
                        String appliance, String applianceInstalled, int vsockConnections,
                        String launcherInstalled, int memoryMiB, int configuredMemoryMiB) {

        static State notRunning(int configuredMemoryMiB) {
            return new State(false, -1, null, null, null, null, null, -1, null, -1, configuredMemoryMiB);
        }

        public String render() {
            if (!running) return "VM not running";
            var sb = new StringBuilder();
            sb.append("VM running (pid=").append(pid).append(")");
            if (launcher != null) {
                sb.append("\n  Launcher: ").append(launcher);
                if (launcherInstalled != null) {
                    sb.append("  (not the installed one — 'isx vm restart' starts the installed one)");
                }
            }
            sb.append("\n  Log: ").append(log);
            if (appliance != null) {
                sb.append("\n  Appliance: ").append(appliance);
                if (applianceInstalled != null) {
                    sb.append("  (installed: ").append(applianceInstalled)
                            .append(" — restart to apply)");
                }
            }
            if (memoryMiB >= 0) {
                sb.append("\n  Memory: ").append(shownMiB(memoryMiB));
                if (memoryMiB != configuredMemoryMiB) {
                    sb.append("  (configured: ").append(shownMiB(configuredMemoryMiB))
                            .append(" — 'isx vm restart' applies it and stops the running instances)");
                }
            }
            if (vsockConnections >= 0) {
                sb.append("\n  vsock forwarder connections: ").append(vsockConnections);
                if (vsockConnections > VSOCK_CONN_WARN_THRESHOLD) {
                    sb.append("  ⚠ high — the in-VM forwarder may be leaking streams; 'isx vm restart' clears them");
                }
            }
            return sb.toString();
        }
    }

    public static State state() {
        var vm = runningVm();
        if (vm == null) {
            // A pid file runningVm() left is a vfkit VM's, which the release that started it stops by.
            if (!Files.exists(Environment.vmPidFile())) cleanupStaleFiles();
            return State.notRunning(configuredMemoryMiB());
        }
        long pid = vm.pid();
        var launcher = vm.launcher();
        var control = Environment.vmControlSocket();
        var appliance = runningApplianceVersion();
        var skew = applianceSkew(appliance);
        var launcherSkew = launcherCheck(vm, VmManager::installedLauncher).skew();
        return new State(true, pid, launcher, Files.exists(control) ? control.toString() : null,
                Environment.vmLogFile().toString(), appliance,
                skew == null ? null : skew.installed(), vsockForwarderConnectionCount(),
                launcherSkew == null ? null : launcherSkew.installed(),
                runningMemoryMiB(pid), configuredMemoryMiB());
    }

    /**
     * Which program runs the VM: {@code isx-vm}; null when it cannot be read.
     */
    static String runningLauncher(long pid) {
        return launcherOf(ProcessHandle.of(pid).flatMap(h -> h.info().command()).orElse(""));
    }

    /** {@link #runningLauncher} for a process command already read. */
    static String launcherOf(String cmd) {
        if (cmd.contains(LAUNCHER)) return LAUNCHER;
        return null;
    }

    // Above this many held vsock connections, the appliance's forwarder is
    // likely leaking streams (it does not reap connections whose close never
    // propagates across the vsock boundary), which degrades new-connection latency.
    public static final int VSOCK_CONN_WARN_THRESHOLD = 64;

    /**
     * The connections the launcher's relay holds on the Incus socket, as the relay itself counts
     * them on its control socket (macOS only). Each is one host connection and one in-guest
     * forwarder connection; a steadily climbing count is the signature of the forwarder leak. Returns
     * -1 if the count can't be read (non-macOS, or no launcher answering).
     */
    public static int vsockForwarderConnectionCount() {
        var control = Environment.vmControlSocket();
        if (!Platform.isMacOS() || !Files.exists(control)) return -1;
        return VmControl.held(control, INCUS_VSOCK_PORT).orElse(-1);
    }

    /**
     * The pause between two checks of {@link #waitUntilReady(int)}. A person waits for up to all of
     * it after the VM is ready (#3747, design/instances.md "Post-launch readiness").
     */
    private static final long READY_POLL_INTERVAL_MS = 100;

    /**
     * Wait for the Incus daemon inside the VM to become reachable.
     *
     * Bounded by a wall-clock deadline, not an iteration count: each isReachable()
     * probe can take up to the connect watchdog (seconds) when the vsock is stalled,
     * so a count-based loop would silently overrun its "maxWaitSeconds" budget several
     * fold in exactly the degraded state we need to bound.
     */
    public static boolean waitUntilReady(int maxWaitSeconds) {
        return waitUntilReady(maxWaitSeconds, IncusClient::isReachable);
    }

    /** Testable core of {@link #waitUntilReady(int)}: {@code reachable} is one check. */
    static boolean waitUntilReady(int maxWaitSeconds, BooleanSupplier reachable) {
        long deadline = System.nanoTime() + maxWaitSeconds * 1_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (reachable.getAsBoolean()) return true;
            try { Thread.sleep(READY_POLL_INTERVAL_MS); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    // Recovery budget for a VM that is up but whose Incus tunnel is not answering. The primary
    // recovery is the agent-driven forwarder restart (~1 s); the grace and backstop are short
    // bounded probes around it. This is deliberately NOT sized to outwait the forwarder's own
    // inactivity backstop (`isx-start-vsock-forwarder`): if the agent cannot restart the
    // forwarder and it does not clear within the budget, we give up so the caller can surface an actionable error rather than
    // blocking the command for minutes.
    private static final int REACHABILITY_GRACE_SECONDS = 10;
    private static final int FORWARDER_RECOVERY_WAIT_SECONDS = 15;
    private static final int REACHABILITY_BACKSTOP_SECONDS = 30;

    /**
     * Recover reachability when the VM is running but the Incus tunnel is not answering.
     *
     * Almost always this means the vsock forwarder is wedged with leaked connections: a tunnel
     * that does not propagate connection close (vfkit's did not) leaves stranded streams that pin host-side fds
     * and degrade new-connection latency until the forwarder's own inactivity
     * backstop reaps them. Rather than block a command for that long, we give a brief transient a
     * chance to clear, then proactively restart the forwarder via the control agent — an
     * independent vsock port that answers even when the Incus tunnel is wedged, so recovery is
     * ~1 s. Restarting drops every isx process's connections. In a wedged tunnel those are already
     * stalled, but in a VM short of memory they are slow and still served, so the forwarder is left
     * alone there (#3562).
     *
     * <p>Before attempting a forwarder restart, the recovery path now checks which tunnel layer is
     * wedged (see {@link LeakLayer}). A host-side (launcher) wedge cannot be fixed by restarting the
     * guest forwarder — the recovery skips the restart and fails fast with an actionable message.
     */
    private static boolean recoverReachability() {
        return recoverReachability(VmManager::waitUntilReady, VmAgentClient::restartForwarder,
                VmManager::detectLeakLayer, VmDisk::read, VmManager::loadUnlessWedged);
    }

    static boolean recoverReachability(IntPredicate waitUntilReady, BooleanSupplier restartForwarder,
                                       Supplier<Optional<LeakLayer>> detectLayer) {
        return recoverReachability(waitUntilReady, restartForwarder, detectLayer, Optional::empty, Optional::empty);
    }

    /**
     * Testable core of {@link #recoverReachability()}. {@code waitUntilReady} probes reachability
     * for a given number of seconds; {@code restartForwarder} asks the control agent to restart the
     * forwarder and returns whether it confirmed; {@code detectLayer} identifies whether the wedge
     * is on the host (launcher) or guest (forwarder) side. Split out so the grace / restart / backstop
     * orchestration can be unit-tested without a live VM. {@code disk} is the data disk as the
     * agent reports it: a full one stops Incus, which no forwarder restart can bring back (#2555).
     * {@code load} is the VM's load, empty when a leak was counted or the launcher's Incus socket is
     * gone: a VM short of memory makes Incus slow, and restarting the forwarder would only cut the
     * connections still being served (#3562). It is asked before the layer, since an overloaded guest
     * accepts connections late, and a few the host alone holds then look like a launcher's leak.
     */
    static boolean recoverReachability(IntPredicate waitUntilReady, BooleanSupplier restartForwarder,
                                       Supplier<Optional<LeakLayer>> detectLayer, Supplier<Optional<VmDisk>> disk,
                                       Supplier<Optional<VmLoad>> load) {
        // A momentary blip (e.g. the daemon finishing a burst of work) may clear on its own.
        if (waitUntilReady.test(REACHABILITY_GRACE_SECONDS)) return true;

        // Incus cannot run on a full disk: say so and what brings it back, rather than wait on a remedy that cannot
        if (VmDisk.warnIfFull(disk.get())) return false;

        var overloaded = load.get().filter(VmLoad::explainsSlowIncus);
        if (overloaded.isPresent()) {
            var explained = overloaded.get().explanation();
            BuildOutput.warn(lines(explained.getFirst()),
                    explained.stream().skip(1).map(TerminalText::lines).toArray(TerminalText[]::new));
            return waitUntilReady.test(REACHABILITY_BACKSTOP_SECONDS);
        }

        // Determine which layer is wedged before attempting the wrong remedy.
        var layer = detectLayer.get();
        if (layer.isPresent() && layer.get() == LeakLayer.LAUNCHER) {
            BuildOutput.warn("The VM's launcher on this host has stopped passing connections to Incus, and restarting the forwarder in the VM cannot fix that.",
                    "Run 'isx vm restart' to reach Incus again.");
            return false;
        }

        // Forwarder-layer issue or unknown layer: restart the wedged forwarder in place.
        if (restartForwarder.getAsBoolean()) {
            BuildOutput.step("Restarted the vsock forwarder.");
            BuildOutput.stepStart("Waiting for Incus");
            if (waitUntilReady.test(FORWARDER_RECOVERY_WAIT_SECONDS)) {
                BuildOutput.stepDone();
                return true;
            }
            BuildOutput.stepBreak();
        } else {
            BuildOutput.warn("The VM's control agent did not confirm that it restarted the forwarder.");
        }

        // Bounded final probe; if this fails, ensureRunning() returns false and the caller surfaces
        // an actionable connection error (rather than blocking for the forwarder's ~180 s self-heal).
        return waitUntilReady.test(REACHABILITY_BACKSTOP_SECONDS);
    }

    /**
     * Auto-start hook: ensure VM is running and Incus is reachable.
     * Holds the VM lifecycle lock for the full check-then-start window so a concurrent
     * restart cannot race between the isRunning() check and the start attempt.
     */
    public static boolean ensureRunning() {
        try (var ignored = acquireVmLock()) {
            return ensureRunningLocked();
        } catch (VmException e) {
            BuildOutput.error(lines(e.getMessage()));
            return false;
        }
    }

    private static boolean ensureRunningLocked() {
        var vm = runningVm();
        if (vm != null) {
            if (IncusClient.isReachable()) {
                // The pid and process just read: the launcher's check reads neither again.
                warnIfRestartWouldUpdate(vm);
                return true;
            }
            // A step: a blip usually clears within the grace period, and the failures after it warn
            BuildOutput.step("VM is running but Incus is not reachable, attempting recovery");
            return recoverReachability();
        }

        // The same start and wait as 'isx vm start', under a header of its own, a download first
        try (var ignored = BuildOutput.header("Starting isx's Linux VM", null)) {
            if (!Files.exists(Environment.applianceKernel())
                    || (!Files.exists(Environment.applianceDiskImage())
                        && !Files.exists(Environment.vmDiskImage()))) {
                BuildOutput.step("Downloading the Linux VM");
                try {
                    downloadArtifacts();
                } catch (IOException e) {
                    BuildOutput.error(format("Failed to download the Linux VM: %s", lines(e.getMessage())));
                    return false;
                }
            }

            if (startLocked() == StartResult.FAILED) return false;
            return awaitReady();
        }
    }

    private static final long SKEW_WARN_INTERVAL_MS = 60_000;

    /**
     * The version of the appliance actually running in the VM. Prefers the live agent response
     * ({@code /etc/isx-version}); falls back to the host-side {@code disk.version} file.
     */
    public static String runningApplianceVersion() {
        var agentVer = VmAgentClient.applianceVersion();
        if (agentVer.isPresent()) return agentVer.get();
        var diskVer = readVersionFile();
        return diskVer.isEmpty() ? null : diskVer;
    }

    /**
     * Something installed that the running VM does not use yet, and that restarting it would: the
     * appliance, or the launcher. Every "restart the VM" hint is one, from {@link #restartReasons}.
     */
    public sealed interface RestartReason permits ApplianceSkew, LauncherSkew {
        /** The hint, with the command that clears it. */
        String message();

        /** The same hint, short enough for the TUI's header row. */
        String banner();
    }

    /** The running appliance differs from the installed one, and restarting the VM would apply it. */
    public record ApplianceSkew(String running, String installed) implements RestartReason {
        public String message() {
            return "VM is running appliance " + running + "; " + installed
                    + " is installed — run 'isx vm restart' to apply it.";
        }

        public String banner() {
            return "Appliance " + running + ": restart VM for " + installed;
        }

        static final String WARNED_MARKER = ".appliance-skew-warned";
    }

    /**
     * The running launcher was started from another {@code isx-vm} than the one installed now:
     * an upgrade replaced it, and the old one runs the VM until the VM restarts. {@code running}
     * and {@code installed} are the two binaries' real paths, the same path when it was rebuilt
     * in place.
     */
    public record LauncherSkew(String running, String installed) implements RestartReason {
        public String message() {
            return "The VM runs another " + LAUNCHER + " launcher than the one installed;"
                    + " run 'isx vm restart' to use the installed one.";
        }

        public String banner() {
            return "Restart VM to use the installed " + LAUNCHER;
        }

        static final String WARNED_MARKER = ".launcher-skew-warned";
    }

    /**
     * Every reason to restart the VM, the appliance's first; empty when a restart would change
     * nothing that is known. Every "restart the VM" hint goes through here.
     */
    public static List<RestartReason> restartReasons() {
        var reasons = new ArrayList<RestartReason>();
        var appliance = applianceSkew();
        if (appliance != null) reasons.add(appliance);
        var launcher = launcherSkew();
        if (launcher != null) reasons.add(launcher);
        return reasons;
    }

    /**
     * The TUI header's one line for {@code reasons}, every reason in it, or {@code null} when
     * there is none: a header that showed only the first would hide a launcher update behind an
     * appliance one. Each form is about as long as the appliance's banner alone, which fits the
     * header beside the storage gauge at 120 columns; {@code MainScreen} falls back to a bare
     * "Restart VM" where even that does not fit.
     */
    public static String restartBanner(List<RestartReason> reasons) {
        if (reasons.isEmpty()) return null;
        if (reasons.size() == 1) return reasons.getFirst().banner();
        var installed = reasons.stream().map(r -> r instanceof ApplianceSkew a ? "appliance " + a.installed() : LAUNCHER)
                .toList();
        return "Restart VM for " + String.join(" and ", installed);
    }

    /**
     * The skew between the running appliance and the installed one, or {@code null} when there
     * is none a restart would clear. One of the {@link #restartReasons}.
     */
    public static ApplianceSkew applianceSkew() {
        var installed = applianceVersion();
        var diskVersion = readVersionFile();
        // When disk.version already matches the installed release, a restart boots the same disk
        // regardless of what the live agent reports — skip the vsock round trip entirely.
        if (diskIsCurrent(installed, diskVersion)) return null;
        var running = runningApplianceVersion();
        if (running == null || running.equals(installed)) return null;
        return new ApplianceSkew(running, installed);
    }

    /**
     * {@link #applianceSkew()} for a caller that already read {@link #runningApplianceVersion()}
     * and also shows it: asking the agent twice costs a round trip, and the two answers can differ.
     */
    public static ApplianceSkew applianceSkew(String running) {
        if (running == null) return null;
        var installed = applianceVersion();
        if (running.equals(installed)) return null;
        return applianceSkew(running, installed, readVersionFile());
    }

    /**
     * A restart boots whatever {@link #ensureDisk()} leaves in place, and it keeps the root disk
     * when {@code disk.version} already names the installed version. The running appliance can
     * still report something else: a locally built appliance embeds the project version
     * ({@code 0.0.0-SNAPSHOT}) while a dev CLI stamps the disk with the latest release. Restarting
     * then boots the same disk, so only a differing stamp is skew worth reporting.
     */
    static ApplianceSkew applianceSkew(String running, String installed, String diskVersion) {
        if (running.equals(installed) || diskIsCurrent(installed, diskVersion)) return null;
        return new ApplianceSkew(running, installed);
    }

    /** Whether {@link #ensureDisk()} keeps a root disk stamped {@code diskVersion}. */
    private static boolean diskIsCurrent(String installed, String diskVersion) {
        return installed.equals(diskVersion);
    }

    private static final String NO_RECORD =
            "isx has no record of the VM's launcher: an isx that writes none started it, or its record could not be written";

    /** What {@link #launcherCheck()} knows: the VM runs the installed launcher, another one, or it cannot tell. */
    public enum LauncherState { CURRENT, CHANGED, UNKNOWN }

    /**
     * The answer of {@link #launcherCheck()}: {@code skew} is set for {@link LauncherState#CHANGED},
     * and {@code why} says, for {@link LauncherState#UNKNOWN}, what isx could not read.
     */
    public record LauncherCheck(LauncherState state, LauncherSkew skew, String why) {
        static final LauncherCheck CURRENT = new LauncherCheck(LauncherState.CURRENT, null, null);

        public static LauncherCheck unknown(String why) {
            return new LauncherCheck(LauncherState.UNKNOWN, null, why);
        }
    }

    /** The launcher's {@link LauncherSkew}, or {@code null} when there is none or it is not known. */
    public static LauncherSkew launcherSkew() {
        return launcherCheck().skew();
    }

    /**
     * Whether the running VM's launcher is the installed {@code isx-vm}. Not known when the VM is
     * not running, was started by an isx that wrote no record (the record then names another launch's pid, or none), or no
     * {@code isx-vm} is installed or readable. File reads
     * alone, with no Incus request and no process started; a hash only when an install touched
     * the binary.
     */
    public static LauncherCheck launcherCheck() {
        long pid = readPid();
        return launcherCheck(new RunningVm(pid, runningLauncher(pid)), VmManager::installedLauncher);
    }

    /** {@link #findLauncher}, or {@code null} when no {@code isx-vm} is installed. */
    private static Path installedLauncher() {
        try {
            return findLauncher();
        } catch (VmException e) {
            return null;
        }
    }

    /**
     * {@link #launcherCheck()} for a caller that already read the running {@code vm}, so neither
     * {@code vm.pid} nor its process is read twice; {@code installed} finds the installed
     * launcher, {@code null} for none, and is asked only once the record names this VM's launch.
     */
    static LauncherCheck launcherCheck(RunningVm vm, java.util.function.Supplier<Path> installed) {
        long pid = vm.pid();
        var hypervisor = vm.launcher();
        var record = Environment.vmLauncherRecord();
        if (!LAUNCHER.equals(hypervisor)) return LauncherCheck.unknown("isx could not read the VM's process");
        return launcherCheck(record, pid, installed);
    }

    /**
     * Compares the launcher {@code record} names with {@code installed}, when the record is the
     * launch of the VM whose launcher is {@code pid}: a record left by another launch, which an
     * isx that writes none did not replace, says nothing of this one. The same real path, size
     * and modification time is the same binary, with no read of its bytes. Otherwise its content
     * decides: {@code install.sh} copies an unchanged build into place with a new modification
     * time, and two installs of one release have the same bytes at two paths. When the bytes
     * match at the recorded path, the record is rewritten with its new attributes, so the next
     * check is cheap again, unless it changed or went away meanwhile (a start, or a stop).
     */
    static LauncherCheck launcherCheck(Path record, long pid, Path installed) {
        return launcherCheck(record, pid, () -> installed);
    }

    private static LauncherCheck launcherCheck(Path record, long pid, java.util.function.Supplier<Path> find) {
        String text;
        try {
            var read = HostFile.readStringIfPresent(record);
            if (read.isEmpty()) {
                return LauncherCheck.unknown(NO_RECORD);
            }
            text = read.get();
        } catch (IOException e) {
            return LauncherCheck.unknown("isx could not read " + record);
        }
        var launch = LaunchRecord.parse(text);
        if (launch == null) return LauncherCheck.unknown(record + " is not one isx wrote");
        if (launch.pid() != pid) {
            return LauncherCheck.unknown("the VM was started by an isx that did not record its launcher");
        }
        var recorded = launch.launcher();
        var installed = find.get();
        if (installed == null) return LauncherCheck.unknown("no " + LAUNCHER + " is installed");
        LauncherIdentity current;
        try {
            current = LauncherIdentity.attributes(installed);
            if (launch.knows(current)) return LauncherCheck.CURRENT;
            if (current.size() == recorded.size()) {
                current = current.withDigest(LauncherIdentity.digest(Path.of(current.path())));
                if (current.digest().equals(recorded.digest())) {
                    // At the recorded path, its new attributes; at another, the same build
                    // installed twice, remembered beside it, so the record keeps naming the
                    // binary the VM runs and neither install hashes again.
                    refreshRecord(record, text, current.path().equals(recorded.path())
                            ? new LaunchRecord(pid, current, launch.sameBytes())
                            : launch.withSameBytes(current.withDigest("")));
                    return LauncherCheck.CURRENT;
                }
            }
        } catch (IOException e) {
            return LauncherCheck.unknown("isx could not read " + installed);
        }
        return new LauncherCheck(LauncherState.CHANGED, new LauncherSkew(recorded.path(), current.path()), null);
    }

    /**
     * What identifies an {@code isx-vm} binary across an upgrade: its real path, size and
     * modification time, which say cheaply that it did not change, and the SHA-256 of its bytes,
     * which says whether it did.
     */
    record LauncherIdentity(String path, long size, long modifiedMillis, String digest) {
        /** {@code launcher}'s identity with its bytes hashed. */
        static LauncherIdentity of(Path launcher) throws IOException {
            var attributes = attributes(launcher);
            return attributes.withDigest(digest(Path.of(attributes.path())));
        }

        /** {@code launcher}'s identity without its digest, which is empty. */
        static LauncherIdentity attributes(Path launcher) throws IOException {
            var real = launcher.toRealPath();
            var attributes = Files.readAttributes(real, java.nio.file.attribute.BasicFileAttributes.class);
            return new LauncherIdentity(real.toString(), attributes.size(), attributes.lastModifiedTime().toMillis(), "");
        }

        static String digest(Path file) throws IOException {
            try (var in = Files.newInputStream(file)) {
                var sha = java.security.MessageDigest.getInstance("SHA-256");
                var buffer = new byte[64 * 1024];
                for (int n; (n = in.read(buffer)) > 0; ) sha.update(buffer, 0, n);
                return java.util.HexFormat.of().formatHex(sha.digest());
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        LauncherIdentity withDigest(String digest) {
            return new LauncherIdentity(path, size, modifiedMillis, digest);
        }

        boolean sameAttributes(LauncherIdentity other) {
            return path.equals(other.path) && size == other.size && modifiedMillis == other.modifiedMillis;
        }

    }

    /**
     * What {@code vm.launcher} holds: the pid of the launcher a launch started, which ties the
     * record to that VM alone, and the binary it runs.
     */
    record LaunchRecord(long pid, LauncherIdentity launcher, List<LauncherIdentity> sameBytes) {
        /** At most this many other installs are remembered, the latest first. */
        static final int SAME_BYTES_KEPT = 4;

        LaunchRecord(long pid, LauncherIdentity launcher) {
            this(pid, launcher, List.of());
        }

        /**
         * Whether {@code installed}'s attributes are the launcher's, or those of another install
         * a check already found to hold its bytes, so the check needs no hash.
         */
        boolean knows(LauncherIdentity installed) {
            return installed.sameAttributes(launcher) || sameBytes.stream().anyMatch(installed::sameAttributes);
        }

        /** This record with {@code other}, at another path, remembered as holding the launcher's bytes. */
        LaunchRecord withSameBytes(LauncherIdentity other) {
            var kept = new ArrayList<LauncherIdentity>();
            kept.add(other);
            for (var known : sameBytes) {
                if (!known.path().equals(other.path()) && kept.size() < SAME_BYTES_KEPT) kept.add(known);
            }
            return new LaunchRecord(pid, launcher, List.copyOf(kept));
        }

        String serialize() {
            var sb = new StringBuilder().append(pid).append('\n').append(launcher.path()).append('\n')
                    .append(launcher.size()).append('\n').append(launcher.modifiedMillis()).append('\n')
                    .append(launcher.digest()).append('\n');
            // Size and time first: a path may hold a tab, and it is read as the rest of the line.
            for (var other : sameBytes) {
                sb.append(other.size()).append('\t').append(other.modifiedMillis()).append('\t').append(other.path()).append('\n');
            }
            return sb.toString();
        }

        /** The record {@link #serialize} wrote, or {@code null} for text it did not write. */
        static LaunchRecord parse(String text) {
            var lines = text.lines().toList();
            if (lines.size() < 5 || lines.get(1).isEmpty() || lines.get(4).length() != 64 || !text.endsWith("\n")) {
                return null;
            }
            try {
                var sameBytes = new ArrayList<LauncherIdentity>();
                for (var line : lines.subList(5, lines.size())) {
                    var fields = line.split("\t", 3);
                    if (fields.length != 3 || fields[2].isEmpty()) return null;
                    sameBytes.add(new LauncherIdentity(fields[2], Long.parseLong(fields[0]), Long.parseLong(fields[1]), ""));
                }
                return new LaunchRecord(Long.parseLong(lines.get(0)), new LauncherIdentity(lines.get(1),
                        Long.parseLong(lines.get(2)), Long.parseLong(lines.get(3)), lines.get(4)), List.copyOf(sameBytes));
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }

    /**
     * Records which binary the launch that just started, as {@code pid}, runs, in place of the
     * last record. A record that cannot be written is left absent: the launcher is then not
     * known, which gives no hint, never a wrong one.
     */
    static void recordLauncher(Path record, long pid, Path launcher) {
        recordLauncher(record, pid, launcherIdentity(launcher));
    }

    /** {@link #recordLauncher(Path, long, Path)} for an identity read before the launch; {@code null} leaves no record. */
    static void recordLauncher(Path record, long pid, LauncherIdentity identity) {
        if (identity == null) {
            HostFile.delete(record).insideOwnDirectory().quietly();
            return;
        }
        writeRecord(record, new LaunchRecord(pid, identity));
    }

    /** {@code launcher}'s identity with its bytes hashed, or {@code null} when it cannot be read. */
    private static LauncherIdentity launcherIdentity(Path launcher) {
        try {
            return LauncherIdentity.of(launcher);
        } catch (IOException e) {
            dev.incusspawn.ClientLog.debug("Could not read " + launcher + " to record it: " + e.getMessage());
            return null;
        }
    }

    private static void writeRecord(Path record, LaunchRecord launch) {
        try {
            // Replaced whole: two isx processes may refresh it at once. Remade when lost: a record
            // a power loss empties is not one isx wrote, so the launcher is then not known.
            HostFile.at(record).remadeWhenLost().notFollowingLinks().readable()
                    .replace(launch.serialize());
        } catch (IOException e) {
            dev.incusspawn.ClientLog.debug("Could not record " + LAUNCHER + " in " + record + ": " + e.getMessage());
        }
    }

    /**
     * Rewrites {@code record} with {@code launch} only while it still holds {@code read}: a stop
     * that removed it during the hash, or a start that replaced it, wins. What is left between
     * this read and the move is a window of one read, and a record it puts back names the
     * stopped launcher's pid, which no later VM's {@link #launcherCheck} takes as its own.
     */
    static void refreshRecord(Path record, String read, LaunchRecord launch) {
        try {
            if (!HostFile.readStringIfPresent(record).map(read::equals).orElse(false)) return;
        } catch (IOException unreadable) {
            return;
        }
        writeRecord(record, launch);
    }

    /** When this process last checked the launcher, for {@link #warnIfRestartWouldUpdate}. */
    private static volatile long launcherCheckedAt = Long.MIN_VALUE / 2;

    // Each kind's throttle is read before its check: the appliance's asks the guest's agent.
    private static void warnIfRestartWouldUpdate(RunningVm vm) {
        try {
            var applianceMarker = Environment.vmStateDir().resolve(ApplianceSkew.WARNED_MARKER);
            if (!isSkewWarningThrottled(applianceMarker)) {
                var skew = applianceSkew();
                if (skew != null) warnOfSkew(skew, applianceMarker);
            }
        } catch (Exception ignored) {
            // Best-effort; never block a command for a stale-version warning.
        }
        // Its own try: an appliance check that fails (the guest's agent not answering) must not
        // also skip the launcher's, which reads host files alone.
        try {
            // The launcher changes only with an install, which install.sh's check-version reports
            // at once: a process checks it once per interval, kept in memory so a current launcher
            // costs no write, and the marker, written only with a warning, quiets other processes.
            long now = System.currentTimeMillis();
            if (now - launcherCheckedAt >= SKEW_WARN_INTERVAL_MS) {
                launcherCheckedAt = now;
                var launcherMarker = Environment.vmStateDir().resolve(LauncherSkew.WARNED_MARKER);
                if (!isSkewWarningThrottled(launcherMarker)) {
                    var skew = launcherCheck(vm, VmManager::installedLauncher).skew();
                    if (skew != null) warnOfSkew(skew, launcherMarker);
                }
            }
        } catch (Exception ignored) {
            // Best-effort; never block a command for a stale-version warning.
        }
    }

    private static boolean isSkewWarningThrottled(Path marker) throws IOException {
        if (!Files.exists(marker)) return false;
        long age = System.currentTimeMillis() - Files.getLastModifiedTime(marker).toMillis();
        return age < SKEW_WARN_INTERVAL_MS;
    }

    /**
     * Report a reason to restart at most once per {@link #SKEW_WARN_INTERVAL_MS}, tracked by
     * {@code marker}. Through {@link Warnings}: bare {@code isx} runs this before its TUI opens,
     * and the TUI would draw over a line printed straight to stderr (#1154).
     */
    static void warnOfSkew(RestartReason skew, Path marker) throws IOException {
        if (isSkewWarningThrottled(marker)) return;
        Warnings.warn(lines(skew.message()));
        Files.createDirectories(marker.getParent());
        // Only its time is read, and a lost one costs one warning more
        HostFile.at(marker).remadeWhenLost().notFollowingLinks().ownerOnly().replace("");
    }

    /**
     * Records the launcher's pid, replaced whole so a reader never takes a half-written number for
     * another process. Not synced: a power loss that could lose it also ends the VM it names, and
     * a launcher still running is found again by its disks ({@link #adoptHypervisorOnDisks}).
     */
    static void writePid(Path pidFile, long pid) throws HostFile.Failure {
        HostFile.at(pidFile).remadeWhenLost().notFollowingLinks().ownerOnly().replace(String.valueOf(pid));
    }

    // --- Internal: the launcher ---

    /** The bundle's Info.plist: macOS takes the permission dialogs' text from it. */
    static final String APP_BUNDLE_PLIST = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" \
            "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            <plist version="1.0">
            <dict>
                <key>CFBundleIdentifier</key>
                <string>dev.incusspawn.vm</string>
                <key>CFBundleName</key>
                <string>incus-spawn VM</string>
                <key>CFBundleExecutable</key>
                <string>isx-vm</string>
                <key>NSLocalNetworkUsageDescription</key>
                <string>incus-spawn runs Linux containers inside a lightweight \
            virtual machine on your Mac. Local network access is required so \
            that containers can reach the network and communicate with the \
            host.</string>
                <key>NSHomeDirectoryUsageDescription</key>
                <string>incus-spawn runs Linux containers inside a lightweight \
            virtual machine on your Mac. Your home directory is mounted \
            read-only to enable host file sharing — no data is modified. \
            Agents run inside sandboxed containers, and each container only \
            receives access to the specific paths you explicitly configure \
            (such as a project directory or a build cache). Containers never \
            see your full home directory.</string>
            </dict>
            </plist>
            """;

    /**
     * Puts the launcher inside a macOS .app bundle, as a link to the installed binary. macOS uses
     * the bundle's Info.plist for permission dialog text (home folder access, local network),
     * giving users meaningful descriptions instead of a generic prompt.
     */
    static String ensureAppBundle(Path bundle, Path launcher) throws IOException {
        var macosDir = bundle.resolve("Contents/MacOS");
        var plistFile = bundle.resolve("Contents/Info.plist");
        var linkedBin = macosDir.resolve(LAUNCHER);
        var target = launcher.toRealPath();

        if (Files.isSymbolicLink(linkedBin) && Files.readSymbolicLink(linkedBin).equals(target)
                && Files.exists(plistFile) && Files.readString(plistFile).equals(APP_BUNDLE_PLIST)) {
            return linkedBin.toString();
        }
        // The links themselves, not their targets: a dangling link is not "exists" but still blocks the new link.
        HostFile.delete(linkedBin).under(bundle).ifPresent();

        Files.createDirectories(macosDir);
        // Compared with what this build writes before every launch, so one a crash emptied is written again
        HostFile.at(plistFile).remadeWhenLost().notFollowingLinks().readable().replace(APP_BUNDLE_PLIST);
        Files.createSymbolicLink(linkedBin, target);
        return linkedBin.toString();
    }

    private static void startLauncher(Path launcher, int cpus, int memoryMiB, boolean swapNosync) throws IOException {
        var cmd = launcherCommand(ensureAppBundle(Environment.vmAppBundle(), launcher), cpus, memoryMiB, swapNosync);

        // The launcher's own output goes to launcherLogFile(), never vmLogFile(): the launcher
        // opens that one itself, non-append, for the VM's console, and a second, append-mode
        // writer on the same file corrupts both (#971 review). Its own lines (a wake, the guest's
        // clock, a relay's complaint) and perl's, should the exec into it fail, go there.
        // Hashed before the launch: an install landing after it would otherwise be recorded as
        // the binary this VM runs, and its hint never shown.
        var identity = launcherIdentity(launcher);
        long pid = launchInOwnSession(cmd, LAUNCHER, Environment.launcherLogFile(), Environment.vmPidFile());
        // After vm.pid names the launcher: before, another isx reading no VM would clean the
        // record up with the stale files, and this VM would never be told apart (launcherCheck).
        recordLauncher(Environment.vmLauncherRecord(), pid, identity);
        dev.incusspawn.ClientLog.debug("Started " + LAUNCHER + " (pid=" + pid + ")");
        BuildOutput.stepDone(startedDetail(OwnSession.available()));
    }

    /**
     * The launcher's command line (launcher/Sources/IsxVmCore/VmSpec.swift reads it). The disks
     * are the guest's vda, vdb and vdc in this order; the home is shared read-only, at the
     * hypervisor; the control socket answers isx's questions and a stop. The swap disk is
     * {@code --disk-nosync} when {@code swapNosync}, for a launcher that reads it.
     */
    static List<String> launcherCommand(String launcherBin, int cpus, int memoryMiB, boolean swapNosync) {
        return new ArrayList<>(List.of(
                launcherBin,
                "--cpus", String.valueOf(cpus),
                "--memory", String.valueOf(memoryMiB),
                "--kernel", Environment.applianceKernel().toString(),
                "--cmdline", kernelCmdline(),
                "--disk", Environment.vmDiskImage().toString(),
                swapNosync ? "--disk-nosync" : "--disk", Environment.vmSwapImage().toString(),
                "--disk", Environment.vmDataImage().toString(),
                "--nat", VmNetwork.ISX_VM_MAC,
                "--console", Environment.vmLogFile().toString(),
                "--share", "hostfs=" + System.getProperty("user.home"),
                "--vsock", INCUS_VSOCK_PORT + "=" + Environment.vmVsockSocket(),
                "--vsock", AGENT_VSOCK_PORT + "=" + Environment.vmAgentSocket(),
                "--clock-port", String.valueOf(GA_VSOCK_PORT),
                "--control", Environment.vmControlSocket().toString()
        ));
    }

    /**
     * What every {@code isx-vm} before {@code --disk-nosync} answers it with (VmSpec.Refused), up to
     * v0.6.2's. Those builds never change, so the words are theirs for good.
     */
    static final String NOSYNC_UNKNOWN = "unknown option '--disk-nosync'";

    /** What a launcher answered when asked for {@code --disk-nosync} alone. */
    enum Nosync {
        /** It reads the option. */
        READ,
        /** It refused the option by name: an {@code isx-vm} older than this isx. */
        REFUSED,
        /** It gave no answer in time. */
        UNANSWERED
    }

    /**
     * Whether {@code launcher} reads {@code --disk-nosync}: asked it alone, a launcher that does
     * refuses the missing {@code --cpus}, and one before it refuses the option by name. Either exits
     * at once, before any machine is made. An older {@code isx-vm} is one on the PATH or in
     * {@code ~/.local/bin} that no upgrade of isx replaced, such as a JBang install's, and it still
     * runs the VM with every disk given as {@code --disk}.
     * <p>
     * A launcher that does not answer in time, or cannot be asked at all, is {@link Nosync#UNANSWERED}
     * and gets a plain {@code --disk} with no warning (why: design/macos-and-vms.md "The launcher's
     * machine").
     */
    static Nosync launcherNosync(Path launcher) {
        return launcherNosync(launcher, Duration.ofSeconds(5));
    }

    /** {@link #launcherNosync(Path)}, waiting at most {@code wait} for the answer. */
    static Nosync launcherNosync(Path launcher, Duration wait) {
        var outcome = Subprocess.command(List.of(launcher.toString(), "--disk-nosync", "/dev/null"))
                .timeout(wait).noInput().merged(NOSYNC_ANSWER).run();
        if (!(outcome instanceof Subprocess.Outcome.Exited exited)) return Nosync.UNANSWERED;
        return exited.code() == 64 && exited.out().stdout().contains(NOSYNC_UNKNOWN) ? Nosync.REFUSED : Nosync.READ;
    }

    /** What {@link #launcherNosync} keeps of the launcher's answer: its usage error is a line or two. */
    private static final int NOSYNC_ANSWER = 16 * 1024;

    /**
     * Starts the VM's hypervisor as the leader of a session of its own ({@link OwnSession}), output
     * and errors appended to {@code log}, and records its pid in {@code pidFile} once it has become
     * {@code program}, the word {@link #isRunning()} recognises it by (#971, #993).
     * <p>
     * The VM has to outlive the command that starts it. Started as a plain child it stays in
     * that command's process group and on its terminal, and both take it down: closing the
     * terminal hangs up every process on it, Ctrl+C reaches the whole foreground group, and
     * launchd kills whatever is left in a job's process group once the job exits, which is what
     * the launch agent's {@code isx vm start} does as soon as the VM is up (#971).
     */
    static long launchInOwnSession(List<String> cmd, String program, Path log, Path pidFile) throws IOException {
        try (var launched = Subprocess.launch(cmd).noInput().appendTo(log).ownSession().start()) {
            try {
                awaitExec(launched, program);
                writePid(pidFile, launched.handle().pid());
            } catch (IOException e) {
                // Nothing was recorded, so nothing else will ever find this process to stop it: closing does
                throw new IOException(e.getMessage() + " (see " + log + ")", e);
            }
            launched.detach("the VM outlives the command that starts it; its recorded pid is how isx stops it");
            return launched.handle().pid();
        }
    }

    /**
     * What the VM's start step adds to its line: nothing in the usual case, since an empty detail
     * still prints as {@code ()}, and why the VM will stop with the command when it has no session of its own.
     */
    static TerminalText startedDetail(boolean ownSession) {
        return ownSession ? null : literal("no setsid or perl, so it stops when the command that started it exits");
    }

    /**
     * Waits until a process started through {@link OwnSession} has become {@code program}.
     * <p>
     * For its first moments the pid is still the wrapper's (setsid or perl). {@link #isRunning()}
     * takes a recorded pid whose command is not the VM's for a stale one and removes the VM's
     * files, so the pid must not be recorded before the exec; and an exec that fails, which {@code ProcessBuilder}
     * used to report itself, now shows only as the wrapper exiting.
     */
    static void awaitExec(Subprocess.Running process, String program) throws IOException {
        Optional<String> last = Optional.empty();
        for (int i = 0; i < 100; i++) {
            var exit = process.exitWithin(Duration.ZERO);
            if (exit.isPresent()) throw new IOException(program + " could not be started (exit " + exit.getAsInt() + ")");
            last = process.handle().info().command();
            if (last.map(c -> c.contains(program)).orElse(false)) return;
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while starting " + program);
            }
        }
        if (last.isPresent()) {
            // Still the wrapper two seconds in: something is wrong with the exec, not with reading it.
            throw new IOException(program + " did not exec within 2s (still " + last.get() + ")");
        }
        // The command could not be read at all; a live process is the best answer there is.
    }

    // --- Internal: disk management ---

    static void checkArtifacts() {
        if (!Files.exists(Environment.applianceKernel())) {
            throw new VmException(Environment.applianceKernel() + " not found.\n"
                    + "Run 'isx init' to download appliance artifacts, or set ISX_APPLIANCE_DIR.");
        }
        // Version-mismatch download and offline fallback onto an existing vmDiskImage belong to ensureDisk().
        if (!Files.exists(Environment.vmDiskImage()) && !Files.exists(Environment.applianceDiskImage())) {
            throw new VmException("No disk image found.\n"
                    + "Run 'isx init' to download appliance artifacts, or set ISX_APPLIANCE_DIR.");
        }
    }

    private static String readVersionFile() {
        try {
            return Files.readString(Environment.vmDiskVersion()).strip();
        } catch (IOException e) {
            return "";
        }
    }

    static void ensureDisk() {
        var currentVersion = applianceVersion();
        var versionFile = Environment.vmDiskVersion();
        var tmp = Environment.vmDiskImage().resolveSibling("disk.img.tmp");

        // Clean up incomplete extraction from a prior crash.
        HostFile.delete(tmp).madeHere().quietly();

        if (Files.exists(Environment.vmDiskImage())) {
            String diskVersion;
            try {
                diskVersion = Files.exists(versionFile) ? Files.readString(versionFile).strip() : "untracked";
            } catch (IOException e) {
                // A good disk with an unreadable stamp (a wrong owner, an EIO) still boots.
                BuildOutput.warn(format("Could not read the appliance disk's version: %s", lines(e.getMessage())),
                        literal("The VM starts on its current appliance."));
                return;
            }
            if (diskIsCurrent(currentVersion, diskVersion)) return;
            // Downloaded before the old disk goes: a failed download keeps it, and the old
            // disk.img.gz is never extracted under the new version's stamp (#2552).
            // A failed download boots the disk it would have replaced, beside the kernel it came
            // with: an offline dev build, whose version falls back to an old release, still starts.
            try {
                downloadArtifacts();
            } catch (IOException e) {
                BuildOutput.warn(format("Could not download appliance %s: %s", line(currentVersion), lines(e.getMessage())),
                        literal("The VM starts on its current appliance. Run 'isx vm restart' once github.com can be reached."));
                return;
            }
            // Only once the download succeeded, so a failed one does not first claim the replacement.
            // Keep the old disk in place until the replacement is extracted and swapped atomically.
            BuildOutput.step(format("Replacing appliance root disk (%s → %s)", line(diskVersion), line(currentVersion)));
        }

        var compressed = Environment.applianceDiskImage();
        if (!Files.exists(compressed)) {
            throw new VmException("disk.img.gz not found at " + compressed
                    + "\nRun 'isx init' to download appliance artifacts.");
        }

        BuildOutput.stepStart("Unpacking system disk");
        try {
            Files.createDirectories(Environment.vmStateDir());
            try (var gzIn = new GZIPInputStream(Files.newInputStream(compressed), 64 * 1024);
                 var out = Files.newOutputStream(tmp)) {
                gzIn.transferTo(out);
            }
            try (var raf = new RandomAccessFile(tmp.toFile(), "rw")) {
                raf.setLength(parseDiskSize(rootDiskSize()));
                raf.getFD().sync();
            }
            validateBtrfsMagic(tmp);
            Files.move(tmp, Environment.vmDiskImage(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            BuildOutput.stepBreak();
            HostFile.delete(tmp).madeHere().quietly();
            throw new VmException("Failed to extract disk image: " + e.getMessage(), e);
        }
        BuildOutput.stepDone();
        // The new disk is in place: a stamp that cannot be written only costs a second
        // replacement at the next start, so it does not fail this one.
        try {
            writeVersion(versionFile, currentVersion);
        } catch (IOException e) {
            BuildOutput.warn(literal("Could not record the appliance disk's version."), lines(e.getMessage()),
                    literal("The VM starts on the new appliance disk, and the next start unpacks it again."));
        }
    }

    private static final long BTRFS_SUPERBLOCK_MAGIC_OFFSET = 0x10040;
    private static final byte[] BTRFS_MAGIC = "_BHRfS_M".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    public static void validateBtrfsMagic(Path diskImage) throws IOException {
        var magic = new byte[BTRFS_MAGIC.length];
        try (var raf = new RandomAccessFile(diskImage.toFile(), "r")) {
            if (raf.length() < BTRFS_SUPERBLOCK_MAGIC_OFFSET + BTRFS_MAGIC.length) {
                throw new IOException("disk image too small for a btrfs superblock ("
                        + raf.length() + " bytes)");
            }
            raf.seek(BTRFS_SUPERBLOCK_MAGIC_OFFSET);
            raf.readFully(magic);
        }
        if (!java.util.Arrays.equals(magic, BTRFS_MAGIC)) {
            throw new IOException("disk image has no valid btrfs superblock");
        }
    }

    static void ensureDataDisk() {
        if (Files.exists(Environment.vmDataImage())) return;
        createDataDisk(parseDiskSize(diskSize()));
    }

    /** A blank sparse data disk; the appliance's rcS formats it on the next boot. */
    private static void createDataDisk(long bytes) {
        BuildOutput.stepStart(format("Creating %s storage disk (grows as used)", line(humanDiskSize(bytes))));
        try {
            Files.createDirectories(Environment.vmStateDir());
            try (var raf = new RandomAccessFile(Environment.vmDataImage().toFile(), "rw")) {
                raf.setLength(bytes);
            }
            BuildOutput.stepDone();
        } catch (IOException e) {
            BuildOutput.stepBreak();
            throw new VmException("Failed to create data disk: " + e.getMessage(), e);
        }
    }

    /**
     * Wipe everything Incus knows -- its database, the {@code cow} pool with every instance,
     * template and image, the dnf cache -- by replacing the data disk with a blank one, then boot
     * so the appliance formats it and recreates the bridge, pool and default profile. The root
     * disk, swap and appliance artifacts are kept. The last resort for a pool Incus cannot account
     * for, such as orphaned subvolumes (#717), when nothing on it is worth keeping.
     *
     * <p>The new disk keeps the old one's size, so a disk grown with {@code isx vm resize} stays
     * grown. Holds the VM lifecycle lock throughout, so no other command can start the VM on the
     * old disk halfway through.
     *
     * @return whether the disk was replaced, and if so whether the VM came back with Incus answering
     */
    public static ResetResult resetDataDisk() {
        boolean wiped = false;
        try (var ignored = acquireVmLock()) {
            long size = dataDiskSizeBytes();
            if (size <= 0) size = parseDiskSize(diskSize());
            if (runningOrAdopted()) {
                // stopLocked() itself throws if the hypervisor doesn't exit, which is exactly
                // what must hold here: a lingering process means the disk it still writes to
                // must not be replaced.
                stopLocked(false);
            }
            BuildOutput.stepStart("Deleting data disk");
            try {
                HostFile.delete(Environment.vmDataImage()).insideOwnDirectory().ifPresent();
            } catch (IOException e) {
                BuildOutput.stepBreak();
                throw new VmException("Failed to delete data disk: " + e.getMessage(), e);
            }
            wiped = true;
            markDataDiskReset(java.time.LocalDate.now());
            BuildOutput.stepDone();
            createDataDisk(size);
            return startLocked() == StartResult.LAUNCHED && awaitReady() ? ResetResult.READY : ResetResult.VM_DOWN;
        } catch (VmException e) {
            BuildOutput.error(lines(e.getMessage()));
            return wiped ? ResetResult.VM_DOWN : ResetResult.NOT_RESET;
        }
    }

    /** When {@link #resetDataDisk} last replaced the disk, so {@code isx list} can say why it is empty (#1393); else null. */
    public static java.time.LocalDate dataDiskResetOn() {
        try {
            return java.time.LocalDate.parse(Files.readString(dataDiskResetMarker()).strip());
        } catch (IOException | java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    static void markDataDiskReset(java.time.LocalDate on) {
        try {
            Files.createDirectories(Environment.vmStateDir());
            HostFile.at(dataDiskResetMarker()).remadeWhenLost().notFollowingLinks().ownerOnly().replace(on + "\n");
        } catch (IOException e) {
            // Only the hint in 'isx list' is lost.
        }
    }

    public static void forgetDataDiskReset() {
        try {
            HostFile.delete(dataDiskResetMarker()).insideOwnDirectory().ifPresent();
        } catch (IOException e) {
            // The hint stays one more listing.
        }
    }

    private static Path dataDiskResetMarker() {
        return Environment.vmStateDir().resolve("data-disk-reset-on");
    }

    /**
     * How {@link #resetDataDisk} ended. Only {@code NOT_RESET} leaves the old disk, and with it
     * every instance, in place: callers must not clean up after instances in that case.
     */
    public enum ResetResult { NOT_RESET, VM_DOWN, READY }

    /**
     * Current logical size of the data-disk image in bytes, or -1 if it does not exist.
     * An I/O error on an <em>existing</em> image is surfaced as a {@link VmException} rather than
     * folded into -1, so callers can distinguish "no disk yet" from "disk present but unreadable".
     */
    public static long dataDiskSizeBytes() {
        var dataImage = Environment.vmDataImage();
        if (!Files.exists(dataImage)) return -1;
        try {
            return Files.size(dataImage);
        } catch (IOException e) {
            throw new VmException("Could not read data disk size at " + dataImage + ": " + e.getMessage(), e);
        }
    }

    /**
     * Grow the appliance data disk — the sparse raw image at {@link Environment#vmDataImage()}
     * that the guest exposes as {@code /dev/vdc} and mounts at {@code /var/lib/incus} to back the
     * btrfs {@code cow} storage pool. Grow-only: {@code newSize} must exceed the current size.
     *
     * This only extends the host-side image (a sparse {@code setLength}, so no host blocks are
     * allocated up front); the guest expands btrfs to fill the larger device on its next boot
     * (see the appliance rcS "btrfs filesystem resize max /var/lib/incus"). The VM must be
     * stopped first so it re-reads the device geometry on restart.
     *
     * @return the new size in bytes
     */
    public static long resizeDataDisk(String newSize) {
        long target = parseDiskSize(newSize);
        try (var ignored = acquireVmLock()) {
            var dataImage = Environment.vmDataImage();
            if (!Files.exists(dataImage)) {
                throw new VmException("No data disk found at " + dataImage
                        + "\nRun 'isx vm start' once to create it before resizing.");
            }
            if (runningOrAdopted()) {
                throw new VmException("VM is running. Stop it ('isx vm stop') before resizing the data disk.");
            }
            long current;
            try {
                current = Files.size(dataImage);
            } catch (IOException e) {
                throw new VmException("Could not read current data disk size: " + e.getMessage(), e);
            }
            if (target <= current) {
                throw new VmException("New size (" + humanSize(target) + ") must be larger than the current size ("
                        + humanSize(current) + "). Shrinking is not supported.");
            }
            try (var raf = new RandomAccessFile(dataImage.toFile(), "rw")) {
                raf.setLength(target);
            } catch (IOException e) {
                throw new VmException("Failed to resize data disk: " + e.getMessage(), e);
            }
            return target;
        }
    }

    static void ensureSwap() {
        var swapImage = Environment.vmSwapImage();
        if (Files.exists(swapImage)) return;

        try {
            Files.createDirectories(Environment.vmStateDir());
            try (var raf = new RandomAccessFile(swapImage.toFile(), "rw")) {
                raf.setLength(parseDiskSize(swapSize()));
            }
        } catch (IOException e) {
            throw new VmException("Failed to create swap image: " + e.getMessage(), e);
        }
    }

    /**
     * Download vmlinuz and disk.img.gz from the GitHub release matching
     * the current isx version. Re-downloads when the version changes —
     * a stale disk.img.gz would produce a disk.img missing features
     * added in newer releases.
     */
    public static void downloadArtifacts() throws IOException {
        var version = applianceVersion();
        var arch = normalizeArch();
        var baseUrl = releaseDownloads + "/v" + version;

        Files.createDirectories(Environment.applianceDir());

        var versionFile = Environment.applianceDir().resolve("version");
        boolean versionMatch = false;
        if (Files.exists(versionFile)) {
            try {
                versionMatch = Files.readString(versionFile).strip().equals(version);
            } catch (IOException ignored) {}
        }
        // Another version's files are downloaded beside the current ones and moved into place only
        // once both arrived: a download that fails leaves the last working pair in place, and the
        // version file still names it (#2552).
        var cache = new DownloadCache();
        var kernel = Environment.applianceKernel();
        var image = Environment.applianceDiskImage();
        var nextKernel = kernel.resolveSibling(kernel.getFileName() + ".next");
        var nextImage = image.resolveSibling(image.getFileName() + ".next");
        boolean newKernel = !versionMatch || !Files.exists(kernel);
        boolean newImage = !versionMatch || !Files.exists(image);
        try {
            if (newKernel) downloadKernel(cache, baseUrl, arch, nextKernel);
            if (newImage) {
                downloadStep(cache, "System disk (" + arch + ")",
                        baseUrl + "/disk-" + arch + ".img.gz", nextImage);
            }
            // Synced before the renames, which the version's durable write then keeps: a power loss
            // never leaves a version that names a kernel or disk whose content did not reach the disk
            if (newKernel) syncContent(nextKernel);
            if (newImage) syncContent(nextImage);
            if (newKernel) Files.move(nextKernel, kernel, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            if (newImage) Files.move(nextImage, image, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            HostFile.delete(nextKernel).madeHere().ifPresent();
            HostFile.delete(nextImage).madeHere().ifPresent();
        }

        writeVersion(versionFile, version);
    }

    /**
     * Records which version the files beside {@code versionFile} are. Durable: its directory's sync
     * also keeps the renames that put those files in place, so a power loss never leaves a version
     * that names a disk or kernel the rename did not keep. Their content is synced by whoever
     * wrote them, before the rename.
     */
    private static void writeVersion(Path versionFile, String version) throws HostFile.Failure {
        HostFile.at(versionFile).durable().notFollowingLinks().ownerOnly().replace(version);
    }

    private static void syncContent(Path file) throws IOException {
        try (var channel = java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    /**
     * Fetch the appliance kernel, which is published gzipped.
     *
     * <p>Compressing it for distribution matters most on aarch64 -- the macOS target -- because
     * that arch has no self-decompressing kernel target: {@code Image} is the raw thing, where
     * x86_64's {@code bzImage} already compresses itself. Gzipping the asset roughly halves the
     * download rather than shipping 11 MB of uncompressed kernel.
     *
     * <p>Releases published before that change carry only the uncompressed asset. A dev build
     * resolves its appliance version to whatever the latest release is, so it can legitimately
     * point at one of those; fall back to the old name instead of failing, and report the
     * compressed attempt's failure if neither is there.
     */
    private static void downloadKernel(DownloadCache cache, String baseUrl, String arch, java.nio.file.Path dest)
            throws IOException {
        try {
            downloadStep(cache, "Kernel (" + arch + ")",
                    baseUrl + "/vmlinuz-" + arch + ".gz", dest, true);
        } catch (IOException compressed) {
            try {
                downloadStep(cache, "Kernel (" + arch + ", uncompressed)",
                        baseUrl + "/vmlinuz-" + arch, dest, false);
            } catch (IOException legacy) {
                compressed.addSuppressed(legacy);
                throw compressed;
            }
        }
    }

    /**
     * Run one download as a single terminal step, closing its own dangling step line on failure
     * before propagating. Because only the code that printed the {@code stepStart} knows a line is
     * outstanding, owning the {@code stepBreak} here lets callers report the error with a plain
     * message rather than each guessing whether a line needs terminating.
     */
    private static void downloadStep(DownloadCache cache, String label, String url, java.nio.file.Path dest)
            throws IOException {
        downloadStep(cache, label, url, dest, false);
    }

    /**
     * As above, optionally gunzipping the download on the way to {@code dest}. The decompressed
     * form lands via a temp file and an atomic move: {@link #downloadArtifacts()} treats an
     * existing file as a completed download, so a half-written one would be indistinguishable
     * from a good one on the next run.
     */
    private static void downloadStep(DownloadCache cache, String label, String url,
            java.nio.file.Path dest, boolean gunzip) throws IOException {
        BuildOutput.stepStart(line(label));
        try {
            var cached = cache.download(url, null);
            if (gunzip) {
                var tmp = dest.resolveSibling(dest.getFileName() + ".part");
                try {
                    try (var gzIn = new GZIPInputStream(Files.newInputStream(cached), 64 * 1024);
                         var out = Files.newOutputStream(tmp)) {
                        gzIn.transferTo(out);
                    }
                    Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException | RuntimeException e) {
                    HostFile.delete(tmp).madeHere().quietly();
                    throw e;
                }
            } else {
                // Through a temp file too: it replaces the previous version's copy (#2552)
                var tmp = dest.resolveSibling(dest.getFileName() + ".part");
                try {
                    Files.copy(cached, tmp, StandardCopyOption.REPLACE_EXISTING);
                    Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException | RuntimeException e) {
                    HostFile.delete(tmp).madeHere().quietly();
                    throw e;
                }
            }
        } catch (IOException | RuntimeException e) {
            BuildOutput.stepBreak();
            throw e;
        }
        BuildOutput.stepDone();
    }

    public static long parseDiskSize(String size) {
        if (size == null) {
            throw new VmException("Invalid disk size: 'null'. Expected a positive number with optional G, M, or T suffix (e.g., 60G, 512M).");
        }
        String raw = size.strip();
        String normalized = raw.toUpperCase(Locale.ROOT);
        long multiplier = 1;
        if (normalized.endsWith("G")) {
            multiplier = 1024L * 1024 * 1024;
            normalized = normalized.substring(0, normalized.length() - 1);
        } else if (normalized.endsWith("M")) {
            multiplier = 1024L * 1024;
            normalized = normalized.substring(0, normalized.length() - 1);
        } else if (normalized.endsWith("T")) {
            multiplier = 1024L * 1024 * 1024 * 1024;
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        try {
            long value = Long.parseLong(normalized);
            if (value <= 0) {
                throw new VmException("Invalid disk size: '" + raw
                        + "'. Expected a positive number with optional G, M, or T suffix (e.g., 60G, 512M).");
            }
            return Math.multiplyExact(value, multiplier);
        } catch (NumberFormatException | ArithmeticException e) {
            throw new VmException("Invalid disk size: '" + raw
                    + "'. Expected a positive number with optional G, M, or T suffix (e.g., 60G, 512M).", e);
        }
    }

    // --- Internal: helpers ---

    static String kernelCmdline() {
        // No mitigations=off: the macOS appliance is aarch64, where arm64 forces
        // CPU_MITIGATIONS on (only x86_64 compiles them off). rootfstype=btrfs
        // avoids the kernel probing fuseblk (which rejects the 'commit'
        // rootflag) before btrfs at root mount.
        return "root=/dev/vda rootfstype=btrfs rw rootflags=commit=300 console=hvc0"
                + " isx.gateway=" + gatewayIp()
                + " isx.mitm_port=" + mitmPort()
                + " isx.time=" + (System.currentTimeMillis() / 1000)
                + " isx.ga_vsock=" + GA_VSOCK_PORT
                + " isx.vsock_incus=" + INCUS_VSOCK_PORT
                + " isx.agent_vsock=" + AGENT_VSOCK_PORT
                + " isx.proxy=remote"
                + " isx.shared=/host";
    }

    private static String normalizeArch() {
        var arch = System.getProperty("os.arch");
        if ("amd64".equals(arch)) return "x86_64";
        if ("arm64".equals(arch)) return "aarch64";
        return arch;
    }


    static void cleanupStaleFiles() {
        HostFile.delete(Environment.vmPidFile()).insideOwnDirectory().quietly();
        HostFile.delete(Environment.vmLauncherRecord()).insideOwnDirectory().quietly();
        HostFile.delete(Environment.vmControlSocket()).insideOwnDirectory().quietly();
        HostFile.delete(Environment.vmVsockSocket()).insideOwnDirectory().quietly();
        HostFile.delete(Environment.vmAgentSocket()).insideOwnDirectory().quietly();
    }

    /** In GiB, as config.yaml takes it: there {@code GB} counts in 1000s. */
    private static String shownMiB(int memoryMiB) {
        return MemorySize.shown(memoryMiB * MemorySize.MIB);
    }

    public static String humanDiskSize(long bytes) {
        long gib = 1024L * 1024 * 1024;
        if (bytes >= gib && bytes % gib == 0) return (bytes / gib) + " GB";
        // In the same unit as the whole sizes, never humanSize's "1.5G"
        if (bytes >= gib) return String.format(java.util.Locale.ROOT, "%.1f GB", bytes / (double) gib);
        return humanSize(bytes);
    }

    public static String humanSize(long bytes) {
        if (bytes >= 1024 * 1024 * 1024) {
            return String.format("%.1fG", bytes / (1024.0 * 1024 * 1024));
        }
        if (bytes >= 1024 * 1024) {
            return String.format("%.1fM", bytes / (1024.0 * 1024));
        }
        return bytes + "B";
    }
}
