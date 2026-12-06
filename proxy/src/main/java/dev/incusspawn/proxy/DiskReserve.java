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
 * It warns once when it starts refusing and once when it admits again what it refused (#2982),
 * so a store that stopped storing on a full disk does not look like one working normally.
 */
final class DiskReserve {

    static final long MAX_KEEP_FREE = 4L * 1024 * 1024 * 1024;
    static final long RESAMPLE_BYTES = 8L * 1024 * 1024;
    static final long RESAMPLE_MILLIS = 1000;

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
    /**
     * The smallest write refused since the last admitted one at least as large, or 0 when not
     * refusing: a small write admitted beside a large one refused says nothing about room for it.
     */
    private long refused;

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
            // Room for one byte says nothing about a larger write refused, and no room starts refusing
            say = room || refused > 0 ? null : settle(1, false);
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
            say = settle(Math.max(n, 1), admitted);
        }
        if (say != null) say.run();
        maybeResample();
        return admitted;
    }

    /** What is reserved and not yet written or given back. */
    synchronized long pending() {
        return pending;
    }

    /** Whether it is refusing writes: from the first refusal until it admits one as large again. */
    synchronized boolean refusing() {
        return refused > 0;
    }

    /** Moves between refusing and admitting on the answer for {@code n} bytes; what to log, if it moved. */
    private Runnable settle(long n, boolean admitted) {
        if (admitted) {
            if (refused == 0 || n < refused) return null;
            refused = 0;
            return () -> ProxyLog.info("The host's disk has room again: " + store + " stores again ("
                    + describe() + ")");
        }
        var started = refused == 0;
        refused = started ? n : Math.min(refused, n);
        if (!started) return null;
        var why = describe();
        return () -> ProxyLog.warn("The host's disk is nearly full: " + store + " stores only what fits ("
                + why + ")", "It stores in full again once the host has more disk space free");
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
        }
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
