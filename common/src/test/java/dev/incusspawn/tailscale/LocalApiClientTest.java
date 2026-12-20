package dev.incusspawn.tailscale;

import dev.incusspawn.tailscale.TailscaleClient.CertState;
import dev.incusspawn.tailscale.TailscaleUnavailable.Reason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Optional;

import static dev.incusspawn.tailscale.TailscaleFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class LocalApiClientTest {

    @TempDir
    Path dir;

    private static final String STATUS = "/localapi/v0/status?peers=false";
    private static final InetAddress PHONE = InetAddress.ofLiteral("100.64.0.2");
    private static final String WHOIS_PHONE = "/localapi/v0/whois?addr=100.64.0.2";

    private FakeLocalApi api() throws Exception {
        return new FakeLocalApi(dir.resolve("tailscaled.sock"));
    }

    @Test
    void statusHoldsBothAddressFamiliesTheNameAndTheOwner() throws Exception {
        try (var api = api().answer(STATUS, 200, status())) {
            var status = api.client().status();
            assertTrue(status.running());
            assertEquals(List.of(InetAddress.ofLiteral("100.101.102.103")), status.ipv4());
            assertEquals(List.of(InetAddress.ofLiteral("fd7a:115c:a1e0::1")), status.ipv6());
            assertEquals(HOST, status.dnsName(), "the trailing dot is dropped");
            assertEquals(OWNER, status.ownerUserId());
            assertEquals("owner@example.com", status.ownerLogin());
            assertTrue(status.ownedByUser());
            assertTrue(status.httpsEnabled());
        }
    }

    @Test
    void aChunkedAnswerIsRead() throws Exception {
        try (var api = api().answerChunked(STATUS, 200, status())) {
            assertEquals(HOST, api.client().status().dnsName());
        }
    }

    @Test
    void theOwnersOtherDeviceIsAdmitted() throws Exception {
        try (var api = api().answer(STATUS, 200, status())
                .answer(WHOIS_PHONE, 200, whois("nPHONE", 12, OWNER, 0, null))) {
            var client = api.client();
            assertTrue(client.admits(client.status(), PHONE));
        }
    }

    @Test
    void anotherUserIsRefused() throws Exception {
        assertRefused(status(), whois("nOTHER", 13, 77, 0, null));
    }

    @Test
    void aTaggedCallerIsRefused() throws Exception {
        assertRefused(status(), whois("nSERVER", 14, OWNER, 0, "tag:server"));
    }

    @Test
    void aNodeSharedInIsRefused() throws Exception {
        assertRefused(status(), whois("nSHARED", 15, OWNER, 99, null));
    }

    @Test
    void theHostsOwnNodeIsRefused() throws Exception {
        // Any local process, of any local user, reaches the host's address as this node.
        assertRefused(status(), whois("nSELF", 11, OWNER, 0, null));
    }

    @Test
    void aTaggedHostAdmitsNobody() throws Exception {
        assertRefused(status("Running", OWNER, "tag:server", true), whois("nPHONE", 12, OWNER, 0, null));
    }

    @Test
    void anOwnerlessHostAdmitsNobody() throws Exception {
        assertRefused(status("Running", 0, null, true), whois("nPHONE", 12, 0, 0, null));
    }

    @Test
    void aStoppedHostAdmitsNobody() throws Exception {
        assertRefused(status("Stopped", OWNER, null, true), whois("nPHONE", 12, OWNER, 0, null));
    }

    @Test
    void anUnknownAddressIsRefused() throws Exception {
        try (var api = api().answer(STATUS, 200, status())) {
            var client = api.client();
            assertEquals(Optional.empty(), client.whois(PHONE), "tailscaled answers 404 for an address it does not know");
            assertFalse(client.admits(client.status(), PHONE));
        }
    }

    @Test
    void anUnreachableTailscaledAdmitsNobody() throws Exception {
        TailscaleStatus status;
        TailscaleClient client;
        try (var api = api().answer(STATUS, 200, status())) {
            client = api.client();
            status = client.status();
        }
        Files.deleteIfExists(dir.resolve("tailscaled.sock"));
        assertFalse(client.admits(status, PHONE));
    }

    @Test
    void anIPv6CallerIsAskedAbout() throws Exception {
        try (var api = api().answer(STATUS, 200, status())
                .answer("/localapi/v0/whois?addr=fd7a%3A115c%3Aa1e0%3A0%3A0%3A0%3A0%3A2", 200, whois("nPHONE", 12, OWNER, 0, null))) {
            var client = api.client();
            assertTrue(client.admits(client.status(), InetAddress.ofLiteral("fd7a:115c:a1e0::2")));
        }
    }

    @Test
    void noSocketIsNotInstalled() {
        var client = new LocalApiClient(List.of(), Duration.ofSeconds(1), Duration.ofSeconds(1));
        assertEquals(Reason.NOT_INSTALLED, assertThrows(TailscaleUnavailable.class, client::status).reason());
    }

    @Test
    void aSocketNobodyListensOnIsUnreachable() throws Exception {
        var socket = Files.createFile(dir.resolve("tailscaled.sock"));
        var client = new LocalApiClient(List.of(socket), Duration.ofSeconds(1), Duration.ofSeconds(1));
        assertEquals(Reason.UNREACHABLE, assertThrows(TailscaleUnavailable.class, client::status).reason());
    }

    @Test
    void certStateReadsCertStatus() throws Exception {
        var path = "/localapi/v0/cert-status/" + HOST;
        try (var api = api().answer(path, 200, "{\"Valid\":true,\"NotAfter\":\"2027-03-01T00:00:00Z\"}\n")) {
            assertEquals(CertState.CACHED, api.client().certState(HOST));
        }
        Files.delete(dir.resolve("tailscaled.sock"));
        try (var api = api().answer(path, 200, "{\"Error\":\"cert not found\",\"Missing\":true}\n")) {
            assertEquals(CertState.MISSING, api.client().certState(HOST));
        }
        Files.delete(dir.resolve("tailscaled.sock"));
        try (var api = api().answer(path, 200, "{\"Error\":\"expired\",\"Expired\":true}\n")) {
            assertEquals(CertState.EXPIRED, api.client().certState(HOST));
        }
        Files.delete(dir.resolve("tailscaled.sock"));
        try (var api = api()) {
            assertEquals(CertState.UNKNOWN, api.client().certState(HOST), "an older tailscaled answers 404");
        }
    }

    @Test
    void aCertificateIsReadIntoMemory() throws Exception {
        try (var api = api().answer("/localapi/v0/cert/" + HOST + "?type=pair", 200, pemPair())) {
            var certificate = api.client().certificate(HOST);
            assertEquals("EC", certificate.key().getAlgorithm());
            assertTrue(certificate.leaf().getSubjectX500Principal().getName().contains(HOST));
            assertFalse(certificate.toString().contains("PRIVATE"));
        }
    }

    @Test
    void aRefusedCertificateIsNoPermission() throws Exception {
        try (var api = api().answer("/localapi/v0/cert/" + HOST + "?type=pair", 403, "cert access denied\n")) {
            var e = assertThrows(TailscaleUnavailable.class, () -> api.client().certificate(HOST));
            assertEquals(Reason.NO_CERT_PERMISSION, e.reason());
        }
    }

    @Test
    void aNameThatIsNotADomainIsNeverSent() throws Exception {
        try (var api = api()) {
            var e = assertThrows(TailscaleUnavailable.class, () -> api.client().certificate("../status?x=" + HOST));
            assertEquals(Reason.FAILED, e.reason());
            assertEquals(List.of(), api.requested);
        }
    }

    @Test
    void aCertificateIsRefreshedPastTwoThirdsOfItsLife() throws Exception {
        var notBefore = Instant.parse("2027-01-01T00:00:00Z");
        var notAfter = Instant.parse("2027-04-01T00:00:00Z"); // 90 days
        var certificate = TailscaleCertificate.fromPemPair(
                pemPair(Date.from(notBefore), Date.from(notAfter)).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        assertFalse(certificate.refreshDue(notBefore.plus(Duration.ofDays(59))));
        assertTrue(certificate.refreshDue(notBefore.plus(Duration.ofDays(60))));
    }

    private void assertRefused(String status, String whois) throws Exception {
        try (var api = api().answer(STATUS, 200, status).answer(WHOIS_PHONE, 200, whois)) {
            var client = api.client();
            assertFalse(client.admits(client.status(), PHONE));
        }
    }
    // ---- whether isx may read the certificate, without asking for it ----

    private static final String PREFS = "/localapi/v0/prefs";

    private TailscaleClient clientAs(int uid, String user) {
        var socket = dir.resolve("tailscaled.sock");
        return new LocalApiClient(() -> LocalApiClient.firstSocket(List.of(socket)),
                Duration.ofSeconds(5), Duration.ofSeconds(5), () -> uid, () -> user);
    }

    /** A uid that does not own the test's socket, as tailscaled's socket is root's. */
    private int notTheSocketsOwner() throws Exception {
        return (Integer) Files.getAttribute(dir.resolve("tailscaled.sock"), "unix:uid") + 1000;
    }

    @Test
    void tailscalesOperatorMayReadTheCertificate() throws Exception {
        try (var api = api().answer(PREFS, 200, "{\"OperatorUser\":\"alice\"}")) {
            assertEquals(TailscaleClient.CertAccess.ALLOWED, clientAs(notTheSocketsOwner(), "alice").certAccess());
            assertEquals(TailscaleClient.CertAccess.NOT_OPERATOR, clientAs(notTheSocketsOwner() + 1, "bob").certAccess());
            assertFalse(api.requested.stream().anyMatch(p -> p.startsWith("/localapi/v0/cert")), api.requested.toString());
        }
    }

    @Test
    void withoutAnOperatorOnlyRootMayReadTheCertificate() throws Exception {
        try (var api = api().answer(PREFS, 200, "{\"OperatorUser\":\"\"}")) {
            assertEquals(TailscaleClient.CertAccess.NOT_OPERATOR, clientAs(notTheSocketsOwner(), "alice").certAccess());
            assertEquals(TailscaleClient.CertAccess.ALLOWED, clientAs(0, "root").certAccess());
        }
    }

    @Test
    void aTailscaledRunAsThisUserIsNotTakenForOneThatRefusesIt() throws Exception {
        // A userspace tailscaled run as the user owns its socket and names no operator
        try (var api = api().answer(PREFS, 200, "{\"OperatorUser\":\"\"}")) {
            var owner = (Integer) Files.getAttribute(dir.resolve("tailscaled.sock"), "unix:uid");
            org.junit.jupiter.api.Assumptions.assumeTrue(owner != 0, "root is allowed before the owner is asked");
            assertEquals(TailscaleClient.CertAccess.UNKNOWN, clientAs(owner, "alice").certAccess());
        }
    }

    @Test
    void prefsTailscaledWillNotShowLeaveItUnknown() throws Exception {
        try (var api = api().answer(PREFS, 403, "prefs access denied\n")) {
            assertEquals(TailscaleClient.CertAccess.UNKNOWN, clientAs(notTheSocketsOwner(), "alice").certAccess());
        }
    }
}
