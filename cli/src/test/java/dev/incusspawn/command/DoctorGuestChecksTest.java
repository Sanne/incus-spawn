package dev.incusspawn.command;

import dev.incusspawn.incus.FakeIncusDaemon;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Root in a running instance can block what {@code isx doctor} runs there: a check that never
 * ends is killed at its limit and reported, so one guest cannot hold the whole report.
 */
class DoctorGuestChecksTest {

    /** Far above the cap and the kill's grace, far below the limits isx gives these checks. */
    private static final Duration HELD = Duration.ofSeconds(30);

    @Test
    void aDnsCheckThatNeverEndsIsKilledAndReported() {
        var daemon = new FakeIncusDaemon().container("box", Map.of()).execHangs("getent hosts");

        var findings = assertTimeoutPreemptively(HELD, () -> DoctorCommand.checkSingleInstance(
                daemon.clientWithBoundedExecsCappedAt(Duration.ofMillis(300)), "box", "10.166.11.1"));

        assertEquals(1, daemon.killedExecs(), "the guest's command is killed, never left running");
        var dns = findings.stream().filter(f -> f.label().equals("box: DNS interception")).toList();
        assertEquals(1, dns.size(), findings::toString);
        assertEquals(DoctorCommand.Status.WARN, dns.getFirst().status());
        assertEquals("(did not finish within " + DoctorCommand.DNS_CHECK_LIMIT.toSeconds() + " s)", dns.getFirst().detail());
    }

    @Test
    void aTlsCheckThatNeverEndsIsKilledAndReported() {
        // curl's own --max-time is the guest's to honour: root there can replace curl
        var daemon = new FakeIncusDaemon().container("box", Map.of()).execHangs("curl");

        var findings = assertTimeoutPreemptively(HELD, () -> DoctorCommand.checkSingleInstance(
                daemon.clientWithBoundedExecsCappedAt(Duration.ofMillis(300)), "box", "10.166.11.1"));

        assertEquals(1, daemon.killedExecs(), "the guest's command is killed, never left running");
        var tls = findings.stream().filter(f -> f.label().equals("box: TLS proxy handshake")).toList();
        assertEquals(1, tls.size(), findings::toString);
        assertEquals("(did not finish within " + DoctorCommand.TLS_CHECK_LIMIT.toSeconds() + " s)", tls.getFirst().detail());
    }

    /** The whole line is compared, as the shell's repair does: an address the gateway's is only a prefix of is another one. */
    @Test
    void onlyANameserverThatIsTheGatewayPointsToIt() {
        assertEquals(DoctorCommand.Status.OK, resolvConfFinding("search lan\nnameserver 10.1.2.1\n").status());
        var wrong = resolvConfFinding("nameserver 10.1.2.10\n");
        assertEquals(DoctorCommand.Status.WARN, wrong.status(), wrong::toString);
        assertEquals("does not point to gateway 10.1.2.1", wrong.detail());
    }

    private static DoctorCommand.Finding resolvConfFinding(String resolvConf) {
        var daemon = new FakeIncusDaemon().container("box", Map.of()).execOutput("/etc/resolv.conf", resolvConf);
        return DoctorCommand.checkSingleInstance(daemon.client(), "box", "10.1.2.1").stream()
                .filter(f -> f.label().equals("box: resolv.conf")).findFirst().orElseThrow();
    }

    /**
     * What the guest answered is listed on the finding's own line, since a second line would read as
     * another finding, while the finding itself, which {@code --format=json} prints, keeps it as given.
     */
    @Test
    void aGuestsAnswerOfSeveralLinesStaysOnItsFinding() {
        var daemon = new FakeIncusDaemon().container("box", Map.of())
                .execOutput("getent hosts", "10.0.0.1\n\u2713 box: TLS proxy handshake successful\n");

        var dns = DoctorCommand.checkSingleInstance(daemon.client(), "box", "10.166.11.1").stream()
                .filter(f -> f.label().equals("box: DNS interception")).toList();

        assertEquals(1, dns.size(), dns::toString);
        assertEquals(1, DoctorCommand.formatFindings(dns).lines().count(), dns::toString);
        assertTrue(dns.getFirst().detail().contains("10.0.0.1\n\u2713 box: TLS"), dns::toString);
    }
}
