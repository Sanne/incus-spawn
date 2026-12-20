package dev.incusspawn.command;

import dev.incusspawn.command.DoctorCommand.Finding;
import dev.incusspawn.command.DoctorCommand.Status;
import dev.incusspawn.config.RexConfig;
import dev.incusspawn.incus.CidrUtils;
import dev.incusspawn.proxy.InstanceRegistry.RexTarget;
import dev.incusspawn.tailscale.TailscaleCaller;
import dev.incusspawn.tailscale.TailscaleCertificate;
import dev.incusspawn.tailscale.TailscaleClient;
import dev.incusspawn.tailscale.TailscaleInstall;
import dev.incusspawn.tailscale.TailscaleStatus;
import dev.incusspawn.tailscale.TailscaleUnavailable;
import dev.incusspawn.tailscale.TailscaleUnavailable.Reason;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** isx doctor's check of the host's Tailscale for Rex (#3423): it reads, and never asks for the certificate. */
class DoctorRexTailscaleTest {

    private static final String NAME = "host.tail1234.ts.net";
    private static final RexConfig AUTO = RexConfig.DEFAULT;
    private static final RexConfig ON = new RexConfig(RexConfig.Tailscale.ON, null);
    private static final RexConfig OFF = new RexConfig(RexConfig.Tailscale.OFF, null);
    private static final List<RexTarget> ONE_REX = List.of(new RexTarget("rex-1", "10.1.2.5", true));
    private static final Optional<CidrUtils.Cidr> SUBNET = Optional.of(CidrUtils.parseCidr("10.1.2.0/24"));

    private static final java.util.function.Supplier<TailscaleInstall.Kind> NOTHING_INSTALLED = () -> TailscaleInstall.Kind.NONE;

    private static TailscaleStatus status(boolean running, long owner, boolean tagged, boolean https) {
        return new TailscaleStatus(running, List.of(InetAddress.ofLiteral("100.101.102.103")), NAME, "nSELF", 11,
                owner, "owner@example.com", tagged, https ? List.of(NAME) : List.of());
    }

    private static final TailscaleStatus READY = status(true, 42, false, true);

    /** A host's Tailscale whose certificate must never be asked for. */
    private record Fake(TailscaleStatus host, TailscaleUnavailable failure, CertAccess access, CertState state)
            implements TailscaleClient {
        Fake(TailscaleStatus host, CertAccess access, CertState state) { this(host, null, access, state); }

        static Fake failing(Reason reason) {
            return new Fake(null, new TailscaleUnavailable(reason, null), CertAccess.ALLOWED, CertState.CACHED);
        }

        @Override public TailscaleStatus status() throws TailscaleUnavailable {
            if (failure != null) throw failure;
            return host;
        }
        @Override public Optional<TailscaleCaller> whois(InetAddress address) { throw new AssertionError("doctor asks no whois"); }
        @Override public CertAccess certAccess() { return access; }
        @Override public CertState certState(String domain) {
            assertEquals(NAME, domain);
            return state;
        }
        @Override public TailscaleCertificate certificate(String domain) {
            throw new AssertionError("doctor must never ask for the certificate, which creates one");
        }
    }

    private static List<Finding> check(RexConfig rex, TailscaleClient client) {
        return RexTailscaleCheck.findings(rex, false, client, ONE_REX, SUBNET, NOTHING_INSTALLED);
    }

    private static Finding only(List<Finding> findings) {
        assertEquals(1, findings.size(), findings.toString());
        assertEquals(RexTailscaleCheck.LABEL, findings.getFirst().label());
        return findings.getFirst();
    }

    @Test
    void readyWithACachedCertificateNamesTheHost() {
        var f = only(check(AUTO, new Fake(READY, TailscaleClient.CertAccess.ALLOWED, TailscaleClient.CertState.CACHED)));
        assertEquals(Status.OK, f.status());
        assertTrue(f.detail().contains(NAME), f.detail());
        assertTrue(f.detail().contains("already there"), f.detail());
    }

    @Test
    void readyWithoutACertificateSaysTheFirstUseCreatesOneAndPublishesTheName() {
        var f = only(check(AUTO, new Fake(READY, TailscaleClient.CertAccess.ALLOWED, TailscaleClient.CertState.MISSING)));
        assertEquals(Status.OK, f.status());
        assertTrue(f.detail().contains("creates its certificate"), f.detail());
        assertTrue(f.detail().contains("certificate transparency"), f.detail());
    }

    @Test
    void aTailscaledThatCannotSayIsNotTakenForOneWithACertificate() {
        var f = only(check(AUTO, new Fake(READY, TailscaleClient.CertAccess.ALLOWED, TailscaleClient.CertState.UNKNOWN)));
        assertTrue(f.detail().contains("does not say"), f.detail());
    }

    @Test
    void permissionIsNotClaimedWhereIsxCannotTell() {
        var f = only(check(AUTO, new Fake(READY, TailscaleClient.CertAccess.UNKNOWN, TailscaleClient.CertState.CACHED)));
        assertEquals(Status.NOTE, f.status());
        assertTrue(f.detail().contains("cannot tell"), f.detail());
    }

    @Test
    void eachReasonIsNamedWithItsFix() {
        record Case(TailscaleClient client, String why, String fix) {}
        var cases = List.of(
                new Case(new Fake(status(false, 42, false, true), TailscaleClient.CertAccess.ALLOWED, TailscaleClient.CertState.CACHED),
                        "not running", "tailscale up"),
                new Case(new Fake(status(true, 0, true, true), TailscaleClient.CertAccess.ALLOWED, TailscaleClient.CertState.CACHED),
                        "belongs to no user", "without tags"),
                new Case(new Fake(status(true, 42, false, false), TailscaleClient.CertAccess.ALLOWED, TailscaleClient.CertState.CACHED),
                        "HTTPS certificates are turned off", "HTTPS Certificates"),
                new Case(new Fake(READY, TailscaleClient.CertAccess.NOT_OPERATOR, TailscaleClient.CertState.CACHED),
                        "may not read", "sudo tailscale set --operator=$USER"),
                new Case(new Fake(READY, TailscaleClient.CertAccess.ADMINISTRATORS_ONLY, TailscaleClient.CertState.CACHED),
                        "administrators", "administers this Mac"),
                new Case(Fake.failing(Reason.UNREACHABLE), "did not answer", "tailscaled"),
                new Case(new Fake(null, new TailscaleUnavailable(Reason.FAILED, "status answered 500 boom"),
                        TailscaleClient.CertAccess.ALLOWED, TailscaleClient.CertState.CACHED), "status answered 500 boom", "tailscaled"));
        for (var c : cases) {
            var auto = only(check(AUTO, c.client()));
            assertEquals(Status.NOTE, auto.status(), "auto is on only where it is set up: " + auto);
            assertTrue(auto.detail().contains(c.why()), auto.detail());
            assertTrue(auto.remediation().description().contains(c.fix()), auto.remediation().description());
            var on = only(check(ON, c.client()));
            assertEquals(Status.WARN, on.status(), "true promised the bridge: " + on);
        }
    }

    @Test
    void notInstalledIsSaidOnlyUnderTrue() {
        assertEquals(List.of(), check(AUTO, Fake.failing(Reason.NOT_INSTALLED)));
        var f = only(check(ON, Fake.failing(Reason.NOT_INSTALLED)));
        assertEquals(Status.WARN, f.status());
        assertTrue(f.remediation().description().contains("rex.tailscale: false"), f.remediation().description());
    }

    @Test
    void silentWhenOffOrWithoutARexInstanceUnderAuto() {
        var never = new TailscaleClient() {
            @Override public TailscaleStatus status() { throw new AssertionError("Tailscale is not asked"); }
            @Override public Optional<TailscaleCaller> whois(InetAddress a) { throw new AssertionError(); }
            @Override public CertState certState(String d) { throw new AssertionError(); }
            @Override public TailscaleCertificate certificate(String d) { throw new AssertionError(); }
        };
        assertEquals(List.of(), RexTailscaleCheck.findings(OFF, false, never, ONE_REX, SUBNET, NOTHING_INSTALLED));
        assertEquals(List.of(), RexTailscaleCheck.findings(AUTO, false, never, List.of(), SUBNET, NOTHING_INSTALLED));
        assertEquals(List.of(), RexTailscaleCheck.findings(AUTO, false, never, null, SUBNET, NOTHING_INSTALLED), "a listing that failed");
    }

    @Test
    void trueSpeaksWithoutAnyRexInstance() {
        var f = RexTailscaleCheck.findings(ON, false,
                new Fake(READY, TailscaleClient.CertAccess.ALLOWED, TailscaleClient.CertState.CACHED), List.of(), SUBNET, NOTHING_INSTALLED);
        assertEquals(Status.OK, only(f).status());
    }

    @Test
    void onAMacTheOperatorIsNotTheOnlyOneWhoMayReadIt() {
        var f = RexTailscaleCheck.findings(AUTO, true,
                new Fake(READY, TailscaleClient.CertAccess.NOT_OPERATOR, TailscaleClient.CertState.CACHED), ONE_REX, SUBNET, NOTHING_INSTALLED);
        assertEquals(Status.NOTE, only(f).status());
        assertTrue(f.getFirst().detail().contains("cannot tell"), f.getFirst().detail());
    }

    @Test
    void aPortRangeSmallerThanTheSubnetNamesWhatItNeedsAndWhoGetsNoPort() {
        var rex = new RexConfig(RexConfig.Tailscale.AUTO, new RexConfig.PortRange(41000, 41009));
        var instances = List.of(new RexTarget("near", "10.1.2.5", true), new RexTarget("far", "10.1.2.200", true));
        var findings = RexTailscaleCheck.findings(rex, false,
                new Fake(READY, TailscaleClient.CertAccess.ALLOWED, TailscaleClient.CertState.CACHED), instances, SUBNET, NOTHING_INSTALLED);
        assertEquals(2, findings.size(), findings.toString());
        var ports = findings.get(1);
        assertEquals(RexTailscaleCheck.PORTS_LABEL, ports.label());
        assertEquals(Status.WARN, ports.status());
        assertTrue(ports.detail().contains("41000-41009") && ports.detail().contains("needs 255"), ports.detail());
        assertTrue(ports.detail().contains("far") && !ports.detail().contains("near"), ports.detail());
        assertTrue(ports.remediation().description().contains("255"), ports.remediation().description());
    }

    @Test
    void theDefaultRangeCoversABridgeSubnetUpToASlash22() {
        var findings = RexTailscaleCheck.findings(AUTO, false,
                new Fake(READY, TailscaleClient.CertAccess.ALLOWED, TailscaleClient.CertState.CACHED), ONE_REX,
                Optional.of(CidrUtils.parseCidr("10.1.0.0/22")), NOTHING_INSTALLED);
        assertEquals(1, findings.size(), findings.toString());
    }

    @Test
    void anInstanceBuiltWithoutTheRelayIsNamed() {
        var instances = List.of(new RexTarget("old", "10.1.2.5", false), new RexTarget("new", "10.1.2.6", true));
        var findings = RexTailscaleCheck.findings(AUTO, false,
                new Fake(READY, TailscaleClient.CertAccess.ALLOWED, TailscaleClient.CertState.CACHED), instances, SUBNET, NOTHING_INSTALLED);
        var relay = findings.stream().filter(f -> f.label().equals(RexTailscaleCheck.RELAY_LABEL)).findFirst().orElseThrow();
        assertTrue(relay.detail().contains("old") && !relay.detail().contains("new"), relay.detail());
        assertTrue(relay.detail().contains("socat"), relay.detail());
    }

    @Test
    void anInstalledTailscaleThatIsNotRunningIsNeverTakenForAMissingOne() {
        // tailscaled's unit removes its socket when it stops; the standalone app names no port until it starts
        record Case(TailscaleInstall.Kind kind, boolean macOS, String why, String fix) {}
        for (var c : List.of(
                new Case(TailscaleInstall.Kind.DAEMON, false, "tailscaled is not running", "sudo systemctl enable --now tailscaled"),
                new Case(TailscaleInstall.Kind.MAC_APP, true, "the Tailscale app is not running", "Open the Tailscale app"),
                new Case(TailscaleInstall.Kind.HOMEBREW, true, "Homebrew's tailscaled is not running", "brew services start tailscale"))) {
            for (var rex : List.of(AUTO, ON)) {
                var f = only(RexTailscaleCheck.findings(rex, c.macOS(), Fake.failing(Reason.NOT_INSTALLED), ONE_REX, SUBNET, c::kind));
                assertEquals(rex == ON ? Status.WARN : Status.NOTE, f.status(), f.toString());
                assertTrue(f.detail().contains(c.why()), f.detail());
                assertFalse(f.detail().contains("not installed"), f.detail());
                assertTrue(f.remediation().description().contains(c.fix()), f.remediation().description());
                assertFalse(f.remediation().description().contains("Install"), f.remediation().description());
            }
        }
    }

    @Test
    void whatIsInstalledIsAskedOnlyWhenTheClientFindsNoTailscale() {
        RexTailscaleCheck.findings(AUTO, false, new Fake(READY, TailscaleClient.CertAccess.ALLOWED, TailscaleClient.CertState.CACHED),
                ONE_REX, SUBNET, () -> { throw new AssertionError("Tailscale answered, so its files are not read"); });
    }

    @Test
    void underAutoTheInstanceFindingsAreNotesWhileNoBridgeRuns() {
        // Tailscale stopped or HTTPS off: no bridge runs under auto, so its instances are no problem yet
        var rex = new RexConfig(RexConfig.Tailscale.AUTO, new RexConfig.PortRange(41000, 41009));
        var instances = List.of(new RexTarget("old", "10.1.2.200", false));
        var stopped = new Fake(status(false, 42, false, true), TailscaleClient.CertAccess.ALLOWED, TailscaleClient.CertState.CACHED);
        var httpsOff = new Fake(status(true, 42, false, false), TailscaleClient.CertAccess.ALLOWED, TailscaleClient.CertState.CACHED);
        for (var client : List.<TailscaleClient>of(stopped, httpsOff, Fake.failing(Reason.UNREACHABLE))) {
            var findings = RexTailscaleCheck.findings(rex, false, client, instances, SUBNET, NOTHING_INSTALLED);
            assertEquals(3, findings.size(), findings.toString());
            assertTrue(findings.stream().allMatch(f -> f.status() == Status.NOTE), findings.toString());
        }
        var installedStopped = RexTailscaleCheck.findings(rex, false, Fake.failing(Reason.NOT_INSTALLED), instances, SUBNET,
                () -> TailscaleInstall.Kind.DAEMON);
        assertTrue(installedStopped.stream().allMatch(f -> f.status() == Status.NOTE), installedStopped.toString());

        // true promised the bridge, so the same findings are warnings
        var on = new RexConfig(RexConfig.Tailscale.ON, rex.portRange());
        var promised = RexTailscaleCheck.findings(on, false, stopped, instances, SUBNET, NOTHING_INSTALLED);
        assertTrue(promised.stream().allMatch(f -> f.status() == Status.WARN), promised.toString());
        // and under auto once Tailscale is ready, the bridge runs and leaves them unserved
        var ready = RexTailscaleCheck.findings(rex, false,
                new Fake(READY, TailscaleClient.CertAccess.UNKNOWN, TailscaleClient.CertState.CACHED), instances, SUBNET, NOTHING_INSTALLED);
        assertEquals(List.of(Status.NOTE, Status.WARN, Status.WARN), ready.stream().map(Finding::status).toList(),
                "a readiness isx cannot confirm still lets the bridge run: " + ready);
    }
}
