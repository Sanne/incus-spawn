package dev.incusspawn.tailscale;

import java.net.InetAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * What isx asks of the host's Tailscale: this computer's own node, who owns a calling address,
 * and the certificate for the node's name (design/proxy.md "The host's Tailscale").
 *
 * <p>No instance ever holds Tailscale state: the host's node and its one certificate serve them
 * all. Every failure is a {@link TailscaleUnavailable}, which admits nobody.
 */
public interface TailscaleClient {

    /** This computer's node: whether it runs, its addresses and name, who owns it. */
    TailscaleStatus status() throws TailscaleUnavailable;

    /**
     * The node behind {@code address}, or empty when Tailscale knows no node there.
     */
    Optional<TailscaleCaller> whois(InetAddress address) throws TailscaleUnavailable;

    /**
     * What tailscaled has cached for {@code domain}, read without fetching or issuing one.
     * A tailscaled too old to say answers {@link CertState#UNKNOWN}.
     */
    CertState certState(String domain) throws TailscaleUnavailable;

    /**
     * The certificate and key for {@code domain}, kept in memory alone. Tailscale issues one when
     * none is cached, which publishes the name to certificate transparency logs.
     */
    TailscaleCertificate certificate(String domain) throws TailscaleUnavailable;

    /**
     * Whether isx may read the certificate, learned without asking for it: asking creates one where
     * the host has none, which publishes the host's name (design/doctor.md "Doctor reads the
     * host's Tailscale, and only reads it"). A client that cannot tell answers {@link CertAccess#UNKNOWN}.
     */
    default CertAccess certAccess() throws TailscaleUnavailable {
        return CertAccess.UNKNOWN;
    }

    /** Whether this user may read the certificate, as far as isx can tell without asking for it. */
    enum CertAccess {
        /** This process runs as root, or as the user {@code tailscale set --operator} named. */
        ALLOWED,
        /** At tailscaled's socket, this user is neither root nor Tailscale's operator. */
        NOT_OPERATOR,
        /** The standalone macOS app gave this user its read-only token, which gets no certificate. */
        ADMINISTRATORS_ONLY,
        /** isx cannot tell without asking for the certificate. */
        UNKNOWN
    }

    /** What tailscaled holds for a name before isx asks it for the certificate. */
    enum CertState {
        /** A valid certificate is cached: asking for it publishes nothing new. */
        CACHED,
        /** A certificate was issued before and has expired: renewing it publishes nothing new. */
        EXPIRED,
        /** None was ever issued: asking for one publishes the name. */
        MISSING,
        /** This tailscaled cannot say, since it predates the read-only {@code cert-status}. */
        UNKNOWN
    }

    /**
     * Whether {@code caller} may reach an instance through the host's node: only when the host
     * names one, fail closed (design/proxy.md "The host's Tailscale").
     *
     * <p>Any failure to ask, an address Tailscale does not know, or a status that names no owner
     * admits nobody.
     */
    default boolean admits(TailscaleStatus host, InetAddress caller) {
        try {
            return whois(caller).map(node -> Admission.admits(host, node)).orElse(false);
        } catch (TailscaleUnavailable | RuntimeException e) {
            return false;
        }
    }

    /**
     * The client for this host: the LocalAPI socket on Linux; on macOS, the App Store
     * Tailscale.app's bundled CLI, the standalone app's loopback LocalAPI, or else Homebrew's
     * tailscaled at its socket.
     */
    static TailscaleClient forHost() {
        if (dev.incusspawn.Platform.isMacOS()) {
            return forMac(AppStoreCliClient.APP, StandaloneApp.DIR, LocalApiClient.HOMEBREW_SOCKETS);
        }
        return LocalApiClient.linux();
    }

    /**
     * The client for a Mac whose Tailscale.app would be {@code app}, the standalone one naming its
     * LocalAPI in {@code dir}, and Homebrew's tailscaled at the first of {@code sockets} when no app
     * is installed or the standalone one cannot be reached, as Tailscale's own CLI finds them. All but
     * the App Store build are looked for again before each request, so a long-running proxy follows
     * a move between the standalone app and Homebrew.
     */
    static TailscaleClient forMac(Path app, Path dir, List<Path> sockets) {
        if (AppStoreCliClient.isAppStoreBuild(app)) return new AppStoreCliClient(AppStoreCliClient.cliOf(app), AppStoreCliClient.QUICK, AppStoreCliClient.ISSUE);
        return StandaloneApp.client(app, dir, sockets);
    }
}
