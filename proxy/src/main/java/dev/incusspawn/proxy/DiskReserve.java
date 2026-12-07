package dev.incusspawn.proxy;

import java.io.IOException;
import java.util.function.LongSupplier;

/**
 * Keeps the proxy's stores, the spool, the confirmed cache and the artifact cache, from filling
 * the host's disk (#1315), one reserve per filesystem whichever of them write to it: it leaves free min(15% of the filesystem, 4 GiB), journald's
 * {@code SystemKeepFree} default, the rule the same host's logger already keeps.
 * <p>
 * Free space is sampled, never asked per write, and a sample is out of date from the moment it is
 * taken: a write is admitted only if the sample, less every write still pending and every write
 * completed since the sample began, leaves the reserve free. A new sample is taken off the event
 * loop every {@link #RESAMPLE_BYTES} written or {@link #RESAMPLE_MILLIS}, whichever comes first.
 * Space a closed spool gave back counts only from the next sample on.
 * <p>
 * A cache's copy may not take the free space below {@link #SPOOL_SHARE} above the reserve
 * ({@link Floor}): it is served whether stored or not, while a body the spool cannot hold is
 * answered 507, so a large pending download never refuses a request body.
 * <p>
 * For each floor it warns once when the disk is nearly full, its headroom past that floor under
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
    /**
     * Headroom past the reserve the caches leave to the spool: a cache's copy is served whether
     * it is stored or not, a body the spool must hold is answered 507 when it cannot be.
     */
    static final long SPOOL_SHARE = 1024L * 1024 * 1024;

    /** How far down a write may take the free space: the spool to the reserve, a cache to the spool's share above it. */
    enum Floor {
        SPOOL(0, "the spool"),
        CACHE(SPOOL_SHARE, "the caches");

        final long above;
        final String label;

        Floor(long above, String label) {
            this.above = above;
            this.label = label;
        }
    }

    /** The filesystem the stores write to. */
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
    // What the warnings call the stores sharing it, such as "the spool", in the order they joined
    private final java.util.Set<String> stores = new java.util.concurrent.CopyOnWriteArraySet<>();

    private long sampled;
    private long sampledAt;
    private boolean sampling;
    private long pending;
    private long written;
    /** {@link #written} when the current sample began: what was written since is not in it. */
    private long writtenAtSample;
    private long writtenAtLastResample;
    // Per floor, the disk is nearly full for it: from a refusal with short headroom until a sample shows it again
    private final boolean[] full = new boolean[Floor.values().length];
    // Per floor, when a refused oversized write was last said; far enough back that the first one is
    private final long[] oversizedLoggedAt = new long[Floor.values().length];

    DiskReserve(String store, Probe probe, Blocking blocking, LongSupplier clock) throws IOException {
        stores.add(store);
        java.util.Arrays.fill(oversizedLoggedAt, Long.MIN_VALUE / 2);
        this.probe = probe;
        this.blocking = blocking;
        this.clock = clock;
        this.keepFree = keepFree(probe.total());
        this.sampled = probe.usable();
        this.sampledAt = clock.getAsLong();
    }

    // One reserve per filesystem, whichever stores write to it (#2982)
    private static final java.util.Map<java.nio.file.FileStore, DiskReserve> SHARED =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The reserve of the filesystem holding {@code dir}, shared by every store that writes to it
     * (blocking: it may sample the filesystem). Shared, so each store counts the others' pending
     * writes: two reserves of one disk would each see the whole headroom, and together write
     * past it. It samples on a thread of its own, so no store's event loop owns it.
     */
    static DiskReserve of(String store, java.nio.file.Path dir) throws IOException {
        var fileStore = java.nio.file.Files.getFileStore(dir);
        return shared(SHARED, fileStore, store, () -> new DiskReserve(store, new Probe() {
            @Override
            public long usable() throws IOException {
                return fileStore.getUsableSpace();
            }

            @Override
            public long total() throws IOException {
                return fileStore.getTotalSpace();
            }
        }, task -> Thread.ofVirtual().name("isx-disk-sample").start(task), System::currentTimeMillis));
    }

    /** Makes a reserve. */
    interface Maker {
        DiskReserve make() throws IOException;
    }

    /** The reserve in {@code shared} for {@code key}, made by {@code maker} the first time, joined by {@code store}. */
    static <K> DiskReserve shared(java.util.Map<K, DiskReserve> shared, K key, String store, Maker maker)
            throws IOException {
        DiskReserve reserve;
        synchronized (shared) {
            reserve = shared.get(key);
            if (reserve == null) {
                reserve = maker.make();
                shared.put(key, reserve);
            }
        }
        reserve.stores.add(store);
        return reserve;
    }

    /** What the warnings call the stores sharing it. */
    String stores() {
        var names = java.util.List.copyOf(stores);
        if (names.size() < 2) return String.join("", names);
        return String.join(", ", names.subList(0, names.size() - 1)) + " and " + names.getLast();
    }

    static long keepFree(long total) {
        return Math.min(total * 15 / 100, MAX_KEEP_FREE);
    }

    /** Whether anything can be written at all: the check made before a body is accepted. */
    boolean hasRoom() {
        boolean room;
        Runnable say;
        long startedWith;
        synchronized (this) {
            room = free() > keepFree;
            say = room ? null : refused(Floor.SPOOL, Floor.SPOOL.label, 1);
            // Also when there is none: a sample may show space given back since
            startedWith = claimResampleLocked();
        }
        if (say != null) say.run();
        if (startedWith >= 0) dispatchResample(startedWith);
        return room;
    }

    /** What the sample says is free, less what was written since it and what is pending. */
    synchronized long free() {
        return sampled - pending - (written - writtenAtSample);
    }

    /** Reserves {@code n} bytes of a body the spool must hold, or false when that would eat into the reserve. */
    boolean admit(long n) {
        return admit(Floor.SPOOL, Floor.SPOOL.label, n);
    }

    /**
     * Reserves {@code n} bytes of a copy {@code store} keeps, or false when that would eat into
     * the reserve or the spool's share above it ({@link #SPOOL_SHARE}).
     */
    boolean admitCache(String store, long n) {
        return admit(Floor.CACHE, store, n);
    }

    private boolean admit(Floor floor, String store, long n) {
        boolean admitted;
        Runnable say;
        long startedWith;
        synchronized (this) {
            admitted = free() - n >= keepFree + floor.above;
            if (admitted) pending += n;
            say = admitted ? null : refused(floor, store, n);
            startedWith = claimResampleLocked();
        }
        if (say != null) say.run();
        if (startedWith >= 0) dispatchResample(startedWith);
        return admitted;
    }

    /** What is reserved and not yet written or given back. */
    synchronized long pending() {
        return pending;
    }

    /** Whether the disk is nearly full for {@code floor}: from a refusal with short headroom until a sample shows headroom again. */
    synchronized boolean refusing(Floor floor) {
        return full[floor.ordinal()];
    }

    /** Whether the disk is nearly full for either floor. */
    synchronized boolean refusing() {
        return refusing(Floor.SPOOL) || refusing(Floor.CACHE);
    }

    /** What the headroom past {@code floor} is, as far as the sample and the writes since it say. */
    private long headroom(Floor floor) {
        return free() - keepFree - floor.above;
    }

    /** A write of {@code n} bytes for {@code store} was refused at {@code floor}; what to log, if anything. */
    private Runnable refused(Floor floor, String store, long n) {
        var why = describe(floor);
        var f = floor.ordinal();
        if (headroom(floor) >= SHORT_HEADROOM) {
            // One large write, with room to spare for the rest: not a full disk.
            // Not said while the nearly-full warning stands, which it would contradict
            if (full[f]) return null;
            var now = clock.getAsLong();
            if (now - oversizedLoggedAt[f] < OVERSIZED_LOG_MILLIS) return null;
            oversizedLoggedAt[f] = now;
            return () -> ProxyLog.info("Not stored in " + store + ": a write of " + mib(n)
                    + ", more than the host can spare for it (" + why + "); smaller writes are still stored");
        }
        if (full[f]) return null;
        full[f] = true;
        return floor == Floor.SPOOL
                ? () -> ProxyLog.warn("The host's disk is nearly full: the spool stopped storing request bodies,"
                        + " and those that need it are answered 507 (" + why + ")",
                        "It stores again once the host has more disk space free")
                : () -> ProxyLog.warn("The host's disk is nearly full: the caches stopped storing, and serve"
                        + " what they would have stored uncached (" + why + ")",
                        "They store again once the host has more disk space free");
    }

    /** Checks under {@code this}'s monitor whether a new sample is due; returns {@code written} when claimed, else -1. */
    private long claimResampleLocked() {
        if (sampling || (written - writtenAtLastResample < RESAMPLE_BYTES
                && clock.getAsLong() - sampledAt < RESAMPLE_MILLIS)) {
            return -1;
        }
        sampling = true;
        writtenAtLastResample = written;
        return written;
    }

    private void dispatchResample(long startedWith) {
        try {
            blocking.run(() -> sample(startedWith));
        } catch (RuntimeException e) {
            ProxyLog.warn("Could not sample the free disk space of " + stores() + ": " + e.getMessage());
            synchronized (this) {
                sampling = false;
            }
        }
    }

    private void sample(long startedWith) {
        try {
            sampleNow(startedWith);
        } finally {
            // Whatever ended it, on its own thread nobody else would notice: the next one may start
            synchronized (this) {
                sampling = false;
            }
        }
    }

    private void sampleNow(long startedWith) {
        Runnable say = null;
        long usable = -1;
        try {
            usable = probe.usable();
        } catch (IOException | RuntimeException e) {
            ProxyLog.warn("Could not read the free disk space of " + stores() + ": " + e.getMessage());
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
            for (var floor : Floor.values()) {
                var f = floor.ordinal();
                if (usable >= 0 && full[f] && headroom(floor) >= 2 * SHORT_HEADROOM) {
                    full[f] = false;
                    var line = "The host's disk has room again for " + floor.label + " (" + describe(floor) + ")";
                    var before = say;
                    say = () -> {
                        if (before != null) before.run();
                        ProxyLog.info(line);
                    };
                }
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
        return describe(Floor.SPOOL);
    }

    /** For a refusal at {@code floor}: what the host has, and keeps below it. */
    synchronized String describe(Floor floor) {
        return "the host has " + mib(Math.max(0, free())) + " free for it and keeps " + mib(keepFree + floor.above);
    }

    /**
     * How much a streaming write lets land before it moves it from pending to written, so it does
     * not take the reserve's monitor for every socket chunk. A sample taken meanwhile sees those
     * bytes on disk while they are still pending and counts them twice, at most this much per
     * write under way: it refuses early, never late. Far below {@link #RESAMPLE_BYTES}.
     */
    static final long WRITE_BATCH_BYTES = 256 * 1024;

    /**
     * Space reserved piecemeal for one file whose final size need not be known up front. What
     * reaches the disk moves from pending to written once per {@link #WRITE_BATCH_BYTES}, so a
     * sample taken meanwhile may count up to that much twice and refuse early, never late; the
     * rest, written or still pending, is settled once the file is kept or dropped. Space a dropped
     * file gave back counts from the next sample on.
     */
    final class Claim {
        // What the warnings call the cache it writes for
        private final String store;
        // Reserved and not yet written, buffered written bytes not yet reported, and total claimed
        private long pending;
        private long unflushed;
        private long claimed;

        Claim(String store) {
            this.store = store;
        }

        /** Reserves {@code n} more bytes, or false when that would eat into the reserve or the spool's share. */
        synchronized boolean grow(long n) {
            if (!admitCache(store, n)) return false;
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
            pending -= share;
            unflushed += share;
            if (unflushed >= WRITE_BATCH_BYTES) {
                written(unflushed);
                unflushed = 0;
            }
        }

        /** The file stays on disk: what is still pending counts as written. */
        synchronized void kept() {
            var total = unflushed + pending;
            unflushed = 0;
            pending = 0;
            if (total > 0) written(total);
        }

        /** The file is gone, or never was. */
        synchronized void dropped() {
            var flushed = unflushed;
            var left = pending;
            unflushed = 0;
            pending = 0;
            if (flushed > 0) written(flushed);
            if (left > 0) abandoned(left);
        }
    }

    private static String mib(long bytes) {
        return bytes / (1024 * 1024) + " MiB";
    }
}
