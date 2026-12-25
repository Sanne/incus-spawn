package dev.incusspawn.tool;

import dev.incusspawn.Environment;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.FileTrees;
import dev.incusspawn.RuntimeConstants;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.util.HttpRedirect;
import dev.incusspawn.util.HttpValidator;
import dev.incusspawn.util.SystemTrust;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ProtocolException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;

/**
 * Host-side download manager with a persistent file cache.
 * <p>
 * Files are cached in {@code ~/.cache/incus-spawn/downloads/} keyed by
 * a hash of the URL. When a sha256 checksum is provided, cached files
 * are validated before reuse and downloads are verified before caching.
 */
public class DownloadCache {

    private static final int MAX_REDIRECTS = 10;

    /**
     * Pauses before each retry of a download that failed transiently (a 5xx, a 429 or a broken
     * connection); one entry per retry. GitHub release downloads have been seen to answer 500
     * transiently, around when a new base image had just been published and was first pulled, and a
     * CI runner to time out connecting to github.com for 100s (#1572); with those connect timeouts
     * the attempts span about four minutes. A name that does not resolve is final, so a machine
     * without DNS does not wait them out.
     */
    static final List<Duration> RETRY_DELAYS = List.of(
            Duration.ofSeconds(2), Duration.ofSeconds(8), Duration.ofSeconds(30), Duration.ofSeconds(60));

    /** Statuses a later attempt may not get; other errors (501, 505, every other 4xx) are final. */
    private static final Set<Integer> RETRIED_STATUSES = Set.of(429, 500, 502, 503, 504);

    /**
     * The longest {@code Retry-After} honoured, so a server cannot park a build: the longest pause
     * of the default schedule, so a server may stretch every wait up to it.
     */
    private static final Duration MAX_RETRY_AFTER = Collections.max(RETRY_DELAYS);

    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);

    /**
     * How long a body may deliver no bytes before it is cancelled as a transient network failure,
     * which the retry and resume path then handles (#2417). Re-armed on each chunk, so a slow but
     * live link never trips it. Not final so a test need not wait a minute.
     */
    Duration bodyIdleTimeout = Duration.ofSeconds(60);

    /**
     * How long a download waits for another process downloading the same URL: long enough for a
     * base image on a slow link. A holder that dies frees the lock at once, so this bounds only one
     * that hangs, after which this process downloads into a file of its own.
     */
    static final Duration LOCK_TIMEOUT = Duration.ofHours(1);

    /** Under the cache directory: downloads in progress, named for their URL, each with its record. */
    static final String PARTIAL_DIR = "partial";
    static final String META_SUFFIX = ".response";
    static final String LOCK_DIR = "locks";
    /** The longest file name Linux and macOS filesystems take, in bytes. */
    static final int MAX_NAME_BYTES = 255;

    /**
     * The name of a cached file an older isx wrote: a 31-bit {@code String.hashCode} of the URL, in
     * at most 8 hex digits, then the basename. A name today starts with 64 hex digits, so it never
     * matches.
     */
    private static final Pattern OLD_NAME = Pattern.compile("[0-9a-f]{1,8}-.*", Pattern.DOTALL);

    /**
     * A cached file under an older isx's name is deleted once nobody has written it for this long, since
     * no download looks it up any more. The last write does not show that an older isx is done with
     * it: one still running beside this one may have just found it as a cache hit, and its build then
     * fails once, to be run again. This hour only spares a file an older isx has just downloaded.
     */
    static final Duration STALE_OLD_NAME = Duration.ofHours(1);

    /**
     * A temporary file (an older isx's, or one written when the lock could not be had) nobody has
     * written to for this long belongs to no live process: a download that is still running writes
     * every few seconds, and its longest pause between retries is a minute.
     */
    static final Duration STALE_TEMPORARY = Duration.ofHours(1);

    /** A partial download nobody has continued for this long is deleted, unless it is being continued. */
    static final Duration STALE_PARTIAL = Duration.ofDays(7);

    /**
     * A directory a build stages a cached file in, or extracts it into, beside the cache: the kind,
     * then the pid of the isx that made it and, after {@code s}, when that process started
     * ({@link #processStart}). An older isx named a staging directory without either.
     */
    private static final Pattern STAGING =
            Pattern.compile("isx-(?:mount|extract)-(?:(\\d+)-(?:s([0-9a-fm.]+)-)?)?.*", Pattern.DOTALL);

    /** The separator of {@code /proc/<pid>/stat}'s fields after the command name. */
    private static final Pattern SPACE = Pattern.compile(" ");

    /** Hyphens of the boot id, which a staging directory's name leaves out. */
    private static final Pattern HYPHEN = Pattern.compile("-");

    /** The buffer a file is hashed through: large reads, since a tool archive can be several GB. */
    static final int HASH_BUFFER = 1 << 20;

    /**
     * A file this process hashed and found to match a checksum, as it was then: its real path, its
     * {@link Version} and its last status change (ctime, which no write can set back, unlike the last
     * write). A file is hashed in full the first time a process uses it, and again whenever any of
     * those differ, but never twice while they hold: a build does not read through SHA-256 again a
     * file it fetched ahead or that another layer already asked for.
     */
    private record Verified(Path path, Version version, Object changed, String sha256) {}

    /** What this process verified, kept no longer than the process. */
    private static final Set<Verified> VERIFIED = ConcurrentHashMap.newKeySet();

    /** Entries past this are dropped all at once; a process verifies a few dozen files at most. */
    private static final int VERIFIED_LIMIT = 4096;

    /** Waits before a retry; a seam so tests neither sleep nor lose what was asked for. */
    interface Pause {
        void sleep(Duration duration) throws InterruptedException;
    }

    /**
     * Observes a download as it runs, so a caller can show progress for a large file. Methods
     * are called on the downloading thread; {@link #received} once per chunk, so keep it cheap.
     */
    public interface Listener {
        Listener NONE = new Listener() {};

        /** A cached copy exists and its checksum is being verified before it is reused. */
        default void verifyingCached() {}

        /**
         * Bytes of the body written so far; a {@code file://} copy reports only its start and end.
         *
         * @param total the {@code Content-Length}, or {@code -1} when the server sent none
         */
        default void received(long bytes, long total) {}

        /**
         * An attempt failed transiently and the download goes on after a pause: from where its body
         * broke off when the server can resume it, otherwise from byte 0. The next {@link #received}
         * reports where it starts.
         *
         * @param reason why the previous attempt failed, e.g. {@code HTTP 500 from example.com}
         */
        default void retrying(String reason, int attempt, int attempts) {}

        /** The download finished and its checksum is being verified. */
        default void verifying() {}

        /** Another isx process, or another thread of this one, is downloading the same URL, and this one waits for it. */
        default void waitingForAnother() {}

        /**
         * While this one waits, how far the other download has got: the bytes in its partial file,
         * read about every {@link #WATCH_INTERVAL}, when its record names this URL and its length
         * (a download with a checksum, from a server that can resume it). Called on a thread of its
         * own, never after the wait ends.
         */
        default void anotherReceived(long bytes, long total) {}
    }

    /** A download a build will make, with the checksum that lets a copy fetched ahead be reused. */
    public record Pinned(String url, String sha256) {}

    /** How often a waiting download reads how far the other one has got. */
    static final Duration WATCH_INTERVAL = Duration.ofMillis(250);

    private final Path cacheDir;
    private final Predicate<URI> hostLocal;
    private final List<Duration> retryDelays;
    private final Pause pause;

    public DownloadCache() {
        this(RuntimeConstants.DOWNLOAD_CACHE_DIR);
    }

    /** Constructor for testing with a custom cache directory. */
    DownloadCache(Path cacheDir) {
        this(cacheDir, DownloadCache::resolvesToHostLocal);
    }

    /** Constructor for testing which addresses count as local to this machine. */
    DownloadCache(Path cacheDir, Predicate<URI> hostLocal) {
        this(cacheDir, hostLocal, RETRY_DELAYS, Thread::sleep);
    }

    /** Constructor for testing the waits before each retry. */
    DownloadCache(Path cacheDir, Predicate<URI> hostLocal, List<Duration> retryDelays, Pause pause) {
        this.cacheDir = cacheDir;
        this.hostLocal = hostLocal;
        this.retryDelays = retryDelays;
        this.pause = pause;
    }

    /**
     * Download a URL and return the path to the cached file.
     * If sha256 is provided and a cached file matches, the download is skipped.
     * If sha256 is null, the file is downloaded again, unless another download put a new copy of this
     * URL in place while this call waited for the URL's lock.
     * <p>
     * Every download runs on the host on behalf of a definition, and the result lands in a
     * container. So only {@code http(s)} is accepted, never a host address: {@code file://}
     * would copy host files, and a loopback or link-local address would reach services that
     * only the host can see (the proxy, local dev servers, cloud metadata). Redirects are
     * checked hop by hop, since a public URL could otherwise redirect to one of those.
     */
    public Path download(String url, String sha256) throws IOException {
        return download(url, sha256, Listener.NONE);
    }

    /** As {@link #download(String, String)}, reporting progress to {@code listener}. */
    public Path download(String url, String sha256, Listener listener) throws IOException {
        return download(url, sha256, false, listener);
    }

    /**
     * As {@link #download}, but also accepts {@code file://}. Only for base images, where a
     * local tarball is how a freshly built image is tested. The caller confines the path when
     * the URL comes from a project-local definition.
     */
    public Path downloadAllowingLocalFile(String url, String sha256) throws IOException {
        return downloadAllowingLocalFile(url, sha256, Listener.NONE);
    }

    /** As {@link #downloadAllowingLocalFile(String, String)}, reporting progress to {@code listener}. */
    public Path downloadAllowingLocalFile(String url, String sha256, Listener listener) throws IOException {
        return download(url, sha256, true, listener);
    }

    private final java.util.concurrent.atomic.AtomicBoolean swept = new java.util.concurrent.atomic.AtomicBoolean();

    private Path download(String url, String sha256, boolean allowLocalFile, Listener listener) throws IOException {
        var uri = parse(url);
        var localFile = allowLocalFile && "file".equalsIgnoreCase(uri.getScheme());
        if (!localFile) requireRemote(uri, url);
        try {
            Files.createDirectories(cacheDir);
        } catch (IOException e) {
            // NIO filesystem exceptions carry the path as their entire message, which reads as a
            // mystery path inside a caller's "failed to install <tool>" wrapper.
            throw new IOException("Cannot create download cache directory " + cacheDir, e);
        }

        var filename = cacheFilename(url);
        if (swept.compareAndSet(false, true)) sweep(filename);
        var cached = cacheDir.resolve(filename);

        // Cache hit: file exists and sha256 matches
        if (sha256 != null && matches(cached, sha256, listener)) return cached;

        var before = sha256 == null ? version(cached) : null;
        HostLock lock;
        var watch = new Watch(cacheDir.resolve(PARTIAL_DIR).resolve(filename), url, listener);
        try {
            lock = HostLock.acquire(lockFile(filename), "downloading " + url, message -> watch.start(),
                    LOCK_TIMEOUT);
        } catch (HostLock.HostLockException e) {
            // Interrupted while waiting: the caller is cancelling, so nothing is downloaded
            if (Thread.currentThread().isInterrupted()) throw new IOException("Download interrupted: " + url, e);
            // A holder that never finishes, or a cache on a filesystem without locks: download into a
            // file of this process's own, as before there was a lock, so nothing else writes to it.
            lock = null;
        } finally {
            watch.stop();
        }
        try {
            // Another process may have downloaded it meanwhile. The name is a SHA-256 of the URL, so the
            // file is this URL's; without a checksum, only a copy finished after this one asked is fresh:
            // one put in place since, which a comparison of the file itself tells, never a clock's.
            if (lock != null && lock.waited()
                    && (sha256 != null ? matches(cached, sha256, listener) : replacedSince(cached, before))) {
                return cached;
            }
            var transfer = lock == null
                    ? new Transfer(Files.createTempFile(cacheDir, "download-", ".tmp"), null, url)
                    : held(filename, url, sha256);
            return fetchInto(transfer, uri, url, sha256, localFile, cached, listener);
        } finally {
            if (lock != null) lock.close();
        }
    }

    /** Which file is at a path: its file key (the inode on Linux and macOS), time of last write and size. */
    private record Version(Object key, FileTime modified, long size) {}

    /** Which file is at {@code cached} now, or null if none. */
    private static Version version(Path cached) {
        try {
            var attributes = Files.readAttributes(cached, BasicFileAttributes.class);
            return new Version(attributes.fileKey(), attributes.lastModifiedTime(), attributes.size());
        } catch (IOException e) {
            return null;
        }
    }

    /** Whether a file is at {@code cached} now that was not there as {@code before}. */
    private static boolean replacedSince(Path cached, Version before) {
        var now = version(cached);
        return now != null && !now.equals(before);
    }

    /**
     * Reports, while this download waits for the lock, how far the holder has got: it writes to the
     * partial file named for the URL, and its record names the length. So a build that starts while
     * a download fetched ahead is still running shows that download's progress, whether a thread of
     * this process or another process holds it.
     */
    private static final class Watch {
        private final Path partial;
        private final Path meta;
        private final String url;
        private final Listener listener;
        private Thread thread;

        Watch(Path partial, String url, Listener listener) {
            this.partial = partial;
            this.meta = partial.resolveSibling(partial.getFileName() + META_SUFFIX);
            this.url = url;
            this.listener = listener;
        }

        /**
         * Called on the waiting thread when the lock is found held: once for another thread of this
         * process and again for another process when both held it, so only the first starts a watch.
         */
        void start() {
            listener.waitingForAnother();
            if (listener == Listener.NONE || thread != null) return;
            thread = Thread.ofVirtual().name("download-watch").start(this::run);
        }

        void stop() {
            var t = thread;
            if (t == null) return;
            t.interrupt();
            try {
                // Joined so no report arrives after the wait ends
                t.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private void run() {
            long last = -1;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    var total = total();
                    if (total > 0 && Files.exists(partial)) {
                        var bytes = Files.size(partial);
                        if (bytes != last && !Thread.currentThread().isInterrupted()) {
                            listener.anotherReceived(bytes, total);
                            last = bytes;
                        }
                    }
                    Thread.sleep(WATCH_INTERVAL);
                } catch (InterruptedException e) {
                    return;
                } catch (IOException | RuntimeException e) {
                    // The holder may replace or delete the file at any moment; read again next time
                    try {
                        Thread.sleep(WATCH_INTERVAL);
                    } catch (InterruptedException stopped) {
                        return;
                    }
                }
            }
        }

        /**
         * The length the holder's record names, when it is this URL's; otherwise {@code -1}, and
         * nothing is reported (a download without a checksum keeps no record). The name is a SHA-256
         * of the URL, so the record is this URL's; its URL is checked all the same.
         */
        private long total() {
            try {
                var lines = Files.readAllLines(meta);
                return lines.size() == 3 && lines.get(0).equals(url) ? Long.parseLong(lines.get(2)) : -1;
            } catch (IOException | RuntimeException e) {
                return -1;
            }
        }
    }

    private static boolean matches(Path cached, String sha256, Listener listener) throws IOException {
        if (!Files.exists(cached)) return false;
        var before = verified(cached, sha256);
        if (before != null && VERIFIED.contains(before)) return true;
        listener.verifyingCached();
        if (!sha256.equalsIgnoreCase(computeSha256(cached))) return false;
        // Remembered only when the file did not change while it was read
        if (before != null && before.equals(verified(cached, sha256))) remember(before);
        return true;
    }

    /**
     * {@code file} as it is now, with the checksum it is checked against; null when it cannot be told
     * apart, which a file system without file keys or a status change time is.
     */
    private static Verified verified(Path file, String sha256) {
        try {
            var version = version(file);
            if (version == null || version.key() == null) return null;
            var changed = Files.getAttribute(file, "unix:ctime");
            if (changed == null) return null;
            return new Verified(file.toRealPath(), version, changed, sha256.toLowerCase(Locale.ROOT));
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
            return null;
        }
    }

    private static void remember(Verified file) {
        if (VERIFIED.size() >= VERIFIED_LIMIT) VERIFIED.clear();
        VERIFIED.add(file);
    }

    /**
     * The transfer for a download this process holds the lock of, in the partial file named for its
     * URL. With a checksum it continues what an earlier run left there, when that run recorded which
     * response the bytes came from; without one it starts from byte 0, since only the checksum would
     * catch bytes a crash left wrong on disk.
     */
    private Transfer held(String filename, String url, String sha256) throws IOException {
        Files.createDirectories(cacheDir.resolve(PARTIAL_DIR));
        var file = cacheDir.resolve(PARTIAL_DIR).resolve(filename);
        // The name leaves room for the record's suffix (cacheFilename)
        var keep = sha256 != null;
        var transfer = new Transfer(file, keep ? file.resolveSibling(filename + META_SUFFIX) : null, url);
        var left = keep ? transfer.leftover() : null;
        if (left == null) {
            transfer.discard();
        } else {
            transfer.partial = left;
        }
        return transfer;
    }

    private Path fetchInto(Transfer transfer, URI uri, String url, String sha256, boolean localFile, Path cached,
                           Listener listener) throws IOException {
        var done = false;
        try {
            for (var again = false; ; again = true) {
                if (localFile) {
                    var source = Path.of(uri);
                    var size = Files.size(source);
                    listener.received(0, size);
                    Files.copy(source, transfer.file, StandardCopyOption.REPLACE_EXISTING);
                    listener.received(size, size);
                } else {
                    transfer.digesting = sha256 != null;
                    fetch(uri, url, transfer, listener);
                }

                if (sha256 != null) {
                    listener.verifying();
                    var actual = transfer.digestOfFile();
                    if (!sha256.equalsIgnoreCase(actual)) {
                        var spliced = transfer.spliced;
                        transfer.discard();
                        // Bytes from two responses, or left on disk by an earlier run, may be what is
                        // wrong: fetched once more, whole. A file fetched whole that fails is wrong at
                        // its source, and fetching it again would not help.
                        if (spliced && !again) {
                            listener.retrying("the resumed file failed its checksum", 2, 2);
                            continue;
                        }
                        throw new IOException("SHA-256 mismatch for " + url
                                + ": expected " + sha256 + " but got " + actual);
                    }
                }

                // A rename keeps the file key, last write and size (not the ctime): what was checked is what is cached
                var checked = sha256 == null ? null : version(transfer.file);
                Files.move(transfer.file, cached, StandardCopyOption.REPLACE_EXISTING);
                if (checked != null) {
                    var now = verified(cached, sha256);
                    if (now != null && now.version().equals(checked)) remember(now);
                }
                done = true;
                transfer.discardQuietly();
                return cached;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Download interrupted: " + url, e);
        } finally {
            // A partial a later run can continue stays, the rest goes
            if (!done && !transfer.resumable()) transfer.discardQuietly();
        }
    }

    /**
     * Deletes what interrupted downloads left that nobody will continue: temporary files, of an older
     * isx or of a download that could not take its lock, which no process has written to for an
     * hour, partial files of other URLs nobody has asked for in a week, whose lock is free, and
     * staging directories no live process uses ({@link #abandonedStaging}).
     */
    private void sweep(String current) {
        var now = System.currentTimeMillis();
        try (var entries = Files.newDirectoryStream(cacheDir)) {
            for (var file : entries) {
                var name = file.getFileName().toString();
                if (name.startsWith("download-") && name.endsWith(".tmp")) {
                    if (olderThan(file, STALE_TEMPORARY, now)) deleteQuietly(file);
                } else if (OLD_NAME.matcher(name).matches() && Files.isRegularFile(file)) {
                    if (olderThan(file, STALE_OLD_NAME, now)) deleteQuietly(file);
                } else if (abandonedStaging(file, name, now)) {
                    HostFile.delete(file).under(cacheDir).treeQuietlyGivingOwnerWrite();
                }
            }
        } catch (IOException ignored) {
            // Swept again by the next DownloadCache instance's first use
        }
        var partials = cacheDir.resolve(PARTIAL_DIR);
        if (!Files.isDirectory(partials)) return;
        var names = new LinkedHashSet<String>();
        try (var files = Files.newDirectoryStream(partials)) {
            for (var file : files) {
                var name = file.getFileName().toString();
                names.add(name.endsWith(META_SUFFIX) ? name.substring(0, name.length() - META_SUFFIX.length()) : name);
            }
        } catch (IOException ignored) {
            return;
        }
        for (var name : names) {
            if (name.equals(current)) continue;
            var file = partials.resolve(name);
            var meta = partials.resolve(name + META_SUFFIX);
            if (!olderThan(file, STALE_PARTIAL, now) || !olderThan(meta, STALE_PARTIAL, now)) continue;
            try (var ignored = HostLock.acquire(lockFile(name), "downloading " + name, message -> {}, Duration.ZERO)) {
                // Checked again under the lock: a run may have continued it since the check above
                if (!olderThan(file, STALE_PARTIAL, now) || !olderThan(meta, STALE_PARTIAL, now)) continue;
                deleteQuietly(file);
                deleteQuietly(meta);
            } catch (HostLock.HostLockException busy) {
                // Being downloaded right now
            }
        }
    }

    /**
     * A directory beside {@code cached}, on the cache's filesystem, for a build to stage that file in
     * ({@code kind} {@code mount}) or extract it into ({@code extract}). Never the host's {@code /tmp}:
     * on Fedora that is a tmpfs, and an extracted IDE or JDK of a few GB would sit in the host's
     * memory. The name carries this process's pid and start, so a later use of the cache deletes
     * what a killed build left ({@link #sweep}), even once a reboot has given the pid to another
     * process.
     */
    public static Path stagingDirectory(Path cached, String kind) throws IOException {
        var pid = ProcessHandle.current().pid();
        var start = processStart(pid).map(token -> "s" + token + "-").orElse("");
        return Files.createTempDirectory(cached.toAbsolutePath().getParent(), "isx-" + kind + "-" + pid + "-" + start);
    }

    /**
     * When process {@code pid} started, as a token two readings of one process always agree on and
     * a pid's next process never shares. On Linux it is the boot id and the start in clock ticks
     * since that boot ({@code /proc/<pid>/stat}, field 22), which no clock step moves: the JDK's
     * {@code startInstant} there adds a boot time each JVM reads once from the clock, so a clock
     * stepped between two isx starts would put their readings of one process apart. Elsewhere, macOS
     * included, the kernel records the start itself, and the token is it in milliseconds after
     * {@code m}.
     */
    static Optional<String> processStart(long pid) {
        var stat = Path.of("/proc", Long.toString(pid), "stat");
        var bootId = Path.of("/proc/sys/kernel/random/boot_id");
        if (Files.isReadable(bootId)) {
            try {
                var line = Files.readString(stat);
                // The command name, in parentheses, may hold spaces; the fields after it do not
                var fields = SPACE.split(line.substring(line.lastIndexOf(')') + 2));
                var ticks = Long.parseLong(fields[19]);
                var boot = HYPHEN.matcher(Files.readString(bootId).strip()).replaceAll("");
                return Optional.of(boot + "." + ticks);
            } catch (IOException | RuntimeException e) {
                return Optional.empty();
            }
        }
        return ProcessHandle.of(pid).flatMap(p -> p.info().startInstant()).map(started -> "m" + started.toEpochMilli());
    }

    /**
     * Whether {@code file} is a {@link #stagingDirectory} no live process uses: no process runs
     * under its pid, or the one that does started at another time than the name records, so the pid
     * was reused, after a reboot or not. Named by an older isx without a pid, it is abandoned once
     * nobody has written to it for an hour.
     */
    private static boolean abandonedStaging(Path file, String name, long now) {
        var staging = STAGING.matcher(name);
        if (!staging.matches() || !Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) return false;
        if (staging.group(1) == null) return olderThan(file, STALE_TEMPORARY, now);
        try {
            var pid = Long.parseLong(staging.group(1));
            if (ProcessHandle.of(pid).filter(ProcessHandle::isAlive).isEmpty()) return true;
            var recorded = staging.group(2);
            if (recorded == null) return false;
            // A start that cannot be read, or is read another way than the name's, is taken to be the owner's
            return processStart(pid)
                    .filter(live -> live.startsWith("m") == recorded.startsWith("m"))
                    .map(live -> !live.equals(recorded))
                    .orElse(false);
        } catch (NumberFormatException e) {
            return olderThan(file, STALE_TEMPORARY, now);
        }
    }

    /** Whether {@code file} is missing or was last written more than {@code age} before {@code now}. */
    private static boolean olderThan(Path file, Duration age, long now) {
        try {
            return Files.getLastModifiedTime(file).toMillis() < now - age.toMillis();
        } catch (IOException e) {
            return true;
        }
    }

    /** Deletes an entry of the cache; a failure is another process's sweep, or a file tried again next time. */
    private void deleteQuietly(Path file) {
        HostFile.delete(file).under(cacheDir).quietly();
    }

    /** Where the host's download cache keeps its lock files, one held for each download under way. */
    public static Path lockDir() {
        return Environment.downloadCacheDir().resolve(LOCK_DIR);
    }

    private Path lockFile(String filename) {
        return cacheDir.resolve(LOCK_DIR).resolve(filename + ".lock");
    }

    /**
     * The file a download is written to, and what a later attempt or run needs to continue it: the
     * response its bytes came from, recorded beside it in {@code meta} (null when they are not kept
     * for a later run). Fields are written on the HTTP client's thread and read after {@code send}
     * returns.
     */
    private static final class Transfer {
        final Path file;
        final Path meta;
        final String url;
        /** The response the bytes on disk came from, when a later request can continue it. */
        volatile Partial partial;
        /** Whether the bytes on disk continue earlier ones, from another response or another run. */
        volatile boolean spliced;
        /** A failure to prepare the file for a new body, raised once {@code send} returns. */
        volatile IOException localFailure;
        /** Whether the body is hashed as it arrives, which a download with a checksum wants. */
        volatile boolean digesting;
        /** The SHA-256 of the bytes written so far, when {@link #digesting}; null once unknown. */
        volatile MessageDigest digest;
        /** How many bytes {@link #digest} has taken. */
        volatile long digested;

        Transfer(Path file, Path meta, String url) {
            this.file = file;
            this.meta = meta;
            this.url = url;
        }

        /**
         * A {@code 200} is about to replace the file: emptied first, so the record written next
         * never describes bytes of an earlier response, even if this process is killed in between.
         */
        void starting(Partial next) throws IOException {
            partial = next;
            spliced = false;
            if (meta == null) return;
            HostFile.delete(meta).madeHere().ifPresent();
            Files.write(file, new byte[0]);
            if (next != null) {
                Files.writeString(meta, url + "\n" + next.validator() + "\n" + next.length() + "\n");
            }
        }

        /** What an earlier run left for this URL, when it can be continued; otherwise null. */
        Partial leftover() {
            try {
                if (!Files.exists(file) || !Files.exists(meta)) return null;
                var lines = Files.readAllLines(meta);
                // The URL is checked too: the file name holds only a short hash of it
                if (lines.size() != 3 || !lines.get(0).equals(url)) return null;
                var left = new Partial(lines.get(1), Long.parseLong(lines.get(2)));
                var size = Files.size(file);
                return size > 0 && size < left.length() ? left : null;
            } catch (IOException | RuntimeException e) {
                return null;
            }
        }

        /** Whether what is on disk is worth keeping for a later run. */
        boolean resumable() {
            try {
                return meta != null && partial != null && Files.exists(meta) && Files.size(file) > 0;
            } catch (IOException e) {
                return false;
            }
        }

        /** A digest for a body that starts the file afresh. */
        void startingAfresh() {
            digested = 0;
            digest = digesting ? sha256() : null;
        }

        /**
         * The file's SHA-256: the one taken as the body arrived when it took every byte now on disk,
         * otherwise read from the file.
         */
        String digestOfFile() throws IOException {
            var taken = digest;
            digest = null;
            if (taken != null && digested == Files.size(file)) return HexFormat.of().formatHex(taken.digest());
            return computeSha256(file);
        }

        void discard() throws IOException {
            partial = null;
            spliced = false;
            digest = null;
            if (meta != null) HostFile.delete(meta).madeHere().ifPresent();
            HostFile.delete(file).madeHere().ifPresent();
        }

        /** As {@link #discard}, leaving what cannot be deleted now to a later sweep. */
        void discardQuietly() {
            try {
                discard();
            } catch (IOException ignored) {
                // Swept on a later use
            }
        }
    }

    private void fetch(URI uri, String url, Transfer transfer, Listener listener) throws IOException, InterruptedException {
        var watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "download-idle-watchdog");
            t.setDaemon(true);
            return t;
        });
        try (var client = SystemTrust.httpClient()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(CONNECT_TIMEOUT)
                .build()) {
            var failures = new ArrayList<TransientDownloadException>();
            for (int attempt = 0; ; attempt++) {
                try {
                    // Each attempt starts again from the original URL: a redirect target is often
                    // a short-lived signed URL, and the failing hop may be the redirector itself.
                    fetchOnce(client, uri, url, transfer, listener, watchdog);
                    return;
                } catch (TransientDownloadException e) {
                    failures.add(e);
                    if (attempt == retryDelays.size()) throw exhausted(url, failures);
                    var delay = e.retryAfter != null && e.retryAfter.compareTo(retryDelays.get(attempt)) > 0
                            ? e.retryAfter : retryDelays.get(attempt);
                    listener.retrying(e.reason, attempt + 2, retryDelays.size() + 1);
                    pause.sleep(delay);
                }
            }
        } finally {
            watchdog.shutdownNow();
        }
    }

    /**
     * The error for a download that failed on every attempt. Earlier attempts may have failed
     * differently, on another hop, so they are named too rather than only attached.
     */
    private static IOException exhausted(String url, List<TransientDownloadException> failures) {
        var last = failures.getLast();
        var reasons = new LinkedHashSet<String>();
        for (var f : failures) reasons.add(f.reason);
        var message = "Download failed: " + String.join("; then ", reasons) + " for " + url;
        if (failures.size() > 1) message += " (after " + failures.size() + " attempts)";
        var e = new IOException(message, last.getCause());
        for (var f : failures.subList(0, failures.size() - 1)) e.addSuppressed(f);
        return e;
    }

    /**
     * A failure worth retrying: the server or the connection broke, not the request, our own
     * policy or the local disk. {@code reason} is short and names the host, as a status line
     * can show it: behind a redirect, the URL the user sees is not the one that failed.
     */
    private static final class TransientDownloadException extends IOException {
        final String reason;
        final Duration retryAfter;

        TransientDownloadException(String reason, String url, Throwable cause, Duration retryAfter) {
            super("Download failed: " + reason + " for " + url, cause);
            this.reason = reason;
            this.retryAfter = retryAfter;
        }
    }

    private void fetchOnce(HttpClient client, URI uri, String url, Transfer transfer, Listener listener,
            ScheduledExecutorService watchdog)
            throws IOException, InterruptedException {
        // Checked again on every attempt, just before connecting: a retry comes seconds after the
        // first check, by when the JDK's address cache may have let a rebinding domain move to
        // 127.0.0.1.
        requireRemote(uri, url);
        var tmp = transfer.file;
        var partial = transfer.partial;
        var offset = partial == null ? 0 : Files.size(tmp);
        if (partial != null && (offset == 0 || offset >= partial.length())) {
            partial = null;
            offset = 0;
        }
        var asked = partial;
        var from = offset;
        var current = uri;
        for (int hops = 0; ; hops++) {
            var builder = HttpRequest.newBuilder(current).GET();
            if (asked != null) {
                // On every hop, since which one serves the file is only known from its answer; a
                // redirect ignores it. If-Range is sent but not relied on: GitHub's asset store
                // answers 206 to a mismatched one, so the 206 is checked here.
                builder.header("Range", "bytes=" + from + "-").header("If-Range", asked.validator());
            }
            var request = builder.build();
            var body = new AtomicReference<CountingSubscriber<Path>>();
            // Only the file reaches the disk (a 200, or a 206 continuing it): a redirect or error body
            // is discarded unread, so a server cannot fill the host's disk through responses that
            // never become the download.
            HttpResponse<Path> response;
            try {
                response = client.send(request, info -> {
                    var headers = info.headers();
                    if (info.statusCode() == 200) {
                        try {
                            transfer.starting(Partial.of(headers));
                        } catch (IOException e) {
                            transfer.localFailure = e;
                            return cancelling(tmp);
                        }
                        transfer.startingAfresh();
                        body.set(new CountingSubscriber<>(HttpResponse.BodySubscribers.ofFile(tmp,
                                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING),
                                0, headers.firstValueAsLong("Content-Length").orElse(-1), listener,
                                watchdog, bodyIdleTimeout, transfer));
                    } else if (info.statusCode() == 206 && asked != null && asked.continuedBy(headers, from)) {
                        transfer.spliced = true;
                        // No digest of what is on disk: the file is hashed once it is complete
                        transfer.digest = null;
                        body.set(new CountingSubscriber<>(HttpResponse.BodySubscribers.ofFile(tmp,
                                StandardOpenOption.WRITE, StandardOpenOption.APPEND),
                                from, asked.length(), listener, watchdog, bodyIdleTimeout));
                    } else if (info.statusCode() == 206) {
                        // Not the rest of this file, and possibly most of another: not read at all.
                        return cancelling(tmp);
                    } else {
                        return HttpResponse.BodySubscribers.replacing(tmp);
                    }
                    return body.get();
                });
            } catch (IOException e) {
                if (transfer.localFailure != null) throw writeFailure(transfer.localFailure, tmp, url);
                var counting = body.get();
                if (counting != null && counting.localFailure != null) {
                    // The listener threw: a bug here, not a network error, so neither retried nor
                    // blamed on the host.
                    throw counting.localFailure;
                }
                // Once the body has started, only a failure the connection delivered is worth
                // retrying: anything else came from writing the file (a full disk, say), which
                // is neither the host's fault nor one another attempt would fix.
                if (counting != null && !counting.networkFailure) throw writeFailure(e, tmp, url);
                var reason = describe(e, current.getHost());
                if (counting != null || !isPermanent(e)) throw new TransientDownloadException(reason, url, e, null);
                throw new IOException("Download failed: " + reason + " for " + url, e);
            }
            if (transfer.localFailure != null) throw writeFailure(transfer.localFailure, tmp, url);
            var status = response.statusCode();
            if (body.get() != null) return;
            if (asked != null && (status == 206 || status == 416)) {
                // The server would not continue the broken body: start over from byte 0, in the same
                // attempt, since finding that out must not use up a retry.
                transfer.partial = null;
                fetchOnce(client, uri, url, transfer, listener, watchdog);
                return;
            }
            if (!HttpRedirect.isRedirect(status)) {
                var reason = "HTTP " + status + " from " + current.getHost();
                if (RETRIED_STATUSES.contains(status)) {
                    throw new TransientDownloadException(reason, url, null, retryAfter(response));
                }
                throw new IOException("Download failed: " + reason + " for " + url);
            }
            if (hops == MAX_REDIRECTS) {
                throw new IOException("Download failed: more than " + MAX_REDIRECTS + " redirects for " + url);
            }
            var location = response.headers().firstValue("Location")
                    .orElseThrow(() -> new IOException("Download failed: HTTP " + status
                            + " without a Location header for " + url));
            URI next;
            try {
                next = current.resolve(location);
            } catch (IllegalArgumentException e) {
                throw new IOException("Download failed: invalid redirect to " + location + " for " + url, e);
            }
            // The same rule HttpClient.Redirect.NORMAL applies: never downgrade https to http.
            if ("https".equalsIgnoreCase(current.getScheme()) && !"https".equalsIgnoreCase(next.getScheme())) {
                throw new IOException("Download failed: refusing redirect from https to " + next + " for " + url);
            }
            requireRemote(next, url);
            current = next;
        }
    }

    /** A failure on this side of the connection, writing the download: neither retried nor blamed on the host. */
    private static IOException writeFailure(IOException e, Path file, String url) {
        return new IOException("Download failed writing to " + file.getParent() + ": " + e.getMessage()
                + " (" + url + ")", e);
    }

    /**
     * The file a {@code 200} started to deliver, as far as a later {@code 206} can be checked
     * against it: its validator and its length. Only made for a body that arrives as it is stored
     * (no coding but {@code identity}) and has a strong validator, since a body without a checksum
     * depends on this check alone.
     */
    private record Partial(String validator, long length) {
        static Partial of(HttpHeaders headers) {
            var header = header(headers);
            var validator = HttpValidator.strong(header);
            var length = HttpValidator.contentLength(header);
            if (validator == null || length <= 0
                    || !HttpValidator.codings(headers.allValues("Content-Encoding")).isEmpty()) return null;
            return new Partial(validator, length);
        }

        /** Whether a {@code 206} is the rest of this file from {@code offset}: same file, same length, to its end. */
        boolean continuedBy(HttpHeaders headers, long offset) {
            return HttpValidator.continues(validator, length, offset, header(headers));
        }

        private static Function<String, String> header(HttpHeaders headers) {
            // Every Content-Encoding value, so a second one is not missed; any other header's first
            return name -> {
                if (!name.equalsIgnoreCase("Content-Encoding")) return headers.firstValue(name).orElse(null);
                var values = headers.allValues(name);
                return values.isEmpty() ? null : String.join(", ", values);
            };
        }
    }

    /** Completes with {@code value} at once and cancels the body, closing the connection unread. */
    private static <T> HttpResponse.BodySubscriber<T> cancelling(T value) {
        return new HttpResponse.BodySubscriber<>() {
            @Override
            public CompletionStage<T> getBody() {
                return CompletableFuture.completedFuture(value);
            }

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.cancel();
            }

            @Override
            public void onNext(List<ByteBuffer> item) {
            }

            @Override
            public void onError(Throwable throwable) {
            }

            @Override
            public void onComplete() {
            }
        };
    }

    private static Duration retryAfter(HttpResponse<?> response) {
        return retryAfter(response.headers().firstValue("Retry-After").orElse(null));
    }

    /**
     * A {@code Retry-After} given in seconds, capped at {@link #MAX_RETRY_AFTER}, or null when
     * there is none; the HTTP-date form is ignored, since the servers isx downloads from send
     * seconds. The proxy bounds its rate-limit backoff with it too.
     */
    public static Duration retryAfter(String value) {
        if (value == null) return null;
        try {
            var seconds = Long.parseLong(value.trim());
            return seconds < 0 ? null : Duration.ofSeconds(Math.min(seconds, MAX_RETRY_AFTER.toSeconds()));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Failures before the response that another attempt cannot fix: a name that does not
     * resolve, a TLS certificate or handshake the host fails, a response that breaks HTTP.
     */
    private static boolean isPermanent(IOException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof UnresolvedAddressException || t instanceof UnknownHostException
                    || t instanceof SSLHandshakeException || t instanceof SSLPeerUnverifiedException
                    || t instanceof ProtocolException) {
                return true;
            }
        }
        return false;
    }

    /**
     * Passes the body through to {@code delegate}, reporting the running byte count, and records
     * where a failure came from: the connection ({@link #onError}) or this side of it.
     */
    static final class CountingSubscriber<T> implements HttpResponse.BodySubscriber<T> {
        private final HttpResponse.BodySubscriber<T> delegate;
        private final long total;
        private final Listener listener;
        private Flow.Subscription subscription;
        private long received;
        volatile boolean networkFailure;
        volatile RuntimeException localFailure;
        private final ScheduledExecutorService watchdog;
        private final Duration idle;
        private volatile long lastActivity = System.nanoTime();
        private volatile ScheduledFuture<?> check;
        private boolean ended;
        /** The transfer whose digest the body is hashed into as it passes, or null. */
        private final Transfer hashed;

        /** @param from the bytes already on disk, which a resumed body continues */
        CountingSubscriber(HttpResponse.BodySubscriber<T> delegate, long from, long total, Listener listener,
                ScheduledExecutorService watchdog, Duration idle) {
            this(delegate, from, total, listener, watchdog, idle, null);
        }

        /** As the other constructor, also hashing the body into {@code hashed}'s digest. */
        CountingSubscriber(HttpResponse.BodySubscriber<T> delegate, long from, long total, Listener listener,
                ScheduledExecutorService watchdog, Duration idle, Transfer hashed) {
            this.hashed = hashed;
            this.watchdog = watchdog;
            this.idle = idle;
            this.delegate = delegate;
            this.received = from;
            this.total = total;
            this.listener = listener;
        }

        @Override
        public CompletionStage<T> getBody() {
            return delegate.getBody();
        }

        @Override
        public synchronized void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            if (report(received)) {
                delegate.onSubscribe(subscription);
                lastActivity = System.nanoTime();
                var period = Math.max(10, idle.toMillis() / 4);
                check = watchdog.scheduleWithFixedDelay(this::checkIdle, period, period, TimeUnit.MILLISECONDS);
            }
        }

        /** Cancels a body that has been silent for the idle time, as a failure the connection delivered. */
        private synchronized void checkIdle() {
            // Under the lock the signals share, so the watchdog never overlaps a chunk being written
            // (a blocked write holds it, and refreshes lastActivity when it ends) or a terminal signal.
            if (ended || System.nanoTime() - lastActivity < idle.toNanos()) return;
            ended = true;
            stopWatching();
            networkFailure = true;
            subscription.cancel();
            delegate.onError(new IOException("no data received for " + idle.toSeconds() + " s"));
        }

        private void stopWatching() {
            var c = check;
            if (c != null) c.cancel(false);
        }

        @Override
        public synchronized void onNext(List<ByteBuffer> items) {
            if (ended) return;
            // Counted before the delegate consumes the buffers and leaves them with nothing remaining.
            for (var item : items) received += item.remaining();
            var digest = hashed == null ? null : hashed.digest;
            if (digest != null) {
                // From duplicates, before the delegate writes the buffers themselves, in the same order
                long taken = 0;
                for (var item : items) {
                    taken += item.remaining();
                    digest.update(item.duplicate());
                }
                hashed.digested += taken;
            }
            lastActivity = System.nanoTime();
            delegate.onNext(items);
            report(received);
            lastActivity = System.nanoTime();
        }

        private boolean report(long bytes) {
            try {
                listener.received(bytes, total);
                return true;
            } catch (RuntimeException e) {
                ended = true;
                stopWatching();
                localFailure = e;
                subscription.cancel();
                delegate.onError(e);
                return false;
            }
        }

        @Override
        public synchronized void onError(Throwable throwable) {
            if (ended) return;
            ended = true;
            stopWatching();
            // A file write that failed has already completed the body; an error signalled after
            // that is the connection being torn down in response, not a network failure.
            if (!delegate.getBody().toCompletableFuture().isDone()) networkFailure = true;
            delegate.onError(throwable);
        }

        @Override
        public synchronized void onComplete() {
            if (ended) return;
            ended = true;
            stopWatching();
            delegate.onComplete();
        }
    }

    /**
     * What went wrong, and where: the innermost cause usually says it best ("Connection reset"),
     * and an unresolvable name surfaces as a {@link java.net.ConnectException} with no message.
     */
    private static String describe(IOException e, String host) {
        String message = null;
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof UnresolvedAddressException || t instanceof UnknownHostException) {
                return "cannot resolve " + host;
            }
            if (t.getMessage() != null) message = t.getMessage();
        }
        return (message != null ? message : e.getClass().getSimpleName()) + " from " + host;
    }

    private static URI parse(String url) throws IOException {
        try {
            return URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid download URL: " + url, e);
        }
    }

    private void requireRemote(URI uri, String url) throws IOException {
        var scheme = uri.getScheme();
        if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) {
            throw new IOException("Refusing to download " + uri
                    + ": only http:// and https:// URLs are allowed" + via(uri, url));
        }
        if (uri.getHost() == null) {
            throw new IOException("Invalid download URL (no host): " + uri + via(uri, url));
        }
        if (hostLocal.test(uri)) {
            throw new IOException("Refusing to download " + uri + ": " + uri.getHost()
                    + " is a loopback or link-local address, reachable only from this machine" + via(uri, url));
        }
    }

    private static String via(URI uri, String url) {
        return uri.toString().equals(url) ? "" : " (redirected from " + url + ")";
    }

    /**
     * Whether the host names this machine or its link: loopback, the wildcard address (which
     * connects to loopback), or link-local (which includes the 169.254.169.254 cloud metadata
     * service). An unresolvable host is left to fail in the request itself.
     */
    static boolean resolvesToHostLocal(URI uri) {
        var host = uri.getHost();
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        try {
            for (var address : InetAddress.getAllByName(host)) {
                if (address.isLoopbackAddress() || address.isAnyLocalAddress() || address.isLinkLocalAddress()) {
                    return true;
                }
            }
            return false;
        } catch (UnknownHostException e) {
            return false;
        }
    }

    /**
     * The cache name of a URL: the SHA-256 of the whole URL in hex, then its last path segment (e.g.
     * {@code apache-maven-3.9.14-bin.tar.gz}) for people and for the extension extraction reads.
     * The digest alone tells URLs apart, so no URL can be crafted to share another's file (#2418).
     * A long segment keeps its end, so that the name and its record's suffix fit in a file name.
     */
    static String cacheFilename(String url) {
        var lastSlash = url.lastIndexOf('/');
        var basename = lastSlash >= 0 ? url.substring(lastSlash + 1) : url;
        String digest;
        try {
            digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(url.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
        var room = MAX_NAME_BYTES - digest.length() - 1 - META_SUFFIX.length();
        var start = basename.length();
        var bytes = 0;
        while (start > 0) {
            var cp = basename.codePointBefore(start);
            // A lone surrogate encodes as '?', one byte, as it did through String.getBytes
            var size = cp < 0x80 || cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE ? 1
                    : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            if (bytes + size > room) break;
            bytes += size;
            start -= Character.charCount(cp);
        }
        return digest + "-" + basename.substring(start);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    static String computeSha256(Path file) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var is = Files.newInputStream(file)) {
                var buf = new byte[HASH_BUFFER];
                int n;
                while ((n = is.read(buf)) != -1) {
                    digest.update(buf, 0, n);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 not available", e);
        }
    }
}
