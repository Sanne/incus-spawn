package dev.incusspawn.config;

import dev.incusspawn.proxy.ProxyConfig;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * {@code maven-repositories:} in config.yaml (#2312): Maven repositories, beyond the four isx
 * caches itself, whose artifacts the proxy caches, each with what the proxy cannot find out about
 * it by itself. {@link #WELL_KNOWN} are cached the same way unless an entry names their host.
 *
 * <pre>
 * maven-repositories:
 *   - url: https://repo.clojars.org/
 *     access: public
 *     confirm: sidecar              # or checksum-header, or etag-sha1
 *     replaces-releases: false
 *     fresh: 2h                     # optional, 0 by default
 *     max-stale: 7d                 # optional, 0 by default
 *   - url: https://nexus.example.com/repository/releases/
 *     access: private
 *     credentials: nexus            # the config namespace whose credential the proxy injects there
 *     confirm: etag-sha1            # Nexus 3 sends the SHA-1 as its ETag, not as X-Checksum-SHA1
 *     replaces-releases: false
 * </pre>
 *
 * <p>Host config only: a template, and above all a project-local definition, cannot add one, since
 * a cached repository decides what every other instance on the host is served. Kept as the raw YAML
 * value, so a mistyped section never fails the whole config.yaml, which would leave the proxy with
 * no credentials: an entry that does not pass every check is dropped with a warning naming it.
 * Every field that could loosen a protection is required, and the defaults only go the cautious
 * way: an entry with no sound confirmation is refused, never cached on hope.
 */
public final class MavenRepositories {

    /** How a cached copy is confirmed with upstream, as {@code confirm:} names it. */
    public enum Confirm {
        /** The {@code X-Checksum-SHA1} the server computes, sent with the artifact (Central, Artifactory). */
        CHECKSUM_HEADER("checksum-header"),
        /** The artifact's SHA-1 as its strong, quoted {@code ETag} (Nexus 3, #2336). */
        ETAG_SHA1("etag-sha1"),
        /** The {@code .sha1} sidecar, uploaded apart from the artifact. */
        SIDECAR("sidecar");

        private final String key;

        Confirm(String key) {
            this.key = key;
        }

        /** As written in config.yaml. */
        public String key() {
            return key;
        }

        /** Confirmed by a value the server sends with the artifact itself, never by a sidecar. */
        public boolean byServer() {
            return this != SIDECAR;
        }
    }

    /**
     * One declared repository.
     *
     * @param domain           the host, lower case
     * @param pathPrefix       the path before the Maven coordinates, starting and ending with {@code /}
     * @param confirm          how a copy is confirmed: by a checksum the server sends with the artifact, or by its sidecar
     * @param replacesReleases the bytes at a release path may be replaced, so a copy is confirmed before every serve
     * @param fresh            served with no check for this long after a confirmation
     * @param maxStale         until then, served at once and confirmed again in the background
     * @param credentials      the config namespace whose credential the proxy injects, or null for a public repository
     * @param wellKnown        one of {@link #WELL_KNOWN}, which isx caches unless config.yaml declares its host
     */
    public record Entry(String domain, String pathPrefix, Confirm confirm, boolean replacesReleases,
                        Duration fresh, Duration maxStale, String credentials, boolean wellKnown) {

        public Entry(String domain, String pathPrefix, Confirm confirm, boolean replacesReleases,
                     Duration fresh, Duration maxStale, String credentials) {
            this(domain, pathPrefix, confirm, replacesReleases, fresh, maxStale, credentials, false);
        }

        public boolean isPrivate() {
            return credentials != null;
        }

        public String url() {
            return "https://" + domain + pathPrefix;
        }
    }

    /** Until a confirmation is trusted for longer, every hit is confirmed with upstream first. */
    public static final Duration DEFAULT_FRESH = Duration.ZERO;
    public static final Duration DEFAULT_MAX_STALE = Duration.ZERO;

    /**
     * Well-known public repositories the proxy caches as if config.yaml declared them (#3152), so
     * a team's builds against them are cached without every member declaring them. Each publishes
     * an artifact and its {@code .sha1} together and never replaces a release, as checked against
     * each one's answers, so each is confirmed by its sidecar, with the cautious tiers of a declared
     * entry. A host config.yaml declares any repository on takes over from these: the user's
     * entries for it are the only ones kept, so a user can change how one is cached. Why these and
     * not others: design/proxy.md "Well-known repositories are declared by isx".
     */
    public static final List<Entry> WELL_KNOWN = List.of(
            // Google's Maven repository, where Gradle's google() points; maven.google.com only redirects here
            wellKnown("dl.google.com", "/dl/android/maven2/"),
            wellKnown("maven.repository.redhat.com", "/ga/"),
            wellKnown("maven.repository.redhat.com", "/earlyaccess/all/"),
            wellKnown("build.shibboleth.net", "/maven/releases/"),
            wellKnown("packages.confluent.io", "/maven/"),
            wellKnown("maven.artifacts.atlassian.com", "/"),
            wellKnown("repo.spring.io", "/milestone/"));

    private static Entry wellKnown(String domain, String pathPrefix) {
        return new Entry(domain, pathPrefix, Confirm.SIDECAR, false, DEFAULT_FRESH, DEFAULT_MAX_STALE, null, true);
    }

    private static final Set<String> KEYS = Set.of("url", "access", "credentials", "confirm",
            "replaces-releases", "fresh", "max-stale");
    // A host name: labels of letters, digits and hyphens, at least two of them
    private static final Pattern HOST = Pattern.compile("(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]");
    // A mirror's host may also be one label (nas): the last label starts with a letter, so no address passes
    private static final Pattern MIRROR_HOST = Pattern.compile("(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)*[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?");
    // A path of plain segments, so the prefix means one thing to the proxy and to the repository
    private static final Pattern PREFIX = Pattern.compile("/(?:[A-Za-z0-9._~-]+/)*");
    private static final Pattern NAMESPACE = Pattern.compile("[a-z][a-z0-9_-]*");

    private static final MavenRepositories NONE = new MavenRepositories(null);

    private final Object raw;

    private MavenRepositories(Object raw) {
        this.raw = raw;
    }

    /** The section as written, null when config.yaml has none. */
    static MavenRepositories of(Object raw) {
        return raw == null ? NONE : new MavenRepositories(raw);
    }

    /**
     * The entries that pass every check, in the order written; each one refused is named through
     * {@code warn} with the reason. {@code taken} are the domains the proxy intercepts for something
     * else, which an entry may not claim.
     */
    public List<Entry> entries(Set<String> taken, Consumer<String> warn) {
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> list)) {
            warn.accept("Ignoring maven-repositories: in config.yaml (expected a list of repositories,"
                    + " each with url:, access:, confirm: and replaces-releases:)");
            return List.of();
        }
        var entries = new ArrayList<Entry>();
        var seen = new HashSet<String>();
        for (int i = 0; i < list.size(); i++) {
            var item = list.get(i);
            var label = "maven-repositories[" + i + "]";
            if (item instanceof Map<?, ?> map && map.get("url") instanceof String url) label += " (" + url + ")";
            try {
                var entry = entry(item, taken);
                if (!seen.add(entry.url())) throw new Refused("it is listed more than once");
                entries.add(entry);
            } catch (Refused e) {
                warn.accept("Ignoring " + label + " in config.yaml: " + e.getMessage());
            }
        }
        return List.copyOf(entries);
    }

    /**
     * The repositories the proxy caches beside its built-in four: {@link #entries}, then each of
     * {@link #WELL_KNOWN} on a host that no entry kept names and that {@code taken} does not hold.
     */
    public List<Entry> cached(Set<String> taken, Consumer<String> warn) {
        var declared = entries(taken, warn);
        var hosts = new HashSet<String>();
        declared.forEach(e -> hosts.add(e.domain()));
        var all = new ArrayList<>(declared);
        for (var entry : WELL_KNOWN) {
            if (!hosts.contains(entry.domain()) && !taken.contains(entry.domain())) all.add(entry);
        }
        return List.copyOf(all);
    }

    /** The domains of the entries config.yaml declares that pass every check, without {@link #WELL_KNOWN}. */
    public Set<String> declaredDomains(Set<String> taken) {
        var domains = new LinkedHashSet<String>();
        entries(taken, warning -> {}).forEach(e -> domains.add(e.domain()));
        return Set.copyOf(domains);
    }

    /** The domains of the repositories {@link #cached}: the proxy intercepts them. */
    public Set<String> domains(Set<String> taken) {
        var domains = new LinkedHashSet<String>();
        cached(taken, warning -> {}).forEach(e -> domains.add(e.domain()));
        return Set.copyOf(domains);
    }

    /** The domains no entry may claim: every one the proxy intercepts by itself. */
    public static Set<String> builtInTaken() {
        var taken = new HashSet<>(ProxyConfig.builtinInterceptedDomains());
        taken.add(ExposedHostPorts.HOST_NAME);
        return Set.copyOf(taken);
    }

    static final class Refused extends Exception {
        Refused(String reason) {
            super(reason, null, false, false);
        }
    }

    private static Entry entry(Object item, Set<String> taken) throws Refused {
        if (!(item instanceof Map<?, ?> map)) throw new Refused("expected a mapping with url:, access:, confirm: and replaces-releases:");
        for (var key : map.keySet()) {
            if (!KEYS.contains(String.valueOf(key))) throw new Refused(MappedDefinition.unknownKey(key, KEYS, ""));
        }
        var url = repositoryUrl(required(map, "url"), "url");
        var host = url.host();
        if (taken.contains(host)) throw new Refused(host + " is already intercepted by isx for something else");
        var prefix = url.pathPrefix();

        var access = required(map, "access");
        String credentials;
        switch (access) {
            case "public" -> {
                if (map.containsKey("credentials")) throw new Refused("credentials: is for access: private");
                credentials = null;
            }
            case "private" -> {
                credentials = required(map, "credentials");
                if (!NAMESPACE.matcher(credentials).matches()) throw new Refused("credentials: must name a config namespace, such as nexus");
            }
            default -> throw new Refused("access: must be public or private");
        }

        var confirmKey = required(map, "confirm");
        var confirm = Arrays.stream(Confirm.values()).filter(c -> c.key().equals(confirmKey)).findFirst()
                .orElseThrow(() -> new Refused("confirm: must be checksum-header, etag-sha1 or sidecar"));
        var replaces = map.get("replaces-releases");
        if (!(replaces instanceof Boolean replacesReleases)) throw new Refused("replaces-releases: must be true or false");
        if (!confirm.byServer() && replacesReleases) {
            throw new Refused("a repository that replaces releases has no sound confirmation by sidecar,"
                    + " since a sidecar is uploaded apart from its artifact; it needs confirm: checksum-header or etag-sha1");
        }
        if (!confirm.byServer() && credentials != null) {
            throw new Refused("a private repository needs confirm: checksum-header or etag-sha1: only a request for the"
                    + " artifact itself shows that its credential may still read it");
        }

        var fresh = duration(map, "fresh", DEFAULT_FRESH);
        var maxStale = duration(map, "max-stale", DEFAULT_MAX_STALE);
        if ((replacesReleases || credentials != null) && (!fresh.isZero() || !maxStale.isZero())) {
            throw new Refused("a copy from a repository that " + (credentials != null ? "is private" : "replaces releases")
                    + " is confirmed before every serve, so fresh: and max-stale: must be 0 or left out");
        }
        return new Entry(host, prefix, confirm, replacesReleases, fresh, maxStale, credentials);
    }

    /**
     * A repository's URL, cut into the host, lower case, the port, and the path prefix, starting and
     * ending with {@code /}, and whether it is reached over TLS. Only a mirror's port may be other
     * than 443, and only a mirror may be plain http (#3188).
     */
    public record Url(String host, int port, String pathPrefix, boolean tls) {
        public Url(String host, int port, String pathPrefix) {
            this(host, port, pathPrefix, true);
        }

        public Url(String host, String pathPrefix) {
            this(host, 443, pathPrefix);
        }

        /** The host, with the port when it is not its scheme's own: what {@code Host} says, and how a mirror is told apart. */
        public String authority() {
            return dev.incusspawn.util.Authority.of(host, port, tls);
        }

        @Override
        public String toString() {
            return (tls ? "https://" : "http://") + authority() + pathPrefix;
        }
    }

    /**
     * {@code url}, written under {@code key}, checked as a repository URL the proxy can intercept
     * and hold one meaning for: https on port 443, a domain name outside {@code .internal}, and a
     * path of plain segments, so the prefix means one thing to the proxy and to the repository.
     */
    static Url repositoryUrl(String url, String key) throws Refused {
        return url(url, key, false);
    }

    /**
     * {@code url}, written under {@code key}, checked as a mirror's (#2681): as a repository's, but on
     * any port and under a host name of one label too, since the proxy never intercepts a mirror's
     * host, it only asks it. Still a name, never an address. It may be plain http too (#3188), on
     * the person's word that nobody on the path to it is hostile: over http, the mirror's
     * {@code .sha1} comes over the same unauthenticated connection as its artifact, so the first
     * build to fetch one trusts that path until the repository confirms the copy at its next use.
     */
    static Url mirrorUrl(String url, String key) throws Refused {
        return url(url, key, true);
    }

    private static Url url(String url, String key, boolean mirror) throws Refused {
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            throw new Refused(key + " is not a URL");
        }
        var tls = "https".equals(uri.getScheme());
        if (!tls && !(mirror && "http".equals(uri.getScheme()))) {
            throw new Refused(key + (mirror ? " must be https:// or http://"
                    : " must be https://, the only scheme the proxy intercepts"));
        }
        if (uri.getRawUserInfo() != null) throw new Refused(key + " must not hold a user or password"
                + (key.equals("url") ? ": name a credentials: namespace instead" : ""));
        var port = uri.getPort() == -1 ? (tls ? 443 : 80) : uri.getPort();
        if (mirror ? port < 1 || port > 65535 : port != 443) {
            throw new Refused(mirror ? key + " must use a port from 1 to 65535" : key + " must use port 443, the only one the proxy intercepts");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) throw new Refused(key + " must not have a query or a fragment");
        var host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!(mirror ? MIRROR_HOST : HOST).matcher(host).matches()) {
            throw new Refused(key + " must name a host by its " + (mirror ? "name" : "domain name") + ", not an address");
        }
        if (host.equals("internal") || host.endsWith(".internal")) throw new Refused("names under .internal are isx's own");
        var prefix = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        if (!prefix.endsWith("/")) prefix += "/";
        if (!PREFIX.matcher(prefix).matches()) throw new Refused("the " + key + "'s path must be plain segments (no '.', '..', '%' or empty segment)");
        for (var segment : prefix.split("/")) {
            if (segment.equals(".") || segment.equals("..")) throw new Refused("the " + key + "'s path must not hold '.' or '..'");
        }
        return new Url(host, port, prefix, tls);
    }

    static String required(Map<?, ?> map, String key) throws Refused {
        var value = map.get(key);
        if (value == null) throw new Refused(key + ": is required");
        if (!(value instanceof String s) || s.isBlank()) throw new Refused(key + ": must be a string");
        return s.strip();
    }

    private static Duration duration(Map<?, ?> map, String key, Duration fallback) throws Refused {
        var value = map.get(key);
        if (value == null) return fallback;
        var parsed = value instanceof String || value instanceof Number
                ? ArtifactCacheConfig.parseDuration(String.valueOf(value)) : null;
        if (parsed == null) throw new Refused(key + ": '" + value + "' is not a duration (expected e.g. 30m, 2h, 7d or 0)");
        return parsed;
    }
}
