package dev.incusspawn.lifecycle;

import dev.incusspawn.incus.HostSideStartFailure;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.LeftoverVm;
import dev.incusspawn.util.Output;

import java.util.List;
import java.util.function.Supplier;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.literal;

/**
 * One more start for a VM that Incus stopped by telling a healthy QEMU to quit (#2675).
 *
 * <p>Incus 6.23 has been seen to do so milliseconds into a start, about once in 150 starts, which
 * cost a whole build. Its monitor log says so ({@link HostSideStartFailure}), and the VM is
 * stopped, so starting it again costs about a second. The failed start already consumed the first
 * start's template application. A guest that died on its own shuts down for another reason and is
 * never retried, and neither is a second host-side stop: one that persists costs one extra start
 * and is then reported as before.
 *
 * <p>The VM reads {@code Stopped} before Incus has torn the failed start down: after such a stop
 * Incus unmounts the config drive and removes the tap and the disks a moment later. So the start
 * again waits until the VM reads {@code Stopped} and this host shows neither a QEMU process nor a
 * device mount for it ({@link LeftoverVm.Host}), for at most {@link #SETTLE_LIMIT_MS}. A start that
 * landed in that teardown once left a QEMU Incus had lost, which failed every later build of its
 * template (#3438). On a Mac the host shows neither, so there it waits for the status alone.
 *
 * <p>Used by the code that owns a start, around the wait for its guest; the wait itself only
 * classifies, since it does not own the start. A wait that succeeds costs no request here.
 */
public final class HostSideStart {

    private HostSideStart() {}

    /** How long the start again waits for the failed start's teardown before it goes ahead anyway. */
    static final long SETTLE_LIMIT_MS = 30_000;

    /** {@link #SETTLE_LIMIT_MS}, which a test shortens. */
    static long settleLimitMs = SETTLE_LIMIT_MS;

    /** How often it looks again meanwhile. */
    static long settlePauseMs = 250;

    /** What this host shows of Incus's VM processes and device mounts; a test's stand-in replaces it. */
    static volatile Supplier<LeftoverVm.Host> host = LeftoverVm.Host::read;

    /**
     * {@code ready}, the wait for the started VM {@code name}; when it reports a host-side stop,
     * say so to {@code out}, wait for the failed start's teardown, start the VM again with
     * {@code start}, the caller's own start with whatever handling of its failures that has, and
     * wait once more.
     */
    public static <T> T retryOnce(IncusClient incus, InstanceName name, Output out, Runnable start, Supplier<T> ready) {
        try {
            return ready.get();
        } catch (HostSideStartFailure e) {
            out.warn(format("Incus stopped VM %s while it was starting, so isx is starting it again.", name),
                    literal("Incus sometimes does this to a healthy VM on a busy host."));
            try {
                awaitTeardown(incus, name, out);
                start.run();
            } catch (RuntimeException startFailed) {
                // Why it stopped stays with the start that could not follow it
                startFailed.addSuppressed(e);
                throw startFailed;
            }
            return ready.get();
        }
    }

    /** {@link #retryOnce(IncusClient, InstanceName, Output, Runnable, Supplier)}, starting it again as a build or branch starts it. */
    public static <T> T retryOnce(IncusClient incus, InstanceName name, Output out, Supplier<T> ready) {
        return retryOnce(incus, name, out, () -> InstanceLifecycle.startInstance(incus, name, out), ready);
    }

    /**
     * Wait until {@code name} reads {@code Stopped} and this host shows neither a QEMU process nor
     * a device mount for it, or {@link #SETTLE_LIMIT_MS} passed, then say to {@code out} what still
     * shows: the start that follows then fails on it, if it fails. A status Incus does not give
     * counts as not stopped.
     */
    static void awaitTeardown(IncusClient incus, InstanceName name, Output out) {
        long deadline = System.nanoTime() + settleLimitMs * 1_000_000;
        while (true) {
            boolean stopped;
            try {
                var meta = incus.instanceMetadataOrThrow(name.value());
                var status = meta == null ? "" : meta.pathText("status", "");
                stopped = status.isEmpty() || "Stopped".equals(status);
            } catch (RuntimeException cannotTell) {
                stopped = false;
            }
            var shown = host.get();
            var pids = shown.qemus().getOrDefault(name.value(), List.of());
            var mounts = shown.mounts().getOrDefault(name.value(), List.of());
            if (stopped && pids.isEmpty() && mounts.isEmpty()) return;
            if (System.nanoTime() > deadline) {
                if (!pids.isEmpty()) {
                    var listed = String.join(" ", pids.stream().map(String::valueOf).toList());
                    out.warn(format("QEMU process %s of VM %s is still running after Incus stopped the VM, so its start again may fail.",
                                    line(listed), name),
                            format("If it fails, end that process with 'sudo kill %s', which needs root, and try again.", line(listed)));
                } else if (!mounts.isEmpty()) {
                    out.warn(format("%s is still mounted after Incus stopped VM %s, so its start again may fail.",
                            line(mounts.getFirst()), name));
                }
                return;
            }
            try {
                Thread.sleep(settlePauseMs);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
