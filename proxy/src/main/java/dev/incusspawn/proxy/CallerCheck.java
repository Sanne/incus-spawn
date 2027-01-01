package dev.incusspawn.proxy;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.ServerWebSocketHandshake;

import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SNIHostName;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * What the names the proxy answers itself ({@code isx mcp}, host routes) share: identifying the
 * instance behind a request by address and per-start secret (on macOS, where the address names no
 * instance, by the secret alone, #1583), and refusing a request in plain text.
 */
final class CallerCheck {

    /**
     * How long a refused caller waits for a listing, on a timer of its own while one shared worker
     * job lists ({@link ListingWait}): the registry reports a listing that runs longer than this as
     * hung, so the two are one number (#1596).
     */
    static final long REFRESH_WAIT_MILLIS = InstanceRegistry.LISTING_HUNG_AFTER_MS;

    private CallerCheck() {}

    /**
     * Who sent {@code req}, by {@code identify} against {@code registry}'s snapshot, handed to
     * {@code then}; null when nobody passes. A refusal right after a start may come from a
     * snapshot that predates it, since a start rotates the secret without telling the proxy:
     * then one refresh, throttled by {@link InstanceRegistry#wantsMissRefresh}, and one more try.
     * Within the throttle's interval the caller is asked again once it has passed, from a listing
     * that started after the refusal, not refused: a branch signals the proxy just before it
     * starts the instance, so the snapshot is that young when the instance first calls, and it
     * predates the secret (#1800). Whatever {@code then} or that second try throws on that path
     * answers 502, as it would from the request handler. A listing that could not run at all
     * (Vert.x closing) leaves the second try to the snapshot the proxy has, so the caller is
     * most likely refused again.
     */
    static <T> void identify(Vertx vertx, ProxyClock clock, HttpServerRequest req, InstanceRegistry registry,
                             Function<InstanceRegistry, T> identify, Consumer<T> then) {
        identify(vertx, clock, registry, identify, then, e -> {
            // The name it was routed by: a Host whose port does not parse has no authority
            ProxyLog.warn("Request to " + domainOf(req) + " failed: " + e.getMessage());
            refuse(req, 502, "Internal proxy error");
        });
    }

    /**
     * As above, for any caller, a WebSocket handshake included: {@code failed} answers instead
     * of the 502. {@code clock} sets the timers of the wait, so a test moves past them (#3425).
     */
    static <T> void identify(Vertx vertx, ProxyClock clock, InstanceRegistry registry, Function<InstanceRegistry, T> identify,
                             Consumer<T> then, Consumer<RuntimeException> failed) {
        var caller = identify.apply(registry);
        if (caller != null) {
            then.accept(caller);
            return;
        }
        // The caller's secret is older than its call: a listing that starts from now has it
        var wanted = registry.nextListing();
        var wait = registry.missRefreshDelayMillis();
        if (wait == 0) {
            refreshAndRetry(vertx, clock, registry, identify, then, failed, wanted);
            return;
        }
        // Each refused request waits once, and a listing is still taken at most once an interval:
        // one that started after the refusal meanwhile is the answer
        clock.setListingWait(vertx, wait, id -> {
            T again;
            try {
                again = identify.apply(registry);
            } catch (RuntimeException e) {
                failed.accept(e);
                return;
            }
            if (again != null || registry.listedFrom(wanted)) answer(then, failed, again);
            else refreshAndRetry(vertx, clock, registry, identify, then, failed, wanted);
        });
    }

    private static <T> void refreshAndRetry(Vertx vertx, ProxyClock clock, InstanceRegistry registry, Function<InstanceRegistry, T> identify,
                                            Consumer<T> then, Consumer<RuntimeException> failed, long wanted) {
        // Not refresh(): the request path schedules one for the same miss, which may be listing
        // already, and from before the start that rotated the secret. Shared, so a burst of refused
        // callers while Incus hangs holds one worker, not one each
        ListingWait.from(vertx, clock, registry, wanted, REFRESH_WAIT_MILLIS).onComplete(ignored -> {
            T again;
            try {
                again = identify.apply(registry);
            } catch (Throwable e) {
                // An Error too, as when this try ran in a blocking job: the request is still answered
                failed.accept(e instanceof RuntimeException r ? r : new IllegalStateException(e));
                return;
            }
            answer(then, failed, again);
        });
    }

    /** {@code then} told {@code caller}, off the handler: what it throws goes to {@code failed}. */
    private static <T> void answer(Consumer<T> then, Consumer<RuntimeException> failed, T caller) {
        try {
            then.accept(caller);
        } catch (RuntimeException e) {
            failed.accept(e);
        }
    }

    /**
     * Why {@code req} is refused with a 400 for naming its host or its secret more than once, or
     * null: the secret checked must be the only one the request carries, and the {@code Host} the
     * one the route was chosen by.
     */
    static String repeatedHeader(HttpServerRequest req) {
        if (req.headers().getAll("Host").size() > 1) return "more than one Host header";
        var secrets = req.headers().getAll(InstanceSecret.HEADER);
        if (secrets.size() > 1 || (secrets.size() == 1 && secrets.getFirst().indexOf(',') >= 0)) {
            return "more than one " + InstanceSecret.HEADER + " header";
        }
        return null;
    }

    /**
     * Why {@code identify} named nobody, for the 403 of a call to {@code what}: the address is no
     * instance, unless the secret alone may identify (#1583); otherwise the secret is wrong.
     */
    static String unidentified(InstanceRegistry registry, String address, boolean bySecretAlone, String what) {
        if (!bySecretAlone && registry.lookup(address) == null) return "the proxy serves " + what + " only to isx instances, and this request did not come from one";
        return "this request did not carry the instance's current secret: send the contents of the file $"
                + InstanceSecret.FILE_ENV_VAR + " names, as the " + InstanceSecret.HEADER + " header";
    }

    /** Answer {@code req} with {@code status} and a plain-text line, reading and dropping any body. */
    static void refuse(HttpServerRequest req, int status, String message) {
        req.resume();
        var resp = req.response();
        if (resp.ended() || resp.closed()) return;
        try {
            resp.setStatusCode(status).putHeader("Content-Type", "text/plain; charset=utf-8").end(message + "\n");
        } catch (IllegalStateException ignored) {
            // the client went away meanwhile
        }
    }

    // One reading of the two names a connection gives, for every route that claims by either:
    // two copies of it could drift apart, and a mismatch is what lets a route be reached by the other name

    /** The name {@code req}'s {@code Host} gives, as {@link #hostName} reads it, or null. */
    static String hostOf(HttpServerRequest req) {
        return hostName(req.authority() == null ? null : req.authority().host());
    }

    /** The TLS name {@code req}'s connection asked for, as {@link #hostName} reads it, or null. */
    static String sniOf(HttpServerRequest req) {
        return hostName(rawSni(req));
    }

    /**
     * The name a request is routed by: its {@code Host} before any port, read as text, so a port
     * Vert.x cannot parse still leaves the name, else its TLS name; as {@link #hostName} reads it.
     */
    static String domainOf(HttpServerRequest req) {
        var host = req.getHeader("Host");
        if (host == null) return sniOf(req);
        var colon = host.indexOf(':');
        return hostName(colon > 0 ? host.substring(0, colon) : host);
    }

    /** As above, for a WebSocket handshake. */
    static String hostOf(ServerWebSocketHandshake ws) {
        return hostName(ws.authority() == null ? null : ws.authority().host());
    }

    /** As above, for a WebSocket handshake. */
    static String sniOf(ServerWebSocketHandshake ws) {
        return hostName(rawSni(ws));
    }

    /**
     * The TLS name {@code req}'s connection asked for, as the client sent it, or null. Shape checks
     * (ChatGPT's, Google's) compare it unchanged, so a name spelled another way is refused there.
     */
    static String rawSni(HttpServerRequest req) {
        var connection = req.connection();
        return connection == null ? null : connection.indicatedServerName();
    }

    /** As above, for a WebSocket handshake. */
    static String rawSni(ServerWebSocketHandshake ws) {
        if (!(ws.sslSession() instanceof ExtendedSSLSession session)) return null;
        for (var name : session.getRequestedServerNames()) {
            if (name instanceof SNIHostName host) return host.getAsciiName();
        }
        return null;
    }

    /**
     * Whether a request's {@code target} names a host other than {@code domain}, the one it is
     * routed by. In absolute form ({@code GET https://host/path}) a server takes the host from the
     * target and ignores {@code Host}, as Google does, so relayed as written such a request
     * reaches a host the proxy never judged. A target in no form a client sends a server counts too.
     */
    static boolean targetsAnotherHost(String target, String domain) {
        if (target.startsWith("/") || target.equals("*")) return false;
        var scheme = target.indexOf("://");
        if (scheme < 0 || !(target.regionMatches(true, 0, "https", 0, scheme) || target.regionMatches(true, 0, "http", 0, scheme))) {
            return true;
        }
        var end = scheme + 3;
        while (end < target.length() && "/?#".indexOf(target.charAt(end)) < 0) end++;
        // Compared whole but for the port, so user info (host:443@other) is no way past it
        var authority = target.substring(scheme + 3, end);
        if (authority.endsWith(":443")) authority = authority.substring(0, authority.length() - 4);
        return !domain.equals(hostName(authority));
    }

    /**
     * {@code name} as every route matches it: lowercased, less its trailing dots, or null when
     * nothing is left. DNS reads {@code CHATGPT.COM} and {@code chatgpt.com.} as {@code chatgpt.com},
     * and a resolver may read {@code chatgpt.com..} so too, so a name spelled any of these ways must
     * reach the same route, never be relayed as another host.
     */
    static String hostName(String name) {
        if (name == null) return null;
        var end = name.length();
        while (end > 0 && name.charAt(end - 1) == '.') end--;
        return end == 0 ? null : name.substring(0, end).toLowerCase(Locale.ROOT);
    }
}
