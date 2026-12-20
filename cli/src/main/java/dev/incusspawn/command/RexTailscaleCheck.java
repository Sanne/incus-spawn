package dev.incusspawn.command;

import dev.incusspawn.command.DoctorCommand.Finding;
import dev.incusspawn.command.DoctorCommand.Remediation;
import dev.incusspawn.command.DoctorCommand.Status;
import dev.incusspawn.config.RexConfig;
import dev.incusspawn.incus.CidrUtils;
import dev.incusspawn.proxy.InstanceRegistry.RexTarget;
import dev.incusspawn.tailscale.TailscaleClient;
import dev.incusspawn.tailscale.TailscaleInstall;
import dev.incusspawn.tailscale.TailscaleClient.CertAccess;
import dev.incusspawn.tailscale.TailscaleClient.CertState;
import dev.incusspawn.tailscale.TailscaleStatus;
import dev.incusspawn.tailscale.TailscaleUnavailable;
import dev.incusspawn.tailscale.TailscaleUnavailable.Reason;
import dev.incusspawn.util.OutputFormat;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * {@code isx doctor}'s check of whether the host's Tailscale is ready to serve each {@code rex}
 * instance's Rex (#3423, design/doctor.md "Doctor reads the host's Tailscale, and only reads it").
 *
 * <p>It only reads: the status, whether isx may read the certificate as far as that can be learned
 * without asking for it, and {@code cert-status}. It never asks for the certificate, since that
 * creates one where the host has none and publishes the host's name.
 *
 * <p>It speaks when Tailscale is installed and some instance has the {@code rex} tool, or when
 * {@code rex.tailscale} is {@code true}. A reason the bridge is not up is a warning under
 * {@code true} and a note under {@code auto}, which is on only where everything is set up.
 */
final class RexTailscaleCheck {

    static final String LABEL = "Rex over Tailscale";
    static final String PORTS_LABEL = "Rex over Tailscale ports";
    static final String RELAY_LABEL = "Rex over Tailscale relay";

    private RexTailscaleCheck() {}

    /**
     * The findings, or none.
     *
     * @param rex       {@code rex:} in config.yaml
     * @param macOS     whether this host is a Mac, which changes the fixes
     * @param tailscale the host's Tailscale
     * @param instances every instance the bridge would serve while it runs, or null when the
     *                  listing could not be read
     * @param subnet    the bridge's subnet, or empty when it could not be read
     * @param installed what of Tailscale is installed, asked only when its client finds none
     */
    static List<Finding> findings(RexConfig rex, boolean macOS, TailscaleClient tailscale,
                                  List<RexTarget> instances, Optional<CidrUtils.Cidr> subnet,
                                  Supplier<TailscaleInstall.Kind> installed) {
        if (rex.tailscale() == RexConfig.Tailscale.OFF) return List.of();
        var on = rex.tailscale() == RexConfig.Tailscale.ON;
        var known = instances == null ? List.<RexTarget>of() : instances;
        if (!on && known.isEmpty()) return List.of();

        var findings = new ArrayList<Finding>();
        TailscaleStatus status;
        try {
            status = tailscale.status();
        } catch (TailscaleUnavailable e) {
            if (e.reason() == Reason.NOT_INSTALLED) {
                // No socket or port is also what an installed Tailscale that is not running leaves
                var kind = installed.get();
                if (kind == TailscaleInstall.Kind.NONE) {
                    if (!on) return List.of();
                    findings.add(notReady(on, e.getMessage(), fix(e.reason(), macOS)));
                } else {
                    findings.add(notRunning(on, kind));
                }
                findings.addAll(instanceFindings(rex, known, subnet, on));
                return findings;
            }
            findings.add(notReady(on, e.getMessage(), fix(e.reason(), macOS)));
            findings.addAll(instanceFindings(rex, known, subnet, on));
            return findings;
        } catch (RuntimeException e) {
            findings.add(notReady(on, Reason.FAILED.why() + ": " + e.getMessage(), fix(Reason.FAILED, macOS)));
            findings.addAll(instanceFindings(rex, known, subnet, on));
            return findings;
        }
        var readiness = readiness(on, macOS, tailscale, status);
        findings.add(readiness.finding());
        findings.addAll(instanceFindings(rex, known, subnet, on || readiness.bridgeRuns()));
        return findings;
    }

    /**
     * The one finding on the host's Tailscale itself, and whether the bridge would run: when it is
     * ready, or may be where isx cannot tell whether it may read the certificate.
     */
    private record Readiness(Finding finding, boolean bridgeRuns) {
        static Readiness notUp(Finding finding) { return new Readiness(finding, false); }
    }

    private static Readiness readiness(boolean on, boolean macOS, TailscaleClient tailscale, TailscaleStatus status) {
        // The same order of reasons as TailscaleBridgeSetup.prepare, the start's own check
        if (!status.running() || status.addresses().isEmpty()) return Readiness.notUp(notReady(on, Reason.STOPPED, macOS));
        if (!status.ownedByUser()) return Readiness.notUp(notReady(on, Reason.NOT_OWNED, macOS));
        if (!status.httpsEnabled()) return Readiness.notUp(notReady(on, Reason.HTTPS_DISABLED, macOS));

        CertAccess access;
        try {
            access = tailscale.certAccess();
        } catch (TailscaleUnavailable | RuntimeException e) {
            access = CertAccess.UNKNOWN;
        }
        // At Homebrew's socket on a Mac, its administrators may read the certificate too
        if (access == CertAccess.NOT_OPERATOR && macOS) access = CertAccess.UNKNOWN;
        switch (access) {
            case NOT_OPERATOR -> {
                return Readiness.notUp(notReady(on, Reason.NO_CERT_PERMISSION.why() + " (this user is neither root nor Tailscale's operator)",
                        "Run: sudo tailscale set --operator=$USER"));
            }
            case ADMINISTRATORS_ONLY -> {
                return Readiness.notUp(notReady(on, Reason.NO_CERT_PERMISSION.why() + " (the Tailscale app gives it only to this Mac's administrators)",
                        "Run isx as a user who administers this Mac: the app offers no setting that gives the certificate to another user"));
            }
            case ALLOWED, UNKNOWN -> { }
        }

        var name = OutputFormat.oneLine(status.dnsName());
        CertState state;
        try {
            state = tailscale.certState(status.dnsName());
        } catch (TailscaleUnavailable | RuntimeException e) {
            state = CertState.UNKNOWN;
        }
        var certificate = switch (state) {
            case CACHED -> "its certificate is already there";
            case EXPIRED -> "its expired certificate is renewed when the first rex instance is served";
            case MISSING -> "the first rex instance served creates its certificate, which publishes " + name
                    + " to public certificate transparency logs";
            case UNKNOWN -> "Tailscale does not say whether it holds a certificate; if it holds none, the first rex"
                    + " instance served creates one, which publishes " + name + " to public certificate transparency logs";
        };
        if (access == CertAccess.UNKNOWN) {
            return new Readiness(Finding.note(LABEL, "(at " + name + ", if isx may read its certificate: isx cannot tell without"
                    + " asking for it, and asking creates one where there is none; " + certificate + ")"), true);
        }
        return new Readiness(Finding.ok(LABEL, "(ready at " + name + "; " + certificate + ")"), true);
    }

    /**
     * The bridge's port range against the subnet, and instances built without the relay: warnings
     * where the bridge would run ({@code warn}), notes under {@code auto} where it will not.
     */
    private static List<Finding> instanceFindings(RexConfig rex, List<RexTarget> instances, Optional<CidrUtils.Cidr> subnet,
                                                  boolean warn) {
        var level = warn ? Status.WARN : Status.NOTE;
        var findings = new ArrayList<Finding>();
        subnet.ifPresent(cidr -> {
            var range = rex.ports();
            var needed = RexConfig.PortRange.neededFor(cidr);
            if (range.size() >= needed) return;
            var outside = instances.stream()
                    .filter(i -> inSubnet(i.address(), cidr) && dev.incusspawn.tailscale.RexBridgeState.port(range, cidr, i.address()).isEmpty())
                    .map(RexTarget::instanceName).toList();
            var subnetText = CidrUtils.longToIp(cidr.network()) + "/" + cidr.prefixLen();
            findings.add(new Finding(level, PORTS_LABEL, "(rex.tailscale-port-range " + range + " holds " + range.size()
                            + " ports, and the bridge's subnet " + subnetText + " needs " + needed
                            + ", so an instance at an address past port " + range.last() + " gets no port"
                            + (outside.isEmpty() ? "" : ": " + String.join(", ", outside)) + ")",
                    new Remediation("Set rex.tailscale-port-range in config.yaml to a range of at least " + needed + " ports",
                            false, null)));
        });
        var unrelayed = instances.stream().filter(i -> !i.relays()).map(RexTarget::instanceName).toList();
        if (!unrelayed.isEmpty()) {
            findings.add(new Finding(level, RELAY_LABEL, "(" + String.join(", ", unrelayed)
                            + (unrelayed.size() == 1 ? " was" : " were")
                            + " built before isx's rex tool installed socat, so the bridge does not serve "
                            + (unrelayed.size() == 1 ? "it" : "them") + ")",
                    new Remediation("Rebuild the template, then branch a new instance from it: an instance keeps the build it was branched from",
                            false, null)));
        }
        return findings;
    }

    private static boolean inSubnet(String address, CidrUtils.Cidr subnet) {
        try {
            return CidrUtils.isInSubnet(address, subnet);
        } catch (IllegalArgumentException notIpv4) {
            return false;
        }
    }

    /** Tailscale is installed, but nothing of it answers. */
    private static Finding notRunning(boolean on, TailscaleInstall.Kind kind) {
        return switch (kind) {
            case DAEMON -> notReady(on, "Tailscale is installed, but tailscaled is not running",
                    "Start it: sudo systemctl enable --now tailscaled");
            case MAC_APP -> notReady(on, "Tailscale is installed, but the Tailscale app is not running",
                    "Open the Tailscale app");
            case HOMEBREW -> notReady(on, "Tailscale is installed, but Homebrew's tailscaled is not running",
                    "Start it: sudo brew services start tailscale");
            case NONE -> throw new IllegalArgumentException("Tailscale is not installed");
        };
    }

    private static Finding notReady(boolean on, Reason reason, boolean macOS) {
        return notReady(on, reason.why(), fix(reason, macOS));
    }

    /** A warning under {@code true}, which promised the bridge; a note under {@code auto}. */
    private static Finding notReady(boolean on, String why, String fix) {
        var detail = "(not ready: " + OutputFormat.oneLine(why) + ")";
        var remediation = new Remediation(fix, false, null);
        return on ? Finding.warn(LABEL, detail, remediation) : new Finding(Status.NOTE, LABEL, detail, remediation);
    }

    /** What a person does about {@code reason}. */
    static String fix(Reason reason, boolean macOS) {
        return switch (reason) {
            case NOT_INSTALLED -> "Install Tailscale, or set rex.tailscale: false in config.yaml";
            case UNREACHABLE, FAILED -> macOS ? "Check that Tailscale runs: open the Tailscale app"
                    : "Check that tailscaled runs: systemctl status tailscaled";
            case STOPPED -> macOS ? "Connect from the Tailscale app" : "Run: sudo tailscale up";
            case NOT_OWNED -> "Sign this computer in to Tailscale as a user, without tags:"
                    + " the bridge admits only the devices of the user who owns this computer's node";
            case HTTPS_DISABLED -> "The tailnet's admin turns on HTTPS Certificates on the DNS page of Tailscale's admin console";
            case NO_CERT_PERMISSION -> macOS ? "Run isx as a user who administers this Mac"
                    : "Run: sudo tailscale set --operator=$USER";
        };
    }
}
