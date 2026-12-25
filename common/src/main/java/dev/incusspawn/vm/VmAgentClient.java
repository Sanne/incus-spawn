package dev.incusspawn.vm;

import dev.incusspawn.Environment;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.regex.Pattern;

/**
 * Talks to the in-VM control agent over its dedicated vsock port (exposed on the host as a
 * Unix socket). The agent speaks one verb per connection: we write "{@code <verb>\n}", read
 * the response until EOF, and the connection closes. Independent of the Incus tunnel, so it
 * works even when the forwarder is wedged.
 *
 * The agent only honours a fixed allowlist of verbs (see appliance/.../isx-agent); this
 * client exposes typed wrappers for them.
 */
public final class VmAgentClient {
    private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9._-]+");

    private static final int TIMEOUT_SECONDS = 5;

    /**
     * The most of a reply isx reads. {@code btrfs-usage} lists every subvolume of the pool twice,
     * which a pool holding Docker layers inside instances grows to hundreds of KiB, so the bound is
     * far above that; a longer reply reads as unavailable, never as a truncated answer.
     */
    static final int MAX_REPLY_BYTES = 16 * 1024 * 1024;

    private static final String VERSION_UNAVAILABLE = "";
    private static volatile String cachedApplianceVersion;
    private VmAgentClient() {}

    /** Send a raw verb; returns the trimmed response, or empty if the agent is unreachable. */
    public static Optional<String> send(String verb) {
        var result = send(Environment.vmAgentSocket(), verb);
        if (result.isPresent() && result.get().equals("error: unknown verb")) {
            var ver = cachedApplianceVersion;
            if (ver != null && !ver.isEmpty()) {
                dev.incusspawn.ClientLog.debug("agent verb '" + verb + "' unsupported "
                        + "(appliance " + ver + ", CLI " + dev.incusspawn.BuildInfo.instance().version() + ")");
            }
        }
        return result;
    }

    /** Package-private overload so tests can point at a fake agent socket. */
    static Optional<String> send(Path socketPath, String verb) {
        if (!Files.exists(socketPath)) return Optional.empty();
        var addr = UnixDomainSocketAddress.of(socketPath.toString());
        try (var ch = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            var watchdog = dev.incusspawn.incus.TransportTimer.shared().schedule(() -> {
                try { ch.close(); } catch (IOException ignored) {}
            }, TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            try {
                ch.connect(addr);
                var out = Channels.newOutputStream(ch);
                out.write((verb + "\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();
                var body = Channels.newInputStream(ch).readNBytes(MAX_REPLY_BYTES + 1);
                if (body.length > MAX_REPLY_BYTES) return Optional.empty();
                return Optional.of(new String(body, StandardCharsets.UTF_8).strip());
            } finally {
                watchdog.cancel(false);
            }
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /**
     * In-guest forwarder count, one plus its open connections (socat's process count on an
     * appliance from before isx-vsock-forwarder), or empty if unavailable/unparseable.
     */
    public static OptionalInt socatCount() {
        var resp = send("socat-count");
        if (resp.isEmpty()) return OptionalInt.empty();
        try {
            return OptionalInt.of(Integer.parseInt(resp.get().strip()));
        } catch (NumberFormatException e) {
            return OptionalInt.empty();
        }
    }

    /** Restart the in-VM forwarder without rebooting the VM. Returns true on confirmed success. */
    public static boolean restartForwarder() {
        return send("forwarder-restart").map("restarted"::equals).orElse(false);
    }

    /**
     * Ask the guest to shut itself down (#881): the agent replies {@code shutting down} and then
     * runs {@code poweroff}, so init runs {@code rcK} (Incus and its instances stop, the disks are
     * synced) and the hypervisor exits by itself. {@code false} when the agent is unreachable or
     * predates the verb; the caller then has only the hypervisor to stop.
     */
    public static boolean shutdown() {
        return send("shutdown").map("shutting down"::equals).orElse(false);
    }

    /** Whether the agent is reachable at all. */
    public static boolean ping() {
        return send("ping").map("ok"::equals).orElse(false);
    }

    /**
     * The appliance version reported by the running VM agent ({@code /etc/isx-version}).
     * A version, and an {@code error:} reply (such as {@code error: unknown verb} from an older
     * appliance), are cached until {@link #clearVersionCache()}. No answer is not cached, so a
     * long-lived process reads the version once the agent answers. A blank reply is no answer:
     * while the VM boots, the launcher's relay accepts the connection and closes it, because the
     * agent does not listen yet.
     */
    public static Optional<String> applianceVersion() {
        return applianceVersion(Environment.vmAgentSocket());
    }

    static Optional<String> applianceVersion(Path socket) {
        var cached = cachedApplianceVersion;
        if (cached != null) return cached.isEmpty() ? Optional.empty() : Optional.of(cached);
        var resp = send(socket, "version");
        if (resp.isEmpty() || resp.get().isBlank()) return Optional.empty();
        var value = resp.get();
        if (value.startsWith("error:")) {
            cachedApplianceVersion = VERSION_UNAVAILABLE;
            return Optional.empty();
        }
        cachedApplianceVersion = value;
        return Optional.of(value);
    }

    /** Clear cached appliance version (called on VM restart to pick up the new version). */
    public static void clearVersionCache() {
        cachedApplianceVersion = null;
    }

    /**
     * Raw {@code btrfs qgroup show}/{@code subvolume list} output for a pool inside the VM (macOS),
     * where the pool lives and only the root agent can read it. The reply concatenates both command
     * outputs separated by {@code BtrfsUsage.AGENT_SECTION_MARKER}; empty if unavailable. The pool
     * name is validated here and again in the agent before it touches a path.
     *
     * <p>{@code sync} appends the allowlisted {@code sync} option so the agent passes {@code --sync}
     * to {@code qgroup show} (force a commit before reading). Reserve it for the accuracy-critical
     * read after a build; periodic sampling should pass {@code false}.
     */
    public static Optional<String> btrfsUsage(String poolName, boolean sync) {
        if (!dev.incusspawn.incus.BtrfsUsage.isSafePoolName(poolName)) return Optional.empty();
        return send("btrfs-usage " + poolName + (sync ? " sync" : ""));
    }

    /**
     * The data disk's {@code "<free> <total> <reserve>"} bytes ({@link VmDisk#parse}, #2555). It
     * answers while Incus does not, which is what a full disk does to Incus. An agent that predates
     * the verb answers {@code error: unknown verb}, which parses as unavailable.
     */
    public static Optional<String> diskFree() {
        return send("disk-free");
    }

    /**
     * The VM's load, memory, swap and largest instances as {@code key=value} lines
     * ({@link VmLoad#parse}, #3562). An agent that predates the verb answers {@code error: unknown
     * verb}, which parses as unavailable.
     */
    public static Optional<String> load() {
        return send("load");
    }

    /**
     * The pool's qgroup accounting status as {@code key=value} lines read from sysfs inside the VM
     * ({@code enabled}, {@code inconsistent}, {@code mode}, {@code drop_subtree_threshold}), for
     * {@code BtrfsUsage.parseStatus}. An agent that predates the verb answers {@code error: unknown
     * verb}, which parses as unavailable — so an old appliance degrades to the pre-check behaviour.
     */
    public static Optional<String> btrfsStatus(String poolName) {
        if (!dev.incusspawn.incus.BtrfsUsage.isSafePoolName(poolName)) return Optional.empty();
        return send("btrfs-status " + poolName);
    }

    /**
     * Ask the agent to start a {@code btrfs quota rescan} on the pool (asynchronous: the kernel
     * rebuilds the accounting in the background). Replies {@code started}, {@code running} (one was
     * already in flight) or {@code error: ...}.
     */
    public static Optional<String> btrfsRescan(String poolName) {
        if (!dev.incusspawn.incus.BtrfsUsage.isSafePoolName(poolName)) return Optional.empty();
        return send("btrfs-rescan " + poolName);
    }

    /**
     * Ask the agent to set the pool's {@code drop_subtree_threshold} to 0 under full qgroups, so a
     * delete skips tracing what it shared (#2061, {@code BtrfsUsage.skipDropAccounting}). Replies
     * {@code ok <the threshold it replaced>}, or {@code error: ...}, {@code error: settle running}
     * while its detached settle of the pool has not started its rescan (#2436). An agent that
     * predates the lock answers a bare {@code ok}, and one that predates the verb {@code error: unknown verb}.
     */
    public static Optional<String> btrfsSkipDropAccounting(String poolName) {
        if (!dev.incusspawn.incus.BtrfsUsage.isSafePoolName(poolName)) return Optional.empty();
        return send("btrfs-skip-drop-accounting " + poolName + " previous");
    }

    /**
     * Ask the agent to settle the pool's deletes in the background: force a commit, wait for the
     * cleaner, put back {@code restoreTo} as the threshold when it is 0 to 8, then start the rescan
     * ({@code BtrfsUsage.settleDeletes}). Replies {@code started} at once, so the caller does not
     * wait for the cleaner.
     */
    public static Optional<String> btrfsSettle(String poolName, int restoreTo) {
        if (!dev.incusspawn.incus.BtrfsUsage.isSafePoolName(poolName)) return Optional.empty();
        return send("btrfs-settle " + poolName + (restoreTo >= 0 && restoreTo <= 8 ? " " + restoreTo : ""));
    }

    /** The two top-level directories a pool keeps instance subvolumes under; mirrors the agent's check. */
    private static boolean isSafeSubvolumeKind(String kindDir) {
        return "containers".equals(kindDir) || "virtual-machines".equals(kindDir);
    }

    /**
     * Ask the agent to delete one orphaned subvolume (#874): a top-level {@code kindDir/name} under
     * the pool that Incus has no record of. The agent re-checks this itself, from inside the VM and
     * against every project, before touching anything — a separate trust boundary from whatever the
     * host believes, so a stale scan on this side cannot delete something that is no longer an
     * orphan. Replies {@code deleted} or {@code error: ...}; an appliance that predates the verb
     * answers {@code error: unknown verb}, same as the other {@code btrfs-*} verbs.
     */
    public static Optional<String> btrfsOrphanDelete(String poolName, String kindDir, String name) {
        if (!dev.incusspawn.incus.BtrfsUsage.isSafePoolName(poolName)) return Optional.empty();
        if (!isSafeSubvolumeKind(kindDir)) return Optional.empty();
        // A leading '.' or '-' is rejected outright: '.' and '..' are themselves valid
        // A-Za-z0-9._- strings, and the agent's own mirrored check closes the same gap on its
        // side, but this one must agree or a client-side-only name could still reach it some
        // other way in the future (review on #874).
        if (!isSafeSubvolumeName(name)) return Optional.empty();
        return send("btrfs-orphan-delete " + poolName + " " + kindDir + " " + name);
    }

    /** The subvolume names {@link #btrfsOrphanDelete} sends; mirrors the agent's check. */
    static boolean isSafeSubvolumeName(String name) {
        return name != null && !name.startsWith(".") && !name.startsWith("-")
                && SAFE_NAME.matcher(name).matches();
    }

    /**
     * The name {@link #supportsOrphanDelete} probes with: one the agent accepts and no instance's
     * subvolume can have, so the probe never reaches a delete (design/storage.md "Orphaned
     * subvolumes and dangling records").
     */
    static final String ORPHAN_DELETE_PROBE = "isx.orphan-delete.probe";

    /**
     * Whether this appliance's agent recognizes {@code btrfs-orphan-delete} at all, so a caller
     * can offer that remediation only where it can work and keep {@code isx vm reset} as the
     * only option on an older appliance (review on #874). Probes with {@link #ORPHAN_DELETE_PROBE},
     * a name Incus never gives an instance's subvolume: on a supported appliance that reaches
     * {@code btrfs subvolume show}, which fails and replies {@code error: not a subvolume}, never
     * the Incus re-check or the delete. {@code false} on any reply this probe did not expect,
     * including a timeout, so a flaky agent does not get offered the destructive remediation either.
     */
    public static boolean supportsOrphanDelete(String poolName) {
        if (!dev.incusspawn.incus.BtrfsUsage.isSafePoolName(poolName)) return false;
        return isOrphanDeleteSupported(
                send("btrfs-orphan-delete " + poolName + " containers " + ORPHAN_DELETE_PROBE));
    }

    /** The decision {@link #supportsOrphanDelete} makes from a probe reply; package-private for tests. */
    static boolean isOrphanDeleteSupported(Optional<String> reply) {
        return reply.isPresent() && "error: not a subvolume".equals(reply.get());
    }
}
