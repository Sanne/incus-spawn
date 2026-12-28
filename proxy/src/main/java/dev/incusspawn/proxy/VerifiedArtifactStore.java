package dev.incusspawn.proxy;

import dev.incusspawn.util.HostFile;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.SequencedMap;

/**
 * On-disk half of the Maven/Gradle artifact cache: an artifact plus the stored
 * copies of the sidecars upstream published for it, kept next to each other.
 * <p>
 * Invariants:
 * <ul>
 *   <li>An artifact is only committed after its bytes matched a checksum from
 *       upstream, and that checksum is committed with it as a sidecar.</li>
 *   <li>A stored checksum sidecar always describes the artifact beside it: it was
 *       either committed with it or checked against its hash before being stored.</li>
 *   <li>The stored checksum's modification time is when upstream last confirmed
 *       the artifact: set to the time of the lookup a commit was verified on, and
 *       again on every match by an answer that could have evicted it. Renewing it is
 *       best-effort: a file the proxy cannot re-stamp just ages, and gets confirmed
 *       before it is served. A commit never replaces a copy confirmed after its own
 *       lookup.</li>
 *   <li>Commit, reconcile and evict for one artifact are serialized, so a store
 *       racing an eviction cannot leave a sidecar next to an artifact it does not
 *       describe. Hashing, which can take long for a large artifact, happens
 *       outside that lock.</li>
 * </ul>
 * All methods block; call them from a worker thread.
 */
final class VerifiedArtifactStore {

    private VerifiedArtifactStore() {}

    /** What a fresh sidecar answer did to the cached artifact. */
    enum Outcome {
        /** The cached artifact is confirmed to be what upstream describes. */
        MATCHED,
        /** The cached artifact no longer matches upstream (or was withdrawn) and was removed. */
        EVICTED,
        /**
         * The answer contradicts the cached artifact, but the caller did not allow
         * this sidecar to evict it; nothing was changed.
         */
        DISAGREES,
        /** Nothing was decided: no cached artifact, or an answer that says nothing about it. */
        UNCHANGED,
        /**
         * Upstream confirmed the cached artifact after this answer's lookup, so the
         * answer is older news; nothing was changed.
         */
        SUPERSEDED
    }

    private static final Object[] LOCKS = new Object[64];
    static {
        for (int i = 0; i < LOCKS.length; i++) LOCKS[i] = new Object();
    }

    /** For {@link #verifyAndCommit(Path, Path, Sidecar, byte[], boolean, SequencedMap, Instant)}: no file beside the artifact. */
    static final SequencedMap<String, byte[]> NOTHING_ALONGSIDE = Collections.emptySortedMap();

    static Object lockFor(Path artifact) {
        return LOCKS[Math.floorMod(artifact.hashCode(), LOCKS.length)];
    }

    /** What became of a download given to {@link #verifyAndCommit}. */
    enum Commit {
        /** It matched, and is now the cached copy. */
        COMMITTED,
        /**
         * It matched, but upstream confirmed the cached copy after this download's lookup,
         * so that copy stays and the download is dropped.
         */
        SUPERSEDED,
        /** It did not match, and was dropped. */
        REJECTED
    }

    /**
     * Commit a downloaded file if it matches the expected checksum; otherwise
     * delete the download. With {@code storeSidecar}, the checksum is committed
     * beside it as that sidecar, replacing any sidecars stored for a previous copy.
     *
     * @param expected the checksum, as a sidecar body
     * @param lookedUp when upstream was asked for {@code expected} (see the full overload)
     */
    static Commit verifyAndCommit(Path download, Path artifact, Sidecar checksum,
                                  byte[] expected, boolean storeSidecar, Instant lookedUp) throws IOException {
        return verifyAndCommit(download, artifact, checksum, expected, storeSidecar, NOTHING_ALONGSIDE, lookedUp);
    }

    /**
     * {@link #verifyAndCommit(Path, Path, Sidecar, byte[], boolean, Instant)}, also committing
     * {@code alongside}: files stored beside the artifact outside {@link Sidecar}'s layout
     * (npm's {@code .etag} and {@code .shasum}), by the suffix of the artifact's name. Each
     * one stored for a previous copy goes before the artifact is replaced, and they are
     * written after it, in their order, so the one that vouches for the artifact goes last.
     * A null content only removes the previous copy's.
     * <p>
     * The file that vouches for the artifact (the checksum sidecar, else the last of
     * {@code alongside}) is stamped with {@code lookedUp}: that is when upstream confirmed
     * these bytes, not when their download finished. A cached copy whose vouching file is
     * newer than {@code lookedUp} was confirmed after this download's lookup, so it is
     * kept ({@link Commit#SUPERSEDED}): of two downloads racing a republish, the one that
     * finishes last no longer wins when its lookup came first (#1538).
     */
    static Commit verifyAndCommit(Path download, Path artifact, Sidecar checksum, byte[] expected,
                                  boolean storeSidecar, SequencedMap<String, byte[]> alongside,
                                  Instant lookedUp) throws IOException {
        return verifyAndCommit(download, artifact, checksum, expected, null, storeSidecar, alongside, lookedUp);
    }

    /**
     * {@link #verifyAndCommit(Path, Path, Sidecar, byte[], boolean, SequencedMap, Instant)} with
     * {@code precomputedHash} (lowercase hex already hashed while writing {@code download}, e.g.
     * during gzip expansion), avoiding a second full-file read from disk.
     */
    static Commit verifyAndCommit(Path download, Path artifact, Sidecar checksum, byte[] expected,
                                  String precomputedHash, boolean storeSidecar,
                                  SequencedMap<String, byte[]> alongside, Instant lookedUp) throws IOException {
        return commit(download, artifact, checksum, expected, precomputedHash, storeSidecar, alongside, lookedUp).commit();
    }

    /** What became of a download, and the copy it committed: null unless {@link Commit#COMMITTED}. */
    record Committed(Commit commit, FileState copy) {}

    private static final Committed REJECTED = new Committed(Commit.REJECTED, null);
    private static final Committed SUPERSEDED = new Committed(Commit.SUPERSEDED, null);

    private static Committed commit(Path download, Path artifact, Sidecar checksum, byte[] expected,
                                    String precomputedHash, boolean storeSidecar,
                                    SequencedMap<String, byte[]> alongside, Instant lookedUp) throws IOException {
        var hex = checksum.hex(expected);
        var actual = hex == null ? null : (precomputedHash != null ? precomputedHash : checksum.hashOf(download));
        if (hex == null || !hex.equals(actual)) {
            HostFile.delete(download).madeHere().ifPresent();
            return REJECTED;
        }
        var vouching = storeSidecar ? checksum.storedFile(artifact)
                : alongside.isEmpty() ? null : sibling(artifact, alongside.lastEntry().getKey());
        var confirmedAt = FileTime.from(lookedUp);
        // On disk before it is named: a power loss must not leave a truncated
        // artifact beside an intact checksum
        force(download);
        // So are the files beside it, before the lock: other artifacts share it, and
        // would wait out these flushes too (#3827)
        var pending = new ArrayList<Pending>();
        try {
            if (storeSidecar) pending.add(Pending.write(checksum.storedFile(artifact), expected, confirmedAt));
            for (var file : alongside.entrySet()) {
                if (file.getValue() == null) continue;
                var target = sibling(artifact, file.getKey());
                pending.add(Pending.write(target, file.getValue(), target.equals(vouching) ? confirmedAt : null));
            }
            return commitLocked(download, artifact, storeSidecar, alongside, vouching, lookedUp, pending);
        } finally {
            for (var file : pending) file.discard();
        }
    }

    /** The part of a commit that needs the lock: whether it may replace the cached copy, and the renames. */
    private static Committed commitLocked(Path download, Path artifact, boolean storeSidecar,
                                          SequencedMap<String, byte[]> alongside, Path vouching,
                                          Instant lookedUp, List<Pending> pending) throws IOException {
        synchronized (lockFor(artifact)) {
            // A vouching file left without its artifact vouches for nothing
            if (vouching != null && confirmedAfter(vouching, lookedUp) && Files.isRegularFile(artifact)) {
                HostFile.delete(download).madeHere().ifPresent();
                return SUPERSEDED;
            }
            // In this order a crash at any point leaves no sidecar describing other
            // bytes: sidecars of a previous copy go first, the checksum comes last,
            // and an artifact without a stored checksum is hashed before one is trusted
            if (storeSidecar) deleteSidecarsLocked(artifact);
            for (var suffix : alongside.keySet()) HostFile.delete(sibling(artifact, suffix)).madeHere().ifPresent();
            var replaces = Files.exists(artifact);
            // Replaced in one step, so a concurrent reader never finds it missing
            Files.move(download, artifact,
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            // Read under the lock, so it is this commit's copy and not one committed after it
            var copy = FileState.of(artifact);
            // A power loss must not keep the new checksum's name and lose the artifact's, leaving
            // it beside the old bytes. With no copy here there are none to come back, since an
            // eviction flushes its deletes (flushEviction), so a cold fill does not pay for this
            if (replaces) HostFile.forceDirectory(artifact.getParent().toRealPath());
            for (var file : pending) file.name();
            return new Committed(Commit.COMMITTED, copy);
        }
    }

    private static Path sibling(Path artifact, String suffix) {
        return artifact.resolveSibling(artifact.getFileName() + suffix);
    }

    /**
     * Bring a file from outside the cache (the host's {@code ~/.m2}) in as a
     * detached copy, and commit it if the copy matches upstream's checksum. The
     * copy is hashed, not the source, so a source changing mid-way cannot slip in.
     * <p>
     * {@code Files.copy} clones where the filesystem can ({@code copy_file_range},
     * which btrfs and XFS turn into a reflink; {@code clonefile} on APFS), so the
     * copy costs no space there and a plain copy elsewhere. A hardlink would share
     * the inode, so an in-place rewrite of the source would change the cache.
     * The copy committed is returned with the outcome, for its serve to open
     * ({@link #openForServe}).
     */
    static Committed importCopy(Path source, Path artifact, Sidecar checksum,
                             byte[] expected, Instant lookedUp) throws IOException {
        Files.createDirectories(artifact.getParent());
        var temp = CacheTemps.create(artifact.getParent(), CacheTemps.Kind.M2_COPY);
        try {
            Files.copy(source, temp, StandardCopyOption.REPLACE_EXISTING);
            return commit(temp, artifact, checksum, expected, null, true, NOTHING_ALONGSIDE, lookedUp);
        } finally {
            HostFile.delete(temp).madeHere().ifPresent();
        }
    }

    /**
     * Reconcile a cached artifact with a fresh upstream answer for one of its sidecars.
     * <ul>
     *   <li>200 with a stored copy: equal confirms the artifact, different evicts it.</li>
     *   <li>200 without a stored copy: a checksum is checked against the artifact's
     *       hash (stored on a match, evicted otherwise); a signature is just stored.</li>
     *   <li>200 with a checksum we cannot parse says nothing: it is not evidence
     *       that the artifact changed.</li>
     *   <li>404/410 for a sidecar we have a stored copy of: upstream withdrew the
     *       release, so the artifact is evicted.</li>
     *   <li>Anything else says nothing about the artifact.</li>
     * </ul>
     *
     * An answer from a lookup made before upstream last confirmed the artifact (its
     * stored {@code checksum}) changes nothing ({@link Outcome#SUPERSEDED}): a slow,
     * older probe neither evicts a copy committed or confirmed after it, nor renews it.
     * A match, or a checksum stored for the first time, is stamped with {@code lookedUp},
     * never moving a confirmation back (#1542).
     *
     * @param checksum the artifact's checksum, whose stored copy records its confirmation
     * @param mayEvict whether this sidecar may evict on its own; if not, a
     *                 contradiction is reported as {@link Outcome#DISAGREES}
     * @param lookedUp when upstream was asked for {@code body}
     */
    static Outcome reconcile(Path artifact, Sidecar checksum, Sidecar sidecar, int status, byte[] body,
                             boolean mayEvict, Instant lookedUp) throws IOException {
        return reconcileCopy(artifact, checksum, sidecar, status, body, mayEvict, lookedUp).outcome();
    }

    /** What {@link #reconcile(Path, Sidecar, Sidecar, int, byte[], boolean, Instant)} decided, and about which copy. */
    record Reconciled(Outcome outcome, FileState copy) {}

    /**
     * {@link #reconcile(Path, Sidecar, Sidecar, int, byte[], boolean, Instant)}, also returning the
     * artifact it judged, read under the lock (null when no regular file was cached). After
     * {@link Outcome#DISAGREES}, which leaves it in place, that is the copy a later step acting on the
     * same answer must find still cached (#1555); after the other outcomes it may already be gone.
     */
    static Reconciled reconcileCopy(Path artifact, Sidecar checksum, Sidecar sidecar, int status, byte[] body,
                                    boolean mayEvict, Instant lookedUp) throws IOException {
        var confirmation = checksum.storedFile(artifact);
        FileState before;
        synchronized (lockFor(artifact)) {
            var attrs = readableAttributesOrNull(artifact);
            if (attrs == null || !attrs.isRegularFile()) return new Reconciled(Outcome.UNCHANGED, null);
            before = FileState.of(attrs);
            if (confirmedAfter(confirmation, lookedUp)) return new Reconciled(Outcome.SUPERSEDED, before);
            var storedFile = sidecar.storedFile(artifact);
            var stored = Files.isRegularFile(storedFile) ? Files.readAllBytes(storedFile) : null;

            if (status == 404 || status == 410) {
                var outcome = stored == null ? Outcome.UNCHANGED : contradictedLocked(artifact, mayEvict);
                return new Reconciled(outcome, before);
            }
            if (status != 200) return new Reconciled(Outcome.UNCHANGED, before);
            if (sidecar.isChecksum() && sidecar.hex(body) == null) return new Reconciled(Outcome.UNCHANGED, before);

            if (stored != null) {
                if (!sidecar.sameContent(stored, body)) {
                    return new Reconciled(contradictedLocked(artifact, mayEvict), before);
                }
                // Only an answer that could have evicted the copy may vouch for it (a .sha1
                // on Central is outranked by the checksum header, and so confirms nothing)
                if (mayEvict) renewConfirmation(artifact, storedFile, lookedUp);
                return new Reconciled(Outcome.MATCHED, before);
            }
            if (!sidecar.isChecksum()) {
                writeAtomically(storedFile, body);
                return new Reconciled(Outcome.UNCHANGED, before);
            }
        }

        String actual;
        try {
            actual = sidecar.hashOf(artifact);
        } catch (NoSuchFileException e) {
            return new Reconciled(Outcome.UNCHANGED, before);
        }

        synchronized (lockFor(artifact)) {
            // Replaced or evicted while it was being hashed: the hash describes nothing cached
            if (!before.equals(FileState.of(artifact))) return new Reconciled(Outcome.UNCHANGED, before);
            // Confirmed by another answer while it was being hashed
            if (confirmedAfter(confirmation, lookedUp)) return new Reconciled(Outcome.SUPERSEDED, before);
            if (sidecar.hex(body).equals(actual)) {
                writeAtomically(sidecar.storedFile(artifact), body,
                        FileTime.from(mayEvict ? lookedUp : Instant.EPOCH));
                return new Reconciled(Outcome.MATCHED, before);
            }
            return new Reconciled(contradictedLocked(artifact, mayEvict), before);
        }
    }

    /** {@link #reconcile(Path, Sidecar, Sidecar, int, byte[], boolean, Instant)} for the artifact's own checksum. */
    static Outcome reconcile(Path artifact, Sidecar checksum, int status, byte[] body,
                             boolean mayEvict, Instant lookedUp) throws IOException {
        return reconcile(artifact, checksum, checksum, status, body, mayEvict, lookedUp);
    }

    /**
     * What is cached for an artifact: the artifact file ({@code state}, and so its
     * size); its stored checksum and when upstream last confirmed it (both null
     * without one); and the stored copy of the sidecar asked for (null without one,
     * or when none was asked for).
     */
    record CachedCopy(FileState state, byte[] checksum, FileTime confirmedAt, byte[] sidecar) {
        long size() { return state.size(); }
    }

    // A read that saw the artifact replaced under it
    private static final CachedCopy TORN = new CachedCopy(null, null, null, null);

    /**
     * The cached copy of an artifact, or null when it is not cached. Read without the
     * lock, which other artifacts share: a commit drops the old sidecars before
     * it replaces the artifact and writes the new checksum after, and an eviction
     * removes the artifact first, so while the artifact stays the same file across
     * the reads, the checksum read describes it. Otherwise it is read again under the
     * lock.
     */
    static CachedCopy cachedCopy(Path artifact, Sidecar checksum, Sidecar sidecar) throws IOException {
        var copy = readCopy(artifact, checksum, sidecar);
        if (copy != TORN) return copy;
        synchronized (lockFor(artifact)) {
            copy = readCopy(artifact, checksum, sidecar);
            return copy == TORN ? null : copy;
        }
    }

    private static CachedCopy readCopy(Path artifact, Sidecar checksum, Sidecar sidecar) throws IOException {
        var before = attributesOrNull(artifact);
        if (before == null || !before.isRegularFile()) return null;
        var storedFile = checksum.storedFile(artifact);
        var checksumAttrs = attributesOrNull(storedFile);
        var stored = checksumAttrs != null && checksumAttrs.isRegularFile() ? readOrNull(storedFile) : null;
        var sidecarBody = sidecar == null ? null
                : sidecar == checksum ? stored
                : readOrNull(sidecar.storedFile(artifact));
        var state = FileState.of(before);
        if (!state.equals(FileState.of(artifact))) return TORN;
        return new CachedCopy(state, stored, stored == null ? null : checksumAttrs.lastModifiedTime(), sidecarBody);
    }

    /** What {@link #openForServe} found: the copy judged, open, or why there is none to serve. */
    sealed interface Opened {
        /** The copy judged, open: its bytes stay readable through {@code channel} after an eviction unlinks it. */
        record Copy(FileChannel channel, FileState state) implements Opened {}

        /** Not the copy judged: none was, or it was gone or replaced by the time it was opened. */
        record Miss() implements Opened {}

        /** A file is there, but it cannot be opened (no permission, an I/O error). */
        record Unreadable(IOException cause) implements Opened {}
    }

    private static final Opened MISS = new Opened.Miss();

    /**
     * Open the cached artifact for a serve, if it is still the {@code judged} copy: the one whose
     * checksum, confirmation or commit the caller decided on (null when it judged none). This is
     * the only way a cached artifact is opened for a serve (#3166): another request may evict or
     * replace the copy at any time after the caller judged it, and an open file stays readable after
     * it is unlinked, so only the open settles which bytes go out. The check comes after the open:
     * a copy replaced after it has another file key, so it fails rather than pass bytes the caller
     * did not judge. Run on a worker, never the event loop.
     */
    static Opened openForServe(Path artifact, FileState judged) {
        if (judged == null) return MISS;
        FileChannel channel;
        try {
            channel = CachedFile.openHere(artifact);
        } catch (NoSuchFileException e) {
            return MISS;
        } catch (IOException e) {
            return new Opened.Unreadable(e);
        }
        if (isCopy(artifact, judged)) return new Opened.Copy(channel, judged);
        CachedFile.closeQuietly(channel);
        return MISS;
    }

    /**
     * {@link #openForServe} for the copy cached now, for a serve that judged none and sends no
     * checksum header with it: a copy served unconfirmed while upstream cannot be asked. Every
     * cached copy was verified when it was committed, so a newer one committed meanwhile is as
     * good as the one the request first read. The copy judged is the one opened: a commit that
     * lands between the read of its state and the open is read again, once, and only a second
     * such commit makes it a miss.
     */
    static Opened openCurrentForServe(Path artifact) {
        var opened = openForServe(artifact, FileState.of(artifact));
        return opened instanceof Opened.Miss ? openForServe(artifact, FileState.of(artifact)) : opened;
    }

    /**
     * Make the artifact's last confirmation untrusted, so its next hit confirms it
     * first: for a background confirmation that could neither renew nor evict.
     */
    static void expireConfirmation(Path artifact, Sidecar checksum) {
        expireConfirmation(artifact, checksum.storedFile(artifact));
    }

    /** {@link #expireConfirmation(Path, Sidecar)} for a checksum stored outside {@link Sidecar}'s layout (npm's {@code .shasum}). */
    static void expireConfirmation(Path artifact, Path storedChecksum) {
        synchronized (lockFor(artifact)) {
            if (Files.isRegularFile(storedChecksum)) stampConfirmation(storedChecksum, Instant.EPOCH);
        }
    }

    /**
     * Record that upstream confirmed the artifact's stored checksum (npm's {@code .shasum}) on a
     * lookup made at {@code lookedUp}. A confirmation already newer than that lookup stays.
     */
    static void renewConfirmation(Path artifact, Path storedChecksum, Instant lookedUp) throws IOException {
        synchronized (lockFor(artifact)) {
            if (Files.isRegularFile(storedChecksum) && !confirmedAfter(storedChecksum, lookedUp)) {
                stampConfirmation(storedChecksum, lookedUp);
            }
        }
    }

    /**
     * Whether upstream confirmed a stored checksum after a lookup made at {@code lookedUp}, so
     * that lookup's answer is older than what the copy already knows. Call it under the lock.
     * A confirmation in the future (the clock stepped back) is never newer: it must not outrank
     * an answer that would evict, such as a takedown.
     */
    static boolean confirmedAfter(Path storedChecksum, Instant lookedUp) throws IOException {
        var attrs = attributesOrNull(storedChecksum);
        if (attrs == null) return false;
        var confirmed = attrs.lastModifiedTime().toInstant();
        return confirmed.isAfter(lookedUp) && !confirmed.isAfter(Instant.now());
    }

    // Best-effort (see the class invariants): a file owned by another user can be
    // readable, and even writable, and still refuse a new modification time
    private static void stampConfirmation(Path storedChecksum, Instant at) {
        try {
            Files.setLastModifiedTime(storedChecksum, FileTime.from(at));
        } catch (IOException e) {
            ProxyLog.warn("Cannot record the confirmation of " + storedChecksum + ": " + e.getMessage());
        }
    }

    /**
     * {@link #attributesOrNull}, with a file whose attributes cannot be read (a symlink loop, no
     * permission) taken as absent too, as {@link Files#isRegularFile} takes it.
     */
    private static BasicFileAttributes readableAttributesOrNull(Path file) {
        try {
            return Files.readAttributes(file, BasicFileAttributes.class);
        } catch (IOException e) {
            return null;
        }
    }

    static BasicFileAttributes attributesOrNull(Path file) throws IOException {
        try {
            return Files.readAttributes(file, BasicFileAttributes.class);
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    private static byte[] readOrNull(Path file) throws IOException {
        try {
            return Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    /**
     * Whether the cached artifact is still the {@code answered} copy: the one a sidecar answer was
     * reconciled against ({@link Reconciled#copy()}, null when none was cached). A header that
     * settles the answer later may describe a copy committed since (#1555).
     */
    static boolean isCopy(Path artifact, FileState answered) {
        return answered != null && answered.equals(FileState.of(artifact));
    }

    /** Store a sidecar beside a cached artifact, if it is still the {@code answered} copy; returns whether it is. */
    static boolean storeSidecar(Path artifact, FileState answered, Sidecar sidecar, byte[] body) throws IOException {
        synchronized (lockFor(artifact)) {
            if (!isCopy(artifact, answered)) return false;
            writeAtomically(sidecar.storedFile(artifact), body);
            return true;
        }
    }

    /**
     * Drop the stored copy of a sidecar upstream no longer publishes, if the artifact is still the
     * {@code answered} copy; returns whether it is.
     */
    static boolean dropSidecar(Path artifact, FileState answered, Sidecar sidecar) throws IOException {
        synchronized (lockFor(artifact)) {
            if (!isCopy(artifact, answered)) return false;
            HostFile.delete(sidecar.storedFile(artifact)).madeHere().ifPresent();
            return true;
        }
    }

    private static Outcome contradictedLocked(Path artifact, boolean mayEvict) throws IOException {
        if (!mayEvict) return Outcome.DISAGREES;
        evictLocked(artifact);
        return Outcome.EVICTED;
    }

    // The artifact goes first: a sidecar left without its artifact is ignored,
    // but an artifact left without its sidecars would still be served.
    // A copy and its sidecars are made by this class's commit alone, so every delete here says madeHere
    private static void evictLocked(Path artifact) throws IOException {
        HostFile.delete(artifact).madeHere().ifPresent();
        deleteSidecarsLocked(artifact);
        flushEviction(artifact);
    }

    /**
     * Puts an eviction's deletes on the disk, before the lock is released: a power loss must not
     * bring the evicted bytes back beside the checksum of a copy committed after them.
     */
    static void flushEviction(Path artifact) throws IOException {
        try {
            HostFile.forceDirectory(artifact.getParent().toRealPath());
        } catch (NoSuchFileException gone) {
            // The directory was deleted meanwhile (isx clean cache)
        }
    }

    private static void deleteSidecarsLocked(Path artifact) throws IOException {
        for (var s : Sidecar.ALL) {
            HostFile.delete(s.storedFile(artifact)).madeHere().ifPresent();
        }
    }

    /** Enough to tell whether a file was replaced: a new inode or new contents change it. */
    record FileState(Object fileKey, FileTime modified, long size) {
        static FileState of(BasicFileAttributes attrs) {
            return new FileState(attrs.fileKey(), attrs.lastModifiedTime(), attrs.size());
        }

        static FileState of(Path file) {
            try {
                return of(Files.readAttributes(file, BasicFileAttributes.class));
            } catch (IOException e) {
                return null;
            }
        }
    }

    private static void force(Path file) throws IOException {
        try (var channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    private static void writeAtomically(Path target, byte[] content) throws IOException {
        writeAtomically(target, content, null);
    }

    /** With a {@code modified} time, the file is named with it already set. */
    private static void writeAtomically(Path target, byte[] content, FileTime modified) throws IOException {
        var file = Pending.write(target, content, modified);
        try {
            file.name();
        } finally {
            file.discard();
        }
    }

    /** A file written and flushed to disk under a temporary name, still to be named {@code target}. */
    private record Pending(Path temp, Path target) {

        static Pending write(Path target, byte[] content, FileTime modified) throws IOException {
            Files.createDirectories(target.getParent());
            var file = new Pending(CacheTemps.create(target.getParent(), CacheTemps.Kind.SIDECAR), target);
            var written = false;
            try {
                Files.write(file.temp, content);
                if (modified != null) Files.setLastModifiedTime(file.temp, modified);
                force(file.temp);
                written = true;
                return file;
            } finally {
                if (!written) file.discard();
            }
        }

        void name() throws IOException {
            Files.move(temp, target,
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }

        /** Deletes it if it was not named. */
        void discard() throws IOException {
            HostFile.delete(temp).madeHere().ifPresent();
        }
    }
}
