package dev.incusspawn.proxy;

import dev.incusspawn.util.HostFile;
import dev.incusspawn.config.ConfirmedCache;
import dev.incusspawn.util.HttpValidator;

import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.file.AsyncFile;
import io.vertx.core.file.OpenOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.RequestOptions;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * The "confirm every serve" cache of {@code confirmed-cache:} domains (#2518): sound for any HTTPS
 * domain, private and overwritten content included, because a stored copy is never served without
 * upstream's say for that very request.
 * <p>
 * Each GET goes upstream as the client sent it, its own credential or signed link included, with
 * {@code If-None-Match} naming the stored copy's {@code ETag}. A {@code 304} is upstream saying
 * both that it let this caller in and that the copy is current, so the stored bytes are served,
 * whole or the one range asked for. Anything else is relayed as it came, and a whole {@code 200}
 * with a strong {@code ETag} becomes the new copy as it passes. Nothing is served while upstream
 * cannot be asked: a failed exchange is a {@code 502}, never a stored copy.
 * <p>
 * The cache is keyed by host, path and query less the parameters that sign the link
 * ({@link ConfirmedCacheStore#unsigned}), since a signed link changes on every request while the
 * object it names does not; the whole query still goes upstream with every check. A
 * ranged request with no copy to check against is relayed as it is, and one download of the whole
 * object is started beside it, once per object, with that request's own headers and link: the
 * first download of an object costs its bytes twice, but no client waits on a fill.
 * <p>
 * Like {@link ArtifactCacheHandler}, it is built from {@link Upstream} alone and is given no
 * credential: it never sends one the client did not send itself.
 */
final class ConfirmedCacheHandler {

    // One range of bytes, as Range and Azure's x-ms-range spell it; several ranges are relayed
    private static final Pattern RANGE = Pattern.compile("bytes=(\\d*)-(\\d*)");

    /**
     * Request headers that ask upstream a question of the client's own, or ask for an answer the
     * copy cannot give (Azure's per-range MD5 and CRC64): such a request is relayed as it is.
     */
    private static final List<String> RELAYED_REQUEST_HEADERS = List.of("If-None-Match", "If-Match",
            "If-Modified-Since", "If-Unmodified-Since", "If-Range", "x-ms-if-tags",
            "x-ms-range-get-content-md5", "x-ms-range-get-content-crc64");

    /** The headers a background fill leaves out of the request it copies: it asks for the whole object. */
    private static final Set<String> NOT_FILLED = Set.of("range", "x-ms-range", "accept-encoding");

    /** Response headers that hash the bytes sent: true of a whole copy, never of a range of it. */
    private static final Set<String> WHOLE_BODY_CHECKSUMS = Set.of("content-md5", "x-ms-content-crc64");

    /** Hop-by-hop and request-framing headers stripped when copying headers for a background fill. */
    private static final List<CharSequence> FILL_STRIPPED_HEADERS = List.of(
            io.vertx.core.http.HttpHeaders.CONNECTION,
            io.vertx.core.http.HttpHeaders.KEEP_ALIVE,
            io.vertx.core.http.HttpHeaders.createOptimized("Proxy-Connection"),
            io.vertx.core.http.HttpHeaders.TRANSFER_ENCODING,
            io.vertx.core.http.HttpHeaders.createOptimized("TE"),
            io.vertx.core.http.HttpHeaders.createOptimized("Trailer"),
            io.vertx.core.http.HttpHeaders.UPGRADE,
            io.vertx.core.http.HttpHeaders.PROXY_AUTHORIZATION,
            io.vertx.core.http.HttpHeaders.CONTENT_LENGTH,
            io.vertx.core.http.HttpHeaders.EXPECT);

    /** How old a copy's time must be before a 304 hit updates it for eviction, so ranged reads do not each write it. */
    private static final long TOUCH_INTERVAL_MILLIS = 60_000;

    /**
     * The background fills under way at once, at most: each holds a download of a whole object,
     * and a guest that asks one byte of many objects would otherwise start one for each.
     */
    static final int MAX_BACKGROUND_FILLS = 4;

    /**
     * The slowest a background fill may download on average: one slower is given up once it falls
     * behind ({@link #fillDeadlineMillis}), so four that trickle cannot hold every fill slot and
     * their reservations for hours, however large their objects. A link slower than this still has
     * every download relayed.
     */
    static final long MIN_FILL_BYTES_PER_SECOND = 256 * 1024;

    // What every background fill's deadline starts from; tests shorten it
    volatile long fillDeadlineBaseMillis = 120_000;
    // How temporary fill files are opened; tests override it to provoke a disk write failure
    volatile OpenOptions openTempOptions = new OpenOptions().setWrite(true);

    /**
     * How long a background fill that has written {@code written} bytes may have run: checked as it
     * goes, so a fill is given up as soon as it falls behind, not only at the end of its length.
     */
    long fillDeadlineMillis(long written) {
        return fillDeadlineBaseMillis + written / MIN_FILL_BYTES_PER_SECOND * 1000;
    }

    // How long a background fill may go without a byte from upstream
    static final long FILL_IDLE_MILLIS = 60_000;

    private final Vertx vertx;
    private final Upstream upstream;
    private volatile List<String> domains = List.of();
    private volatile long maxSize = ConfirmedCache.DEFAULT_MAX_SIZE;
    // The objects a background fill is downloading, so a burst of ranges starts one
    final ConcurrentHashMap<Path, Object> filling = new ConcurrentHashMap<>();
    // The bytes every fill under way will write, together never more than max-size; a commit evicts room for them
    final java.util.concurrent.atomic.AtomicLong inFlight = new java.util.concurrent.atomic.AtomicLong();
    // The free disk the host keeps, shared by every fill, made at the first one
    private volatile DiskReserve reserve;
    // At most one eviction pass runs, and the commits that arrive meanwhile share one follow-up
    // at the tightest limit they asked, so a burst of commits never fills the worker pool
    private final Object evictLock = new Object();
    private boolean evicting;
    private io.vertx.core.Promise<Void> pendingEvict;
    private long pendingEvictLimit = Long.MAX_VALUE;

    ConfirmedCacheHandler(Vertx vertx, Upstream upstream) {
        this.vertx = vertx;
        this.upstream = upstream;
    }

    /** Cache these domains (exact names or {@code *.} wildcards) from now on, keeping at most {@code maxSize} bytes. */
    void useConfig(List<String> domains, long maxSize) {
        this.domains = List.copyOf(domains);
        this.maxSize = maxSize;
    }

    /** The domains cached, as config.yaml lists them. */
    List<String> domains() {
        return domains;
    }

    /** Whether requests to {@code host} are this cache's. */
    boolean handles(String requestHost) {
        var configured = domains;
        if (configured.isEmpty()) return false;
        var host = requestHost.toLowerCase(Locale.ROOT);
        for (var domain : configured) {
            if (ConfirmedCache.covers(domain, host)) return true;
        }
        return false;
    }

    /** A request with no body to a domain this cache {@link #handles}. */
    void handle(HttpServerRequest req, long started, String requestHost) {
        // A Host header's case is the client's: the key and the request go by one spelling
        var host = requestHost.toLowerCase(Locale.ROOT);
        if (req.method() != HttpMethod.GET || req.path() == null || asksItsOwnQuestion(req)) {
            upstream.relayRequest(req, host, started);
            return;
        }
        var range = Range.of(req);
        if (range == Range.UNREADABLE) {
            upstream.relayRequest(req, host, started);
            return;
        }
        var object = ConfirmedCacheStore.objectDir(host, req.path(), req.query());
        // Unordered: every MITM connection shares one context, and this waits on the disk alone
        vertx.executeBlocking(() -> ConfirmedCacheStore.current(object), false).onComplete(ar -> {
            var copy = ar.succeeded() ? ar.result() : null;
            if (copy != null) {
                confirm(req, started, host, object, copy, range, Upstream.mayResend(req, false));
            } else if (range != null) {
                upstream.relayRequest(req, host, started);
                fillInBackground(host, req.uri(), req.headers(), object);
            } else {
                fetch(req, started, host, object, Upstream.mayResend(req, false));
            }
        });
    }

    private static boolean asksItsOwnQuestion(HttpServerRequest req) {
        for (var header : RELAYED_REQUEST_HEADERS) {
            if (req.headers().contains(header)) return true;
        }
        return false;
    }

    /** The client's request with {@code If-None-Match} for {@code copy}: a 304 serves the copy. */
    private void confirm(HttpServerRequest req, long started, String host, Path object,
                         ConfirmedCacheStore.Copy copy, Range range, boolean resend) {
        send(req, started, host, copy.etag()).onSuccess(resp -> {
            var status = resp.statusCode();
            var etag = resp.getHeader("ETag");
            if (status == 304 && (etag == null || etag.equals(copy.etag()))) {
                // No body follows; the connection goes back to the pool once it is read
                resp.end();
                // A copy removed since it was read (superseded, evicted) is asked for again
                serveCopy(req, copy, range, () -> fetch(req, started, host, object, false));
                if (System.currentTimeMillis() - copy.lastModifiedMillis() >= TOUCH_INTERVAL_MILLIS) {
                    vertx.executeBlocking(() -> {
                        ConfirmedCacheStore.touch(copy);
                        return null;
                    }, false);
                }
            } else if (status == 304) {
                // Not modified, but for another tag than the copy's: the client asked no question
                // of its own, so it gets the object, asked for again without a condition
                resp.end();
                fetch(req, started, host, object, resend);
            } else if (status == 200 && range == null && storable(resp)) {
                relayAndStore(req, started, host, object, resp);
            } else {
                // A ranged answer for another version: its whole object is fetched beside it
                if (status == 206 && strong(etag) && !etag.equals(copy.etag())) {
                    fillInBackground(host, req.uri(), req.headers(), object);
                }
                upstream.relayResponse(req, host, resp, started);
            }
        }).onFailure(err -> failed(req, started, host, err, resend,
                () -> confirm(req, started, host, object, copy, range, false)));
    }

    /** The client's request as it came, with nothing stored to check: a whole 200 is stored as it passes. */
    private void fetch(HttpServerRequest req, long started, String host, Path object, boolean resend) {
        send(req, started, host, null).onSuccess(resp -> {
            if (resp.statusCode() == 200 && storable(resp)) {
                relayAndStore(req, started, host, object, resp);
            } else {
                upstream.relayResponse(req, host, resp, started);
            }
        }).onFailure(err -> failed(req, started, host, err, resend,
                () -> fetch(req, started, host, object, false)));
    }

    /** Never a stored copy for a request upstream could not answer: it is told so, or asked once more. */
    private void failed(HttpServerRequest req, long started, String host, Throwable err, boolean resend, Runnable again) {
        if (resend && !req.response().closed() && Upstream.closedUnanswered(err)) {
            again.run();
            return;
        }
        ProxyLog.warn("Upstream error for " + host + " (confirmed cache): " + err.getMessage());
        upstream.sendError(req.response(), 502, "Upstream error");
    }

    /** The client's GET, its own headers and query, uncompressed, with {@code If-None-Match: etag} when there is one. */
    private Future<HttpClientResponse> send(HttpServerRequest req, long started, String host, String etag) {
        var options = new RequestOptions().setMethod(HttpMethod.GET).setHost(host).setPort(443).setURI(req.uri())
                .setConnectTimeout(Math.min(Upstream.UPSTREAM_CONNECT_TIMEOUT_MILLIS, upstream.timeoutLeftMillis(started)));
        return upstream.requestWithAsyncDns(options).compose(upReq -> {
            upReq.idleTimeout(upstream.timeoutLeftMillis(started));
            upstream.copyRequestHeaders(req, upReq, host);
            // A copy is served as stored, so it is stored as sent
            ArtifactCacheHandler.askForStoredBytes(upReq.headers());
            if (etag != null) upReq.putHeader("If-None-Match", etag);
            // As relayResponse reads it: a 404 that says when to ask again reaches the client as a 429
            return upReq.send().onSuccess(resp -> upstream.throttles.answered(host, Upstream.status(resp)));
        });
    }

    /**
     * Whether a whole answer may become a copy: a strong {@code ETag}, a known length the cache has
     * room for, no encoding, and nothing that says it is for this exchange alone.
     */
    private boolean storable(HttpClientResponse resp) {
        var length = HttpValidator.contentLength(resp::getHeader);
        var cacheControl = resp.getHeader("Cache-Control");
        var vary = resp.getHeader("Vary");
        return strong(resp.getHeader("ETag")) && length >= 0 && length <= maxSize
                && HttpValidator.codings(resp.headers().getAll("Content-Encoding")).isEmpty()
                && resp.getHeader("Content-Range") == null
                && (cacheControl == null || !cacheControl.toLowerCase(Locale.ROOT).contains("no-store"))
                && (vary == null || vary.isBlank() || vary.strip().equalsIgnoreCase("Accept-Encoding"));
    }

    /** A strong entity tag, quoted: a weak one does not promise the bytes. */
    static boolean strong(String etag) {
        return etag != null && etag.length() >= 2 && etag.startsWith("\"") && etag.endsWith("\"");
    }

    /** Relays a whole 200 as it came, and stores its bytes as the object's copy if all of them passed. */
    private void relayAndStore(HttpServerRequest req, long started, String host, Path object, HttpClientResponse resp) {
        var hold = new ResponseHold(resp);
        var length = HttpValidator.contentLength(resp::getHeader);
        hold.hold();
        openFill(object, length).onComplete(opened -> {
            var fill = opened.succeeded() ? opened.result() : null;
            if (fill == null) {
                upstream.relayResponse(req, host, hold, started, chunk -> {}, v -> {});
                return;
            }
            var headers = storedHeaders(resp);
            var etag = resp.getHeader("ETag");
            var diskHold = hold.newLease();
            fill.onFailure(diskHold::release);
            // A slow disk holds its own lease on upstream independently of the client response's lease,
            // so draining one sink never resumes upstream while the other is still full.
            upstream.relayResponse(req, host, hold, started, chunk -> {
                fill.write(chunk);
                holdWhileFull(fill, diskHold);
            }, v -> {
                diskHold.release();
                fill.end(etag, length, headers);
            });
        });
    }

    /**
     * Downloads the whole object once, with the client's own headers and link but no range, so the
     * next request finds a copy to check against. At most one per object at a time.
     */
    private void fillInBackground(String host, String uri, MultiMap clientHeaders, Path object) {
        var token = new Object();
        if (filling.size() >= MAX_BACKGROUND_FILLS || filling.putIfAbsent(object, token) != null) return;
        // The client's request ends before the fill does: its headers are copied now
        var headers = new ArrayList<Map.Entry<String, String>>();
        for (var header : clientHeaders) {
            if (!NOT_FILLED.contains(header.getKey().toLowerCase(Locale.ROOT))) {
                headers.add(Map.entry(header.getKey(), header.getValue()));
            }
        }
        var options = new RequestOptions().setMethod(HttpMethod.GET).setHost(host).setPort(443).setURI(uri)
                .setConnectTimeout(Upstream.UPSTREAM_CONNECT_TIMEOUT_MILLIS);
        upstream.requestWithAsyncDns(options).compose(upReq -> {
            upReq.idleTimeout(FILL_IDLE_MILLIS);
            copyHeaders(headers, upReq, host);
            ArtifactCacheHandler.askForStoredBytes(upReq.headers());
            return upReq.send();
        }).onComplete(ar -> {
            if (ar.failed()) {
                filling.remove(object, token);
                ProxyLog.trace("Confirmed cache fill for " + host + " failed: " + ar.cause().getMessage());
                return;
            }
            var resp = ar.result();
            upstream.throttles.answered(host, Upstream.status(resp));
            if (resp.statusCode() != 200 || !storable(resp)) {
                filling.remove(object, token);
                resp.request().reset();
                return;
            }
            var hold = new ResponseHold(resp);
            hold.hold();
            var length = HttpValidator.contentLength(resp::getHeader);
            var etag = resp.getHeader("ETag");
            var stored = storedHeaders(resp);
            openFill(object, length).onComplete(opened -> {
                var fill = opened.succeeded() ? opened.result() : null;
                if (fill == null) {
                    filling.remove(object, token);
                    hold.reset();
                    return;
                }
                // A fill that trickles would hold its slot and its reservation for hours: it is given
                // up as soon as it falls behind, checked as it goes, so a large object's is too
                var began = System.nanoTime();
                var deadline = vertx.setPeriodic(Math.max(1, Math.min(1000, fillDeadlineBaseMillis)), t -> {
                    if (fill.over) {
                        vertx.cancelTimer(t);
                        return;
                    }
                    if (java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
                            <= fillDeadlineMillis(fill.written)) return;
                    vertx.cancelTimer(t);
                    ProxyLog.info("Confirmed cache: gave up a background fill for " + host + " past its deadline");
                    filling.remove(object, token);
                    fill.abandon();
                    hold.reset();
                });
                var diskHold = hold.newLease();
                fill.onFailure(() -> {
                    vertx.cancelTimer(deadline);
                    diskHold.release();
                    filling.remove(object, token);
                    fill.abandon();
                    hold.reset();
                });
                hold.handler(chunk -> {
                    fill.write(chunk);
                    holdWhileFull(fill, diskHold);
                });
                hold.endHandler(v -> {
                    vertx.cancelTimer(deadline);
                    diskHold.release();
                    fill.end(etag, length, stored).onComplete(done -> filling.remove(object, token));
                });
                hold.exceptionHandler(err -> {
                    vertx.cancelTimer(deadline);
                    diskHold.release();
                    filling.remove(object, token);
                    fill.abandon();
                });
                hold.release();
            });
        });
    }

    /** Holds upstream's response back while the fill's file has more queued than it takes. */
    private static void holdWhileFull(Fill fill, ResponseHold.Lease lease) {
        if (fill.over || fill.failed || !fill.file.writeQueueFull()) return;
        lease.hold();
        fill.file.drainHandler(v -> lease.release());
    }

    private static void copyHeaders(List<Map.Entry<String, String>> headers, HttpClientRequest upReq, String host) {
        var out = upReq.headers();
        for (var header : headers) out.add(header.getKey(), header.getValue());
        // What the client's own request named hop-by-hop went with it
        for (var hop : FILL_STRIPPED_HEADERS) {
            out.remove(hop);
        }
        out.set(io.vertx.core.http.HttpHeaders.HOST, host);
    }

    private static List<Map.Entry<String, String>> storedHeaders(HttpClientResponse resp) {
        var kept = new ArrayList<Map.Entry<String, String>>();
        for (var header : resp.headers()) {
            if (ConfirmedCacheStore.stored(header.getKey())) kept.add(Map.entry(header.getKey(), header.getValue()));
        }
        return List.copyOf(kept);
    }

    /**
     * A temporary file for {@code length} bytes of {@code object}, or a failure when there is no
     * room. Both are reserved before the file exists, against every fill under way and not only
     * what is on disk now: the fills together stay within {@code max-size}, and the host keeps free
     * the caches' floor of the per-filesystem {@link DiskReserve}, shared with the other stores. A fill that ends
     * gives its reservation back ({@link Fill#release}).
     */
    private Future<Fill> openFill(Path object, long length) {
        var limit = maxSize;
        if (inFlight.addAndGet(length) > limit) {
            inFlight.addAndGet(-length);
            return Future.failedFuture("the fills under way already take what max-size allows");
        }
        return vertx.executeBlocking(() -> {
            if (!reserve().admitCache("the confirmed cache", length)) {
                throw new java.io.IOException("not enough free disk for " + length + " bytes: " + reserve().describe(DiskReserve.Floor.CACHE));
            }
            try {
                return ConfirmedCacheStore.newTemp(object);
            } catch (java.io.IOException | RuntimeException e) {
                reserve().abandoned(length);
                throw e;
            }
        }, false).onFailure(err -> inFlight.addAndGet(-length))
                .compose(temp -> vertx.fileSystem().open(temp.toString(), openTempOptions)
                        .map(file -> new Fill(object, temp, file, length))
                        .recover(err -> {
                            inFlight.addAndGet(-length);
                            reserve.abandoned(length);
                            deleteQuietly(temp);
                            return Future.failedFuture(err);
                        }));
    }

    /** The shared reserve of free disk, made at the first fill (blocking: it samples the filesystem). */
    private DiskReserve reserve() throws java.io.IOException {
        var made = reserve;
        if (made != null) return made;
        synchronized (this) {
            if (reserve == null) {
                Files.createDirectories(ConfirmedCacheStore.dir());
                reserve = DiskReserve.of("the confirmed cache", ConfirmedCacheStore.dir());
            }
            return reserve;
        }
    }

    /** One download being written to a temporary file of its object, committed only whole. */
    private final class Fill {
        final Path object;
        final Path temp;
        final AsyncFile file;
        // What openFill reserved for this fill, given back once by release
        final long reserved;
        // Of it, what has reached the disk, and of that what is not yet handed to the reserve as written
        long onDisk;
        long unflushedOnDisk;
        long written;
        boolean failed;
        boolean over;
        boolean released;
        Runnable failureHook;

        Fill(Path object, Path temp, AsyncFile file, long reserved) {
            this.object = object;
            this.temp = temp;
            this.file = file;
            this.reserved = reserved;
            file.exceptionHandler(err -> fail());
        }

        private void fail() {
            if (failed) return;
            failed = true;
            if (failureHook != null) failureHook.run();
        }

        void onFailure(Runnable hook) {
            this.failureHook = hook;
            if (failed && hook != null) hook.run();
        }

        /** Gives back what is left of the reservation: as written when the copy stayed on disk, else as never written. */
        void release(boolean kept) {
            if (released) return;
            released = true;
            inFlight.addAndGet(-reserved);
            var flushed = unflushedOnDisk;
            unflushedOnDisk = 0;
            var rest = reserved - onDisk;
            if (kept) {
                if (flushed + rest > 0) reserve.written(flushed + rest);
            } else {
                if (flushed > 0) reserve.written(flushed);
                if (rest > 0) reserve.abandoned(rest);
            }
        }

        void write(Buffer chunk) {
            if (over || failed) return;
            var len = chunk.length();
            written += len;
            // Handed over in batches of WRITE_BATCH_BYTES as it lands, not under the shared
            // reserve's monitor per socket chunk: a sample taken meanwhile sees the batch on disk
            // while it is still pending, and counts it twice, so it refuses early, never late
            try {
                file.write(chunk).onComplete(ar -> {
                    if (ar.failed()) {
                        fail();
                        return;
                    }
                    if (released) return;
                    var share = Math.min(len, reserved - onDisk);
                    onDisk += share;
                    unflushedOnDisk += share;
                    if (unflushedOnDisk >= DiskReserve.WRITE_BATCH_BYTES) {
                        reserve.written(unflushedOnDisk);
                        unflushedOnDisk = 0;
                    }
                });
            } catch (RuntimeException e) {
                fail();
            }
        }

        /** Commits the bytes as the copy at {@code etag} when they are all of them, else drops them. */
        Future<Void> end(String etag, long length, List<Map.Entry<String, String>> headers) {
            if (over) return Future.succeededFuture();
            over = true;
            return file.close().transform(closed -> {
                if (closed.failed() || failed || written != length) {
                    release(false);
                    deleteQuietly(temp);
                    return Future.<Void>succeededFuture();
                }
                return vertx.executeBlocking(() -> {
                    ConfirmedCacheStore.commit(object, temp, etag, length, headers);
                    return (Void) null;
                }, false).transform(committed -> {
                    if (committed.failed()) {
                        ProxyLog.warn("Could not store a confirmed-cache copy: " + committed.cause().getMessage());
                        release(false);
                        deleteQuietly(temp);
                        return Future.succeededFuture();
                    }
                    // Stored: what eviction then does, or fails to do, is its own
                    var others = inFlight.get() - reserved;
                    release(true);
                    // Room too for what the other fills under way will add
                    return scheduleEvict(Math.max(0, maxSize - others));
                });
            });
        }

        void abandon() {
            if (over) return;
            over = true;
            release(false);
            file.close().onComplete(v -> deleteQuietly(temp));
        }
    }

    /** Evicts down to {@code limit}; the future ends with the pass that covers this commit. */
    private Future<Void> scheduleEvict(long limit) {
        synchronized (evictLock) {
            if (evicting) {
                pendingEvictLimit = Math.min(pendingEvictLimit, limit);
                if (pendingEvict == null) pendingEvict = io.vertx.core.Promise.promise();
                return pendingEvict.future();
            }
            evicting = true;
        }
        return runEvict(limit);
    }

    /** One pass; once it ends, the follow-up the commits meanwhile asked for starts, if any. */
    private Future<Void> runEvict(long limit) {
        return vertx.executeBlocking(() -> {
            ConfirmedCacheStore.evict(limit);
            return (Void) null;
        }, false).recover(err -> {
            ProxyLog.warn("Could not evict confirmed-cache copies: " + err.getMessage());
            return Future.succeededFuture();
        }).andThen(done -> {
            io.vertx.core.Promise<Void> next;
            long nextLimit;
            synchronized (evictLock) {
                next = pendingEvict;
                nextLimit = pendingEvictLimit;
                pendingEvict = null;
                pendingEvictLimit = Long.MAX_VALUE;
                if (next == null) evicting = false;
            }
            if (next != null) runEvict(nextLimit).onComplete(next);
        });
    }

    private void deleteQuietly(Path temp) {
        vertx.executeBlocking(() -> HostFile.delete(temp).madeHere().quietly(), false);
    }

    /** Serves {@code copy}, whole or the one range asked for, with the headers stored beside it. */
    private void serveCopy(HttpServerRequest req, ConfirmedCacheStore.Copy copy, Range range, Runnable gone) {
        var resp = req.response();
        for (var header : copy.headers()) {
            // The whole object's checksum does not describe a range of it
            if (range != null && WHOLE_BODY_CHECKSUMS.contains(header.getKey().toLowerCase(Locale.ROOT))) continue;
            resp.headers().add(header.getKey(), header.getValue());
        }
        resp.putHeader("ETag", copy.etag());
        resp.putHeader("Accept-Ranges", "bytes");
        long offset = 0;
        long length = copy.length();
        if (range != null) {
            var span = range.within(copy.length());
            if (span == null) {
                resp.headers().remove("Content-Type");
                resp.setStatusCode(416).putHeader("Content-Range", "bytes */" + copy.length()).end();
                return;
            }
            offset = span[0];
            length = span[1] - span[0] + 1;
            resp.setStatusCode(206).putHeader("Content-Range",
                    "bytes " + span[0] + "-" + span[1] + "/" + copy.length());
        } else {
            resp.setStatusCode(200);
        }
        long from = offset;
        long bytes = length;
        // Opened on a worker: Vert.x opens a path given to sendFile on the event loop (CachedFile)
        CachedFile.open(vertx, copy.body())
                .compose(channel -> CachedFile.send(resp, channel, from, bytes)).onFailure(err -> {
            ProxyLog.trace("Failed to serve a confirmed-cache copy: " + err.getMessage());
            if (resp.ended() || resp.closed()) return;
            if (resp.headWritten()) {
                upstream.sendError(resp, 500, "Cache read error");
                return;
            }
            if (isMissingFile(err)) {
                retryMissingCopy(resp, gone);
                return;
            }
            vertx.executeBlocking(() -> Files.exists(copy.body()), false).onComplete(ar -> {
                if (resp.ended() || resp.closed()) return;
                if (ar.succeeded() && !ar.result() && !resp.headWritten()) {
                    retryMissingCopy(resp, gone);
                } else {
                    upstream.sendError(resp, 500, "Cache read error");
                }
            });
        });
    }

    private static void retryMissingCopy(io.vertx.core.http.HttpServerResponse resp, Runnable gone) {
        resp.headers().clear();
        resp.setStatusCode(200);
        gone.run();
    }

    /**
     * Whether {@code err} says the copy is gone. Only {@code NoSuchFileException} does: any other
     * failure, an unreadable file's included, goes through the {@code Files.exists} check, and an
     * unreadable copy is a 500, not a silent fetch again.
     */
    private static boolean isMissingFile(Throwable err) {
        for (var cur = err; cur != null; cur = cur.getCause()) {
            if (cur instanceof java.nio.file.NoSuchFileException) return true;
        }
        return false;
    }

    /**
     * One range of bytes a request asks for: {@code first} to {@code last}, either open (-1). Null
     * for none; {@link #UNREADABLE} for several, a malformed one, or a {@code Range} and an
     * {@code x-ms-range} that disagree, all of which are relayed.
     */
    record Range(long first, long last) {
        static final Range UNREADABLE = new Range(-2, -2);

        static Range of(HttpServerRequest req) {
            var range = req.headers().getAll("Range");
            var azure = req.headers().getAll("x-ms-range");
            if (range.size() > 1 || azure.size() > 1) return UNREADABLE;
            var plain = range.isEmpty() ? null : parse(range.getFirst());
            var ms = azure.isEmpty() ? null : parse(azure.getFirst());
            if (plain != null && ms != null && !plain.equals(ms)) return UNREADABLE;
            return ms != null ? ms : plain;
        }

        private static Range parse(String value) {
            var m = RANGE.matcher(value.strip());
            if (!m.matches() || (m.group(1).isEmpty() && m.group(2).isEmpty())) return UNREADABLE;
            try {
                var first = m.group(1).isEmpty() ? -1 : Long.parseLong(m.group(1));
                var last = m.group(2).isEmpty() ? -1 : Long.parseLong(m.group(2));
                if (first >= 0 && last >= 0 && last < first) return UNREADABLE;
                return new Range(first, last);
            } catch (NumberFormatException tooLong) {
                return UNREADABLE;
            }
        }

        /** The first and last byte this range takes of {@code length}, or null when it takes none (a 416). */
        long[] within(long length) {
            if (first < 0) {
                // The last n bytes
                if (last <= 0 || length == 0) return null;
                return new long[] {Math.max(0, length - last), length - 1};
            }
            if (first >= length) return null;
            return new long[] {first, last < 0 ? length - 1 : Math.min(last, length - 1)};
        }
    }
}
