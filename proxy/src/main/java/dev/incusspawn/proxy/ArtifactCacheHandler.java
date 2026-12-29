package dev.incusspawn.proxy;

import dev.incusspawn.util.DerivedName;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.Environment;
import dev.incusspawn.FileTrees;
import dev.incusspawn.config.Jjq;
import dev.incusspawn.util.HttpRedirect;
import dev.incusspawn.util.HttpValidator;

import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.RequestOptions;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.FileVisitResult;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SequencedMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * The proxy's artifact cache: container registry blobs and manifests ({@link ManifestCache}), npm
 * tarballs, and Maven/Gradle artifacts confirmed with upstream per {@link ArtifactCacheTiers}.
 * <p>
 * It never chooses a credential: it is built from the {@link Upstream} it fetches through and the
 * cache settings, and is given no {@code MitmProxy.RequestContext}, so it has nothing to inject.
 * A private Maven repository's request comes with the one header to send ({@link #servePrivate}),
 * and a container image's tag is confirmed with the client's own headers before its copy is served. {@link MitmProxy#routeRequest}
 * decides which requests reach it.
 */
class ArtifactCacheHandler {

    private static final Set<String> REGISTRY_DOMAINS = ProxyConfig.REGISTRY_DOMAINS;
    private static final Set<String> NPM_DOMAINS = ProxyConfig.NPM_DOMAINS;

    // OCI blob URL pattern: /v2/<name>/blobs/sha256:<64-hex-chars>
    // Group 1 = image name (e.g. "library/postgres"), group 2 = digest
    private static final Pattern BLOB_DIGEST_PATTERN = Pattern.compile(
            "/v2/(.+)/blobs/(sha256:[a-f0-9]{64})");

    // Gradle distribution archive: /distributions/gradle-<version>-<variant>.zip
    // Group 1 = filename (e.g. "gradle-9.2.1-bin.zip")
    private static final Pattern GRADLE_DIST_PATTERN = Pattern.compile(
            "/distributions/(gradle-[\\w.\\-]+-(?:bin|all)\\.zip)");

    // npm tarball: /<scope>/<name>/-/<name>-<version>.tgz or /<name>/-/<name>-<version>.tgz
    // Group 1 = full path after leading slash (used as cache key)
    static final Pattern NPM_TARBALL_PATTERN = Pattern.compile(
            "/((?:@[^/]+/)?[^/]+/-/[^/]+-\\d[^/]*\\.tgz)");

    // npm packument: /<name> or /@scope/name (no further path segments)
    // Group 1 = package name
    static final Pattern NPM_PACKUMENT_PATTERN = Pattern.compile(
            "/((?:@[^/]+/)?[^/]+)");

    private static Path registryCacheDir() {
        return Environment.registryCacheDir();
    }

    private static Path mavenCacheDir() {
        return Environment.mavenCacheDir();
    }

    private static Path gradleCacheDir() {
        return Environment.gradleCacheDir();
    }

    private static Path npmCacheDir() {
        return Environment.npmCacheDir();
    }

    private static Path m2Repository() {
        return Environment.m2Repository();
    }

    private final Vertx vertx;
    private final Upstream upstream;

    // How long a download to the cache may go without a byte from upstream before it is
    // resumed (#925)
    int downloadIdleSeconds = 20;
    /** Whether the download that last looked waits for its client to read on, not for the disk; only tests read it. */
    volatile boolean waitsForClient;
    // From config.yaml's artifact-cache: section, through useConfig(); null when it has none, so a
    // repository's own default applies (Revalidation.tiersOr)
    volatile ArtifactCacheTiers artifactCacheTiers;
    // The repositories whose artifacts are cached, by domain, the longest prefix first (#2312)
    private volatile Map<String, List<CachedRepository>> repositories = CachedRepository.byDomain(CachedRepository.BUILT_IN);
    // The private ones, reached only through a proven request's credential (servePrivate)
    private volatile Map<String, List<CachedRepository>> privateRepositories = Map.of();
    // Keys the per-credential partitions of the private cache, read once a private repository is declared
    private volatile byte[] partitionKey;
    // Each credential's partition name, so a hit computes no HMAC; a handful of entries, one per credential seen
    private final ConcurrentHashMap<Credential, String> partitions = new ConcurrentHashMap<>();

    /** The Maven cache's directory of private repositories' copies. */
    private static final String PRIVATE_DIR = ".private";

    /** Where private repositories' copies live: one partition per credential, never a domain's name. */
    static Path privateCacheDir() {
        return mavenCacheDir().resolve(PRIVATE_DIR);
    }

    /** The private repository on {@code domain} whose prefix holds {@code path}, or null. */
    CachedRepository privateRepository(String domain, String path) {
        var cached = privateRepositories.get(domain);
        return cached == null || path == null ? null : repositoryOf(cached, path);
    }

    /**
     * Where a proven GET for an artifact of a private repository (#2312) is cached for its
     * {@code credential}, or null for a request the cache does not take (a sidecar, metadata, a
     * SNAPSHOT, a query), which goes through the credentialed relay instead. Decides only: nothing
     * is read or sent.
     */
    PrivateTarget privateTarget(HttpServerRequest clientReq, String domain, Credential credential) {
        var path = clientReq.path();
        var repository = privateRepository(domain, path);
        var key = partitionKey;
        if (repository == null || key == null || clientReq.method() != HttpMethod.GET || clientReq.query() != null
                || Sidecar.of(path) != null || !isMavenCacheable(path)) {
            return null;
        }
        var partition = privateCacheDir().resolve(partitions.computeIfAbsent(credential,
                c -> PrivatePartitions.of(key, c)));
        var artifact = cacheFileUnder(partition, domain, path);
        return artifact == null ? null
                : new PrivateTarget(repository, new ArtifactTarget(artifact, Sidecar.SHA1, credential));
    }

    /** A private repository's request the cache takes, and where its copy lives. */
    record PrivateTarget(CachedRepository repository, ArtifactTarget target) {}

    /**
     * Serve {@code taken} from the copy cached for its credential, or download and cache it there.
     * Every hit is confirmed first with a HEAD carrying that credential: upstream decides each
     * serve, so an account that lost access is refused at once, and nothing is served while
     * upstream cannot be asked.
     */
    void servePrivate(HttpServerRequest clientReq, long started, String domain, PrivateTarget taken) {
        serveArtifact(clientReq, started, domain, taken.repository().revalidation(), taken.target());
    }

    ArtifactCacheHandler(Vertx vertx, Upstream upstream) {
        this.vertx = vertx;
        this.upstream = upstream;
    }

    /** Cache these repositories' artifacts from now on: the built-in ones and config.yaml's. */
    void useRepositories(List<CachedRepository> cached) {
        repositories = CachedRepository.byDomain(cached.stream().filter(r -> !r.isPrivate()).toList());
        var privateOnes = cached.stream().filter(CachedRepository::isPrivate).toList();
        // A reload may have replaced a credential: its old partition's name goes with it
        partitions.clear();
        if (!privateOnes.isEmpty() && partitionKey == null) {
            partitionKey = PrivatePartitions.loadOrCreateKey(privateCacheDir(), ProxyLog::warn);
            if (partitionKey == null) {
                ProxyLog.warn("Private Maven repositories are relayed uncached: their cache has no usable key");
                privateOnes = List.of();
            }
        }
        privateRepositories = CachedRepository.byDomain(privateOnes);
        upstream.backoffDomains = backoffDomains(cached);
        upstream.cacheDomains = cacheDomains(cached);
    }

    /** {@link Upstream#cacheDomains} while {@code cached} are the cached repositories. */
    static Set<String> cacheDomains(List<CachedRepository> cached) {
        var domains = new java.util.HashSet<>(NPM_DOMAINS);
        for (var repository : cached) domains.add(repository.domain());
        return Set.copyOf(domains);
    }

    /** {@link Upstream#backoffDomains} while {@code cached} are the cached repositories. */
    static Set<String> backoffDomains(List<CachedRepository> cached) {
        var domains = new java.util.HashSet<>(NPM_DOMAINS);
        var refused = new java.util.HashSet<String>();
        for (var repository : cached) {
            if (repository.isPrivate() || repository.revalidation().servesOnlyConfirmed()) {
                refused.add(repository.domain());
            } else {
                domains.add(repository.domain());
            }
        }
        // A domain with one such repository keeps none: its backoff would refuse that one's confirmations too
        domains.removeAll(refused);
        return Set.copyOf(domains);
    }

    /**
     * Says where each cache lives, and deletes the caches stored without verification and what
     * unfinished downloads left. Called once this proxy holds its ports.
     */
    void start() {
        ProxyLog.stdout("Registry cache: " + registryCacheDir() +
                " (domains: " + REGISTRY_DOMAINS + ")");
        ProxyLog.stdout("Maven cache: " + mavenCacheDir() +
                " (domains: " + new java.util.TreeSet<>(repositories.keySet()) + ")");
        var configured = artifactCacheTiers;
        ProxyLog.stdout("Maven/Gradle/npm confirmations: " + (configured != null ? configured
                : ArtifactCacheTiers.DEFAULT + "; Maven Central: " + ArtifactCacheTiers.CENTRAL_DEFAULT));
        ProxyLog.stdout("Maven .m2 fallback: " +
                (Files.isDirectory(m2Repository()) ? m2Repository() : "not available"));
        ProxyLog.stdout("Gradle cache: " + gradleCacheDir() +
                " (domains: [" + CachedRepository.GRADLE_DISTRIBUTIONS.domain() + "])");
        deleteUnverifiedLegacyCaches();
        ProxyLog.stdout("npm cache: " + npmCacheDir() +
                " (domains: " + NPM_DOMAINS + ")");
        sweepTemps();
        upstream.clock.setTimer(vertx, SECOND_SWEEP.toMillis(), id -> sweepTemps());
    }

    /**
     * When the temporary files are swept again, once. A supervisor restarts a killed proxy within
     * seconds, when what it left is too young to be told from a download under way; by now it is
     * past {@link HostFile#STALE_COPY}.
     */
    static final java.time.Duration SECOND_SWEEP = HostFile.STALE_COPY.plusMinutes(5);

    private void sweepTemps() {
        var roots = List.of(registryCacheDir(), mavenCacheDir(), gradleCacheDir(), npmCacheDir());
        vertx.executeBlocking(() -> {
            CacheTemps.sweep(roots, upstream.clock.now());
            return null;
        }, false).onFailure(err -> ProxyLog.warn("Could not look for unfinished downloads: " + err.getMessage()));
    }

    /** The handler of a domain served from a cache, or null: it sees only requests without a body. */
    Consumer<HttpServerRequest> cacheHandler(String domain, long started) {
        if (REGISTRY_DOMAINS.contains(domain)) return req -> handleRegistryRequest(req, started, domain);
        var cached = repositories.get(domain);
        if (cached != null) return req -> handleArtifactRequest(req, started, domain, cached);
        if (NPM_DOMAINS.contains(domain)) return req -> handleNpmRequest(req, started, domain);
        return null;
    }

    // --- Registry blob caching ---

    /**
     * Handle a request to a container registry domain.
     * GET requests for blobs with a SHA256 digest are served from cache or
     * fetched, cached, and served. Everything else is relayed transparently.
     */
    private void handleRegistryRequest(HttpServerRequest clientReq, long started, String domain) {
        var path = clientReq.path();

        if (clientReq.method() == HttpMethod.GET && path != null) {
            var matcher = BLOB_DIGEST_PATTERN.matcher(path);
            if (matcher.matches()) {
                var imageName = matcher.group(1);
                var digest = matcher.group(2);
                var imageRef = domain + "/" + imageName;
                var cacheFile = registryCacheDir().resolve(digest.replace(":", "-"));

                openCachedBlob(cacheFile).onSuccess(open -> {
                    if (open != null) {
                        recordRegistryHit(open.size());
                        serveOpenFile(clientReq.response(), open.channel(), digest);
                    } else {
                        fetchCacheAndServe(clientReq, started, domain, cacheFile, imageRef,
                                Verification.ofDigest(digest, upstream.clock.now()));
                    }
                }).onFailure(err -> {
                    ProxyLog.trace("Cache check error: " + err.getMessage());
                    upstream.relayRequest(clientReq, domain, started);
                });
                return;
            }
        }

        if (clientReq.method() == HttpMethod.GET && path != null && clientReq.query() == null) {
            var manifest = ManifestCache.MANIFEST_PATTERN.matcher(path);
            if (manifest.matches()) {
                serveManifest(clientReq, started, domain, manifest.group(1), manifest.group(2));
                return;
            }
        }

        // Not cached: auth tokens, a HEAD (Docker Hub does not count one), anything else
        upstream.relayRequest(clientReq, domain, started);
    }

    // --- Registry manifest caching (#2306) ---

    // How often one manifest is checked for being public, at most: the check is three requests
    private static final long PUBLIC_CHECK_INTERVAL_NANOS = TimeUnit.HOURS.toNanos(6);
    static final int MAX_PUBLIC_CHECKS = 4096;
    /** When this proxy last checked each manifest ({@code domain/name@digest}) for being public (the clock's nanoTime). */
    final ConcurrentHashMap<String, Long> publicChecks = new ConcurrentHashMap<>();

    /**
     * A manifest GET, by digest or by tag. A copy is served only on a {@code HEAD} carrying the
     * client's own headers, its {@code Authorization} and {@code Accept} included, that a registry
     * answers 200 (naming the copy's digest, for a tag): the registry vouches for the caller's
     * access, and for a tag's current digest, and Docker Hub counts a manifest GET as a pull but
     * never a HEAD. A digest is confirmed too, since one is often published: knowing it proves no
     * access. When that HEAD cannot be answered (a connect failure, 5xx, 429), the copy is served
     * unconfirmed only for a digest an anonymous check found public in that repository. Everything
     * else is fetched, served and cached, or relayed.
     */
    private void serveManifest(HttpServerRequest clientReq, long started, String domain, String name, String reference) {
        var byDigest = ManifestCache.isDigest(reference);
        var ref = domain + "/" + name + (byDigest ? "@" : ":") + reference;
        var tag = byDigest ? null : ManifestCache.tag(domain, name, reference, clientReq.headers().getAll("Accept"));
        vertx.executeBlocking(() -> {
            var digest = byDigest ? reference : ManifestCache.resolvedDigest(tag);
            return digest == null || ManifestCache.storedType(digest) == null ? null : digest;
        }, false).onComplete(ar -> {
            var last = ar.succeeded() ? ar.result() : null;
            // No copy to serve: the HEAD would only add a round trip before the GET
            if (last == null) {
                fetchManifest(clientReq, started, domain, name, reference, tag, ref);
                return;
            }
            confirmManifest(clientReq, domain).onComplete(confirmed -> {
                var answer = confirmed.succeeded() ? confirmed.result() : SidecarAnswer.UNREACHABLE;
                if (answer.status() == 200) {
                    // A digest names its bytes, whatever the answer's header says; a tag is what the header says
                    var digest = byDigest ? reference
                            : answer.body() == null ? null : new String(answer.body(), StandardCharsets.US_ASCII);
                    serveConfirmedManifest(clientReq, started, domain, name, reference, tag, ref, digest);
                } else if (answer.unreachable()) {
                    serveManifestUnconfirmed(clientReq, started, domain, name, last, ref, answer);
                } else {
                    // The registry refuses this caller or does not know the manifest: it says so itself
                    upstream.relayRequest(clientReq, domain, started);
                }
            });
        });
    }

    /**
     * A HEAD for the client's manifest request, with the client's own headers: a 200 carries the
     * {@code Docker-Content-Digest} it names as its body, or none. Never fails; an exchange that
     * broke is {@link SidecarAnswer#UNREACHABLE}.
     */
    private Future<SidecarAnswer> confirmManifest(HttpServerRequest clientReq, String domain) {
        var options = probeOptions(HttpMethod.HEAD, domain, 443, clientReq.uri());
        return retryOnceAfterConnect(() -> upstream.requestWithAsyncDns(upstream.probeClient, options)
                        .compose(req -> {
                            upstream.copyRequestHeaders(clientReq, req, domain);
                            askForStoredBytes(req.headers());
                            return afterConnect(upstream.sendProbe(req, (resp, read) -> resp.end().map(v -> {
                                var digest = ManifestCache.usableDigest(resp.getHeader("Docker-Content-Digest"));
                                var status = Upstream.status(resp);
                                return status == 200
                                        ? new SidecarAnswer(200, digest == null ? null : digest.getBytes(StandardCharsets.US_ASCII), true)
                                        : new SidecarAnswer(status, null, true, errorHeaders(resp));
                            })));
                        }))
                .recover(err -> Future.succeededFuture(SidecarAnswer.UNREACHABLE));
    }

    /** A cached manifest verified and opened on a worker thread, ready to send on the event loop. */
    private record OpenedManifest(String digest, String type, java.nio.channels.FileChannel channel) {}

    /** Opens a digest-addressed manifest copy on the current worker thread. */
    private static OpenedManifest openManifestHere(String digest, String type) throws IOException {
        return new OpenedManifest(digest, type, CachedFile.openHere(ManifestCache.copy(digest)));
    }

    /** The registry confirmed the caller's manifest at {@code digest}: serve the copy of it if there is one. */
    private void serveConfirmedManifest(HttpServerRequest clientReq, long started, String domain, String name,
                                        String reference, Path tag, String ref, String digest) {
        if (digest == null) {
            fetchManifest(clientReq, started, domain, name, reference, tag, ref);
            return;
        }
        vertx.executeBlocking(() -> {
            var type = ManifestCache.storedType(digest);
            if (type == null) return null;
            if (tag != null) {
                try {
                    ManifestCache.recordTag(tag, digest);
                } catch (IOException e) {
                    // The record only serves later pulls: a full disk must not fail this confirmed one
                    ProxyLog.trace("Could not record " + ref + ": " + e.getMessage());
                }
            }
            return openManifestHere(digest, type);
        }, false).onComplete(ar -> {
            if (ar.failed()) {
                manifestReadError(clientReq, ar.cause());
                return;
            }
            var opened = ar.result();
            if (opened == null) {
                fetchManifest(clientReq, started, domain, name, reference, tag, ref);
            } else {
                ProxyLog.trace("Registry manifest cache hit: " + ref + " (" + digest.substring(0, 19) + "..., confirmed)");
                serveManifestCopy(clientReq, opened);
                // Hits must renew it too: a manifest that never moves is never fetched again
                checkPublicInBackground(domain, name, digest, opened.type());
            }
        });
    }

    /**
     * The registry could not confirm the manifest: the copy of {@code digest} (the one asked for, or
     * the one the tag last resolved to) is served when the anonymous check found that digest public
     * in that repository, as the Maven cache serves an artifact upstream cannot be asked about. Any
     * other would go to a caller the registry may refuse, so it gets the registry's own answer: a
     * private image's, a digest pushed since a repository was made private, and one the check has
     * not answered for yet.
     */
    private void serveManifestUnconfirmed(HttpServerRequest clientReq, long started, String domain, String name,
                                          String digest, String ref, SidecarAnswer answer) {
        vertx.executeBlocking(() -> {
            if (!ManifestCache.isPublic(domain, name, digest)) return null;
            var type = ManifestCache.storedType(digest);
            if (type == null) return null;
            return openManifestHere(digest, type);
        }, false).onComplete(ar -> {
            if (ar.failed()) {
                manifestReadError(clientReq, ar.cause());
                return;
            }
            var opened = ar.result();
            if (opened == null) {
                upstream.relayRequest(clientReq, domain, started);
                return;
            }
            var why = answer == SidecarAnswer.UNREACHABLE ? "could not be reached" : "answered " + answer.status();
            ProxyLog.info("Registry " + why + ": serving " + ref + " unconfirmed, at " + opened.digest());
            upstream.throttles.servedUnconfirmed(domain, answer.status());
            serveManifestCopy(clientReq, opened);
        });
    }

    private void manifestReadError(HttpServerRequest clientReq, Throwable err) {
        ProxyLog.trace("Failed to serve cached manifest: " + err.getMessage());
        var resp = clientReq.response();
        if (!resp.ended() && !resp.closed()) upstream.sendError(resp, 500, "Cache read error");
    }

    private void serveManifestCopy(HttpServerRequest clientReq, OpenedManifest opened) {
        var resp = clientReq.response();
        if (resp.closed() || resp.ended()) {
            CachedFile.closeQuietly(opened.channel());
            return;
        }
        try {
            resp.setStatusCode(200);
            resp.putHeader("Content-Type", opened.type());
            resp.putHeader("Docker-Content-Digest", opened.digest());
        } catch (RuntimeException e) {
            // Nothing was sent, and only the send closes the channel
            CachedFile.closeQuietly(opened.channel());
            manifestReadError(clientReq, e);
            return;
        }
        CachedFile.send(resp, opened.channel(), 0, Long.MAX_VALUE)
                .onFailure(err -> manifestReadError(clientReq, err));
    }

    /**
     * Fetch the client's manifest with its own headers and serve it, caching it when the answer
     * names a digest the bytes then match: the reference itself when it is one, else the answer's
     * {@code Docker-Content-Digest}. A tag ({@code tag} not null) is recorded as resolving to it.
     */
    private void fetchManifest(HttpServerRequest clientReq, long started, String domain, String name,
                               String reference, Path tag, String ref) {
        fetchManifest(clientReq, started, domain, name, reference, tag, ref, Upstream.mayResend(clientReq, false));
    }

    private void fetchManifest(HttpServerRequest clientReq, long started, String domain, String name,
                               String reference, Path tag, String ref, boolean resend) {
        var options = new RequestOptions()
                .setMethod(HttpMethod.GET)
                .setHost(domain)
                .setPort(443)
                .setURI(clientReq.uri())
                .setConnectTimeout(Math.min(Upstream.UPSTREAM_CONNECT_TIMEOUT_MILLIS, upstream.timeoutLeftMillis(started)));
        upstream.requestWithAsyncDns(options).onSuccess(upReq -> {
            upReq.idleTimeout(upstream.timeoutLeftMillis(started));
            upstream.copyRequestHeaders(clientReq, upReq, domain);
            // The copy is served as stored, so it is stored as sent
            askForStoredBytes(upReq.headers());
            upReq.send().onSuccess(upResp -> {
                upstream.throttles.answered(domain, Upstream.status(upResp));
                var answered = ManifestCache.usableDigest(upResp.getHeader("Docker-Content-Digest"));
                var digest = tag == null ? reference : answered;
                var type = upResp.getHeader("Content-Type");
                if (upResp.statusCode() != 200 || digest == null || type == null || type.isBlank()
                        || (answered != null && !answered.equals(digest))) {
                    upstream.relayResponse(clientReq, domain, upResp, started);
                    return;
                }
                new CachingDownload(clientReq, domain, started, upResp, ManifestCache.copy(digest), ref,
                        Verification.ofManifest(digest, type, upstream.clock.now())).start();
                if (tag != null) {
                    vertx.executeBlocking(() -> {
                        ManifestCache.recordTag(tag, digest);
                        return null;
                    }, false).onFailure(err -> ProxyLog.trace("Could not record " + ref + ": " + err.getMessage()));
                }
                checkPublicInBackground(domain, name, digest, type);
            }).onFailure(err -> {
                if (resend && !clientReq.response().closed() && Upstream.closedUnanswered(err)) {
                    ProxyLog.trace("Upstream closed fetching " + ref + ", sending again: " + err.getMessage());
                    fetchManifest(clientReq, started, domain, name, reference, tag, ref, false);
                    return;
                }
                ProxyLog.warn("Upstream error fetching " + ref + ": " + err.getMessage());
                upstream.sendError(clientReq.response(), 502, "Upstream error");
            });
        }).onFailure(err -> {
            ProxyLog.warn("Connect error fetching " + ref + ": " + err.getMessage());
            upstream.sendError(clientReq.response(), 502, "Upstream connection failed");
        });
    }

    /**
     * Find out, at most every {@link #PUBLIC_CHECK_INTERVAL_NANOS}, whether anyone may pull
     * {@code digest} from {@code domain/name}, and record it: only then is its copy served without
     * the registry's confirmation. Per digest, so a digest new to the repository is checked at once,
     * and stays unserved during a throttle until its check got an answer. It asks as an anonymous
     * client would, with none of the caller's headers: a HEAD for the manifest, and on a Bearer
     * challenge a pull token from its realm and the HEAD again with it. None of these is a pull Docker Hub counts. A failed exchange, a 5xx or a 429 changes
     * nothing, so a flaky registry does not drop the marker it is needed for; any other answer but
     * a 200 finds it not public. The token request follows no redirect.
     */
    private void checkPublicInBackground(String domain, String name, String digest, String type) {
        var key = domain + "/" + name + "@" + digest;
        var now = upstream.clock.nanoTime();
        if (!claimPublicCheck(key, now)) return;
        var path = "/v2/" + name + "/manifests/" + digest;
        anonymousManifestHead(domain, path, type, null).compose(ArtifactCacheHandler::answered).compose(first -> {
            if (first.status() == 200) return Future.succeededFuture(true);
            var tokenUri = first.status() == 401
                    ? ManifestCache.tokenUri(first.header("WWW-Authenticate"), name, REGISTRY_DOMAINS) : null;
            if (tokenUri == null) return Future.succeededFuture(false);
            // Never redirected: the realm was checked, a redirect's target would not be
            var tokenPath = tokenUri.getRawPath() + "?" + tokenUri.getRawQuery();
            return retryOnceAfterConnect(() -> fetchSmallBody(tokenUri.getHost(), 443, true, tokenPath, FOLLOW_NO_REDIRECT,
                            ManifestCache.MAX_TOKEN_BYTES))
                    .compose(ArtifactCacheHandler::answered).compose(answer -> {
                        var token = answer.status() == 200 ? ManifestCache.token(answer.body()) : null;
                        if (token == null) return Future.succeededFuture(false);
                        return anonymousManifestHead(domain, path, type, token).compose(ArtifactCacheHandler::answered)
                                .map(second -> second.status() == 200);
                    });
        }).onSuccess(isPublic -> vertx.executeBlocking(() -> {
            ManifestCache.recordPublic(domain, name, digest, isPublic);
            return null;
        }, false)).onFailure(err -> publicChecks.remove(key));
    }

    /** {@code answer}, or a failure when upstream failed or throttled it: that says nothing about the repository. */
    private static Future<SidecarAnswer> answered(SidecarAnswer answer) {
        return answer.unreachable()
                ? Future.failedFuture(new IOException("upstream answered " + answer.status()))
                : Future.succeededFuture(answer);
    }

    /**
     * A HEAD for a manifest with no credential but an anonymous pull {@code token}, if any. A 401
     * keeps its {@code WWW-Authenticate}. Fails when upstream could not be asked.
     */
    private Future<SidecarAnswer> anonymousManifestHead(String domain, String path, String type, String token) {
        var options = probeOptions(HttpMethod.HEAD, domain, 443, path).putHeader("Accept", type);
        if (token != null) options.putHeader("Authorization", "Bearer " + token);
        return retryOnceAfterConnect(() -> upstream.requestWithAsyncDns(upstream.probeClient, options)
                .compose(req -> afterConnect(upstream.sendProbe(req, (resp, read) -> resp.end().map(v -> {
                    var challenge = resp.getHeader("WWW-Authenticate");
                    return new SidecarAnswer(Upstream.status(resp), null, true,
                            challenge == null ? List.of() : List.of(Map.entry("WWW-Authenticate", challenge)));
                })))));
    }

    boolean claimPublicCheck(String key, long now) {
        if (publicChecks.size() >= MAX_PUBLIC_CHECKS && !publicChecks.containsKey(key)) {
            publicChecks.entrySet().removeIf(e -> now - e.getValue() >= PUBLIC_CHECK_INTERVAL_NANOS);
            // Still full: the check longest ago gives way, so every other manifest keeps its interval
            while (publicChecks.size() >= MAX_PUBLIC_CHECKS) {
                Map.Entry<String, Long> oldest = null;
                for (var e : publicChecks.entrySet()) {
                    if (oldest == null || e.getValue() - oldest.getValue() < 0) oldest = e;
                }
                if (oldest == null || !publicChecks.remove(oldest.getKey(), oldest.getValue())) break;
            }
        }
        var due = new boolean[1];
        publicChecks.compute(key, (k, last) -> {
            due[0] = last == null || now - last >= PUBLIC_CHECK_INTERVAL_NANOS;
            return due[0] ? now : last;
        });
        return due[0];
    }

    /** A cached file opened for serving, and its size when it was opened. */
    private record OpenFile(FileChannel channel, long size) {}

    /** The blob's copy opened for serving, or null when there is none: opened by the worker that looks for it. */
    private Future<OpenFile> openCachedBlob(Path blobFile) {
        return vertx.executeBlocking(() -> {
            var attrs = VerifiedArtifactStore.attributesOrNull(blobFile);
            if (attrs == null || !attrs.isRegularFile()) return null;
            var channel = CachedFile.openHere(blobFile);
            try {
                return new OpenFile(channel, channel.size());
            } catch (IOException | RuntimeException e) {
                CachedFile.closeQuietly(channel);
                throw e;
            }
        }, false);
    }

    /**
     * Serve a file already opened with a synthetic HTTP 200 response; the send closes {@code channel}.
     * If {@code digest} is non-null, includes a Docker-Content-Digest header (OCI blobs).
     */
    private void serveOpenFile(HttpServerResponse clientResp, FileChannel channel, String digest) {
        clientResp.setStatusCode(200);
        clientResp.putHeader("Content-Type", "application/octet-stream");
        if (digest != null) {
            clientResp.putHeader("Docker-Content-Digest", digest);
        }
        CachedFile.send(clientResp, channel, 0, Long.MAX_VALUE).onFailure(err -> cacheReadFailed(clientResp, err));
    }

    private void cacheReadFailed(HttpServerResponse clientResp, Throwable err) {
        ProxyLog.trace("Failed to serve cached file: " + err.getMessage());
        if (!clientResp.ended() && !clientResp.closed()) {
            upstream.sendError(clientResp, 500, "Cache read error");
        }
    }

    /**
     * Fetch a file from upstream, tee-stream it to the client and a temp file,
     * and commit it to the cache only if it passes {@code verification}.
     */
    private void fetchCacheAndServe(HttpServerRequest clientReq, long started, String domain,
                                    Path cacheFile, String ref, Verification verification) {
        fetchCacheAndServe(clientReq, started, domain, cacheFile, ref, null, verification);
    }

    /** {@code credential}: a private repository's, sent in place of the client's own (#2312). */
    private void fetchCacheAndServe(HttpServerRequest clientReq, long started, String domain,
                                    Path cacheFile, String ref, Credential credential, Verification verification) {
        // Never a body: the fetch sends none, whatever the client did
        fetchCacheAndServe(clientReq, started, domain, cacheFile, ref, credential, verification,
                Upstream.mayResend(clientReq, false), 0);
    }

    /** One attempt at the fetch; {@code resend} lets it make one more on a new request; {@code throttled} counts the 429s it has already waited out. */
    private void fetchCacheAndServe(HttpServerRequest clientReq, long started, String domain,
                                    Path cacheFile, String ref, Credential credential, Verification verification,
                                    boolean resend, int throttled) {
        var options = new RequestOptions()
                .setMethod(clientReq.method())
                .setHost(domain)
                .setPort(443)
                .setURI(clientReq.uri())
                .setConnectTimeout(Math.min(Upstream.UPSTREAM_CONNECT_TIMEOUT_MILLIS, upstream.timeoutLeftMillis(started)));

        upstream.requestWithAsyncDns(options).onSuccess(upReq -> {
            // A head that never comes is an error the client can retry, not a silent drop
            upReq.idleTimeout(upstream.timeoutLeftMillis(started));
            upstream.copyRequestHeaders(clientReq, upReq, domain);
            if (credential != null) upReq.putHeader(credential.header(), credential.value());
            // Never Connection: close, here or on a redirect or resume, so the connection is pooled
            // again (#2082). A server that closes anyway loses nothing: ResponseHold (#2088)

            // The copy is served as stored by sendFile on a hit, so it is stored as sent
            askForStoredBytes(upReq.headers());

            upReq.send().onSuccess(upResp -> {
                var statusCode = Upstream.status(upResp);
                // Every answer, a redirect included: the domain answered, whatever its target says
                upstream.throttles.answered(domain, statusCode);

                if (statusCode == 200) {
                    new CachingDownload(clientReq, domain, started, upResp, cacheFile, ref, verification).start();
                } else if (statusCode == 429 && !REGISTRY_DOMAINS.contains(domain)
                        && waitOutThrottle(clientReq, started, domain, upResp, ref, throttled,
                                () -> fetchCacheAndServe(clientReq, started, domain, cacheFile, ref,
                                        credential, verification, resend, throttled + 1))) {
                    // Asked again when the domain's schedule says, within the client's budget (#2302)
                } else if (HttpRedirect.isRedirect(statusCode) && credential != null) {
                    // A private repository's redirect goes to the client, whose next request is proven
                    // and credentialed again: followed here, it would go out without the credential
                    upstream.relayResponse(clientReq, domain, upResp, started);
                } else if (HttpRedirect.isRedirect(statusCode)) {
                    // Follow redirect manually — Vert.x setFollowRedirects carries
                    // the original Host header, which breaks cross-domain redirects
                    // (e.g. plugins.gradle.org -> plugins-artifacts.gradle.org).
                    followRedirect(clientReq, domain, upResp, cacheFile, ref, verification, 0, started);
                } else {
                    upstream.relayResponse(clientReq, domain, upResp, started);
                }
            }).onFailure(err -> {
                // Not for a guest that has left: nobody would read the answer
                if (resend && !clientReq.response().closed() && Upstream.closedUnanswered(err)) {
                    // A pooled connection upstream closed as the fetch went out on it (#1923)
                    ProxyLog.trace("Upstream closed fetching " + ref + ", sending again: " + err.getMessage());
                    fetchCacheAndServe(clientReq, started, domain, cacheFile, ref, credential, verification, false, throttled);
                    return;
                }
                ProxyLog.warn("Upstream error fetching " + ref + ": " + err.getMessage());
                upstream.sendError(clientReq.response(), 502, "Upstream error");
            });
        }).onFailure(err -> {
            ProxyLog.warn("Connect error fetching " + ref + ": " + err.getMessage());
            upstream.sendError(clientReq.response(), 502, "Upstream connection failed");
        });
    }

    // The wait before asking again after a 429 with no Retry-After: this, doubled for each earlier 429 of the fetch
    private static final long THROTTLE_BASE_MILLIS = 2_000;
    // Never less: "Retry-After: 0" would otherwise ask again every slot, until the budget ends
    private static final long THROTTLE_MIN_WAIT_MILLIS = 1_000;
    // Between two fetches of a domain waiting out the same throttling, so the wait's end is not a burst
    private static final long THROTTLE_SPACING_MILLIS = 250;
    // The shortest read timeout of a client we serve: Gradle's socket timeout, 30s by default
    // (org.gradle.internal.http.socketTimeout); Maven's and npm's are minutes
    static final long CLIENT_READ_TIMEOUT_MILLIS = 30_000;
    // What a 429's wait leaves the client at least, for the ask after it
    private static final long THROTTLE_MIN_LEFT_MILLIS = 5_000;
    /** When each domain's next fetch waiting out a 429 may ask again (the clock's nanoTime), one schedule per domain. */
    private final ConcurrentHashMap<String, Long> throttleSchedule = new ConcurrentHashMap<>();

    /**
     * Upstream answered a cache miss 429: waits, then runs {@code again}, and returns true; or returns
     * false when {@link #throttleDelay} finds no wait that fits, or the client has left, so the 429 is
     * relayed as it is, its {@code Retry-After} with it.
     */
    private boolean waitOutThrottle(HttpServerRequest clientReq, long started, String domain,
                                    HttpClientResponse upResp, String ref, int throttled, Runnable again) {
        if (clientReq.response().closed()) return false;
        var delay = throttleDelay(domain, started, upResp.getHeader("Retry-After"), throttled);
        if (delay < 0) return false;
        // Over h2 the reset reaches this response as an error; it is the one we asked for
        upResp.exceptionHandler(ignored -> {});
        upResp.request().reset();
        ProxyLog.trace("Upstream throttled " + ref + " (429), asking again in " + delay + "ms");
        upstream.clock.setTimer(vertx, delay, t -> {
            if (clientReq.response().closed()) return;
            again.run();
        });
        return true;
    }

    /**
     * How long a fetch that upstream answered 429 waits before asking again, its slot on the domain's
     * schedule reserved; or -1, nothing reserved, when the wait does not end in time. The wait is
     * upstream's {@code Retry-After}, else a backoff, and at least the domain's schedule, which spaces
     * the fetches waiting on one domain instead of letting them ask at once. It ends in time when it
     * leaves {@link #THROTTLE_MIN_LEFT_MILLIS} before the client's silence budget and before
     * {@link #CLIENT_READ_TIMEOUT_MILLIS}, both counted from the client's request ({@code started}).
     */
    long throttleDelay(String domain, long started, String retryAfter, int throttled) {
        var now = upstream.clock.nanoTime();
        var advised = retryAfterMillis(retryAfter);
        var wait = Math.max(THROTTLE_MIN_WAIT_MILLIS,
                advised >= 0 ? advised : THROTTLE_BASE_MILLIS << Math.min(throttled, 4));
        var limit = Math.min(upstream.silenceLeftMillis(started),
                CLIENT_READ_TIMEOUT_MILLIS - TimeUnit.NANOSECONDS.toMillis(now - started)) - THROTTLE_MIN_LEFT_MILLIS;
        // Checked before the schedule too: a huge Retry-After would overflow the nanoTime arithmetic below
        if (wait > limit) return -1;
        var slot = new long[] {-1};
        throttleSchedule.compute(domain, (d, next) -> {
            var at = next == null ? now + TimeUnit.MILLISECONDS.toNanos(wait)
                    : Math.max(now + TimeUnit.MILLISECONDS.toNanos(wait), next);
            var delay = TimeUnit.NANOSECONDS.toMillis(at - now);
            // A slot that does not fit is not reserved, so it does not delay the fetches that can
            if (delay > limit) return next;
            slot[0] = delay;
            return at + TimeUnit.MILLISECONDS.toNanos(THROTTLE_SPACING_MILLIS);
        });
        return slot[0];
    }

    /** A {@code Retry-After} in milliseconds, whole seconds or an HTTP date; -1 when absent or unreadable. */
    static long retryAfterMillis(String value) {
        if (value == null) return -1;
        var text = value.trim();
        try {
            if (!text.isEmpty() && text.chars().allMatch(Character::isDigit)) {
                return text.length() > 9 ? Long.MAX_VALUE / 4 : Long.parseLong(text) * 1000;
            }
            var date = ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME);
            // system clock: an HTTP date names the real time, whichever clock then waits it out
            return Math.max(0, date.toInstant().toEpochMilli() - System.currentTimeMillis());
        } catch (DateTimeParseException e) {
            return -1;
        }
    }

    private static final int MAX_REDIRECTS = 10;
    // fetchSmallBody's depth when no redirect may be followed: it follows one only below MAX_REDIRECTS
    private static final int FOLLOW_NO_REDIRECT = MAX_REDIRECTS;

    /**
     * Follow a 3xx redirect from upstream, making a new request to the Location URL.
     * Uses the redirect target's host for both the connection and Host header.
     * Handles multi-hop cross-domain redirects manually because Vert.x's built-in
     * setFollowRedirects carries the original Host header across domains.
     */
    private void followRedirect(HttpServerRequest clientReq, String domain, HttpClientResponse upResp,
                                Path cacheFile, String ref,
                                Verification verification, int depth, long started) {
        if (depth >= MAX_REDIRECTS) {
            ProxyLog.trace("Too many redirects for " + ref);
            upstream.sendError(clientReq.response(), 502, "Too many redirects");
            return;
        }

        var location = upResp.getHeader("Location");
        if (location == null) {
            ProxyLog.trace("Redirect with no Location header for " + ref);
            upstream.sendError(clientReq.response(), 502, "Redirect with no Location");
            return;
        }

        var from = upResp.request();
        var redirectUri = redirectTarget(from.authority().host(), from.authority().port(), from.getURI(), location);
        if (redirectUri == null) {
            ProxyLog.trace("Invalid redirect Location for " + ref + ": " + location);
            upstream.sendError(clientReq.response(), 502, "Invalid redirect Location");
            return;
        }

        fetchRedirect(clientReq, domain, redirectUri, location, cacheFile, ref, verification, depth, started, true);
    }

    /** One attempt at a redirect's GET; {@code resend} lets it make one more on a new request. */
    private void fetchRedirect(HttpServerRequest clientReq, String domain, URI redirectUri, String location,
                               Path cacheFile, String ref, Verification verification, int depth, long started,
                               boolean resend) {
        var redirectHost = redirectUri.getHost();
        var redirectPort = redirectUri.getPort() > 0 ? redirectUri.getPort() : 443;
        var redirectPath = rawPathAndQuery(redirectUri);

        var redirectOptions = new RequestOptions()
                .setMethod(HttpMethod.GET)
                .setHost(redirectHost)
                .setPort(redirectPort)
                .setURI(redirectPath)
                .setConnectTimeout(Math.min(Upstream.UPSTREAM_CONNECT_TIMEOUT_MILLIS, upstream.timeoutLeftMillis(started)));

        upstream.requestToGivenHost(upstream.upstreamClient, redirectOptions).onSuccess(redReq -> {
            redReq.idleTimeout(upstream.timeoutLeftMillis(started));
            // With its port when not 443, as the target's own Host names it
            redReq.putHeader("Host", dev.incusspawn.util.Authority.of(redirectHost, redirectPort));
            askForStoredBytes(redReq.headers());

            redReq.send().onSuccess(redResp -> {
                var statusCode = Upstream.status(redResp);
                // The target's own limit, under its own name, not the domain that redirected there
                upstream.throttles.answered(dev.incusspawn.util.Authority.of(redirectHost, redirectPort), statusCode);
                if (statusCode == 200) {
                    new CachingDownload(clientReq, domain, started, redResp, cacheFile, ref, verification).start();
                } else if (HttpRedirect.isRedirect(statusCode)) {
                    followRedirect(clientReq, domain, redResp, cacheFile, ref, verification, depth + 1, started);
                } else {
                    ProxyLog.warn("Redirect target " + redirectHost + " returned " + redResp.statusCode()
                            + (statusCode != redResp.statusCode() ? " with Retry-After, read as " + statusCode : "")
                            + " for " + ref + " (Location: " + location + ")");
                    upstream.relayResponse(clientReq, domain, redResp, started);
                }
            }).onFailure(err -> {
                if (resend && !clientReq.response().closed() && Upstream.closedUnanswered(err)) {
                    ProxyLog.trace("Upstream closed following redirect for " + ref + ", sending again: " + err.getMessage());
                    fetchRedirect(clientReq, domain, redirectUri, location, cacheFile, ref, verification, depth, started, false);
                    return;
                }
                ProxyLog.warn("Redirect fetch error for " + ref + ": " + err.getMessage());
                upstream.sendError(clientReq.response(), 502, "Redirect fetch failed");
            });
        }).onFailure(err -> {
            ProxyLog.warn("Redirect connect error for " + ref + ": " + err.getMessage());
            upstream.sendError(clientReq.response(), 502, "Redirect connection failed");
        });
    }

    // How often a download may be resumed in a row without getting further
    private static final int MAX_DOWNLOAD_RESUMES = 3;
    // The least of the client's silence budget worth starting a resume with
    private static final long MIN_RESUME_MILLIS = 1_000;

    /**
     * One download, streamed to the client and a temp file at once, and committed to the cache
     * once it passes {@code verification}. When upstream stalls or breaks off mid-body, the rest
     * is asked for with a Range request, so the client still sees one unbroken response: npm
     * drops an optional dependency whose download breaks, and exits 0 without it (#925).
     */
    private final class CachingDownload {
        private final HttpServerRequest clientReq;
        private final String domain;
        private final HttpServerResponse clientResp;
        private final HttpClientResponse first;
        private final Path cacheFile;
        private final String ref;
        private final Verification verification;
        // Upstream's codings, lower case, without `identity`: what the client is told and what decides caching
        private final List<String> contentEncodings;
        private final boolean isGzip;
        private final boolean unsupportedEncoding;
        private final long length;
        // What the rest must still be for a Range request to continue it (If-Range); without
        // one, a changed file would be spliced onto the old one's first bytes
        private final String validator;
        // Why a break could never be resumed, whatever happens: then a stall is not cut either
        private final String neverResumable;
        // The response bytes are coming from; null while a resume is being asked for
        private ResponseHold current;
        private io.vertx.core.file.AsyncFile file;
        private Path tempFile;
        // The temp file's disk space, from the cache's reserve; settled by finalizeCacheFile or discardTempFile
        private DiskReserve.Claim claim;
        // Event-loop mirror of claim.claimed(), avoiding a synchronized read on every socket chunk
        private long claimedBytes;
        private boolean discarded;
        // The disk had no room for the rest: what is left goes to the client alone, and nothing is cached
        private boolean uncached;
        private long received;
        // Resumes since the download last got further
        private int resumes;
        private boolean failed;
        private boolean done;
        // The client left: the download goes on for the cache alone, as it always has, with
        // nobody left to write to or to keep within a silence budget
        private boolean clientGone;
        // Whether upstream is paused on our own backpressure: then it is not stalled
        private boolean waitingForDrain;
        // When the client last heard from us (from its request on, head wait included), and
        // upstream's last sign of life
        private long clientActive;
        private long upstreamActive = upstream.clock.nanoTime();
        // Vert.x numbers timers from 0, so -1 means none is set
        private long stallTimer = -1;

        CachingDownload(HttpServerRequest clientReq, String domain, long started, HttpClientResponse first,
                        Path cacheFile, String ref, Verification verification) {
            this.clientReq = clientReq;
            this.domain = domain;
            this.clientResp = clientReq.response();
            this.clientActive = started;
            this.first = first;
            this.cacheFile = cacheFile;
            this.ref = ref;
            this.verification = verification;
            this.contentEncodings = HttpValidator.codings(first.headers().getAll("Content-Encoding"));
            this.isGzip = contentEncodings.size() == 1
                    && (contentEncodings.getFirst().equals("gzip") || contentEncodings.getFirst().equals("x-gzip"));
            this.unsupportedEncoding = !contentEncodings.isEmpty() && !this.isGzip;
            this.length = HttpValidator.contentLength(first::getHeader);
            // A strong ETag, or with no ETag a Last-Modified a second older than Date: a server
            // ignores a weak ETag in If-Range, and without a validator there is no resume
            this.validator = HttpValidator.strong(first::getHeader);
            // Compressed on the fly, the same file need not give the same bytes twice
            this.neverResumable = !contentEncodings.isEmpty()
                    ? "it is " + String.join(", ", contentEncodings) + "-encoded"
                    : length < 0 ? "its length is unknown"
                    : validator == null
                    ? "upstream gave nothing to resume against (a strong ETag, or Last-Modified without one)"
                    : null;
        }

        void start() {
            clientResp.setStatusCode(200);
            clientResp.putHeader("Content-Type", "application/octet-stream");
            // What length the resumes and the end-of-body check go by, not a header they could not parse
            if (length >= 0) {
                clientResp.putHeader("Content-Length", String.valueOf(length));
            }
            if (!contentEncodings.isEmpty()) {
                clientResp.putHeader("Content-Encoding", String.join(", ", contentEncodings));
            }
            verification.responseHeaders().accept(clientResp, first);
            if (length < 0) {
                clientResp.setChunked(true);
            }
            if (unsupportedEncoding) {
                // Nothing would keep it, so it is relayed as any response is, never written to disk
                ProxyLog.trace("Not caching " + ref + ": it is " + String.join(", ", contentEncodings) + "-encoded");
                finish();
                upstream.relayBody(clientReq, domain, new ResponseHold(first), clientActive);
                return;
            }
            // Before anything asynchronous: an error with no handler yet is only logged by Vert.x
            attach(first);
            watchForStalls();
            clientResp.closeHandler(v -> clientLeft());
            // It may have left while we waited for the head, before there was a handler to tell
            if (clientResp.closed()) clientLeft();

            diskReserve().compose(disk -> {
                claim = disk.new Claim("the artifact cache");
                // A known length is reserved whole before anything is written; any other as it arrives
                if (length >= 0) {
                    if (!claim.grow(length)) return Future.failedFuture(new NoDiskRoom());
                    claimedBytes = length;
                }
                return vertx.executeBlocking(() -> {
                    Files.createDirectories(cacheFile.getParent());
                    return CacheTemps.create(cacheFile.getParent(), CacheTemps.Kind.DOWNLOAD);
                }, false);
            }).compose(temp -> {
                tempFile = temp;
                return vertx.fileSystem().open(temp.toString(),
                        new io.vertx.core.file.OpenOptions().setCreate(true).setWrite(true));
            }).onSuccess(opened -> {
                file = opened;
                file.exceptionHandler(err -> {
                    // A write still queued when the file was given up for lack of room
                    if (uncached) return;
                    ProxyLog.warn("Disk write error caching " + ref + ": " + err.getMessage());
                    if (!failed && !done) recordDeclined(ArtifactCacheStats.Declined.FAILED);
                    fail("Cache write error");
                });
                if (failed) {
                    discardTempFile();
                } else {
                    // Upstream sat paused on us while the file opened: that was no stall
                    upstreamActive = upstream.clock.nanoTime();
                    resumeWhenWritable();
                }
            }).onFailure(err -> {
                if (err instanceof NoDiskRoom) {
                    ProxyLog.trace("Not caching " + ref + ": no disk room for its " + length + " bytes");
                    recordDeclined(ArtifactCacheStats.Declined.NO_DISK_ROOM);
                } else {
                    ProxyLog.warn("Failed to open temp file for caching: " + err.getMessage());
                    if (!failed) recordDeclined(ArtifactCacheStats.Declined.FAILED);
                }
                discardTempFile();
                if (failed) return;
                if (current == null || clientGone) {
                    fail("Cache write error");
                } else {
                    finish();
                    // Relay what is left uncached; the handlers above only knew the cache
                    current.handler(null).endHandler(null).exceptionHandler(null);
                    upstream.relayBody(clientReq, domain, current, clientActive);
                }
            });
        }

        private void clientLeft() {
            if (failed || done || clientGone) return;
            if (uncached) {
                // Nobody to send it to, and nowhere to keep it
                fail("Client left");
                return;
            }
            ProxyLog.info("Client left before " + ref + " was downloaded (" + received
                    + " of " + length + " bytes); finishing it for the cache");
            clientGone = true;
            resumeWhenWritable();
        }

        private void attach(HttpClientResponse response) {
            var upResp = new ResponseHold(response);
            current = upResp;
            upstreamActive = upstream.clock.nanoTime();
            upResp.hold();
            upResp.handler(chunk -> {
                if (upResp != current) return;
                received += chunk.length();
                resumes = 0;
                clientActive = upstreamActive = upstream.clock.nanoTime();
                if (!uncached && received > claimedBytes) {
                    var more = Math.max(received - claimedBytes, CLAIM_STEP);
                    if (!claim.grow(more)) {
                        stopCaching();
                        if (failed) return;
                    } else {
                        claimedBytes += more;
                    }
                }
                if (!clientGone) clientResp.write(chunk);
                if (!uncached) {
                    var held = claim;
                    file.write(chunk).onSuccess(v -> held.wrote(chunk.length()));
                }
                if (clientBackedUp() || fileBackedUp()) {
                    upResp.hold();
                    waitingForDrain = true;
                    resumeWhenWritable();
                }
            });
            upResp.endHandler(v -> {
                if (upResp != current) return;
                if (length >= 0 && received < length) {
                    broken(new IOException("upstream ended at " + received + " of " + length + " bytes"), false);
                } else {
                    complete();
                }
            });
            upResp.exceptionHandler(err -> {
                if (upResp == current) broken(err, false);
            });
        }

        private void resumeWhenWritable() {
            if (failed || done || file == null) return;
            waitsForClient = clientBackedUp();
            if (waitsForClient) {
                upstream.sourceHolds.incrementAndGet();
                clientResp.drainHandler(v -> {
                    // The client took what we had: it was not left waiting. A disk that drains
                    // tells it nothing, so only this renews its budget
                    clientActive = upstream.clock.nanoTime();
                    resumeWhenWritable();
                });
            } else if (fileBackedUp()) {
                file.drainHandler(v -> resumeWhenWritable());
            } else if (current != null) {
                if (waitingForDrain) {
                    // Paused on us, upstream did not stall
                    waitingForDrain = false;
                    upstreamActive = upstream.clock.nanoTime();
                }
                current.release();
                // Checked again now, not an idle period after the pause began
                watchForStalls();
            }
        }

        private boolean clientBackedUp() {
            return !clientGone && clientResp.writeQueueFull();
        }

        private boolean fileBackedUp() {
            return !uncached && file.writeQueueFull();
        }

        /**
         * The disk has no room for the rest of a body whose length was not known up front: the
         * temp file is given up and the rest goes to the client alone, or, with nobody waiting,
         * the download ends.
         */
        private void stopCaching() {
            uncached = true;
            ProxyLog.trace("Not caching " + ref + ": no disk room past " + received + " bytes");
            recordDeclined(ArtifactCacheStats.Declined.NO_DISK_ROOM);
            discardTempFile();
            if (clientGone) fail("No disk room");
        }

        /**
         * Vert.x's request idle timeout stops at the response head, and the upstream client's
         * read-idle timeout outlasts the MITM server's, so a body that stops arriving is noticed here.
         * Not while upstream waits on our own backpressure or for the temp file to open, or while
         * a resume is being asked for (that request has its own timeouts). Each of those ends in
         * {@link #resumeWhenWritable}, which checks at once: a head or a resume that arrived late
         * may leave less of the client's budget than one stall check, and past it the MITM server
         * drops the client silently.
         */
        private void watchForStalls() {
            cancelStallTimer();
            long wait;
            if (current == null || waitingForDrain || file == null) {
                wait = idleMillis();
            } else {
                var quiet = TimeUnit.NANOSECONDS.toMillis(upstream.clock.nanoTime() - upstreamActive);
                // However little budget is left, upstream just let go of gets a moment to send
                var grace = MIN_RESUME_MILLIS - quiet;
                String why;
                if (neverResumable != null) {
                    // Cutting a stall could only fail the download, which may yet go on: only the
                    // client's budget ends it, with a line. With nobody waiting, nothing does
                    // but the upstream client's read-idle timeout, as before resumes
                    if (clientGone) return;
                    wait = Math.max(upstream.silenceLeftMillis(clientActive), grace);
                    why = "no byte for the client in " + upstream.clientSilenceBudgetText();
                } else {
                    wait = Math.min(idleMillis() - quiet, Math.max(resumeBudgetMillis(), grace));
                    why = "no data for " + quiet / 1000 + "s";
                }
                if (wait <= 0) {
                    broken(new java.util.concurrent.TimeoutException(why), false);
                    if (!failed) watchForStalls();
                    return;
                }
            }
            stallTimer = upstream.clock.setTimer(vertx, wait, id -> {
                stallTimer = -1;
                if (!failed && !done) watchForStalls();
            });
        }

        private void cancelStallTimer() {
            if (stallTimer >= 0) {
                upstream.clock.cancelTimer(vertx, stallTimer);
                stallTimer = -1;
            }
        }

        private long idleMillis() {
            return TimeUnit.SECONDS.toMillis(downloadIdleSeconds);
        }

        /** What a resume can still take before the client has waited too long for a byte. */
        private long resumeBudgetMillis() {
            return clientGone ? Long.MAX_VALUE : upstream.silenceLeftMillis(clientActive) - MIN_RESUME_MILLIS;
        }

        /** A resume's connect and head timeouts: what the budget leaves, if anyone is waiting. */
        private long resumeTimeoutMillis(long cap) {
            return clientGone ? cap : Math.min(cap, upstream.timeoutLeftMillis(clientActive));
        }

        private void finish() {
            done = true;
            cancelStallTimer();
        }

        private void complete() {
            finish();
            if (uncached) {
                if (!clientGone) clientResp.end();
                return;
            }
            // Named before the client can hear the end, so its next request waits for the commit (#2491)
            var committed = Promise.<Void>promise();
            // A second download of the same file in flight is waited for too, so its commit is never hidden
            var earlier = committing.put(cacheFile, committed);
            file.close().onComplete(closed -> {
                if (!clientGone) clientResp.end();
                // compose, so a throw from the function is a failure and the promise below still completes
                Future.<Void>succeededFuture().compose(v -> verification.expected().apply(first)).onComplete(ar -> vertx.executeBlocking(() -> {
                    finalizeCacheFile(tempFile, cacheFile, ref, isGzip,
                            verification, ar.succeeded() ? ar.result() : null, claim);
                    return null;
                }, false).onComplete(done -> (earlier == null ? Future.<Void>succeededFuture()
                        : earlier.future().timeout(CLIENT_READ_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS))
                        .onComplete(settled -> {
                            committing.remove(cacheFile, committed);
                            committed.complete();
                        })));
            });
        }

        private void broken(Throwable err, boolean resumeFailed) {
            if (failed || done) return;
            abandonCurrent();
            var cannot = whyNotResumable();
            if (cannot != null) {
                ProxyLog.warn("Stream error caching " + ref + " at " + received + " of " + length
                        + " bytes (" + err.getMessage() + "), not resuming: " + cannot);
                fail("Upstream stream error");
                return;
            }
            resumes++;
            ProxyLog.warn("Download of " + ref + " broke off at " + received + " of " + length
                    + " bytes (" + err.getMessage() + "); resuming");
            // At once after a stall or a broken body; after a failed resume, give the network a moment
            if (resumeFailed) {
                var backoff = Math.min(TimeUnit.SECONDS.toMillis(resumes - 1), resumeBudgetMillis());
                upstream.clock.setTimer(vertx, Math.max(1, backoff), id -> resume());
            } else {
                resume();
            }
        }

        private String whyNotResumable() {
            if (neverResumable != null) return neverResumable;
            if (received >= length) return "every byte had arrived";
            if (resumes >= MAX_DOWNLOAD_RESUMES) return MAX_DOWNLOAD_RESUMES + " resumes in a row got nowhere";
            if (resumeBudgetMillis() < 0) {
                return "the client has waited " + upstream.clientSilenceBudgetText() + " for the next byte";
            }
            return null;
        }

        private void resume() {
            resume(true);
        }

        /** One attempt at the Range request; {@code resend} lets it make one more on a new request. */
        private void resume(boolean resend) {
            if (failed) return;
            var from = first.request();
            var options = new RequestOptions()
                    .setMethod(HttpMethod.GET)
                    .setHost(from.authority().host())
                    .setPort(from.authority().port())
                    // Plain http only where the first was: a mirror's, whose person wrote http:// (#3188).
                    // From the request, fixed when it was made: the connection's isSsl() reads its
                    // pipeline, which Netty empties once the connection has closed
                    .setSsl(from.absoluteURI().startsWith("https://"))
                    .setURI(from.getURI())
                    .setConnectTimeout(resumeTimeoutMillis(Upstream.UPSTREAM_CONNECT_TIMEOUT_MILLIS));
            var headers = io.vertx.core.MultiMap.caseInsensitiveMultiMap().setAll(from.headers());
            var resumeAt = received;
            upstream.requestToGivenHost(upstream.upstreamClient, options).onSuccess(req -> {
                req.idleTimeout(resumeTimeoutMillis(idleMillis()));
                req.headers().setAll(headers);
                req.putHeader("Range", "bytes=" + resumeAt + "-");
                // Only the same bytes may continue: a changed file comes back whole (200)
                req.putHeader("If-Range", validator);
                req.send().onSuccess(resp -> resumed(resp, resumeAt)).onFailure(err -> {
                    if (resend && !failed && Upstream.closedUnanswered(err)) {
                        // A pooled connection upstream closed as the resume went out on it: not a
                        // failed resume, so neither counted nor backed off (#2094, as #1923)
                        ProxyLog.trace("Upstream closed resuming " + ref + ", sending again: " + err.getMessage());
                        resume(false);
                        return;
                    }
                    broken(err, true);
                });
            }).onFailure(err -> broken(err, true));
        }

        /** What the Range request was answered: the rest of this file, or why not. */
        private void resumed(HttpClientResponse resp, long resumeAt) {
            if (failed) {
                resp.request().reset();
                return;
            }
            // Under the host the resume asked, a redirect's target included, not the domain the client named,
            // with its port when not its scheme's own, as a mirror's is tallied (#2681, #3188)
            var status = Upstream.status(resp);
            upstream.throttles.answered(Upstream.tallied(resp.request()), status);
            if (status == 206 && resumesAt(resp, resumeAt)) {
                attach(resp);
                resumeWhenWritable();
            } else {
                resp.request().reset();
                if (status >= 500 || status == 429) {
                    // An overloaded upstream, as a stall often is: tried again like a failed connect
                    broken(new IOException("upstream answered " + resp.statusCode()
                            + (status != resp.statusCode() ? " with Retry-After, read as " + status : "")), true);
                    return;
                }
                ProxyLog.warn("Could not resume " + ref + ": upstream answered " + resp.statusCode()
                        + (resp.statusCode() == 206 ? " with another validator or range" : "")
                        + " to a Range request");
                fail("Upstream stream error");
            }
        }

        /** Detached first: its reset reports back to its handlers, which must not take it as a new break. */
        private void abandonCurrent() {
            var upResp = current;
            current = null;
            if (upResp != null) upResp.reset();
        }

        /** Whether a 206 carries the rest of this file, from {@code offset} to its end, whatever If-Range got. */
        private boolean resumesAt(HttpClientResponse resp, long offset) {
            // Every Content-Encoding value, so a second one is not missed; any other header as sent
            return HttpValidator.continues(validator, length, offset, name -> {
                if (!name.equalsIgnoreCase("Content-Encoding")) return resp.getHeader(name);
                var values = resp.headers().getAll(name);
                return values.isEmpty() ? null : String.join(", ", values);
            });
        }

        private void fail(String message) {
            if (failed || done) return;
            failed = true;
            cancelStallTimer();
            abandonCurrent();
            upstream.sendError(clientResp, 502, message);
            if (file != null) discardTempFile();
        }

        /** Close and delete the temp file, if there is one yet, and give its disk space back; once. */
        private void discardTempFile() {
            if (discarded) return;
            discarded = true;
            var closed = file != null ? file.close() : Future.<Void>succeededFuture();
            var temp = tempFile;
            var held = claim;
            closed.onComplete(v -> vertx.executeBlocking(() -> {
                if (temp != null) HostFile.delete(temp).madeHere().ifPresent();
                return null;
            }, false).onComplete(deleted -> {
                if (held != null) held.dropped();
                if (deleted.failed()) ProxyLog.warn("Could not delete " + temp + ": " + deleted.cause().getMessage());
            }));
        }
    }

    /** The cache's reserve refused a download's known length. */
    private static final class NoDiskRoom extends RuntimeException {
        NoDiskRoom() {
            super("no disk room", null, false, false);
        }
    }

    /**
     * Verify the downloaded {@code tempFile} and commit it as {@code cacheFile}, or delete it.
     * {@code claim} holds its disk space and is settled here: kept for a commit, else dropped.
     */
    private void finalizeCacheFile(Path tempFile, Path cacheFile, String ref, boolean isGzip,
                                   Verification verification, byte[] expected, DiskReserve.Claim claim) {
        var kept = false;
        try {
            var checksum = verification.checksum();
            if (expected == null) {
                ProxyLog.trace("No usable " + checksum.extension + " for " + ref + ", not caching");
                recordDeclined(ArtifactCacheStats.Declined.NO_CHECKSUM);
                HostFile.delete(tempFile).madeHere().ifPresent();
                return;
            }
            // Only a download that can be verified is worth expanding; hash inline during gunzip
            // so gzipped misses do not read the entire decompressed file back from disk
            String precomputedHash = null;
            var expanded = Gunzip.EXPANDED;
            if (isGzip) {
                var md = checksum.isChecksum() ? checksum.resetDigest() : null;
                expanded = gunzipBounded(tempFile, cacheFile.getParent(), claim, md);
                if (expanded == Gunzip.EXPANDED && md != null) {
                    precomputedHash = java.util.HexFormat.of().formatHex(md.digest());
                }
            }
            if (expanded != Gunzip.EXPANDED) {
                if (expanded == Gunzip.OVER_BOUND) {
                    warnOverExpanding(ref, Files.size(tempFile));
                    recordDeclined(ArtifactCacheStats.Declined.OVER_GZIP_BOUND);
                } else {
                    ProxyLog.trace("Not caching " + ref + ": no disk room to expand its gzip body");
                    recordDeclined(ArtifactCacheStats.Declined.NO_DISK_ROOM);
                }
                HostFile.delete(tempFile).madeHere().ifPresent();
                return;
            }
            switch (VerifiedArtifactStore.verifyAndCommit(tempFile, cacheFile, checksum, expected, precomputedHash,
                    verification.storeSidecar(), verification.alongside(), verification.lookedUp())) {
                case COMMITTED -> {
                    kept = true;
                    ProxyLog.trace("Cached: " + ref + " (" + checksum.extension + " verified, " +
                            formatSize(Files.size(cacheFile)) + ")");
                }
                case SUPERSEDED -> ProxyLog.trace("Not caching " + ref
                        + ": upstream confirmed the cached copy after this download's lookup");
                case REJECTED -> {
                    ProxyLog.trace("Cache: " + checksum.extension + " mismatch for " + ref + ", not caching");
                    recordDeclined(ArtifactCacheStats.Declined.MISMATCH);
                }
            }
        } catch (Exception e) {
            ProxyLog.trace("Failed to finalize cache for " + ref + ": " + e.getMessage());
            recordDeclined(ArtifactCacheStats.Declined.FAILED);
            HostFile.delete(tempFile).madeHere().quietly();
        } finally {
            if (kept) claim.kept();
            else claim.dropped();
        }
    }

    /** How much more a download or expansion of unknown size reserves at a time, so not every chunk asks. */
    static final long CLAIM_STEP = 1024 * 1024;

    // The cache's reserve of free disk (#2982), made at the first download; a test may set its own
    volatile DiskReserve diskReserve;

    /** The cache's reserve of free disk, made at the first download (blocking: it samples the filesystem). */
    private Future<DiskReserve> diskReserve() {
        var made = diskReserve;
        if (made != null) return Future.succeededFuture(made);
        return vertx.executeBlocking(() -> {
            synchronized (this) {
                if (diskReserve == null) {
                    Files.createDirectories(Environment.cacheDir());
                    diskReserve = DiskReserve.of("the artifact cache", Environment.cacheDir());
                }
                return diskReserve;
            }
        }, false);
    }

    // Artifacts already warned about for expanding past the gzip bound, by reference
    final Set<String> warnedOverExpanding = ConcurrentHashMap.newKeySet();

    /**
     * Say once per artifact that its gzip body expands past {@link #gunzipLimit}: it is then
     * downloaded again on every request, and nothing else would tell the user why.
     */
    private void warnOverExpanding(String ref, long compressed) {
        // Bounded: a guest chooses the paths, an upstream which of them expand
        if (warnedOverExpanding.size() > 1024) warnedOverExpanding.clear();
        if (!warnedOverExpanding.add(ref)) return;
        ProxyLog.warn("Not caching " + ref + ": its " + formatSize(compressed)
                + " gzip body expands past " + formatSize(gunzipLimit(compressed))
                + ", so it is downloaded again on every request. A real artifact rarely compresses this well,"
                + " so the body is likely crafted or the upstream or mirror serving it misbehaving.");
    }

    /** The smallest bound a gzip-encoded miss may expand to, whatever its compressed size. */
    static final long GUNZIP_FLOOR = 16L * 1024 * 1024;
    /** How many times its compressed size a larger one may expand to; an artifact compresses far less. */
    static final long GUNZIP_RATIO = 64;

    /**
     * What a gzip-encoded body of {@code compressed} bytes may expand to before it is not cached
     * (#2964): a few kilobytes of crafted gzip expand to gigabytes, and only the checksum,
     * read after the whole file, would reject them. A body past it is still served, only not cached.
     */
    static long gunzipLimit(long compressed) {
        return Math.max(GUNZIP_FLOOR, compressed > Long.MAX_VALUE / GUNZIP_RATIO ? Long.MAX_VALUE
                : compressed * GUNZIP_RATIO);
    }

    /** How {@link #gunzipBounded} ended. */
    enum Gunzip { EXPANDED, OVER_BOUND, NO_ROOM }

    /**
     * Replace {@code file} with its gzip decompression, written in {@code dir}, or delete what was
     * written once it would grow past {@link #gunzipLimit} or eat into the disk's reserve, which
     * {@code claim} grows on as it writes: nothing past either reaches disk.
     */
    static Gunzip gunzipBounded(Path file, Path dir, DiskReserve.Claim claim) throws IOException {
        return gunzipBounded(file, dir, claim, null);
    }

    static Gunzip gunzipBounded(Path file, Path dir, DiskReserve.Claim claim,
                                java.security.MessageDigest digest) throws IOException {
        var limit = gunzipLimit(Files.size(file));
        var decompFile = CacheTemps.create(dir, CacheTemps.Kind.GUNZIPPED);
        try {
            // The file's stream its own resource, so a bad gzip header does not leave it open
            try (var in = Files.newInputStream(file);
                 var gzIn = new GZIPInputStream(in);
                 var decompOut = Files.newOutputStream(decompFile)) {
                var buffer = new byte[64 * 1024];
                long written = 0;
                long room = 0;
                for (int n; (n = gzIn.read(buffer)) > 0; ) {
                    if (n > limit - written) return Gunzip.OVER_BOUND;
                    if (written + n > room) {
                        var more = Math.max(n, CLAIM_STEP);
                        if (!claim.grow(more)) return Gunzip.NO_ROOM;
                        room += more;
                    }
                    decompOut.write(buffer, 0, n);
                    if (digest != null) digest.update(buffer, 0, n);
                    claim.wrote(n);
                    written += n;
                }
            }
            Files.move(decompFile, file, StandardCopyOption.REPLACE_EXISTING);
            decompFile = null;
            return Gunzip.EXPANDED;
        } finally {
            if (decompFile != null) {
                HostFile.delete(decompFile).madeHere().quietly();
            }
        }
    }

    // --- npm tarball caching ---

    record NpmPackageRef(String packageName, String version) {}

    /**
     * Parse a matched npm tarball path into a package name and version.
     * Input format: {@code @scope/name/-/name-version.tgz} or {@code name/-/name-version.tgz}.
     */
    static NpmPackageRef parseNpmTarballPath(String tarballPath) {
        var sepIdx = tarballPath.indexOf("/-/");
        if (sepIdx < 0) return null;
        var packageName = tarballPath.substring(0, sepIdx);
        var filename = tarballPath.substring(sepIdx + 3);
        var basename = packageName.contains("/")
                ? packageName.substring(packageName.lastIndexOf('/') + 1)
                : packageName;
        if (filename.length() <= basename.length() + 5) return null;
        var version = filename.substring(basename.length() + 1, filename.length() - 4);
        return new NpmPackageRef(packageName, version);
    }

    /**
     * Handle a request to registry.npmjs.org.
     * <p>
     * Three request types:
     * <ul>
     *   <li><b>Tarball</b> ({@code GET /<pkg>/-/<name>-<ver>.tgz}): served from cache when
     *       the package's ETag hasn't changed since the tarball was verified and that
     *       confirmation is still trusted ({@link #npmTiers}). Otherwise the
     *       tarball's digest is re-verified against per-version metadata. Cache misses
     *       are verified on store.</li>
     *   <li><b>Packument</b> ({@code GET /<pkg>}): relayed fresh to upstream. A 200's or 304's
     *       ETag header is stored so tarball cache hits can be served without re-verification
     *       when the packument is unchanged; a name no package can have does not store one.</li>
     *   <li><b>Everything else</b> (search, audit, publish, per-version metadata):
     *       relayed transparently.</li>
     * </ul>
     */
    private void handleNpmRequest(HttpServerRequest clientReq, long started, String domain) {
        var path = clientReq.path();
        if (path == null) {
            upstream.relayRequest(clientReq, domain, started);
            return;
        }

        if (clientReq.method() == HttpMethod.GET) {
            var matcher = NPM_TARBALL_PATTERN.matcher(path);
            if (matcher.matches()) {
                var tarballPath = matcher.group(1);
                var pkgRef = parseNpmTarballPath(tarballPath);
                if (pkgRef != null) {
                    var cacheFile = npmTarballCacheFile(tarballPath);
                    if (cacheFile == null) {
                        upstream.relayRequest(clientReq, domain, started);
                        return;
                    }
                    var ref = domain + path;
                    fetchNpmTarballAndServe(clientReq, started, domain, cacheFile, ref,
                            pkgRef.packageName(), pkgRef.version());
                    return;
                }
            }
        }

        var packumentMatcher = NPM_PACKUMENT_PATTERN.matcher(path);
        if (clientReq.method() == HttpMethod.GET && packumentMatcher.matches()) {
            var packageName = npmPackumentName(packumentMatcher.group(1));
            if (packageName != null) {
                relayNpmPackument(clientReq, started, domain, packageName);
                return;
            }
        }

        upstream.relayRequest(clientReq, domain, started);
    }

    // Per-package serialization for npm disk operations so one package's packument ETag write
    // stays ahead of its tarball checks without blocking unrelated packages or other handlers.
    private final ConcurrentHashMap<String, Future<?>> npmPackageQueues = new ConcurrentHashMap<>();

    /**
     * The queue a package's disk work joins: npm asks for a scoped packument as {@code @scope%2fname}
     * (or {@code %40scope%2fname}) and for its tarballs under {@code @scope/name}, and both must join
     * one queue.
     */
    static String npmQueueKey(String packageName) {
        if (packageName.indexOf('%') < 0) return packageName;
        return packageName.replace("%2f", "/").replace("%2F", "/").replace("%40", "@");
    }

    /**
     * A package's name, as the packument's ETag write and its tarballs' read both name it, so that
     * no request can name the cache's root or another package's directory. It holds that:
     * <ul>
     *   <li>a name is one segment, or {@code @scope/} and one segment: one {@code /} at most, and only after a scope;</li>
     *   <li>neither the scope nor the name is empty or starts with a dot, so no {@code .} or {@code ..} segment;</li>
     *   <li>the name after the scope does not start with {@code @}, so an unscoped name is never one.</li>
     * </ul>
     */
    private static final Pattern NPM_PACKAGE_NAME = Pattern.compile("(?:@[^/.][^/]*/)?[^/.@][^/]*");

    /**
     * The name a packument request asks for, as its tarballs name it, so they find its ETag (#2978).
     * Null for one no package can have, such as {@code foo%2f..}, whose ETag is then not stored:
     * decoding must not let a request name another package's directory.
     */
    static String npmPackumentName(String requested) {
        var name = npmQueueKey(requested);
        return NPM_PACKAGE_NAME.matcher(name).matches() ? name : null;
    }

    @SuppressWarnings("unchecked")
    private <T> Future<T> runForNpmPackage(String packageName, java.util.concurrent.Callable<T> task) {
        var key = npmQueueKey(packageName);
        var holder = new Future[1];
        npmPackageQueues.compute(key, (pkg, prev) -> {
            Future<T> next = prev == null
                    ? vertx.executeBlocking(task, false)
                    : prev.transform(ignored -> vertx.executeBlocking(task, false));
            holder[0] = next;
            return next;
        });
        Future<T> next = (Future<T>) holder[0];
        next.onComplete(ar -> npmPackageQueues.compute(key, (pkg, tail) -> tail == next ? null : tail));
        return next;
    }

    /**
     * Relay a packument request to upstream and store the response ETag.
     * The ETag is used by tarball cache hits to skip re-verification when
     * the packument hasn't changed. Only a packument's answer (a 200, or a 304 to npm's
     * revalidation) carries one: a 404's or an error's would replace it with one no tarball was verified under.
     */
    private void relayNpmPackument(HttpServerRequest clientReq, long started, String domain,
                                    String packageName) {
        upstream.relayRequest(clientReq, domain, started, upResp -> {
            var etag = upResp.getHeader("ETag");
            var status = upResp.statusCode();
            if ((status == 200 || status == 304) && etag != null && !etag.isBlank()) {
                runForNpmPackage(packageName, () -> {
                    storePackageEtag(packageName, etag);
                    return null;
                });
            }
        });
    }

    /**
     * Where an npm tarball, at {@code tarballPath} under the registry's root, is cached, or null
     * for a path that would land outside the npm cache. Its name keeps case apart, so two packages
     * whose names differ only in case, such as {@code JSONStream} and {@code jsonstream}, never
     * share a file on a Mac (#3225).
     */
    static Path npmTarballCacheFile(String tarballPath) {
        var cacheDir = npmCacheDir();
        var cacheFile = cacheDir.resolve(DerivedName.caseApart(tarballPath)).normalize();
        return cacheFile.startsWith(cacheDir) ? unlessUnswept(cacheFile) : null;
    }

    /**
     * Where a package's packument ETag is kept, for the packument's write and its tarballs' read alike,
     * so the two cannot name it differently (#2978). Null for a name no package can have.
     */
    static Path npmPackageEtagFile(String packageName) {
        var name = npmPackumentName(packageName);
        if (name == null) return null;
        var cacheDir = npmCacheDir();
        var etagFile = cacheDir.resolve(DerivedName.caseApart(name)).resolve(".etag").normalize();
        return etagFile.startsWith(cacheDir) ? unlessUnswept(etagFile) : null;
    }

    static void storePackageEtag(String packageName, String etag) {
        try {
            var etagFile = npmPackageEtagFile(packageName);
            if (etagFile == null) return;
            Files.createDirectories(etagFile.getParent());
            Files.writeString(etagFile, etag);
        } catch (IOException e) {
            ProxyLog.trace("npm: failed to store ETag for " + packageName +
                    ": " + e.getMessage());
        }
    }

    static String readFileOrNull(Path file) {
        try {
            return Files.readString(file).strip();
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * {@code confirmAgain}: a hit served on an aging confirmation, to be confirmed in the background.
     * A miss carries the digest to verify the download on, the package ETag to store with it,
     * and when upstream was asked for that digest, which orders its commit (#1538).
     */
    record NpmVerifyResult(boolean cacheHit, VerifiedArtifactStore.FileState copy, String digest, String packageEtag,
                           Instant lookedUp, boolean confirmAgain) {
        /** A hit on {@code copy}, the tarball judged: the copy its serve must open (none, a miss there). */
        static NpmVerifyResult hit(VerifiedArtifactStore.FileState copy, boolean confirmAgain) {
            return new NpmVerifyResult(true, copy, null, null, null, confirmAgain);
        }

        static NpmVerifyResult miss(String digest, String packageEtag, Instant lookedUp) {
            return new NpmVerifyResult(false, null, digest, packageEtag, lookedUp, false);
        }
    }

    /** Upstream's answer for a version document, and when it was asked for: the ask that answered, after a retry. */
    record NpmLookup(SidecarAnswer answer, Instant askedAt) {
        /** No ask at all (a backoff): the answer is as of now. */
        static NpmLookup unreachable(Instant now) {
            return new NpmLookup(SidecarAnswer.UNREACHABLE, now);
        }
    }

    /**
     * Serve an npm tarball from cache or fetch fresh.
     * <p>
     * <b>Cache hit + ETag unchanged</b>: serve directly while the tarball's last
     * confirmation is within {@link #npmTiers}' fresh window, and confirm it again
     * in the background within max-stale. The ETag alone is not enough: a lockfile
     * install ({@code npm ci}) fetches no packument, so it never changes, and a version
     * removed upstream would be served forever (#1466).
     * <p>
     * <b>Cache hit + ETag changed/missing, or confirmation too old</b>: fetch per-version metadata, compare
     * the upstream digest with the stored sidecar. Same digest → update the tarball's
     * ETag marker and serve. Different digest → evict and re-fetch. No digest: see
     * {@link #checkNpmTarballCache}; only an unreachable registry serves the copy.
     * <p>
     * <b>Cache miss</b>: fetch the per-version digest, download with digest verification,
     * and commit the tarball with its digest + ETag sidecar files ({@link Verification#ofNpmTarball}).
     */
    private void fetchNpmTarballAndServe(HttpServerRequest clientReq, long started, String domain,
                                          Path cacheFile, String ref,
                                          String packageName, String version) {
        // The disk work stays ordered per package behind the packument's ETag write (relayNpmPackument)
        // and other tarballs' settling, while unrelated packages and non-npm handlers run concurrently
        // on unordered workers (#960).
        runForNpmPackage(packageName, () -> {
            var etagFile = npmPackageEtagFile(packageName);
            var packageEtag = etagFile == null ? null : readFileOrNull(etagFile);
            return npmCacheState(cacheFile, packageEtag, npmTiers(), upstream.clock.now());
        }).compose(state -> {
            if (state.hit() != null) return Future.succeededFuture(state.hit());
            // A copy to fall back on is served at once during a backoff, as for Maven/Gradle; with none, the registry is still asked
            var lookup = state.cached() && inBackoff(domain)
                    ? Future.succeededFuture(NpmLookup.unreachable(upstream.clock.now()))
                    : fetchNpmVersion(domain, packageName, version, started,
                            state.cached() ? () -> false : () -> !clientReq.response().closed());
            // Ordered by when upstream was asked, not by when the request came in
            return lookup.compose(l -> runForNpmPackage(packageName,
                    () -> checkNpmTarballCache(cacheFile, state.packageEtag(), ref, l.answer(), l.askedAt()))
                    .onSuccess(r -> {
                        // Served unconfirmed: a lookup that could not answer, or none made during a backoff
                        if (r != null && r.cacheHit() && l.answer().unreachable()) {
                            upstream.throttles.servedUnconfirmed(domain, l.answer().status());
                        }
                    }));
        }).onSuccess(result -> {
            if (result == null) {
                // Said here, so a relay that fails points at the lookup that sent it there
                ProxyLog.warn("No npm digest for " + ref + "; relaying it uncached");
                upstream.relayRequest(clientReq, domain, started);
            } else if (result.cacheHit()) {
                // Opened before its confirmation is queued, since that may evict it (#3109)
                serveCopy(clientReq.response(), cacheFile, result.copy(), ref,
                        () -> upstream.relayRequest(clientReq, domain, started), copy -> {
                    recordNpmHit(copy.state().size());
                    serveOpenFile(clientReq.response(), copy.channel(), null);
                    if (result.confirmAgain()) {
                        confirmNpmInBackground(domain, cacheFile, ref, packageName, version);
                    }
                });
            } else {
                fetchCacheAndServe(clientReq, started, domain, cacheFile, ref,
                        Verification.ofNpmTarball(result.digest(), result.packageEtag(), result.lookedUp()));
            }
        }).onFailure(err -> {
            ProxyLog.trace("npm integrity check error for " + ref +
                    ": " + err.getMessage());
            upstream.relayRequest(clientReq, domain, started);
        });
    }

    /**
     * The package's stored ETag, whether the tarball is cached, and the cached tarball when
     * that ETag and its last confirmation vouch for it without a lookup first.
     */
    record NpmCacheState(String packageEtag, boolean cached, NpmVerifyResult hit) {}

    /**
     * A hit on the cached tarball when the package's ETag is the one it was verified under
     * and {@code tiers} still trusts its last confirmation (the stored shasum's mtime), as
     * for Maven/Gradle; else no hit, and the tarball is confirmed before it is served.
     */
    static NpmCacheState npmCacheState(Path cacheFile, String packageEtag, ArtifactCacheTiers tiers, Instant now)
            throws IOException {
        var tarball = VerifiedArtifactStore.attributesOrNull(cacheFile);
        var cached = tarball != null && tarball.isRegularFile();
        if (packageEtag == null || packageEtag.isEmpty() || !cached
                || !packageEtag.equals(readFileOrNull(Path.of(cacheFile + ".etag")))) {
            return new NpmCacheState(packageEtag, cached, null);
        }
        var shasum = VerifiedArtifactStore.attributesOrNull(Path.of(cacheFile + ".shasum"));
        var tier = tiers.tierOf(shasum == null ? null : shasum.lastModifiedTime(), now);
        return new NpmCacheState(packageEtag, true, tier == ArtifactCacheTiers.Tier.EXPIRED ? null
                : NpmVerifyResult.hit(VerifiedArtifactStore.FileState.of(tarball), tier == ArtifactCacheTiers.Tier.STALE));
    }

    /**
     * Confirm a tarball just served on an aging confirmation, as for Maven/Gradle: a match
     * renews it, a change or removal evicts it so the next request gets upstream's answer,
     * and an answer that settles neither expires the confirmation so the next hit is
     * confirmed first. An unreachable registry, or one in backoff, leaves it as it is.
     * The tarball's ETag marker already matches the package's, or it would not have been a hit.
     */
    private void confirmNpmInBackground(String domain, Path cacheFile, String ref, String packageName,
                                        String version) {
        // Checked when it runs, not when it is queued: past the cap it may start after a backoff began.
        // Timed from then too, not from the request it followed: no client waits on it.
        inBackground(cacheFile, () -> inBackoff(domain) ? Future.succeededFuture()
                : fetchNpmVersion(domain, packageName, version, upstream.clock.nanoTime(), () -> false)
                        .compose(l -> l.answer().unreachable() ? Future.succeededFuture() : runForNpmPackage(packageName, () -> {
                            reconcileNpmCopy(cacheFile, ref, l.answer(), l.askedAt());
                            return null;
                        }))
                        .onFailure(err -> ProxyLog.trace("npm background confirmation error for " + ref
                                + ": " + err.getMessage())));
    }

    /**
     * Reconcile a cached tarball with upstream's (reachable) answer, for a background
     * confirmation. It only ever renews, expires or evicts the copy there is, and never
     * writes a sidecar: a foreground request may have evicted the copy meanwhile and be
     * fetching it again, and its sidecars are not this one's to touch. The check and what
     * follows hold {@link VerifiedArtifactStore}'s per-artifact lock, which the foreground's
     * settling ({@link #checkNpmTarballCache}) and a download's commit with its sidecars hold
     * too, so neither runs in the middle of the other. The answer was fetched before the lock, though, so it
     * is dropped when upstream confirmed the copy after {@code lookedUp}, the answer's lookup: a copy the
     * foreground replaced and committed meanwhile is not evicted, renewed or expired on an older answer.
     */
    static void reconcileNpmCopy(Path cacheFile, String ref, SidecarAnswer answer, Instant lookedUp) throws IOException {
        var digest = answer.status() == 200 ? npmDigest(answer.body()) : null;
        // Under the artifact's lock, as is the foreground's evict-and-write (checkNpmTarballCache)
        synchronized (VerifiedArtifactStore.lockFor(cacheFile)) {
            var storedDigest = Path.of(cacheFile + ".shasum");
            // Confirmed after this lookup, by a commit or another check: the answer has nothing newer to say (#1538)
            if (!Files.isRegularFile(cacheFile) || VerifiedArtifactStore.confirmedAfter(storedDigest, lookedUp)) return;
            var stored = storedNpmDigest(storedDigest);
            if (digest != null && digest.equals(stored)) {
                VerifiedArtifactStore.renewConfirmation(cacheFile, storedDigest, lookedUp);
            } else if (digest != null || answer.gone()) {
                ProxyLog.trace("npm cache: " + ref + (digest != null ? npmMismatch(stored, digest)
                        : " is gone upstream (" + answer.status() + ")") + ", evicting");
                evictNpmTarball(cacheFile);
            } else {
                VerifiedArtifactStore.expireConfirmation(cacheFile, storedDigest);
            }
        }
    }

    /**
     * Settle a tarball that {@link #npmCacheState} could not serve, given upstream's
     * {@code answer} for its version document. Null means relay it uncached.
     * <p>
     * When upstream answers, its answer wins, as for Maven/Gradle (#555): a cached copy is
     * served only on a matching digest, and a version that is gone (404/410: unpublished,
     * or taken down as malware) is evicted so the client gets upstream's answer. Any other
     * answer without a digest confirms nothing and relays. Only an unreachable registry
     * (no connection, 5xx, 429) serves the copy unconfirmed (#787). An answer from a lookup made
     * before upstream last confirmed the copy ({@code lookedUp}) is older news, and serves the copy (#1538).
     */
    static NpmVerifyResult checkNpmTarballCache(Path cacheFile, String packageEtag,
                                                 String ref, SidecarAnswer answer, Instant lookedUp)
            throws IOException {
        // Parsed before taking the lock, which other artifacts share
        var digest = answer.status() == 200 ? npmDigest(answer.body()) : null;
        synchronized (VerifiedArtifactStore.lockFor(cacheFile)) {
            var cached = Files.isRegularFile(cacheFile);
            var storedDigest = Path.of(cacheFile + ".shasum");
            if (cached && VerifiedArtifactStore.confirmedAfter(storedDigest, lookedUp)) {
                // Upstream confirmed the copy after this lookup, which a slow answer can predate (#1538)
                return NpmVerifyResult.hit(VerifiedArtifactStore.FileState.of(cacheFile), false);
            }

            if (digest == null) {
                if (!cached) return null;
                if (answer.unreachable()) {
                    ProxyLog.trace("npm: serving " + ref + " unconfirmed, the registry "
                            + (answer.status() > 0 ? "answered " + answer.status() : "is unreachable"));
                    return NpmVerifyResult.hit(VerifiedArtifactStore.FileState.of(cacheFile), false);
                }
                if (answer.gone()) {
                    ProxyLog.trace("npm cache: " + ref + " is gone upstream (" + answer.status() + "), evicting");
                    evictNpmTarball(cacheFile);
                }
                return null;
            }

            if (cached) {
                var stored = storedNpmDigest(storedDigest);
                if (digest.equals(stored)) {
                    VerifiedArtifactStore.renewConfirmation(cacheFile, storedDigest, lookedUp);
                    if (packageEtag != null) {
                        Files.writeString(Path.of(cacheFile + ".etag"), packageEtag);
                    }
                    return NpmVerifyResult.hit(VerifiedArtifactStore.FileState.of(cacheFile), false);
                }
                ProxyLog.trace("npm cache: " + ref + npmMismatch(stored, digest) + ", evicting");
                evictNpmTarball(cacheFile);
            }

            // Its sidecars are committed with the download (Verification.ofNpmTarball)
            return NpmVerifyResult.miss(digest, packageEtag, lookedUp);
        }
    }

    // A tarball and its sidecars are made by the npm cache's own commit alone, as the artifact store's are
    private static void evictNpmTarball(Path cacheFile) throws IOException {
        HostFile.delete(cacheFile).madeHere().ifPresent();
        HostFile.delete(Path.of(cacheFile + ".shasum")).madeHere().ifPresent();
        HostFile.delete(Path.of(cacheFile + ".etag")).madeHere().ifPresent();
        VerifiedArtifactStore.flushEviction(cacheFile);
    }

    /**
     * The {@link #npmDigest} a tarball was verified against, from its {@code .shasum} sidecar.
     * Before #1465 that held a bare SHA-1, read here as {@code sha1:<hex>}: it still matches a
     * version that has no SHA-512 integrity, and a version that has one is downloaded once
     * more and verified on it.
     */
    static String storedNpmDigest(Path storedDigest) {
        var stored = readFileOrNull(storedDigest);
        return stored == null || stored.indexOf(':') >= 0 ? stored : "sha1:" + stored;
    }

    /** Why a cached tarball stored under {@code stored} does not match upstream's {@code digest}. */
    private static String npmMismatch(String stored, String digest) {
        var was = stored == null ? null : stored.substring(0, Math.max(stored.indexOf(':'), 0));
        var now = digest.substring(0, digest.indexOf(':'));
        return was == null || was.equals(now) ? " changed upstream"
                : " was verified on " + was + ", re-verifying on " + now;
    }

    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern SHA1_HEX = Pattern.compile("[a-f0-9]{40}");

    // A version document is a few KB; old ones can carry their readme
    private static final int MAX_NPM_VERSION_BYTES = 1024 * 1024;

    /**
     * Fetch an npm package version's metadata document ({@code /<package>/<version>}),
     * which carries its digests, through {@code probeClient} like every other checksum, so
     * lookups run concurrently on shared connections. Never fails; see {@link SidecarAnswer}
     * for what comes back instead. {@link #npmDigest} parses it, on a worker thread.
     * <p>
     * A 5xx is asked once more while over half the client's silence budget is left, so the
     * tarball's head still has time: without a digest the tarball is relayed uncached, and a
     * relayed body that stalls cannot be resumed (#925, #929). A 429 is not asked again at once,
     * where it would only be refused again: while {@code clientWaits} (no copy to serve meanwhile),
     * it is asked again after the wait {@link #throttleDelay} gives, on the domain's schedule (#2302).
     * <p>
     * Each ask joins one of the same version already in flight (#1567), but the retry is each
     * caller's own, decided on its own budget, so a joined caller does not depend on the first one's client.
     */
    Future<NpmLookup> fetchNpmVersion(String domain, String packageName, String version, long started,
                                      BooleanSupplier clientWaits) {
        return fetchNpmVersion(domain, packageName, version, started, clientWaits, 0);
    }

    private Future<NpmLookup> fetchNpmVersion(String domain, String packageName, String version, long started,
                                              BooleanSupplier clientWaits, int throttled) {
        var path = "/" + packageName.replace("/", "%2F") + "/" + version;
        Supplier<Future<NpmLookup>> ask = () -> npmLookups.join(domain + path, () -> {
            var asked = upstream.clock.now();
            return fetchSmallBody(domain, path, MAX_NPM_VERSION_BYTES).map(answer -> new NpmLookup(answer, asked));
        });
        return ask.get().compose(lookup -> {
            var status = lookup.answer().status();
            if (status >= 500
                    && upstream.silenceLeftMillis(started) > upstream.clientSilenceBudgetMillis / 2) {
                return ask.get();
            }
            var delay = status == 429 && clientWaits.getAsBoolean()
                    ? throttleDelay(domain, started, lookup.answer().header("Retry-After"), throttled) : -1;
            if (delay < 0) return Future.succeededFuture(lookup);
            ProxyLog.trace("Upstream throttled " + domain + path + " (429), asking again in " + delay + "ms");
            var again = Promise.<NpmLookup>promise();
            upstream.clock.setTimer(vertx, delay, t -> {
                // Not asked again for a client that left meanwhile
                if (!clientWaits.getAsBoolean()) again.complete(lookup);
                else fetchNpmVersion(domain, packageName, version, started, clientWaits, throttled + 1).onComplete(again);
            });
            return again.future();
        });
    }

    /**
     * The digest a version document vouches for its tarball with: {@code sha512:<hex>} from
     * {@code dist.integrity}, else {@code sha1:<hex>} from its {@code sha1-} hash (which npm
     * checks), else from {@code dist.shasum}; or null when it has none we can use. SHA-1 is
     * used only when the integrity is absent or every hash it lists is SHA-1: any other
     * integrity that gives no SHA-512 we can read (malformed, not a string, or only another
     * algorithm) gives null rather than SHA-1 (#1465).
     */
    static String npmDigest(byte[] body) {
        if (body == null) return null;
        try {
            var dist = Jjq.parseForeign(body, "the npm registry's metadata").getField("dist");
            var integrity = dist.getField("integrity");
            if (!integrity.isNull()) {
                if (!integrity.isString()) return null;
                // An SRI string: whitespace-separated <algorithm>-<base64>[?options]
                var sha1Only = true;
                String sha1 = null;
                var text = integrity.asText().trim();
                for (var entry : text.isEmpty() ? new String[0] : WHITESPACE.split(text)) {
                    var dash = entry.indexOf('-');
                    var algorithm = dash < 0 ? "" : entry.substring(0, dash).toLowerCase(Locale.ROOT);
                    if (algorithm.equals("sha512")) {
                        var hash = sriHash(entry.substring(dash + 1), 64);
                        if (hash != null) return "sha512:" + HexFormat.of().formatHex(hash);
                    } else if (algorithm.equals("sha1") && sha1 == null) {
                        var hash = sriHash(entry.substring(dash + 1), 20);
                        if (hash != null) sha1 = "sha1:" + HexFormat.of().formatHex(hash);
                    }
                    sha1Only &= algorithm.equals("sha1");
                }
                if (!sha1Only) return null;
                if (sha1 != null) return sha1;
            }
            var shasum = dist.getField("shasum");
            if (shasum.isString()) {
                var hex = shasum.asText().trim().toLowerCase(Locale.ROOT);
                if (SHA1_HEX.matcher(hex).matches()) return "sha1:" + hex;
            }
        } catch (Exception e) { /* JSON parse error */ }
        return null;
    }

    /** The {@code length}-byte hash an SRI entry's {@code <base64>[?options]} carries, or null if it is not one. */
    private static byte[] sriHash(String value, int length) {
        var options = value.indexOf('?');
        try {
            var hash = Base64.getDecoder().decode(options < 0 ? value : value.substring(0, options));
            return hash.length == length ? hash : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // --- Maven/Gradle artifact caching ---
    //
    // Serve a cached artifact only when a direct fetch would return the same bytes:
    // - an artifact is stored only after matching a checksum from upstream, and that
    //   checksum is stored with it as a sidecar (VerifiedArtifactStore);
    // - a hit is served on its last confirmation with upstream while its repository's
    //   tiers trust it (trustTier, Revalidation.tiersOr; confirmed again in the background once it ages), and confirmed before
    //   it is served after that, the way the domain's Revalidation says (a HEAD's
    //   X-Checksum-SHA1, or a fresh sidecar);
    // - sidecar requests follow their artifact: the stored copy while it is trusted,
    //   else upstream, and the answer is reconciled with the stored copy;
    // - past the tiers, only when upstream cannot be reached are copies served unconfirmed.

    /**
     * Upstream's answer about an artifact's checksum or a sidecar.
     * {@link #UNREACHABLE}: no connection could be made, or it broke. {@link #UNUSABLE}:
     * upstream answered with something we cannot use (an oversized body, a redirect
     * we will not follow), so it confirms nothing and nothing is served from the
     * cache on its strength. {@code fromHeader}: the checksum came from a
     * server-computed header rather than a separately uploaded sidecar. {@code headers}: those of
     * upstream's own that go out with its status when the client gets it (#2309), on an error alone.
     */
    record SidecarAnswer(int status, byte[] body, boolean fromHeader, List<Map.Entry<String, String>> headers) {
        static final SidecarAnswer UNREACHABLE = new SidecarAnswer(-1, null);
        static final SidecarAnswer UNUSABLE = new SidecarAnswer(0, null);

        SidecarAnswer(int status, byte[] body) {
            this(status, body, false);
        }

        SidecarAnswer(int status, byte[] body, boolean fromHeader) {
            this(status, body, fromHeader, List.of());
        }

        /**
         * No connection, or upstream failing (5xx) or throttling (429): without the
         * cache the client would get an error.
         */
        boolean unreachable() {
            return this == UNREACHABLE || status >= 500 || status == 429;
        }

        /** Upstream says the document does not exist (any more). */
        boolean gone() {
            return status == 404 || status == 410;
        }

        /** The first of upstream's {@link #headers} named {@code name}, or null. */
        String header(String name) {
            return headers.stream().filter(h -> h.getKey().equalsIgnoreCase(name))
                    .map(Map.Entry::getValue).findFirst().orElse(null);
        }

        /** Whether this answer may evict a cached artifact on its own. */
        boolean mayEvict(Revalidation revalidation) {
            return fromHeader || revalidation.sidecarsAuthoritative();
        }
    }

    /**
     * What a download must match before it is committed to the cache: a checksum in
     * {@code checksum}'s algorithm, found once the response is in hand. With
     * {@code storeSidecar} the checksum is committed beside the artifact as that
     * sidecar, and {@code alongside} is committed with it (see
     * {@link VerifiedArtifactStore#verifyAndCommit(Path, Path, Sidecar, byte[], boolean, SequencedMap, Instant)}).
     * {@code lookedUp} is no later than the moment upstream was asked for the checksum.
     * {@code responseHeaders} adds what this kind of cache tells the client.
     */
    record Verification(Sidecar checksum,
                        Function<HttpClientResponse, Future<byte[]>> expected,
                        boolean storeSidecar,
                        SequencedMap<String, byte[]> alongside,
                        Instant lookedUp,
                        BiConsumer<HttpServerResponse, HttpClientResponse> responseHeaders) {

        /**
         * A content digest known up front, {@code sha256:<hex>} (OCI blobs). Content-addressed,
         * so nothing beside the blob vouches for it, and when it was looked up does not matter.
         */
        static Verification ofDigest(String digest, Instant now) {
            return ofDigest(digest, VerifiedArtifactStore.NOTHING_ALONGSIDE, now);
        }

        /**
         * An npm tarball, committed with its sidecars: the {@link #npmDigest} it is verified
         * against as {@code .shasum}, and the package ETag it was looked up under as {@code .etag}.
         * Written with the tarball, under its lock, so a concurrent miss for the same tarball
         * whose lookup found another digest cannot leave its digest beside these bytes (#1464),
         * and not over a copy confirmed after {@code lookedUp}, the digest's lookup (#1538).
         */
        static Verification ofNpmTarball(String digest, String packageEtag, Instant lookedUp) {
            var alongside = new LinkedHashMap<String, byte[]>();
            // Without one, a previous copy's is still dropped: it vouched for other bytes
            alongside.put(".etag", packageEtag == null ? null : packageEtag.getBytes(StandardCharsets.UTF_8));
            alongside.put(".shasum", digest.getBytes(StandardCharsets.US_ASCII));
            return ofDigest(digest, alongside, lookedUp);
        }

        /**
         * A container image manifest of digest {@code digest} (#2306), committed with its media type
         * beside it, which goes to the client in place of a blob's {@code application/octet-stream}.
         */
        static Verification ofManifest(String digest, String type, Instant now) {
            var blob = ofDigest(digest, ManifestCache.alongside(type), now);
            return new Verification(blob.checksum(), blob.expected(), false, blob.alongside(), blob.lookedUp(),
                    (clientResp, upResp) -> {
                        clientResp.putHeader("Content-Type", type);
                        blob.responseHeaders().accept(clientResp, upResp);
                    });
        }

        private static Verification ofDigest(String digest, SequencedMap<String, byte[]> alongside, Instant lookedUp) {
            var checksum = digestAlgorithm(digest);
            // An algorithm we cannot check is never cached
            byte[] expected = checksum == null ? null : digestHex(digest).getBytes(StandardCharsets.US_ASCII);
            return new Verification(checksum == null ? Sidecar.SHA256 : checksum,
                    resp -> Future.succeededFuture(expected), false, alongside, lookedUp,
                    (clientResp, upResp) -> clientResp.putHeader("Docker-Content-Digest", digest));
        }

        private static final String[] SMART_CHECKSUM_HEADERS = {"X-Checksum-SHA1", "X-Checksum-MD5"};

        /**
         * A Maven/Gradle artifact, committed with the checksum it was verified against. That
         * checksum comes with or after the download, so the download's start is its lookup.
         */
        static Verification ofArtifact(Sidecar checksum, Function<HttpClientResponse, Future<byte[]>> expected, Instant now) {
            return new Verification(checksum, expected, true, VerifiedArtifactStore.NOTHING_ALONGSIDE, now,
                    (clientResp, upResp) -> {
                        // Pass on the checksums upstream sent with these bytes (Maven smart checksums)
                        for (var header : SMART_CHECKSUM_HEADERS) {
                            var value = upResp.getHeader(header);
                            if (value != null) clientResp.putHeader(header, value);
                        }
                    });
        }

        /** The checksum type a {@code sha256:}/{@code sha512:}/{@code sha1:} digest names, or null for any other. */
        static Sidecar digestAlgorithm(String digest) {
            var colon = digest.indexOf(':');
            return colon < 0 ? null : switch (digest.substring(0, colon)) {
                case "sha256" -> Sidecar.SHA256;
                case "sha1" -> Sidecar.SHA1;
                case "sha512" -> Sidecar.SHA512;
                default -> null;
            };
        }

        static String digestHex(String digest) {
            return digest.substring(digest.indexOf(':') + 1);
        }
    }

    /**
     * Where a request's artifact is cached, the checksum describing it, any copy in the host's
     * ~/.m2 (resolved lazily on cache miss), and where its repository's mirror holds it (#2304), or null.
     */
    record ArtifactTarget(Path artifact, Sidecar checksum, String m2PathPrefix, String m2RequestPath,
                          Credential credential, CachedRepository.MirrorSource mirror) {
        ArtifactTarget(Path artifact, Sidecar checksum) {
            this(artifact, checksum, null, null, null, null);
        }

        ArtifactTarget(Path artifact, Sidecar checksum, Credential credential) {
            this(artifact, checksum, null, null, credential, null);
        }

        /** Host ~/.m2 path for this artifact, resolved only on a cache miss. */
        Path resolveHostCopy() {
            return m2PathPrefix == null ? null : resolveM2Path(m2PathPrefix, m2RequestPath);
        }
    }

    /**
     * The credential a private repository's request carries upstream (#2312): the header the proxy
     * injected for the caller's proven account, in the namespace the repository names. Never a
     * {@code RequestContext}: the cache sees the one header it sends and nothing it could choose by.
     * Every confirmation and download of that request sends it, so upstream decides each serve.
     */
    record Credential(String namespace, String header, String value) {
        @Override
        public String toString() {
            return "Credential[" + namespace + ", " + header + "]";
        }
    }

    private static final int MAX_SIDECAR_BYTES = 64 * 1024;

    /**
     * Handle a GET for an artifact or one of its sidecars on a domain whose
     * repositories are declared for caching (see {@link Revalidation} for what a
     * declaration says): the repository whose prefix holds the path maps it to
     * where it is cached, or to null for a path that must not be. Everything else
     * is relayed, including a request with a query string: the cache is keyed by
     * path, and a query may select something else.
     */
    private void handleArtifactRequest(HttpServerRequest clientReq, long started, String domain,
                                       List<CachedRepository> cached) {
        var path = clientReq.path();
        var repository = path == null ? null : repositoryOf(cached, path);

        if (clientReq.method() == HttpMethod.GET && clientReq.query() == null && repository != null
                && !carriesOwnCredential(clientReq, repository)) {
            var revalidation = repository.revalidation();
            var sidecar = Sidecar.of(path);
            var artifactPath = sidecar == null ? path : sidecar.artifactPath(path);
            // A sidecar of a sidecar (foo.jar.asc.sha1) has no artifact to cache
            var target = Sidecar.of(artifactPath) == null ? targetOf(repository, artifactPath) : null;
            if (target != null && revalidation.fits(target.checksum())
                    // Its stored sidecars would be served on a past confirmation: upstream answers for them
                    && !(sidecar != null && revalidation.servesOnlyConfirmed())) {
                if (sidecar != null) {
                    serveSidecar(clientReq, domain, revalidation, sidecar, target);
                } else {
                    serveArtifact(clientReq, started, domain, revalidation, target);
                }
                return;
            }
        }

        upstream.relayRequest(clientReq, domain, started);
    }

    /**
     * Whether a request to a public repository config.yaml declared carries a credential of the
     * client's own. It is relayed, never cached: the cache is shared by every instance, and the
     * repository answering a credential may be a private one declared public by mistake. The
     * built-in ones are public whatever a client sends.
     */
    private static boolean carriesOwnCredential(HttpServerRequest clientReq, CachedRepository repository) {
        if (CachedRepository.BUILT_IN_DOMAINS.contains(repository.domain())) return false;
        for (var header : CLIENT_CREDENTIAL_HEADERS) {
            if (clientReq.headers().contains(header)) return true;
        }
        return false;
    }

    /**
     * The headers a client carries a credential of its own in: the standard ones, and the token
     * headers repository managers take (GitLab's, Artifactory's), so none of them fills the shared cache.
     */
    private static final List<String> CLIENT_CREDENTIAL_HEADERS = List.of("Authorization", "Cookie",
            "Private-Token", "Job-Token", "Deploy-Token", "X-JFrog-Art-Api", "X-Api-Key");

    // Declared repositories already warned about for answering without their checksum header, by URL:
    // one Nexus host often serves a hosted and a proxy repository, and each is named on its own
    final Set<String> warnedHeaderless = ConcurrentHashMap.newKeySet();

    /**
     * Say once per repository that one config.yaml declared {@code confirm: checksum-header} or
     * {@code etag-sha1} answered an artifact at {@code path} without that header, or without a
     * SHA-1 as its {@code ETag}: its copies are then confirmed by the sidecar, or, where that is
     * unsound, never cached, and nothing else would tell the user why.
     */
    private void warnHeaderless(String domain, String path, Revalidation revalidation) {
        if (CachedRepository.BUILT_IN_DOMAINS.contains(domain)) return;
        var cached = repositories.get(domain);
        var repository = cached == null ? null : repositoryOf(cached, path);
        if (repository == null) repository = privateRepository(domain, path);
        var url = repository == null ? "https://" + domain + "/" : "https://" + domain + repository.pathPrefix();
        if (!warnedHeaderless.add(url)) return;
        var etag = Revalidation.ETAG.equals(revalidation.header());
        ProxyLog.warn(url + " answered an artifact without "
                + (etag ? "its SHA-1 as a strong, quoted ETag" : revalidation.header())
                + ", which maven-repositories: in config.yaml declares it sends (confirm: "
                + (etag ? "etag-sha1" : "checksum-header") + "); "
                + (revalidation.servesOnlyConfirmed() ? "its artifacts are not cached"
                        : "its artifacts are confirmed by their .sha1 instead")
                + ". Check the declaration against what the server sends"
                + (etag ? " (a Nexus 3 proxy repository sends its upstream's ETag, not the SHA-1)." : "."));
    }

    /**
     * Relay a request the cache could not serve. Not a private repository's: the relay sends no
     * credential of its own, so it would only carry the guest's proof upstream.
     */
    private void relayUncached(HttpServerRequest clientReq, String domain, long started, ArtifactTarget target) {
        if (target.credential() != null) {
            upstream.sendError(clientReq.response(), 502, "Artifact cache error");
        } else {
            upstream.relayRequest(clientReq, domain, started);
        }
    }

    /** The repository among a domain's {@code cached} ones whose prefix holds {@code path}, or null. */
    static CachedRepository repositoryOf(List<CachedRepository> cached, String path) {
        for (var repository : cached) {
            if (repository.holds(path)) return repository;
        }
        return null;
    }

    /** Where {@code repository} caches the artifact at {@code path}, or null when it must not be cached. */
    private static ArtifactTarget targetOf(CachedRepository repository, String path) {
        return switch (repository.layout()) {
            case MAVEN -> mavenTarget(repository, path);
            case GRADLE_DISTRIBUTIONS -> gradleTarget(path);
        };
    }

    /** A Maven-layout repository: metadata and SNAPSHOTs are not cached ({@link #isMavenCacheable}). */
    private static ArtifactTarget mavenTarget(CachedRepository repository, String path) {
        if (!isMavenCacheable(path)) return null;
        var artifact = mavenCacheFile(repository.domain(), path);
        return artifact == null ? null
                : new ArtifactTarget(artifact, Sidecar.SHA1, repository.pathPrefix(), path, null,
                        repository.mirrorOf(path));
    }

    /** services.gradle.org: only distribution archives, checked against the {@code .sha256} Gradle publishes. */
    private static ArtifactTarget gradleTarget(String path) {
        var matcher = GRADLE_DIST_PATTERN.matcher(path);
        var artifact = matcher.matches() ? unlessUnswept(gradleCacheDir().resolve(DerivedName.caseApart(matcher.group(1)))) : null;
        return artifact == null ? null : new ArtifactTarget(artifact, Sidecar.SHA256);
    }

    /**
     * Completes when a commit under way for the artifact has finished, or when the wait has taken as
     * long as a mirror's is allowed ({@link #mirrorWaitMillis}), whichever is first: the lookup then
     * goes on as it would have without a commit, and a hung one never outlasts the client's patience.
     * A client is answered before its copy is committed, and one that asks again at once (Maven,
     * checking a jar it just took) would find nothing cached and download it a second time, from a
     * mirror or from a throttling repository. The result completes on the caller's context, never on
     * the commit's, as {@code SingleFlight} does.
     */
    private Future<Void> afterCommit(Path artifact, long started) {
        var pending = committing.get(artifact);
        if (pending == null) return Future.succeededFuture();
        var context = Vertx.currentContext();
        var resumed = Promise.<Void>promise();
        var settled = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable resume = () -> {
            if (!settled.compareAndSet(false, true)) return;
            if (context == null || Vertx.currentContext() == context) resumed.complete();
            else context.runOnContext(v -> resumed.complete());
        };
        var timer = upstream.clock.setTimer(vertx, mirrorWaitMillis(started), id -> resume.run());
        pending.future().onComplete(ar -> {
            upstream.clock.cancelTimer(vertx, timer);
            resume.run();
        });
        return resumed.future();
    }

    private record LocalCopies(VerifiedArtifactStore.CachedCopy cached, Path hostCopy) {}

    /**
     * Serve an artifact from the verified cache, confirmed with upstream as recently
     * as its repository's tiers ask ({@link #trustTier}), or download, verify and store it.
     */
    private void serveArtifact(HttpServerRequest clientReq, long started, String domain, Revalidation revalidation,
                               ArtifactTarget target) {
        var ref = domain + clientReq.path();

        afterCommit(target.artifact(), started).compose(committed -> vertx.executeBlocking(() -> {
            var cached = VerifiedArtifactStore.cachedCopy(target.artifact(), target.checksum(), null);
            Path hostCopy = null;
            if (cached == null) {
                var candidate = target.resolveHostCopy();
                if (candidate != null && Files.isRegularFile(candidate)) hostCopy = candidate;
            }
            return new LocalCopies(cached, hostCopy);
        }, false)).onSuccess(local -> {
            var cached = local.cached();
            if (cached != null) {
                var tier = trustTier(revalidation, cached);
                if (tier == ArtifactCacheTiers.Tier.EXPIRED) {
                    revalidateAndServe(clientReq, started, domain, revalidation, target, ref);
                } else {
                    serveTrusted(clientReq, started, domain, revalidation, target, ref, cached, tier);
                }
            } else if (local.hostCopy() != null && !inBackoff(domain)) {
                var hostCopy = local.hostCopy();
                // The checksum is needed before deciding whether to download at all
                hostImports.join(target.artifact(), () -> importHostCopy(domain, clientReq.path(), revalidation, target, hostCopy, ref))
                        .onSuccess(imported -> importOrDownload(clientReq, started, domain, revalidation, target, ref, imported))
                        // Fails only once upstream answered with a checksum, so never from the mirror
                        .onFailure(err -> download(clientReq, started, domain, revalidation, target, ref));
            } else {
                // No copy to fall back on, so even in a backoff upstream is asked, after its mirror
                downloadMissing(clientReq, started, domain, revalidation, target, ref);
            }
        }).onFailure(err -> {
            ProxyLog.trace("Artifact cache check error for " + ref + ": " + err.getMessage());
            relayUncached(clientReq, domain, started, target);
        });
    }

    /**
     * How far the artifact's last confirmation is trusted: its repository's own tiers, else
     * the configured ones ({@link Revalidation#tiersOr}).
     */
    private ArtifactCacheTiers.Tier trustTier(Revalidation revalidation, VerifiedArtifactStore.CachedCopy cached) {
        return revalidation.tiersOr(artifactCacheTiers).tierOf(cached.confirmedAt(), upstream.clock.now());
    }

    /** The tiers npm tarballs are judged by: config.yaml's, else the default. */
    private ArtifactCacheTiers npmTiers() {
        return java.util.Objects.requireNonNullElse(artifactCacheTiers, ArtifactCacheTiers.DEFAULT);
    }

    /**
     * Serve a copy whose last confirmation is still trusted, with no upstream check.
     * The proxy vouches for its stored checksum as for the bytes: it goes out as the
     * checksum header where upstream would send one, so Maven skips its own
     * {@code .sha1} request, which would otherwise cost the round trip saved here.
     */
    private void serveTrusted(HttpServerRequest clientReq, long started, String domain, Revalidation revalidation,
                              ArtifactTarget target, String ref, VerifiedArtifactStore.CachedCopy cached,
                              ArtifactCacheTiers.Tier tier) {
        // The header must describe the bytes served, so only the copy the checksum was read with is
        // served. A copy replaced, gone or unreadable goes through the confirm-first path instead.
        serveCopy(clientReq.response(), target.artifact(), cached.state(), ref,
                () -> revalidateAndServe(clientReq, started, domain, revalidation, target, ref), copy -> {
            recordHit(tier == ArtifactCacheTiers.Tier.STALE
                    ? ArtifactCacheStats.Hit.TRUSTED_CHECKING : ArtifactCacheStats.Hit.TRUSTED, copy.state().size());
            if (revalidation.clientHeader() != null) {
                var hex = target.checksum().hex(cached.checksum());
                if (hex != null) clientReq.response().putHeader(revalidation.clientHeader(), hex);
            }
            serveOpenFile(clientReq.response(), copy.channel(), null);
            if (tier == ArtifactCacheTiers.Tier.STALE) {
                confirmInBackground(domain, clientReq.path(), revalidation, target, ref);
            }
        });
    }

    // Per-hit counts, logged as one summary line at most every cacheStatsIntervalMs
    final ArtifactCacheStats cacheStats = new ArtifactCacheStats();
    // Overridable for tests, which read the counts themselves
    long cacheStatsIntervalMs = ArtifactCacheStats.INTERVAL_SECONDS * 1000L;
    private final java.util.concurrent.atomic.AtomicBoolean cacheStatsPending =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Count a hit. The first one after a quiet spell schedules the summary, so an
     * idle proxy neither logs nor wakes up for it.
     */
    private void recordHit(ArtifactCacheStats.Hit hit, long size) {
        cacheStats.record(hit, size);
        scheduleCacheStats();
    }

    private void recordDeclined(ArtifactCacheStats.Declined why) {
        cacheStats.recordDeclined(why);
        scheduleCacheStats();
    }

    private void recordNpmHit(long size) {
        cacheStats.recordNpm(size);
        scheduleCacheStats();
    }

    private void recordRegistryHit(long size) {
        cacheStats.recordRegistry(size);
        scheduleCacheStats();
    }

    private void scheduleCacheStats() {
        if (cacheStatsPending.compareAndSet(false, true)) {
            upstream.clock.setTimer(vertx, cacheStatsIntervalMs, id -> logCacheStats());
        }
    }

    void logCacheStats() {
        // Cleared first: a hit landing now schedules the next summary, whichever one counts it
        cacheStatsPending.set(false);
        var summary = cacheStats.drain();
        if (summary != null) ProxyLog.trace(summary);
        var npmSummary = cacheStats.drainNpm();
        if (npmSummary != null) ProxyLog.trace(npmSummary);
        var registrySummary = cacheStats.drainRegistry();
        if (registrySummary != null) ProxyLog.trace(registrySummary);
        // Not trace like the hits: a build downloading the same artifacts every run is told why
        var declined = cacheStats.drainDeclined();
        if (declined != null) ProxyLog.info(declined);
    }

    // Artifacts with a background confirmation queued or in flight, so overlapping hits queue one; the
    // confirmation itself, once it runs, goes through confirmations below like a foreground one
    final SingleFlight<Path, Void> backgroundConfirmations = new SingleFlight<>();
    // Confirmations asking upstream, foreground and background alike, so overlapping ones share one (#1567)
    final SingleFlight<Path, Confirmed> confirmations = new SingleFlight<>();
    // npm version lookups in flight, by domain and path, so overlapping ones share one (#1567)
    final SingleFlight<String, NpmLookup> npmLookups = new SingleFlight<>();
    // Past the limit they wait their turn here; guarded by itself, as is confirmationsInFlight
    private final java.util.ArrayDeque<Runnable> queuedConfirmations = new java.util.ArrayDeque<>();
    private int confirmationsInFlight;
    // Overridable for tests
    int maxBackgroundConfirmations = 16;

    /**
     * Confirm a copy that was just served from its trusted-but-aging confirmation.
     * A match renews the confirmation; a change or withdrawal evicts the copy, so
     * the next request fetches it. An answer that settles neither (a 403, an
     * unusable sidecar) expires the confirmation, so the next hit is confirmed first
     * and gets that path's handling. Past {@link #maxBackgroundConfirmations} in
     * flight, confirmations queue rather than being dropped.
     */
    private void confirmInBackground(String domain, String path, Revalidation revalidation,
                                     ArtifactTarget target, String ref) {
        var artifact = target.artifact();
        inBackground(artifact, () -> confirm(domain, path, revalidation, target).onComplete(ar -> {
            if (ar.failed()) {
                ProxyLog.trace("Background confirmation error for " + ref + ": " + ar.cause().getMessage());
            } else {
                var outcome = ar.result().outcome();
                logEviction(outcome, ref, target.checksum(), ar.result().answer());
                if (outcome != null && outcome != VerifiedArtifactStore.Outcome.MATCHED
                        && outcome != VerifiedArtifactStore.Outcome.EVICTED
                        && outcome != VerifiedArtifactStore.Outcome.SUPERSEDED) {
                    vertx.executeBlocking(() -> {
                        VerifiedArtifactStore.expireConfirmation(artifact, target.checksum());
                        return null;
                    }, false);
                }
            }
        }));
    }

    /**
     * Run a background confirmation of the cached file {@code key}, unless one is already
     * queued or in flight for it; past {@link #maxBackgroundConfirmations} it waits its turn.
     */
    private void inBackground(Path key, Supplier<Future<?>> confirmation) {
        backgroundConfirmations.join(key, () -> {
            var done = Promise.<Void>promise();
            Runnable run = () -> {
                Future<?> running;
                try {
                    running = confirmation.get();
                } catch (RuntimeException e) {
                    running = Future.failedFuture(e);
                }
                running.onComplete(ar -> {
                    done.complete();
                    startNextConfirmation();
                });
            };
            boolean queued;
            synchronized (queuedConfirmations) {
                queued = confirmationsInFlight >= maxBackgroundConfirmations;
                if (queued) queuedConfirmations.add(run);
                else confirmationsInFlight++;
            }
            if (!queued) run.run();
            return done.future();
        });
    }

    /** For tests: background confirmations in flight, and those waiting their turn. */
    String backgroundQueue() {
        synchronized (queuedConfirmations) {
            return confirmationsInFlight + " in flight, " + queuedConfirmations.size() + " queued";
        }
    }

    private void startNextConfirmation() {
        Runnable next;
        synchronized (queuedConfirmations) {
            next = queuedConfirmations.poll();
            if (next == null) {
                confirmationsInFlight--;
                return;
            }
        }
        // On a later turn of the event loop, not this stack: a confirmation can complete at once (in a
        // backoff), and a long queue drained that way would nest a run per entry.
        vertx.runOnContext(v -> next.run());
    }

    /** Ask upstream for the artifact's current checksum, the way the domain allows. */
    private Future<SidecarAnswer> probe(String domain, String path, Revalidation revalidation, ArtifactTarget target) {
        return revalidation.header() != null
                ? fetchChecksumHeader(domain, path, revalidation, target.credential())
                : fetchSidecar(domain, path + target.checksum().extension);
    }

    /**
     * Upstream's answer, what it did to the cached copy, and the copy it judged: no outcome, and no
     * copy, when upstream was unreachable.
     */
    private record Confirmed(SidecarAnswer answer, VerifiedArtifactStore.Outcome outcome,
                             VerifiedArtifactStore.FileState copy) {}

    /**
     * Ask upstream about a cached artifact and reconcile the copy with the answer, or join a
     * confirmation of it still in flight when this caller asked (#1567): its probe may have been
     * answered just before, but its writes precede the reply, as with a lookup of the caller's own.
     */
    private Future<Confirmed> confirm(String domain, String path, Revalidation revalidation, ArtifactTarget target) {
        return confirmations.join(target.artifact(), () -> confirmNow(domain, path, revalidation, target));
    }

    private Future<Confirmed> confirmNow(String domain, String path, Revalidation revalidation, ArtifactTarget target) {
        var lookedUp = upstream.clock.now();
        var probed = inBackoff(domain)
                ? Future.succeededFuture(SidecarAnswer.UNREACHABLE)
                : probe(domain, path, revalidation, target);
        return probed.compose(answer -> answer.unreachable()
                ? Future.succeededFuture(new Confirmed(answer, null, null))
                : vertx.executeBlocking(() -> {
                    var reconciled = VerifiedArtifactStore.reconcileCopy(target.artifact(), target.checksum(),
                            target.checksum(), answer.status(), answer.body(), answer.mayEvict(revalidation), lookedUp);
                    return new Confirmed(answer, reconciled.outcome(), reconciled.copy());
                }, false));
    }

    private void revalidateAndServe(HttpServerRequest clientReq, long started, String domain, Revalidation revalidation,
                                    ArtifactTarget target, String ref) {
        confirm(domain, clientReq.path(), revalidation, target).onSuccess(confirmed -> {
            if (confirmed.outcome() == null && revalidation.servesOnlyConfirmed()) {
                // Never served on a past confirmation, however unreachable upstream is: it answers for itself
                download(clientReq, started, domain, revalidation, target, ref);
            } else if (confirmed.outcome() == null) {
                // Upstream did not answer for the artifact, so a copy gone meanwhile is a miss as any
                // other: its mirror first, and upstream even in a backoff, which asked it nothing
                // Served with no checksum header, so a verified copy committed since serves as well
                serveOpened(clientReq.response(), ref, () -> VerifiedArtifactStore.openCurrentForServe(target.artifact()),
                        () -> downloadMissing(clientReq, started, domain, revalidation, target, ref), copy -> {
                    upstream.throttles.servedUnconfirmed(domain, confirmed.answer().status());
                    recordHit(ArtifactCacheStats.Hit.UNCONFIRMED, copy.state().size());
                    serveOpenFile(clientReq.response(), copy.channel(), null);
                });
            } else if (confirmed.outcome() == VerifiedArtifactStore.Outcome.SUPERSEDED) {
                // Confirmed after this probe, which a slow answer can predate (#1542); the answer's
                // checksum may describe other bytes, so none goes out with the copy
                serveCopy(clientReq.response(), target.artifact(), confirmed.copy(), ref,
                        () -> download(clientReq, started, domain, revalidation, target, ref), copy -> {
                    recordHit(ArtifactCacheStats.Hit.CONFIRMED, copy.state().size());
                    serveOpenFile(clientReq.response(), copy.channel(), null);
                });
            } else if (confirmed.outcome() == VerifiedArtifactStore.Outcome.MATCHED) {
                serveCopy(clientReq.response(), target.artifact(), confirmed.copy(), ref,
                        () -> download(clientReq, started, domain, revalidation, target, ref), copy -> {
                    recordHit(ArtifactCacheStats.Hit.CONFIRMED, copy.state().size());
                    serveConfirmed(clientReq, copy.channel(), revalidation, confirmed.answer());
                });
            } else {
                // Changed, withdrawn, or not confirmed (a 403, a disagreeing sidecar): let upstream answer
                logEviction(confirmed.outcome(), ref, target.checksum(), confirmed.answer());
                download(clientReq, started, domain, revalidation, target, ref);
            }
        }).onFailure(err -> {
            ProxyLog.trace("Artifact revalidation error for " + ref + ": " + err.getMessage());
            relayUncached(clientReq, domain, started, target);
        });
    }

    /**
     * Open the copy this request judged, on a worker, through the store
     * ({@link VerifiedArtifactStore#openForServe}), and hand it to {@code serve}. Another request may
     * evict or replace the copy once it is judged, and an open file stays readable after that, but a
     * copy gone or replaced before its open is a miss, handed to {@code otherwise}, never a {@code 500}
     * (#3126) and never other bytes under the judged copy's checksum (#3165). A copy that is there but
     * cannot be read goes to {@code otherwise} too, so upstream answers in its place (#3166).
     */
    private void serveCopy(HttpServerResponse resp, Path artifact, VerifiedArtifactStore.FileState judged, String ref,
                           Runnable otherwise, Consumer<VerifiedArtifactStore.Opened.Copy> serve) {
        serveOpened(resp, ref, () -> VerifiedArtifactStore.openForServe(artifact, judged), otherwise, serve);
    }

    /** {@link #serveCopy} with the store's open given as {@code open}, run on a worker. */
    private void serveOpened(HttpServerResponse resp, String ref, java.util.concurrent.Callable<VerifiedArtifactStore.Opened> open,
                             Runnable otherwise, Consumer<VerifiedArtifactStore.Opened.Copy> serve) {
        vertx.executeBlocking(open, false).onComplete(opened -> {
            if (opened.succeeded() && opened.result() instanceof VerifiedArtifactStore.Opened.Copy copy) {
                try {
                    serve.accept(copy);
                } catch (RuntimeException e) {
                    // A response already written throws before the send, which alone closes the channel; so
                    // each serve ends with the send, and counts its hit before it
                    CachedFile.closeQuietly(copy.channel());
                    cacheReadFailed(resp, e);
                }
                return;
            }
            // A client gone meanwhile needs nothing from upstream
            if (resp.closed()) return;
            if (opened.failed()) {
                ProxyLog.trace("Cached copy of " + ref + " could not be opened (" + opened.cause() + "); asking upstream");
            } else if (opened.result() instanceof VerifiedArtifactStore.Opened.Unreadable unreadable) {
                ProxyLog.trace("Cached copy of " + ref + " cannot be read (" + unreadable.cause() + "); asking upstream");
            } else {
                ProxyLog.trace("Cached copy of " + ref + " gone or replaced before it was opened; asking upstream");
            }
            otherwise.run();
        });
    }

    /**
     * Serve a copy upstream has just confirmed, already opened. Where upstream itself sends a
     * checksum header, the fresh value is passed on, so the client checks these
     * bytes against upstream (and Maven skips its own {@code .sha1} request).
     * Never send one from the store for a copy whose confirmation is not trusted:
     * that would turn the client's check against upstream into a check against our
     * own cache (see {@link #serveTrusted} for the copies it is trusted for).
     */
    private void serveConfirmed(HttpServerRequest clientReq, FileChannel channel,
                                Revalidation revalidation, SidecarAnswer answer) {
        if (revalidation.clientHeader() != null) {
            var hex = revalidation.headerChecksum().hex(answer.body());
            if (hex != null) clientReq.response().putHeader(revalidation.clientHeader(), hex);
        }
        serveOpenFile(clientReq.response(), channel, null);
    }

    // Host-copy imports probing upstream, by artifact, so overlapping misses share one (#1567)
    final SingleFlight<Path, HostImport> hostImports = new SingleFlight<>();

    /** Upstream's checksum for an artifact with a host copy, and the copy imported: null when it was not. */
    record HostImport(SidecarAnswer answer, VerifiedArtifactStore.FileState imported) {}

    /** Probe upstream, then import the host copy if it matches the answer. */
    private Future<HostImport> importHostCopy(String domain, String path, Revalidation revalidation, ArtifactTarget target,
                                              Path hostCopy, String ref) {
        var checksum = target.checksum();
        var lookedUp = upstream.clock.now();
        return probe(domain, path, revalidation, target).compose(answer -> {
            if (answer == SidecarAnswer.UNREACHABLE || answer.status() != 200 || checksum.hex(answer.body()) == null) {
                return Future.succeededFuture(new HostImport(answer, null));
            }
            // Superseded too goes to upstream: the copy confirmed meanwhile may not be what this answer describes
            return vertx.executeBlocking(() -> {
                var imported = VerifiedArtifactStore.importCopy(hostCopy, target.artifact(), checksum, answer.body(), lookedUp);
                if (imported.commit() == VerifiedArtifactStore.Commit.COMMITTED) {
                    return new HostImport(answer, imported.copy());
                }
                ProxyLog.trace("Maven .m2 copy not imported (differs from upstream, or superseded): " + ref);
                return new HostImport(answer, null);
            }, false);
        }).onFailure(err -> ProxyLog.trace("Maven .m2 import error for " + ref + ": " + err.getMessage()));
    }

    private void importOrDownload(HttpServerRequest clientReq, long started, String domain, Revalidation revalidation,
                                  ArtifactTarget target, String ref, HostImport imported) {
        var answer = imported.answer();
        if (answer == SidecarAnswer.UNREACHABLE && target.mirror() == null) {
            // Downloading would only wait out the same failed connection
            upstream.sendError(clientReq.response(), 502, "Upstream unreachable");
        } else if (imported.imported() != null) {
            serveCopy(clientReq.response(), target.artifact(), imported.imported(), ref,
                    () -> download(clientReq, started, domain, revalidation, target, ref), copy -> {
                recordHit(ArtifactCacheStats.Hit.HOST_COPY, copy.state().size());
                serveConfirmed(clientReq, copy.channel(), revalidation, answer);
            });
        } else if (answer.unreachable()) {
            // Unreachable, throttled or failing, upstream said nothing about the artifact: its mirror may serve it
            downloadMissing(clientReq, started, domain, revalidation, target, ref);
        } else {
            download(clientReq, started, domain, revalidation, target, ref);
        }
    }

    /**
     * Download an artifact upstream has said nothing about: from its repository's mirror when it
     * has one (#2304), else, or when the mirror does not serve it, from upstream ({@link #download}).
     * Never after upstream answered for the artifact: a copy it withdrew or changed would come
     * back from a mirror that still has the old one. The mirror's checksum is asked first, so it
     * goes out with the artifact where the repository sends one (Central's {@code X-Checksum-SHA1}),
     * and Maven does not then ask the repository, maybe throttling, for the {@code .sha1}; a mirror
     * without it is not asked for the artifact. Each of the two requests gets half of what the
     * client has left ({@link #mirrorWaitMillis}), so a mirror that hangs leaves upstream the rest,
     * and one that failed or throttled is not asked again for {@link Upstream#UNREACHABLE_BACKOFF_SECONDS}.
     */
    private void downloadMissing(HttpServerRequest clientReq, long started, String domain, Revalidation revalidation,
                                 ArtifactTarget target, String ref) {
        var mirror = target.mirror();
        if (mirror == null || mirrorResting(mirror.authority())) {
            download(clientReq, started, domain, revalidation, target, ref);
            return;
        }
        var checksum = target.checksum();
        // The probe client's own timeouts outlast Gradle's read timeout: the mirror gets its share
        var settled = new java.util.concurrent.atomic.AtomicBoolean();
        var timer = upstream.clock.setTimer(vertx, mirrorWaitMillis(started), t -> {
            if (!settled.compareAndSet(false, true)) return;
            restMirror(mirror.authority());
            ProxyLog.trace("Mirror " + mirror.authority() + " did not answer for " + ref + " in time, asking " + domain);
            if (!clientReq.response().closed()) download(clientReq, started, domain, revalidation, target, ref);
        });
        fetchSidecar(mirror.host(), mirror.port(), mirror.tls(), mirror.path() + checksum.extension).onSuccess(answer -> {
            if (!settled.compareAndSet(false, true)) return;
            upstream.clock.cancelTimer(vertx, timer);
            if (clientReq.response().closed()) return;
            var hex = answer.status() == 200 ? checksum.hex(answer.body()) : null;
            if (hex == null) {
                if (answer.unreachable()) restMirror(mirror.authority());
                ProxyLog.trace("Mirror " + mirror.authority() + " has no usable " + checksum.extension + " for " + ref
                        + " (" + (answer == SidecarAnswer.UNREACHABLE ? "unreachable" : "HTTP " + answer.status())
                        + "), asking " + domain);
                download(clientReq, started, domain, revalidation, target, ref);
            } else {
                downloadFromMirror(clientReq, started, domain, revalidation, target, ref, mirror, hex);
            }
        });
    }

    /** The mirror's GET for an artifact whose checksum it gave as {@code hex}. */
    private void downloadFromMirror(HttpServerRequest clientReq, long started, String domain, Revalidation revalidation,
                                    ArtifactTarget target, String ref, CachedRepository.MirrorSource mirror, String hex) {
        var wait = mirrorWaitMillis(started);
        Runnable fromUpstream = () -> {
            if (!clientReq.response().closed()) download(clientReq, started, domain, revalidation, target, ref);
        };
        // Only what the mirror needs to find the file: nothing of the client's, a credential
        // included, goes to a third party, and a resume repeats these same headers
        var options = new RequestOptions()
                .setMethod(HttpMethod.GET)
                .setHost(mirror.host())
                .setPort(mirror.port())
                .setSsl(mirror.tls())
                .setURI(mirror.path())
                .setConnectTimeout(Math.min(Upstream.UPSTREAM_CONNECT_TIMEOUT_MILLIS, wait));
        upstream.requestToGivenHost(upstream.upstreamClient, options).onSuccess(req -> {
            req.idleTimeout(wait);
            req.putHeader("Host", mirror.authority());
            askForStoredBytes(req.headers());
            req.send().onSuccess(resp -> {
                var status = Upstream.status(resp);
                // Under the mirror's own name and port: its limit is not the repository's
                upstream.throttles.answered(mirror.authority(), status);
                if (status == 200) {
                    ProxyLog.info("Fetching " + ref + " from its mirror " + mirror.authority()
                            + "; " + domain + " confirms the copy at its next use");
                    new CachingDownload(clientReq, domain, started, resp, target.artifact(), ref,
                            mirroredArtifact(revalidation, target.checksum(), hex)).start();
                } else {
                    if (status == 429 || status >= 500) restMirror(mirror.authority());
                    ProxyLog.trace("Mirror " + mirror.authority() + " answered " + resp.statusCode()
                            + (status != resp.statusCode() ? " with Retry-After, read as " + status : "") + " for " + ref
                            + ", asking " + domain);
                    // Over h2 the reset reaches this response as an error; it is the one we asked for
                    resp.exceptionHandler(ignored -> {});
                    resp.request().reset();
                    fromUpstream.run();
                }
            }).onFailure(err -> {
                restMirror(mirror.authority());
                ProxyLog.trace("Mirror " + mirror.authority() + " failed for " + ref + " (" + err.getMessage()
                        + "), asking " + domain);
                fromUpstream.run();
            });
        }).onFailure(err -> {
            restMirror(mirror.authority());
            ProxyLog.trace("Mirror " + mirror.authority() + " unreachable for " + ref + " (" + err.getMessage()
                    + "), asking " + domain);
            fromUpstream.run();
        });
    }

    /**
     * How long the mirror may take, for each of its two requests: half of what the client has
     * left, of its silence budget and of {@link #CLIENT_READ_TIMEOUT_MILLIS} alike, so a mirror
     * that hangs leaves the repository at least a quarter of it.
     */
    private long mirrorWaitMillis(long started) {
        var readLeft = CLIENT_READ_TIMEOUT_MILLIS - TimeUnit.NANOSECONDS.toMillis(upstream.clock.nanoTime() - started);
        return Math.max(1, Math.min(upstream.timeoutLeftMillis(started), readLeft) / 2);
    }

    // Mirrors that failed, hung or throttled, by host and port (two on one host are apart), and the
    // clock's nanoTime until which they are not asked
    final Map<String, Long> mirrorBackoffs = new ConcurrentHashMap<>();

    // Downloads whose client has been answered while the copy is still being committed (#2491)
    final Map<Path, Promise<Void>> committing = new ConcurrentHashMap<>();

    private boolean mirrorResting(String authority) {
        var until = mirrorBackoffs.get(authority);
        if (until == null) return false;
        if (until - upstream.clock.nanoTime() > 0) return true;
        mirrorBackoffs.remove(authority, until);
        return false;
    }

    private void restMirror(String authority) {
        mirrorBackoffs.put(authority, upstream.clock.nanoTime() + TimeUnit.SECONDS.toNanos(Upstream.UNREACHABLE_BACKOFF_SECONDS));
    }

    /**
     * What a mirrored download must match: the checksum the mirror gave, {@code hex}, which goes
     * out to the client as the repository's checksum header where it sends one. That vouches only
     * for the transfer, so the copy is committed unconfirmed ({@link Instant#EPOCH}): its first hit
     * is confirmed with the repository itself, which evicts it if the repository disagrees.
     */
    private static Verification mirroredArtifact(Revalidation revalidation, Sidecar checksum, String hex) {
        var expected = hex.getBytes(StandardCharsets.US_ASCII);
        var header = revalidation.clientHeader() != null && revalidation.headerChecksum() == checksum ? revalidation.clientHeader() : null;
        return new Verification(checksum, resp -> Future.succeededFuture(expected), true,
                VerifiedArtifactStore.NOTHING_ALONGSIDE, Instant.EPOCH, (clientResp, upResp) -> {
                    if (header != null) clientResp.putHeader(header, hex);
                });
    }

    /**
     * Download the artifact, streaming it to the client, and commit it only if it
     * matches upstream's checksum: the download's own checksum header where the
     * domain sends one, else the sidecar fetched once the download is done.
     * Without either it is served but not cached.
     */
    private void download(HttpServerRequest clientReq, long started, String domain, Revalidation revalidation,
                          ArtifactTarget target, String ref) {
        var path = clientReq.path();
        var sidecarPath = path + target.checksum().extension;
        fetchCacheAndServe(clientReq, started, domain, target.artifact(), ref, target.credential(),
                Verification.ofArtifact(target.checksum(), upResp -> {
                    var hex = revalidation.checksumFrom(upResp);
                    if (hex != null) return Future.succeededFuture(hex.getBytes(StandardCharsets.US_ASCII));
                    // Served, not cached: a sidecar would be no sound check of these bytes
                    if (revalidation.header() != null) warnHeaderless(domain, path, revalidation);
                    if (revalidation.servesOnlyConfirmed() && revalidation.header() != null) return Future.succeededFuture(null);
                    return fetchSidecar(domain, sidecarPath).map(answer -> answer.status() == 200 ? answer.body() : null);
                }, upstream.clock.now()));
    }

    /**
     * Serve a sidecar. While the artifact's last confirmation is trusted
     * ({@link #trustTier}) its stored copy is served, as the artifact
     * itself would be; an aging one is confirmed again in the background.
     * Otherwise it is served as upstream has it now, and used to check the cached
     * artifact (see {@link VerifiedArtifactStore#reconcile}); the stored copy then
     * stands in only when upstream cannot be reached. Where a server-computed header
     * outranks sidecars ({@link Revalidation#sidecarsAuthoritative}), a
     * disagreement is settled by that header instead of evicting.
     */
    private void serveSidecar(HttpServerRequest clientReq, String domain, Revalidation revalidation,
                              Sidecar sidecar, ArtifactTarget target) {
        var artifact = target.artifact();
        afterCommit(artifact, upstream.clock.nanoTime()).compose(committed ->
                vertx.executeBlocking(() -> VerifiedArtifactStore.cachedCopy(artifact, target.checksum(), sidecar), false)
        ).onComplete(ar -> {
            var cached = ar.succeeded() ? ar.result() : null;
            var stored = cached == null ? null : cached.sidecar();
            var tier = stored == null ? ArtifactCacheTiers.Tier.EXPIRED : trustTier(revalidation, cached);
            if (tier != ArtifactCacheTiers.Tier.EXPIRED
                    || (stored != null && inBackoff(domain) && !revalidation.servesOnlyConfirmed())) {
                sendSidecar(clientReq.response(), 200, stored);
                // An expired copy served in a backoff was not asked about upstream
                if (tier == ArtifactCacheTiers.Tier.EXPIRED) upstream.throttles.servedUnconfirmed(domain, 0);
                if (tier == ArtifactCacheTiers.Tier.STALE) {
                    var artifactPath = sidecar.artifactPath(clientReq.path());
                    confirmInBackground(domain, artifactPath, revalidation, target, domain + artifactPath);
                }
            } else {
                // Without a stored copy, upstream may still answer even in a backoff
                fetchAndServeSidecar(clientReq, domain, revalidation, sidecar, target, stored);
            }
        });
    }

    // Sidecar requests settling with upstream, by domain and path, so overlapping ones share one (#1567)
    final SingleFlight<String, SidecarReply> sidecarSettles = new SingleFlight<>();

    /**
     * What a sidecar request is answered with: a body, or an error with its message. An unreachable
     * upstream on the first ask is left to each caller, which serves its own stored copy if it has one.
     */
    record SidecarReply(int status, byte[] body, List<Map.Entry<String, String>> headers, String error,
                        boolean unreachable) {
        static SidecarReply of(int status, byte[] body) {
            return new SidecarReply(status, body, List.of(), null, false);
        }

        static SidecarReply error(int status, String message) {
            return new SidecarReply(status, null, List.of(), message, false);
        }
    }

    /**
     * Answer a sidecar request as upstream has it now, joining a request for the same sidecar
     * that is already settling (#1567): two answers looked up at about the same time could only
     * disagree, and the one settled last overwrote or dropped what the other stored.
     * {@code stored}: the stored copy, served in upstream's place when it cannot be reached.
     */
    private void fetchAndServeSidecar(HttpServerRequest clientReq, String domain, Revalidation revalidation,
                                      Sidecar sidecar, ArtifactTarget target, byte[] stored) {
        var path = clientReq.path();
        sidecarSettles.join(domain + path, () -> settleSidecar(domain, path, revalidation, sidecar, target, false)
                        .onFailure(err -> ProxyLog.trace("Sidecar check error for " + domain + path + ": " + err.getMessage())))
                .otherwise(err -> SidecarReply.error(502, "Sidecar check failed"))
                .onSuccess(reply -> {
                    var resp = clientReq.response();
                    if (reply.unreachable() && stored != null && !revalidation.servesOnlyConfirmed()) {
                        upstream.throttles.servedUnconfirmed(domain, reply.status());
                        sendSidecar(resp, 200, stored);
                    } else if (reply.error() != null) {
                        upstream.sendError(resp, reply.status(), reply.error());
                    } else {
                        sendSidecar(resp, reply.status(), reply.body(), reply.headers());
                    }
                });
    }

    /**
     * Ask upstream for a sidecar, reconcile the cached copy with the answer, and decide the reply.
     * It touches no client response, since every request that joined it is answered with the result.
     * {@code askedAgain}: this is the second ask, after the first answer predated the copy's confirmation;
     * unreachable then, it is an error, since a caller's stored copy may describe the bytes replaced.
     */
    private Future<SidecarReply> settleSidecar(String domain, String path, Revalidation revalidation, Sidecar sidecar,
                                               ArtifactTarget target, boolean askedAgain) {
        var artifact = target.artifact();
        var lookedUp = upstream.clock.now();
        return fetchSidecar(domain, path).compose(answer -> {
            if (answer == SidecarAnswer.UNREACHABLE) {
                return Future.succeededFuture(new SidecarReply(502, null, List.of(), "Upstream unreachable", !askedAgain));
            }
            if (answer.unreachable()) {
                // Throttled or failing: what the client gets, when no stored copy stands in, is upstream's own answer
                return Future.succeededFuture(new SidecarReply(answer.status(), answer.body(), answer.headers(), null, !askedAgain));
            }
            if (answer == SidecarAnswer.UNUSABLE) {
                return Future.succeededFuture(SidecarReply.error(502, "Unusable upstream answer"));
            }
            var artifactPath = sidecar.artifactPath(path);
            // Reconcile before answering, so the client's next request sees any eviction
            return vertx.executeBlocking(() -> VerifiedArtifactStore.reconcileCopy(artifact, target.checksum(), sidecar,
                    answer.status(), answer.body(), revalidation.sidecarsAuthoritative(), lookedUp), false
            ).compose(reconciled -> reconciled.outcome() == VerifiedArtifactStore.Outcome.DISAGREES
                    ? settleWithHeader(domain, artifactPath, artifact, reconciled.copy(), revalidation, sidecar, answer)
                    : Future.succeededFuture(reconciled.outcome())
            ).transform(ar -> {
                if (ar.failed()) {
                    ProxyLog.trace("Sidecar check error for " + domain + path + ": " + ar.cause().getMessage());
                } else if (ar.result() == VerifiedArtifactStore.Outcome.SUPERSEDED) {
                    // Upstream confirmed the copy after this lookup (#1542): the copy's own sidecar
                    // describes the bytes served, where the answer may describe others
                    return keptSidecar(domain, path, revalidation, sidecar, target, askedAgain);
                } else {
                    logEviction(ar.result(), domain + artifactPath, sidecar, answer);
                }
                return Future.succeededFuture(SidecarReply.of(answer.status(), answer.body()));
            });
        });
    }

    /**
     * The reply to a sidecar request whose upstream answer predates the cached copy's confirmation, and may
     * describe other bytes: the copy's stored sidecar, else upstream's answer to one more ask, now
     * after that confirmation. Never the older answer.
     */
    private Future<SidecarReply> keptSidecar(String domain, String path, Revalidation revalidation,
                                             Sidecar sidecar, ArtifactTarget target, boolean askedAgain) {
        return vertx.executeBlocking(() -> VerifiedArtifactStore.cachedCopy(target.artifact(), target.checksum(), sidecar), false)
                .transform(ar -> {
                    if (ar.failed()) {
                        ProxyLog.trace("Stored sidecar read error for " + domain + path + ": "
                                + ar.cause().getMessage());
                    }
                    var kept = ar.succeeded() && ar.result() != null ? ar.result().sidecar() : null;
                    if (kept != null) return Future.succeededFuture(SidecarReply.of(200, kept));
                    // Asked again within this settle, not joined to it: it is still in flight
                    if (!askedAgain) return settleSidecar(domain, path, revalidation, sidecar, target, true);
                    // Superseded twice: the copy was committed or confirmed again during each ask, so
                    // neither answer is known to describe it
                    return Future.succeededFuture(SidecarReply.error(502, "Upstream answers predate the cached copy"));
                });
    }

    /**
     * A sidecar disagreed with the stored copy on a domain whose artifacts carry a
     * server-computed checksum: let that checksum decide, and nothing else (a
     * header-less answer falls back to the very sidecar that disagreed). If it
     * still confirms the artifact, the stored sidecar follows upstream: a fresh
     * signature is kept, and one upstream no longer has is dropped. A checksum
     * sidecar that contradicts the artifact is not stored, since stored checksums
     * describe the artifact beside them. The sidecar answer changes nothing beside
     * a copy other than the {@code answered} one it was reconciled against
     * ({@link VerifiedArtifactStore.Outcome#SUPERSEDED}): the header may then have
     * matched bytes committed after the sidecar was asked for (#1555).
     */
    private Future<VerifiedArtifactStore.Outcome> settleWithHeader(String domain, String artifactPath, Path artifact,
                                                                   VerifiedArtifactStore.FileState answered,
                                                                   Revalidation revalidation, Sidecar sidecar,
                                                                   SidecarAnswer sidecarAnswer) {
        var lookedUp = upstream.clock.now();
        return fetchChecksumHeader(domain, artifactPath, revalidation).compose(header -> {
            if (!header.fromHeader()) {
                return Future.succeededFuture(VerifiedArtifactStore.Outcome.UNCHANGED);
            }
            return vertx.executeBlocking(() -> {
                var outcome = VerifiedArtifactStore.reconcile(
                        artifact, revalidation.headerChecksum(), header.status(), header.body(), true, lookedUp);
                if (outcome != VerifiedArtifactStore.Outcome.MATCHED) return outcome;
                boolean answeredCopy;
                if (sidecarAnswer.gone()) {
                    answeredCopy = VerifiedArtifactStore.dropSidecar(artifact, answered, sidecar);
                } else if (sidecarAnswer.status() == 200 && !sidecar.isChecksum()) {
                    answeredCopy = VerifiedArtifactStore.storeSidecar(artifact, answered, sidecar, sidecarAnswer.body());
                } else {
                    answeredCopy = VerifiedArtifactStore.isCopy(artifact, answered);
                }
                return answeredCopy ? outcome : VerifiedArtifactStore.Outcome.SUPERSEDED;
            }, false);
        });
    }

    private static void logEviction(VerifiedArtifactStore.Outcome outcome, String ref,
                                    Sidecar sidecar, SidecarAnswer answer) {
        if (outcome != VerifiedArtifactStore.Outcome.EVICTED) return;
        ProxyLog.trace("Evicted " + ref + ": upstream " + sidecar.extension +
                (answer.status() == 200 ? " no longer matches" : " is gone (HTTP " + answer.status() + ")"));
    }

    private static void sendSidecar(HttpServerResponse resp, int status, byte[] body) {
        sendSidecar(resp, status, body, List.of());
    }

    /** {@code headers}: upstream's, kept by {@link #readSmallBody} for an error; a Content-Type among them replaces ours. */
    private static void sendSidecar(HttpServerResponse resp, int status, byte[] body,
                                    List<Map.Entry<String, String>> headers) {
        if (resp.ended() || resp.closed()) return;
        resp.setStatusCode(status);
        if (headers.stream().noneMatch(header -> header.getKey().equalsIgnoreCase("Content-Type"))) {
            resp.putHeader("Content-Type", "text/plain");
        }
        // Added, not set: a header upstream repeats (RateLimit-Policy, say) keeps every value
        headers.forEach(header -> resp.headers().add(header.getKey(), header.getValue()));
        resp.end(Buffer.buffer(body == null ? new byte[0] : body));
    }

    /**
     * Fetch a sidecar from upstream, following redirects (Gradle's go to another
     * host). Never fails; see {@link SidecarAnswer} for what comes back instead.
     */
    Future<SidecarAnswer> fetchSidecar(String domain, String path) {
        return fetchSmallBody(domain, path, MAX_SIDECAR_BYTES);
    }

    /** {@link #fetchSidecar} for any small document, of at most {@code maxBytes}. */
    Future<SidecarAnswer> fetchSmallBody(String domain, String path, int maxBytes) {
        return fetchSmallBody(domain, 443, true, path, maxBytes);
    }

    /** {@link #fetchSidecar} from a host on {@code port}, over plain http unless {@code tls}: a mirror's, which may be either (#2681, #3188). */
    private Future<SidecarAnswer> fetchSidecar(String host, int port, boolean tls, String path) {
        return fetchSmallBody(host, port, tls, path, MAX_SIDECAR_BYTES);
    }

    private Future<SidecarAnswer> fetchSmallBody(String host, int port, boolean tls, String path, int maxBytes) {
        return retryOnceAfterConnect(() -> fetchSmallBody(host, port, tls, path, 0, maxBytes))
                .recover(err -> Future.succeededFuture(SidecarAnswer.UNREACHABLE));
    }

    /**
     * The artifact's current checksum from a HEAD's checksum header, as if it
     * were the sidecar's body. Only a 200 without the header falls back to fetching
     * the sidecar; any other status is returned as is.
     */
    Future<SidecarAnswer> fetchChecksumHeader(String domain, String path, Revalidation revalidation) {
        return fetchChecksumHeader(domain, path, revalidation, null);
    }

    /** As above, sending {@code credential} when it is not null: a private repository's HEAD. */
    Future<SidecarAnswer> fetchChecksumHeader(String domain, String path, Revalidation revalidation, Credential credential) {
        var options = probeOptions(HttpMethod.HEAD, domain, 443, path);
        if (credential != null) options.putHeader(credential.header(), credential.value());
        return retryOnceAfterConnect(() -> upstream.requestWithAsyncDns(upstream.probeClient, options)
                        .compose(req -> afterConnect(upstream.sendProbe(req, (resp, read) -> resp.end().map(v -> {
                            var status = Upstream.status(resp);
                            if (status != 200) return new SidecarAnswer(status, null, true);
                            var hex = revalidation.checksumFrom(resp);
                            if (hex == null) warnHeaderless(domain, path, revalidation);
                            return hex == null ? null : new SidecarAnswer(200, hex.getBytes(StandardCharsets.US_ASCII), true);
                        })))))
                .recover(err -> Future.succeededFuture(SidecarAnswer.UNREACHABLE))
                .compose(answer -> answer != null ? Future.succeededFuture(answer)
                        // A sidecar is uploaded apart from its artifact: no confirmation where releases are replaced
                        : revalidation.servesOnlyConfirmed() ? Future.succeededFuture(SidecarAnswer.UNUSABLE)
                        : fetchSidecar(domain, path + revalidation.headerChecksum().extension));
    }

    /**
     * Asks upstream for the bytes as stored, never only removing the client's
     * {@code Accept-Encoding}: a request without one accepts any coding (RFC 9110 §12.5.3), and a
     * body in a coding other than gzip is relayed to a client that may not decode it and never
     * cached (#2963). A resume repeats the first request's headers, this one included.
     */
    static void askForStoredBytes(MultiMap headers) {
        headers.set("Accept-Encoding", "identity");
    }

    private static RequestOptions probeOptions(HttpMethod method, String host, int port, String uri) {
        return new RequestOptions()
                .setMethod(method)
                .setHost(host)
                .setPort(port)
                .setURI(uri)
                .setIdleTimeout(30_000);
    }

    boolean inBackoff(String domain) {
        return upstream.inBackoff(domain);
    }

    /** A connection was made, then the exchange on it failed. */
    private static final class AfterConnect extends RuntimeException {
        AfterConnect(Throwable cause) {
            super(cause.getMessage(), cause, false, false);
        }
    }

    private static <T> Future<T> afterConnect(Future<T> exchange) {
        return exchange.recover(err -> Future.failedFuture(
                err instanceof AfterConnect ? err : new AfterConnect(err)));
    }

    /**
     * A pooled keep-alive connection may have died while idle (the network dropped,
     * the server closed it); acquiring it succeeds, the exchange on it fails. Try
     * once more, on a connection the pool now has to check or open. A timeout is
     * not retried: that would double the wait on a black-holed network.
     */
    private static <T> Future<T> retryOnceAfterConnect(java.util.function.Supplier<Future<T>> exchange) {
        return exchange.get().recover(err -> err instanceof AfterConnect
                && !(err.getCause() instanceof java.util.concurrent.TimeoutException)
                ? exchange.get() : Future.failedFuture(err));
    }

    // Fails when no connection could be made or the exchange broke (fetchSmallBody maps
    // both to UNREACHABLE); an answer we cannot use is UNUSABLE.
    private Future<SidecarAnswer> fetchSmallBody(String host, int port, boolean tls, String uri, int depth, int maxBytes) {
        // The body is read, and a sidecar served, as sent: asked for as stored, like a download
        var options = probeOptions(HttpMethod.GET, host, port, uri).setSsl(tls).putHeader("Accept-Encoding", "identity");
        // Plain http over HTTP/1.1, never the probe client's h2c upgrade, which a home server may not expect (#3188)
        return upstream.requestToGivenHost(tls ? upstream.probeClient : upstream.upstreamClient, options)
                .compose(req -> afterConnect(upstream.sendProbe(req, (resp, read) -> {
                    var location = resp.getHeader("Location");
                    if (HttpRedirect.isRedirect(resp.statusCode()) && location != null) {
                        var target = redirectTarget(host, port, tls, uri, location);
                        if (depth >= MAX_REDIRECTS || target == null) {
                            ProxyLog.warn("Not following redirect to " + location + " for " + host + uri);
                            // Over h2 the reset reaches this response as an error; it is the one we asked for
                            resp.exceptionHandler(ignored -> {});
                            resp.request().reset();
                            return Future.succeededFuture(SidecarAnswer.UNUSABLE);
                        }
                        // Draining the redirect's body is a read too
                        resp.handler(chunk -> read.run());
                        var overTls = "https".equals(target.getScheme());
                        return resp.end().compose(v -> fetchSmallBody(target.getHost(),
                                target.getPort() > 0 ? target.getPort() : overTls ? 443 : 80, overTls,
                                rawPathAndQuery(target), depth + 1, maxBytes));
                    }
                    return readSmallBody(resp, maxBytes, read);
                })));
    }

    /**
     * Where a redirect from an https request points, resolved against the raw request URI when
     * relative; null when it cannot be followed. An http Location is followed over https, as it
     * always has been.
     */
    static URI redirectTarget(String host, int port, String rawUri, String location) {
        return redirectTarget(host, port, true, rawUri, location);
    }

    /**
     * As above, from a request over plain http unless {@code tls}: only a mirror's, whose person
     * wrote http:// (#3188). Such a redirect stays plain http only on that same host and port, a
     * relative one included; one to anywhere else is followed over https, as from any request.
     */
    static URI redirectTarget(String host, int port, boolean tls, String rawUri, String location) {
        try {
            var target = URI.create(location);
            var origin = (tls ? "https://" : "http://") + dev.incusspawn.util.Authority.of(host, port, tls);
            if (!target.isAbsolute()) {
                target = URI.create(origin + rawUri).resolve(target);
            }
            var scheme = target.getScheme();
            if (!tls && "http".equalsIgnoreCase(scheme) && target.getHost() != null
                    && host.equalsIgnoreCase(target.getHost()) && port == (target.getPort() > 0 ? target.getPort() : 80)) {
                return URI.create("http" + target.toString().substring(scheme.length()));
            } else if ("http".equalsIgnoreCase(scheme)) {
                target = URI.create("https" + target.toString().substring(scheme.length()));
            } else if (!"https".equalsIgnoreCase(scheme)) {
                return null;
            }
            return target.getHost() != null ? target : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String rawPathAndQuery(URI uri) {
        return uri.getRawPath() + (uri.getRawQuery() != null ? "?" + uri.getRawQuery() : "");
    }

    private static Future<SidecarAnswer> readSmallBody(HttpClientResponse resp, int maxBytes, Runnable read) {
        var promise = Promise.<SidecarAnswer>promise();
        var body = Buffer.buffer();
        var status = Upstream.status(resp);
        // An error goes to the client with these when nothing stands in for it: when to retry, and what its body is
        var headers = status >= 500 || status == 429 ? errorHeaders(resp) : List.<Map.Entry<String, String>>of();
        resp.handler(chunk -> {
            read.run();
            if (body.length() + chunk.length() > maxBytes) {
                resp.handler(null);
                // An oversized sidecar is unusable; an oversized error page is still that error, without
                // its body, so without the type that described it
                promise.tryComplete(status == 200
                        ? SidecarAnswer.UNUSABLE : new SidecarAnswer(status, null, false, withoutType(headers)));
                resp.request().reset();
            } else {
                body.appendBuffer(chunk);
            }
        });
        resp.endHandler(v -> promise.tryComplete(new SidecarAnswer(status, body.getBytes(), false, headers)));
        resp.exceptionHandler(promise::tryFail);
        return promise.future();
    }

    /** {@link Upstream#retryHeaders}, and the type of the body they come with. */
    private static List<Map.Entry<String, String>> errorHeaders(HttpClientResponse resp) {
        var type = resp.getHeader("Content-Type");
        var retry = Upstream.retryHeaders(resp.headers());
        if (type == null) return retry;
        var headers = new ArrayList<Map.Entry<String, String>>(retry.size() + 1);
        headers.add(Map.entry("Content-Type", type));
        headers.addAll(retry);
        return List.copyOf(headers);
    }

    private static List<Map.Entry<String, String>> withoutType(List<Map.Entry<String, String>> headers) {
        return headers.stream().filter(header -> !header.getKey().equalsIgnoreCase("Content-Type")).toList();
    }

    /** Marks a cache root every name of which went through {@link DerivedName#caseApart}. */
    static final String CASE_APART_MARKER = ".case-apart";
    /** Where a sweep moves what it takes out of a root, to be deleted once the proxy listens. */
    static final String CASE_APART_TRASH = ".case-apart-trash";

    /**
     * The cache roots this proxy has not swept yet ({@link #holdUnsweptRoots}): every request under
     * one is relayed uncached, so nothing stored the old way is served, or written beside it, before
     * the sweep. A root whose sweep failed stays here until a later start sweeps it.
     */
    private static final Set<Path> unswept = ConcurrentHashMap.newKeySet();

    private static List<Path> cacheRoots() {
        return List.of(npmCacheDir(), mavenCacheDir(), gradleCacheDir());
    }

    /**
     * Holds every cache root not marked swept, until {@link #takeOutCaseFoldedLegacyEntries()}
     * sweeps it. Called before the proxy binds, while an older proxy may still be writing there.
     */
    static void holdUnsweptRoots() {
        for (var root : cacheRoots()) {
            if (!Files.exists(root.resolve(CASE_APART_MARKER))) unswept.add(root);
        }
    }

    /** Holds {@code root} unswept, for a test. */
    static void holdUnswept(Path root) {
        unswept.add(root);
    }

    /** {@code file}, or null while its cache root is held unswept. */
    private static Path unlessUnswept(Path file) {
        if (file == null) return null;
        for (var root : unswept) {
            if (file.startsWith(root)) return null;
        }
        return file;
    }

    /**
     * Takes out of each cache root, once, what was stored there before cached names went through
     * {@link DerivedName#caseApart} and could now be served under another name (#3225), and returns
     * the trash directories to delete. Runs once this proxy holds its ports, so no older proxy
     * writes there after it, and until it has swept a root that root's requests are relayed
     * uncached ({@link #holdUnsweptRoots}). It only moves entries aside, and {@link #deleteTrash}
     * deletes them afterwards. A root it could not sweep is not cached, and swept again at the next
     * start.
     */
    static List<Path> takeOutCaseFoldedLegacyEntries() {
        var trash = new ArrayList<Path>();
        for (var root : cacheRoots()) {
            var taken = sweep(root, null);
            if (taken != null) trash.add(taken);
        }
        return trash;
    }

    /**
     * Sweeps {@code root} and releases it to be cached again; returns its trash, or null. A root it
     * could not sweep is warned about and stays held.
     */
    static Path sweep(Path root, Boolean foldsCase) {
        try {
            var taken = takeOutCaseFoldedLegacyEntries(root, foldsCase);
            unswept.remove(root);
            return taken;
        } catch (IOException | RuntimeException e) {
            // A RuntimeException too: a listing's read error arrives as an UncheckedIOException, and
            // it must leave the root held, never stop the proxy from starting
            ProxyLog.warn("Could not take out cached files named before names kept case apart in " + root
                    + ": " + e.getMessage() + ". Its requests are not cached until a later start sweeps it.");
            return null;
        }
    }

    /**
     * Moves into {@code root}'s trash what a request could now be served wrongly from, then marks
     * the root; returns the trash, or null when there is none to delete. A root that is a link is
     * swept where it leads.
     * <ul>
     *   <li>On a disk that folds case, such as a Mac's, every entry: there {@code JSONStream/}
     *       answers for {@code jsonstream/}, and a lower-case entry may hold what was stored for
     *       the other case, its digest and ETag included, which a hit or an offline serve would
     *       trust. Nothing stored before tells the two apart, so all of it goes.
     *   <li>On a disk that tells case apart, only the entries whose name
     *       {@link DerivedName#caseApart} changes: no request reaches them any more.
     * </ul>
     */
    static Path takeOutCaseFoldedLegacyEntries(Path root) throws IOException {
        return takeOutCaseFoldedLegacyEntries(root, null);
    }

    /** As {@link #takeOutCaseFoldedLegacyEntries(Path)}, with {@code foldsCase} null to ask the disk. */
    static Path takeOutCaseFoldedLegacyEntries(Path root, Boolean foldsCase) throws IOException {
        if (!Files.exists(root)) {
            Files.createDirectories(root);
            HostFile.at(root.resolve(CASE_APART_MARKER)).durable().followingLinks().readable().createOnce(out -> {});
            return null;
        }
        var real = root.toRealPath();
        var trash = real.resolve(CASE_APART_TRASH);
        if (Files.exists(real.resolve(CASE_APART_MARKER))) return Files.exists(trash) ? trash : null;
        if (!Files.isDirectory(real)) throw new IOException(root + " is not a directory");
        var taken = new ArrayList<Path>();
        if (foldsCase != null ? foldsCase : foldsCase(real)) {
            var privateDir = real.resolve(PRIVATE_DIR);
            try (var entries = Files.list(real)) {
                entries.filter(entry -> !entry.equals(trash) && !entry.equals(privateDir)).forEach(taken::add);
            }
            // The private cache's key, and the owner-only directory that holds it, stay: the key is
            // already loaded, and only its partitions hold copies stored the old way
            if (Files.isDirectory(privateDir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                try (var entries = Files.list(privateDir)) {
                    entries.filter(entry -> Files.isDirectory(entry, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                            .forEach(taken::add);
                }
            }
        } else {
            Files.walkFileTree(real, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(real)) return FileVisitResult.CONTINUE;
                    if (dir.equals(trash)) return FileVisitResult.SKIP_SUBTREE;
                    if (keepsCaseApart(dir)) return FileVisitResult.CONTINUE;
                    taken.add(dir);
                    return FileVisitResult.SKIP_SUBTREE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!keepsCaseApart(file)) taken.add(file);
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        if (!taken.isEmpty()) {
            ProxyLog.info("Taking out " + taken.size() + " cached entries of " + root
                    + " stored before names kept case apart");
            Files.createDirectories(trash);
            // A batch of its own, so a sweep a crash cut short does not meet its own names when run again
            var batch = Files.createTempDirectory(trash, "sweep-");
            int n = 0;
            for (var entry : taken) {
                Files.move(entry, batch.resolve(Integer.toString(n++)));
            }
        }
        HostFile.at(real.resolve(CASE_APART_MARKER)).durable().notFollowingLinks().readable().createOnce(out -> {});
        return Files.exists(trash) ? trash : null;
    }

    /** Whether the disk {@code dir} is on finds a file by a name in another case, as a Mac's does by default. */
    static boolean foldsCase(Path dir) throws IOException {
        var probe = dir.resolve(".case-probe");
        HostFile.at(probe).remadeWhenLost().notFollowingLinks().readable().replace(out -> {});
        try {
            return Files.exists(dir.resolve(".CASE-PROBE"));
        } finally {
            HostFile.delete(probe).madeHere().ifPresent();
        }
    }

    /** Deletes what {@link #takeOutCaseFoldedLegacyEntries()} took out, off the event loop. */
    void deleteTrash(List<Path> trash) {
        if (trash.isEmpty()) return;
        vertx.executeBlocking(() -> {
            for (var dir : trash) HostFile.delete(dir).under(dir.getParent()).tree();
            return null;
        }, false).onFailure(err -> ProxyLog.warn("Failed to delete cached files taken out: " + err.getMessage()));
    }

    private static boolean keepsCaseApart(Path entry) {
        var name = entry.getFileName().toString();
        return DerivedName.caseApart(name).equals(name);
    }

    private void deleteUnverifiedLegacyCaches() {
        vertx.executeBlocking(() -> {
            for (var dir : Environment.unverifiedLegacyCacheDirs()) {
                if (Files.isDirectory(dir)) {
                    ProxyLog.info("Deleting cache stored without verification: " + dir);
                    HostFile.delete(dir).insideOwnDirectory().tree();
                }
            }
            return null;
        }, false).onFailure(err -> ProxyLog.warn("Failed to delete legacy cache: " + err.getMessage()));
    }

    // --- Maven helpers ---

    /**
     * Check whether a Maven repository path goes through the artifact cache.
     * Hits are confirmed with upstream (within {@link ArtifactCacheTiers}), so these
     * exclusions are not about content changing:
     * <ul>
     *   <li>{@code maven-metadata.xml}: confirming a hit costs the same round trip
     *       as fetching the file, so caching it gains nothing.</li>
     *   <li>SNAPSHOTs: Central and the Plugin Portal reject them, but a declared
     *       repository may serve them. Their content is replaced on every deploy, so
     *       sidecar confirmation would be unsound (see {@link Revalidation#SIDECAR}),
     *       offline serves would rarely be what a fetch returns, and confirming each
     *       one would cost what fetching it costs.</li>
     * </ul>
     */
    private static boolean isMavenCacheable(String path) {
        if (path.contains("..")) return false;
        if (path.endsWith("/")) return false;
        if (path.contains("maven-metadata.xml")) return false;
        if (path.contains("-SNAPSHOT")) return false;
        return true;
    }

    /**
     * Map a Maven repository URL path to the corresponding path in ~/.m2/repository, where
     * {@code prefix} is the path before the coordinates. Returns null if the path doesn't match.
     */
    static Path resolveM2Path(String prefix, String urlPath) {
        if (!urlPath.startsWith(prefix)) return null;
        var relativePath = urlPath.substring(prefix.length());
        if (relativePath.isEmpty() || relativePath.startsWith("/") || relativePath.contains("..")) return null;
        var root = m2Repository().normalize();
        var resolved = root.resolve(relativePath).normalize();
        return resolved.startsWith(root) && !resolved.equals(root) ? resolved : null;
    }

    /** Where a Maven repository URL path is cached, or null if it would land outside the domain's cache. */
    static Path mavenCacheFile(String domain, String urlPath) {
        return cacheFileUnder(mavenCacheDir(), domain, urlPath);
    }

    /**
     * Where a URL path of {@code domain} is cached under {@code root}, or null if it would land
     * outside the domain's directory. The path keeps case apart, so two group or artifact IDs that
     * differ only in case never share a file on a Mac (#3225).
     */
    private static Path cacheFileUnder(Path root, String domain, String urlPath) {
        var domainRoot = root.resolve(domain);
        var file = domainRoot.resolve(DerivedName.caseApart(urlPath.substring(1))).normalize();
        return file.startsWith(domainRoot) && !file.equals(domainRoot) ? unlessUnswept(file) : null;
    }

    static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return formatTenths(bytes, 1024L, " KB");
        if (bytes < 1024L * 1024 * 1024) return formatTenths(bytes, 1024L * 1024, " MB");
        return formatTenths(bytes, 1024L * 1024 * 1024, " GB");
    }

    private static String formatTenths(long bytes, long unit, String suffix) {
        long whole = bytes / unit;
        long rem = bytes % unit;
        long tenths = (rem * 10 + unit / 2) / unit;
        if (tenths == 10) {
            whole++;
            tenths = 0;
        }
        return whole + "." + tenths + suffix;
    }

}
