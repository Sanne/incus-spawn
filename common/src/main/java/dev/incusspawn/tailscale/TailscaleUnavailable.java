package dev.incusspawn.tailscale;

import java.io.IOException;

/**
 * Why isx could not get what it asked of the host's Tailscale. Every reason admits nobody and
 * opens no listener; the reason is what {@code rex.tailscale: true} and {@code isx doctor} name.
 */
public final class TailscaleUnavailable extends IOException {

    /** What a person could change, in the order a check meets them. */
    public enum Reason {
        /** isx has no client yet for this platform, or for this Tailscale install on it. */
        UNSUPPORTED_PLATFORM("isx does not read Tailscale on this platform yet"),
        /** No LocalAPI socket, port or bundled CLI: Tailscale is not installed, or its daemon never ran. */
        NOT_INSTALLED("Tailscale is not installed on this computer"),
        /** The socket or the CLI is there, but Tailscale did not answer through it. */
        UNREACHABLE("Tailscale did not answer"),
        /** The daemon answered, but the node is not running on a tailnet (stopped, logged out). */
        STOPPED("Tailscale is not running"),
        /** The host's node is tagged or has no user, so no caller can be its owner. */
        NOT_OWNED("this computer's Tailscale node belongs to no user (it is tagged)"),
        /** The tailnet has HTTPS certificates turned off, so none can be issued for this name. */
        HTTPS_DISABLED("HTTPS certificates are turned off for this tailnet"),
        /** Tailscale refused the certificate: on Linux only root and Tailscale's operator may read one. */
        NO_CERT_PERMISSION("isx may not read this computer's Tailscale certificate"),
        /** Anything else: a refused request, an answer isx could not read. */
        FAILED("Tailscale did not give isx what it asked for");

        private final String why;

        Reason(String why) { this.why = why; }

        /** The reason in a person's words, for a report or {@code isx doctor}. */
        public String why() { return why; }
    }

    private final Reason reason;

    public TailscaleUnavailable(Reason reason, String detail) {
        super(detail == null || detail.isBlank() ? reason.why() : reason.why() + ": " + detail);
        this.reason = reason;
    }

    public TailscaleUnavailable(Reason reason, String detail, Throwable cause) {
        this(reason, detail);
        initCause(cause);
    }

    public Reason reason() { return reason; }
}
