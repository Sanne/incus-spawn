package dev.incusspawn.proxy;

/**
 * Counts Maven/Gradle cache hits between two log lines. A build asks for thousands
 * of artifacts, and a line per hit, written on the event loop, cost more than
 * serving a hit on trust does; the proxy logs a summary instead, at most every
 * {@link #INTERVAL_SECONDS} and never while idle. Evictions, errors and newly
 * cached artifacts are still logged one by one.
 * <p>
 * Downloads it served but did not cache are counted the same way, by reason (#2982): a build
 * downloading the same artifacts on every run would otherwise only look slow.
 */
final class ArtifactCacheStats {

    static final int INTERVAL_SECONDS = 5;

    enum Hit {
        /** Last confirmation still fresh: served with no upstream request. */
        TRUSTED,
        /** Aging confirmation: served, and confirmed again in the background. */
        TRUSTED_CHECKING,
        /** Confirmed with upstream before it was served. */
        CONFIRMED,
        /** Upstream unreachable, so served unconfirmed. */
        UNCONFIRMED,
        /** Imported from the host's {@code ~/.m2} once upstream confirmed it. */
        HOST_COPY
    }

    enum Declined {
        /** Upstream gave no checksum it could be verified against. */
        NO_CHECKSUM,
        /** Its bytes did not match upstream's checksum. */
        MISMATCH,
        /** A gzip body that expanded past {@link ArtifactCacheHandler#gunzipLimit}. */
        OVER_GZIP_BOUND,
        /** Writing it would have eaten into the disk's reserve ({@link DiskReserve}). */
        NO_DISK_ROOM,
        /** Its temp file could not be opened, written or read back, a corrupt gzip body included. */
        FAILED
    }

    // Counts and bytes change together, so a hit is never split across two summaries.
    // One uncontended monitor per hit is noise next to the file I/O that serves it.
    private final long[] counts = new long[Hit.values().length];
    private long bytes;
    private long npmHits;
    private long npmBytes;
    private long registryHits;
    private long registryBytes;
    private final long[] declined = new long[Declined.values().length];

    synchronized void record(Hit hit, long size) {
        counts[hit.ordinal()]++;
        if (size > 0) bytes += size;
    }

    synchronized void recordDeclined(Declined why) {
        declined[why.ordinal()]++;
    }

    synchronized void recordNpm(long size) {
        npmHits++;
        if (size > 0) npmBytes += size;
    }

    synchronized void recordRegistry(long size) {
        registryHits++;
        if (size > 0) registryBytes += size;
    }

    /** Hits counted since the last summary. */
    synchronized long pending() {
        long total = npmHits + registryHits;
        for (var c : counts) total += c;
        for (var c : declined) total += c;
        return total;
    }

    /** The summary of the hits since the last call, resetting the counts, or null when there were none. */
    String drain() {
        long[] n;
        long total = 0;
        long served;
        synchronized (this) {
            n = counts.clone();
            java.util.Arrays.fill(counts, 0);
            served = bytes;
            bytes = 0;
        }
        for (var c : n) total += c;
        if (total == 0) return null;
        var line = new StringBuilder("Maven/Gradle cache: ").append(total)
                .append(total == 1 ? " hit, " : " hits, ").append(ArtifactCacheHandler.formatSize(served)).append(" (");
        var sep = "";
        for (var hit : Hit.values()) {
            if (n[hit.ordinal()] == 0) continue;
            line.append(sep).append(n[hit.ordinal()]).append(' ').append(label(hit));
            sep = ", ";
        }
        return line.append(")").toString();
    }

    /** The downloads not cached since the last call, by reason, resetting the counts, or null when there were none. */
    String drainDeclined() {
        long[] n;
        synchronized (this) {
            n = declined.clone();
            java.util.Arrays.fill(declined, 0);
        }
        long total = 0;
        for (var c : n) total += c;
        if (total == 0) return null;
        var line = new StringBuilder("Cache: ").append(total)
                .append(total == 1 ? " download not cached (" : " downloads not cached (");
        var sep = "";
        for (var why : Declined.values()) {
            if (n[why.ordinal()] == 0) continue;
            line.append(sep).append(n[why.ordinal()]).append(' ').append(label(why));
            sep = ", ";
        }
        return line.append(")").toString();
    }

    String drainNpm() {
        long hits;
        long served;
        synchronized (this) {
            hits = npmHits;
            served = npmBytes;
            npmHits = 0;
            npmBytes = 0;
        }
        return hits == 0 ? null : "npm cache: " + hits + (hits == 1 ? " hit, " : " hits, ")
                + ArtifactCacheHandler.formatSize(served);
    }

    String drainRegistry() {
        long hits;
        long served;
        synchronized (this) {
            hits = registryHits;
            served = registryBytes;
            registryHits = 0;
            registryBytes = 0;
        }
        return hits == 0 ? null : "Registry cache: " + hits + (hits == 1 ? " hit, " : " hits, ")
                + ArtifactCacheHandler.formatSize(served);
    }

    private static String label(Declined why) {
        return switch (why) {
            case NO_CHECKSUM -> "no usable checksum";
            case MISMATCH -> "checksum mismatch";
            case OVER_GZIP_BOUND -> "past the gzip bound";
            case NO_DISK_ROOM -> "no disk room";
            case FAILED -> "failed to store";
        };
    }

    private static String label(Hit hit) {
        return switch (hit) {
            case TRUSTED -> "served on a fresh confirmation";
            case TRUSTED_CHECKING -> "served while confirming again";
            case CONFIRMED -> "confirmed first";
            case UNCONFIRMED -> "unconfirmed, upstream unreachable";
            case HOST_COPY -> "from ~/.m2";
        };
    }
}
