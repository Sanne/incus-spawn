package dev.incusspawn.tailscale;

import dev.incusspawn.config.RexConfig;
import dev.incusspawn.tailscale.TailscaleClient.CertState;
import dev.incusspawn.tailscale.TailscaleUnavailable.Reason;

import java.util.Optional;

/**
 * Whether the host's Tailscale can carry the Rex bridge, and the certificate it serves with
 * (design/proxy.md "The host's Tailscale").
 *
 * <p>{@code auto} uses what the person already set up and creates no precondition itself: it is
 * on only where Tailscale runs, a user owns the host's node, the tailnet has HTTPS turned on and
 * isx may read the certificate. Turning HTTPS on in the tailnet is where publishing machine names
 * to certificate transparency logs is accepted, so {@code auto} asks for the certificate there,
 * which creates it when the host has none. {@code cert-status} tells a certificate the host
 * already had from one created now, so a person is told only when a name was published.
 */
public final class TailscaleBridgeSetup {

    private TailscaleBridgeSetup() {}

    /** What {@link #prepare} found. */
    public sealed interface Outcome {}

    /** {@code rex.tailscale: false}: nothing was asked of Tailscale. */
    public record Off() implements Outcome {}

    /**
     * The bridge cannot run here.
     *
     * @param reason why
     * @param report whether a start says so: only under {@code true}, since {@code auto} is silent
     */
    public record Unavailable(Reason reason, String detail, boolean report) implements Outcome {}

    /**
     * The bridge can run.
     *
     * @param published the name this call published to certificate transparency logs by creating
     *                  its certificate, or empty when the host already had one
     */
    public record Ready(TailscaleStatus status, TailscaleCertificate certificate,
                        Optional<String> published) implements Outcome {}

    /** Reads the host's Tailscale for {@code mode}, and gets the certificate when it can. */
    public static Outcome prepare(RexConfig.Tailscale mode, TailscaleClient client) {
        if (mode == RexConfig.Tailscale.OFF) return new Off();
        var report = mode == RexConfig.Tailscale.ON;
        TailscaleStatus status;
        try {
            status = client.status();
        } catch (TailscaleUnavailable e) {
            return new Unavailable(e.reason(), e.getMessage(), report);
        }
        if (!status.running() || status.addresses().isEmpty()) return unavailable(Reason.STOPPED, report);
        if (!status.ownedByUser()) return unavailable(Reason.NOT_OWNED, report);
        // Without HTTPS on the tailnet no certificate can be issued, so none is asked for.
        if (!status.httpsEnabled()) return unavailable(Reason.HTTPS_DISABLED, report);

        var domain = status.dnsName();
        CertState before;
        try {
            before = client.certState(domain);
        } catch (TailscaleUnavailable e) {
            before = CertState.UNKNOWN; // isx cannot tell, so it says a name may have been published
        }
        TailscaleCertificate certificate;
        try {
            certificate = client.certificate(domain);
        } catch (TailscaleUnavailable e) {
            return new Unavailable(e.reason(), e.getMessage(), report);
        }
        var published = before == CertState.MISSING || before == CertState.UNKNOWN
                ? Optional.of(domain) : Optional.<String>empty();
        return new Ready(status, certificate, published);
    }

    private static Unavailable unavailable(Reason reason, boolean report) {
        return new Unavailable(reason, reason.why(), report);
    }
}
