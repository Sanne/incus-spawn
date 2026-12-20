package dev.incusspawn.tailscale;

import java.net.InetAddress;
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
     * Tailscale.app's bundled CLI or the standalone app's loopback LocalAPI, none yet for Homebrew's.
     */
    static TailscaleClient forHost() {
        if (dev.incusspawn.Platform.isMacOS()) return forMac(AppStoreCliClient.APP, StandaloneApp.DIR);
        return LocalApiClient.linux();
    }

    /** The client for a Mac whose Tailscale.app would be {@code app}, the standalone one naming its LocalAPI in {@code dir}. */
    static TailscaleClient forMac(java.nio.file.Path app, java.nio.file.Path dir) {
        if (AppStoreCliClient.isAppStoreBuild(app)) return new AppStoreCliClient(AppStoreCliClient.cliOf(app), AppStoreCliClient.QUICK, AppStoreCliClient.ISSUE);
        if (StandaloneApp.isInstalled(app, dir)) return StandaloneApp.client(dir);
        return Unsupported.INSTANCE;
    }

    /** A platform isx cannot read Tailscale on yet: every question is unavailable. */
    final class Unsupported implements TailscaleClient {
        static final Unsupported INSTANCE = new Unsupported();

        private Unsupported() {}

        private static TailscaleUnavailable unavailable() {
            return new TailscaleUnavailable(TailscaleUnavailable.Reason.UNSUPPORTED_PLATFORM, null);
        }

        @Override public TailscaleStatus status() throws TailscaleUnavailable { throw unavailable(); }
        @Override public Optional<TailscaleCaller> whois(InetAddress address) throws TailscaleUnavailable { throw unavailable(); }
        @Override public CertState certState(String domain) throws TailscaleUnavailable { throw unavailable(); }
        @Override public TailscaleCertificate certificate(String domain) throws TailscaleUnavailable { throw unavailable(); }
    }
}
