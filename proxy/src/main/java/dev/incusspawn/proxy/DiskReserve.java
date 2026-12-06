package dev.incusspawn.proxy;

import java.io.IOException;
import java.util.function.LongSupplier;

/**
 * Keeps one of the proxy's stores, the spool, the confirmed cache or the artifact cache, from
 * filling the host's disk (#1315): it leaves free min(15% of the filesystem, 4 GiB), journald's
 * {@code SystemKeepFree} default, the rule the same host's logger already keeps.
 * <p>
 * Free space is sampled, never asked per write, and a sample is out of date from the moment it is
 * taken: a write is admitted only if the sample, less every write still pending and every write
 * completed since the sample began, leaves the reserve free. A new sample is taken off the event
 * loop every {@link #RESAMPLE_BYTES} written or {@link #RESAMPLE_MILLIS}, whichever comes first.
 * Space a closed spool gave back counts only from the next sample on.
 * <p>
 * It warns once when the disk is nearly full, its headroom past the reserve under
 * {@link #SHORT_HEADROOM}, and once when a sample shows headroom again (#2982), so a store that
 * stopped storing does not look like one working normally. A single write larger than ample
 * headroom is refused with a line of its own, without that state: smaller writes still fit.
 */
final class DiskReserve {

    static final long MAX_KEEP_FREE = 4L * 1024 * 1024 * 1024;
    static final long RESAMPLE_BYTES = 8L * 1024 * 1024;
    static final long RESAMPLE_MILLIS = 1000;
    /** Headroom past the reserve under which a refusal means the disk is nearly full, not that one write is large. */
    static final long SHORT_HEADROOM = RESAMPLE_BYTES;
    /** How often a refused write larger than the headroom is logged, at most. */
    static final long OVERSIZED_LOG_MILLIS = 60_000;

    /** The filesystem the store writes to. */
    interface Probe {
        long usable() throws IOException;

        long total() throws IOException;
    }

    /** Runs a blocking task off the event loop. */
    interface Blocking {
        void run(Runnable task);
    }

    private final Probe probe;
    private final Blocking blocking;
    private final LongSupplier clock;
    private final long keepFree;
    // What the warnings call the store, such as "the spool"
    private final String store;

    private long sampled;
    private long sampledAt;
    private boolean sampling;
    private long pending;
    private long written;
    /** {@link #written} when the current sample began: what was written since is not in it. */
    private long writtenAtSample;
    private long writtenAtLastResample;
    // The disk is nearly full: from a refusal with short headroom until a sample shows it again
    private boolean full;
    private long oversizedLoggedAt = Long.MIN_VALUE / 2;

    DiskReserve(String store, Probe probe, Blocking blocking, LongSupplier clock) throws IOException {
        this.store = store;
        this.probe = probe;
        this.blocking = blocking;
        this.clock = clock;
        this.keepFree = keepFree(probe.total());
        this.sampled = probe.usable();
        this.sampledAt = clock.getAsLong();
    }

    /** The reserve of the filesystem holding {@code dir}, sampled off the event loop of {@code vertx} (blocking). */
    static DiskReserve of(String store, java.nio.file.Path dir, io.vertx.core.Vertx vertx) throws IOException {
        var fileStore = java.nio.file.Files.getFileStore(dir);
        return new DiskReserve(store, new Probe() {
            @Override
            public long usable() throws IOException {
                return fileStore.getUsableSpace();
            }

            @Override
            public long total() throws IOException {
                return fileStore.getTotalSpace();
            }
        }, task -> vertx.executeBlocking(() -> {
            task.run();
            return null;
        }, false), System::currentTimeMillis);
    }

    static long keepFree(long total) {
        return Math.min(total * 15 / 100, MAX_KEEP_FREE);
    }

    /** Whether anything can be written at all: the check made before a body is accepted. */
    boolean hasRoom() {
        boolean room;
        Runnable say;
        synchronized (this) {
            room = free() > keepFree;
            say = room ? null : refused(1);
        }
        if (say != null) say.run();
        // Also when there is none: a sample may show space given back since
        maybeResample();
        return room;
    }

    /** What the sample says is free, less what was written since it and what is pending. */
    synchronized long free() {
        return sampled - pending - (written - writtenAtSample);
    }

    /** Reserves {@code n} bytes about to be written, or false when that would eat into the reserve. */
    boolean admit(long n) {
        boolean admitted;
        Runnable say;
        synchronized (this) {
            admitted = free() - n >= keepFree;
            if (admitted) pending += n;
            say = admitted ? null : refused(n);
        }
        if (say != null) say.run();
        maybeResample();
        return admitted;
    }

    /** What is reserved and not yet written or given back. */
    synchronized long pending() {
        return pending;
    }

    /** Whether the disk is nearly full: from a refusal with short headroom until a sample shows headroom again. */
    synchronized boolean refusing() {
        return full;
    }

    /** What the headroom past the reserve is, as far as the sample and the writes since it say. */
    private long headroom() {
        return free() - keepFree;
    }

    /** A write of {@code n} bytes was refused; what to log, if anything. */
    private Runnable refused(long n) {
        var why = describe();
        if (headroom() >= SHORT_HEADROOM) {
            // One large write, with room to spare for the rest: not a full disk.
            // Not said while the nearly-full warning stands, which it would contradict
            if (full) return null;
            var now = clock.getAsLong();
            if (now - oversizedLoggedAt < OVERSIZED_LOG_MILLIS) return null;
            oversizedLoggedAt = now;
            return () -> ProxyLog.info("Not stored by " + store + ": a write of " + mib(n)
                    + ", more than the host can spare (" + why + "); smaller writes are still stored");
        }
        if (full) return null;
        full = true;
        return () -> ProxyLog.warn("The host's disk is nearly full: " + store + " stopped storing ("
                + why + ")", "It stores again once the host has more disk space free");
    }

    private void maybeResample() {
        long startedWith;
        synchronized (this) {
            if (sampling || (written - writtenAtLastResample < RESAMPLE_BYTES
                    && clock.getAsLong() - sampledAt < RESAMPLE_MILLIS)) {
                return;
            }
            sampling = true;
            writtenAtLastResample = written;
            startedWith = written;
        }
        try {
            blocking.run(() -> sample(startedWith));
        } catch (RuntimeException e) {
            ProxyLog.warn("Could not sample the free disk space of " + store + ": " + e.getMessage());
            synchronized (this) {
                sampling = false;
            }
        }
    }

    private void sample(long startedWith) {
        Runnable say = null;
        long usable = -1;
        try {
            usable = probe.usable();
        } catch (IOException | RuntimeException e) {
            ProxyLog.warn("Could not read the free disk space of " + store + ": " + e.getMessage());
        }
        synchronized (this) {
            if (usable >= 0) {
                sampled = usable;
                writtenAtSample = startedWith;
            }
            sampledAt = clock.getAsLong();
            sampling = false;
            // Twice the threshold, so a disk hovering at it does not repeat the warning every sample;
            // only a sample that read the disk, never one that failed, says it has room again
            if (usable >= 0 && full && headroom() >= 2 * SHORT_HEADROOM) {
                full = false;
                var why = describe();
                say = () -> ProxyLog.info("The host's disk has room again: " + store + " stores again (" + why + ")");
            }
        }
        if (say != null) say.run();
    }

    /** A reserved write reached the disk. */
    synchronized void written(long n) {
        pending -= n;
        written += n;
    }

    /** A reserved write never happened, or failed. */
    synchronized void abandoned(long n) {
        pending -= n;
    }

    /** For the refusal: what the host has, and keeps. */
    synchronized String describe() {
        return "the host has " + mib(Math.max(0, free())) + " free for it and keeps " + mib(keepFree);
    }

    /**
     * Space reserved piecemeal for one file whose final size need not be known up front. Each
     * write that reaches the disk moves its share from pending to written, as the spool's do, so
     * a sample taken meanwhile does not count those bytes twice; what is still pending is given
     * back once the file is kept or dropped. Space a dropped file gave back counts from the next
     * sample on.
     */
    final class Claim {
        // Reserved and not yet written, and the whole claimed so far
        private long pending;
        private long claimed;

        /** Reserves {@code n} more bytes, or false when that would eat into the reserve. */
        synchronized boolean grow(long n) {
            if (!admit(n)) return false;
            pending += n;
            claimed += n;
            return true;
        }

        /** What it has claimed in all, written or not. */
        synchronized long claimed() {
            return claimed;
        }

        /** {@code n} of its bytes reached the disk. */
        synchronized void wrote(long n) {
            var share = Math.min(n, pending);
            written(share);
            pending -= share;
        }

        /** The file stays on disk: what is still pending counts as written. */
        synchronized void kept() {
            written(pending);
            pending = 0;
        }

        /** The file is gone, or never was. */
        synchronized void dropped() {
            abandoned(pending);
            pending = 0;
        }
    }

    private static String mib(long bytes) {
        return bytes / (1024 * 1024) + " MiB";
    }
}
