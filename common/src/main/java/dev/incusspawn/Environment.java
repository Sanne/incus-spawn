package dev.incusspawn;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

// WARNING: This class is configured with --initialize-at-run-time for native image.
// Do NOT reference its non-constant fields from static field initializers in other classes —
// that forces this class to initialize at build time (where user.home=/), silently baking
// wrong paths into the native binary. Access these fields from methods or constructors only.
/**
 * Runtime environment paths and constants.
 * <p>
 * This class resolves user.home dynamically to support testing with temporary directories.
 */
public final class Environment {
    private Environment() {}

    /**
     * An environment variable, stripped. Credentials arrive from shells, CI files and
     * copy-paste with stray whitespace attached; a padded token concatenated into an
     * {@code Authorization} header is rejected as if it were the wrong credential.
     * Returns "" when unset, so callers need only an {@code isBlank()} check.
     */
    public static String strippedEnv(String name) {
        dev.incusspawn.graal.RuntimeOnly.requireRuntime("Environment.strippedEnv()");
        var value = System.getenv(name);
        return value == null ? "" : value.strip();
    }

    public static Path home() {
        dev.incusspawn.graal.RuntimeOnly.requireRuntime("Environment.home()");
        return Path.of(System.getProperty("user.home"));
    }

    public static Path configDir() {
        return home().resolve(".config/incus-spawn");
    }

    public static Path initCompleteMarker() {
        return configDir().resolve(".init-complete");
    }

    // v4: install a scoped NOPASSWD sudoers rule (Linux) so the non-root TUI can read btrfs
    // referenced sizes for per-template disk accounting (see HostSetup.configureBtrfsUsageAccess).
    // v5: the btrfs qgroup read now has a --sync flavour (for the accuracy-critical read after a
    // build) alongside the plain one (for periodic sampling); the pinned sudoers rule gained the
    // extra command form, so existing installs must re-run init to rewrite it (else sudo denies it).
    // v6: the sudoers rule also permits `btrfs quota rescan <pool>`, the auto-repair for
    // inconsistent qgroup accounting (see BtrfsUsage); without it the TUI can detect the broken
    // state but not fix it.
    // v7: host sysctl now sets kernel.perf_event_paranoid=-1 so profilers inside containers can
    // access kernel-inclusive perf events (the default of 2 blocks perf record with kernel samples).
    // v8: enable KSM (/etc/tmpfiles.d/incus-spawn-ksm.conf) so VMs branched from one template
    // share identical pages.
    public static final int INIT_VERSION = 8;

    public static boolean hasBeenInitialized() {
        var marker = initCompleteMarker();
        if (!Files.exists(marker)) return false;
        try {
            return Integer.parseInt(Files.readString(marker).strip()) >= INIT_VERSION;
        } catch (IOException | NumberFormatException e) {
            return false;
        }
    }

    /**
     * Throws rather than warns: a caller that could not record completion must not go on to
     * install a service that depends on it (#938 was the silent case this created). Durable,
     * since the proxy refuses to start until it reads the marker, and a crash that emptied it
     * would leave the proxy down after the next boot.
     */
    public static void markInitComplete() throws IOException {
        dev.incusspawn.util.HostFile.at(initCompleteMarker()).durable().notFollowingLinks().ownerOnly()
                .replace(String.valueOf(INIT_VERSION));
    }

    public static Path sshDir() {
        return configDir().resolve("ssh");
    }

    public static Path sshKeyFile() {
        return sshDir().resolve("id_ed25519");
    }

    public static Path sshPubKeyFile() {
        return sshDir().resolve("id_ed25519.pub");
    }

    public static Path sshConfigFile() {
        return sshDir().resolve("config");
    }

    /** The instances' pinned host keys, which their Host blocks name (#1863). */
    public static Path sshKnownHostsFile() {
        return sshDir().resolve("known_hosts");
    }

    public static Path cacheDir() {
        return home().resolve(".cache/incus-spawn");
    }

    public static Path downloadCacheDir() {
        return home().resolve(".cache/incus-spawn/downloads");
    }

    public static Path skillsCacheDir() {
        return home().resolve(".cache/incus-spawn/skills");
    }

    public static Path registryCacheDir() {
        return home().resolve(".cache/incus-spawn/registry");
    }

    // "-verified": entries in the earlier maven/ and gradle/ roots were stored without
    // checking them against upstream checksums, so they are never read (see #555).
    public static Path mavenCacheDir() {
        return home().resolve(".cache/incus-spawn/maven-verified");
    }

    public static Path gradleCacheDir() {
        return home().resolve(".cache/incus-spawn/gradle-verified");
    }

    /** Cache roots written before verification existed; the proxy deletes them on start. */
    public static List<Path> unverifiedLegacyCacheDirs() {
        return List.of(home().resolve(".cache/incus-spawn/maven"),
                home().resolve(".cache/incus-spawn/gradle"));
    }

    public static Path npmCacheDir() {
        return home().resolve(".cache/incus-spawn/npm");
    }

    /** Where the proxy keeps the downloads of {@code confirmed-cache:} domains (#2518). */
    public static Path confirmedCacheDir() {
        return home().resolve(".cache/incus-spawn/confirmed");
    }

    public static Path lockDir() {
        return home().resolve(".cache/incus-spawn/locks");
    }

    public static Path m2Repository() {
        return home().resolve(".m2/repository");
    }

    public static Path systemdUserDir() {
        return home().resolve(".config/systemd/user");
    }

    public static Path localBinIsx() {
        return home().resolve(".local/bin/isx");
    }

    public static Path proxyLogFile() {
        return home().resolve(".local/state/incus-spawn/proxy.log");
    }

    public static Path proxyServiceLogFile() {
        return vmStateDir().resolve("proxy-service.log");
    }

    /** One line per {@code isx mcp} tool call: what an agent did, for the user to review. */
    public static Path mcpLogFile() {
        return home().resolve(".local/state/incus-spawn/mcp.log");
    }

    public static Path proxyLifecycleLogFile() {
        return home().resolve(".local/state/incus-spawn/proxy-lifecycle.log");
    }

    /** Which installed {@code isx-proxy} the service was last restarted onto, and for which CLI. */
    public static Path proxyDriftRestartFile() {
        return home().resolve(".local/state/incus-spawn/proxy-drift-restart.properties");
    }

    /**
     * The gateway the bridge had before an {@code isx init --no-sudo} run moved it off a host route,
     * kept until the person's script moved the redirect after it (#2118).
     */
    public static Path initBridgeMovedFile() {
        return home().resolve(".local/state/incus-spawn/init-bridge-moved-from");
    }

    /** Where {@code isx init --no-sudo} writes the steps that need root, for the person to run (#2074). */
    public static Path privilegedInitScript() {
        return home().resolve(".local/state/incus-spawn/init-privileged.sh");
    }

    /**
     * Client-side diagnostic log. Written to a file only (never stdout/stderr) so it is safe
     * to emit from inside the TUI, which owns the terminal.
     */
    public static Path clientLogFile() {
        return home().resolve(".local/state/incus-spawn/client.log");
    }

    public static final String PROXY_SERVICE_NAME = "incus-spawn-proxy";

    public static Path proxyServiceFile() {
        return systemdUserDir().resolve(PROXY_SERVICE_NAME + ".service");
    }

    /** Where the proxy spills a request body it must hold (#1315); each file is unlinked once open. */
    public static Path proxySpoolDir() {
        return home().resolve(".local/state/incus-spawn/proxy-spool");
    }

    /** The proxy's event log (#2241): one JSON line per model call; older files beside it as {@code .1} to {@code .4}. */
    public static Path proxyEventLogFile() {
        return home().resolve(".local/state/incus-spawn/events/events.jsonl");
    }

    /** When {@code isx branch} last named {@code isx overview} for a filling pool, and at which level (#2563). */
    public static Path diskHintFile() {
        return home().resolve(".local/state/incus-spawn/disk-hint");
    }

    /** The AI Help account that last answered, as {@code <namespace>=<account>}, asked first next time (#2607). */
    public static Path aiHelpAccountFile() {
        return home().resolve(".local/state/incus-spawn/ai-help-account");
    }

    public static Path apiDebugDir() {
        return home().resolve(".local/state/incus-spawn/api-debug");
    }

    /**
     * Host-side copy of a template's build failure report. The in-container copy under
     * {@code ~agentuser/inbox} is unreachable whenever the build container is stopped, crashed,
     * or has a wedged exec channel -- exactly the failures worth reading about -- so the host copy
     * is the one the user is always pointed at.
     */
    public static Path buildFailureLogFile(String template) {
        return stateLogFile("build-failures", "Template", template);
    }

    /**
     * The whole QEMU monitor log of a template's failed VM build, beside its report (#2675): Incus
     * keeps its own copy under the build's temporary name, which the kept instance no longer has.
     */
    public static Path buildFailureQmpLogFile(String template) {
        return stateLogFile("build-failures", "Template", template + ".qmp");
    }

    /**
     * Every command a template's last build ran from its definitions, with what each printed
     * (#1742): beside the failure reports, and written on success too.
     */
    public static Path buildLogFile(String template) {
        return stateLogFile("build-logs", "Template", template);
    }

    /**
     * Host-side copy of a VM's console log, saved when its incus-agent does not come up so the
     * message can point at it: the macOS host has no {@code incus console} to show it (#1139).
     */
    public static Path consoleLogFile(String instance) {
        return stateLogFile("console-logs", "Instance", instance);
    }

    /**
     * Where isx records, per instance, the host herdr machine it added for it ({@code HerdrIntegration},
     * #1720): one file per instance name.
     */
    public static Path herdrMachinesDir() {
        return home().resolve(".local/state/incus-spawn/herdr-machines");
    }

    /**
     * Where isx records, per instance, the machine it added for it to the host's herdr core,
     * {@code hc} ({@code HcIntegration}): one file per instance name. Apart from
     * {@link #herdrMachinesDir}, since the two programs keep separate machines with their own ids.
     */
    public static Path hcMachinesDir() {
        return home().resolve(".local/state/incus-spawn/hc-machines");
    }

    /**
     * Where isx records, per instance, the host Rex host it added for it ({@code RexIntegration},
     * #2647): one file per instance name.
     */
    public static Path rexHostsDir() {
        return home().resolve(".local/state/incus-spawn/rex-hosts");
    }

    /** Valid workshop staging session ID: ASCII letters, digits, '-' and '_', starting with alphanumeric. */
    public static final Pattern STAGING_SESSION_ID = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_-]{0,127}$");

    /**
     * Host-side staging root for {@code isx workshop} sessions (#3335):
     * {@code ~/.local/state/incus-spawn/staging/}.
     */
    public static Path stagingDir() {
        return home().resolve(".local/state/incus-spawn/staging");
    }

    /**
     * Staging directory for one {@code isx workshop} session, refusing any session ID that could
     * escape {@link #stagingDir()}.
     */
    public static Path stagingSessionDir(String sessionId) {
        if (sessionId == null || !STAGING_SESSION_ID.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("Invalid workshop session ID: " + sessionId);
        }
        var root = stagingDir().toAbsolutePath().normalize();
        var sessionDir = root.resolve(sessionId).normalize();
        if (!sessionDir.startsWith(root) || !root.equals(sessionDir.getParent())) {
            throw new IllegalArgumentException("Workshop session ID escapes staging directory: " + sessionId);
        }
        return sessionDir;
    }

    /** {@code <name>.log} in {@code subdir} of the state directory, refusing a name that escapes it. */
    private static Path stateLogFile(String subdir, String what, String name) {
        var dir = home().resolve(".local/state/incus-spawn").resolve(subdir);
        var file = dir.resolve(name + ".log").normalize();
        if (!file.startsWith(dir)) {
            throw new IllegalArgumentException(what + " name escapes " + subdir + " directory: " + name);
        }
        return file;
    }

    // --- VM state paths (under ~/.local/state/incus-spawn/) ---

    public static Path vmStateDir() {
        return home().resolve(".local/state/incus-spawn");
    }

    public static Path vmPidFile() {
        return vmStateDir().resolve("vm.pid");
    }

    public static Path vmLogFile() {
        return vmStateDir().resolve("vm.log");
    }

    /**
     * The launcher's own stdout/stderr (perl's diagnostics if the exec into it fails, and the
     * launcher's lines: a wake, the guest's clock, a relay's complaint). Separate from {@link
     * #vmLogFile()} because the launcher opens that file itself, non-append, for the VM's console:
     * sharing one append-mode fd with that non-append writer corrupts both (#971 review).
     */
    public static Path launcherLogFile() {
        return vmStateDir().resolve("isx-vm.log");
    }

    /**
     * Which {@code isx-vm} binary the running VM's launcher was started from: the launcher's pid,
     * and the binary's real path, size, modification time and SHA-256, written at each launch and
     * removed with the VM's other files once it stops. Compared with the installed launcher to tell a person when a restart would use a new
     * one ({@code VmManager.launcherSkew}).
     */
    public static Path vmLauncherRecord() {
        return vmStateDir().resolve("vm.launcher");
    }

    /** The launcher's control socket: its state, its relays' counts, and a stop (#2031). */
    public static Path vmControlSocket() {
        return vmStateDir().resolve("vm.control.sock");
    }

    public static Path vmVsockSocket() {
        return vmStateDir().resolve("vm.incus.sock");
    }

    /** Host-side Unix socket for the in-VM control agent (introspection/recovery). */
    public static Path vmAgentSocket() {
        return vmStateDir().resolve("vm.agent.sock");
    }

    public static Path vmDiskImage() {
        return vmStateDir().resolve("disk.img");
    }

    public static Path vmDataImage() {
        return vmStateDir().resolve("data.img");
    }

    public static Path vmDiskVersion() {
        return vmStateDir().resolve("disk.version");
    }

    public static Path vmSwapImage() {
        return vmStateDir().resolve("swap.img");
    }

    public static Path vmAppBundle() {
        return vmStateDir().resolve("incus-spawn-vm.app");
    }

    // --- VM appliance artifact paths ---

    public static Path dataDir() {
        return home().resolve(".local/share/incus-spawn");
    }

    public static Path applianceDir() {
        dev.incusspawn.graal.RuntimeOnly.requireRuntime("Environment.applianceDir()");
        var envDir = System.getenv("ISX_APPLIANCE_DIR");
        if (envDir != null && !envDir.isBlank()) {
            return Path.of(envDir);
        }
        return dataDir().resolve("appliance");
    }

    public static Path applianceKernel() {
        return applianceDir().resolve("vmlinuz");
    }

    public static Path applianceRootfs() {
        return applianceDir().resolve("rootfs.tar.zst");
    }

    public static Path applianceDiskImage() {
        return applianceDir().resolve("disk.img.gz");
    }

    // --- Incus client config paths ---

    /** Candidate paths for reading the Incus client config, in priority order. */
    public static List<Path> incusConfigCandidates() {
        return List.of(
                home().resolve(".config/incus/config.yml"),
                home().resolve(".local/share/incus/config.yml")
        );
    }

    private static volatile String incusServer;

    public static String incusClient() {
        return "REST API";
    }

    public static String incusServer() {
        var cached = incusServer;
        if (cached != null) return cached;
        cached = dev.incusspawn.incus.IncusClient.daemonVersion();
        incusServer = cached;
        return cached;
    }

    public static String kernelInfo() {
        return dev.incusspawn.incus.IncusClient.daemonKernelInfo();
    }
}