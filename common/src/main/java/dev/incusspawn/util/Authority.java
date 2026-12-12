package dev.incusspawn.util;

/**
 * A host and its port as {@code Host} names them: the port only when it is not the scheme's own,
 * 443 for https and 80 for plain http. The one formula behind a mirror's name, the proxy's
 * {@code Host} on a redirect or to a mirror and its 429 tally, so two servers on one host are told
 * apart the same way everywhere (#2681, #3188).
 */
public final class Authority {

    private Authority() {}

    /** {@code host} over https, with {@code :port} when the port is neither 443 nor unset (negative). */
    public static String of(String host, int port) {
        return of(host, port, true);
    }

    /** {@code host} over https when {@code tls}, else plain http, with {@code :port} when the port is neither that scheme's own nor unset. */
    public static String of(String host, int port, boolean tls) {
        return port == (tls ? 443 : 80) || port < 0 ? host : host + ":" + port;
    }
}
