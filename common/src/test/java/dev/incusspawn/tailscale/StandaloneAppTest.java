package dev.incusspawn.tailscale;

import dev.incusspawn.tailscale.TailscaleClient.CertState;
import dev.incusspawn.tailscale.TailscaleUnavailable.Reason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static dev.incusspawn.tailscale.TailscaleFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/** The standalone macOS Tailscale.app, through a fake LocalAPI on loopback and a fake {@code /Library/Tailscale}. */
class StandaloneAppTest {

    @TempDir
    Path tmp;

    private static final String TOKEN = "fixture-proof";
    private static final String STATUS = "/localapi/v0/status?peers=false";
    private static final InetAddress PHONE = InetAddress.ofLiteral("100.64.0.2");
    // No Homebrew tailscaled beside the app.
    private static final List<Path> NO_SOCKET = List.of(Path.of("/nonexistent/tailscaled.socket"));

    /** {@code /Library/Tailscale} as the app's extension leaves it: ipnport a link to the port, the token beside it. */
    private Path library(int port, String token) throws Exception {
        var dir = Files.createDirectories(tmp.resolve("Library/Tailscale"));
        Files.createSymbolicLink(dir.resolve("ipnport"), Path.of(Integer.toString(port)));
        Files.writeString(dir.resolve("sameuserproof-" + port), token + "\n");
        return dir;
    }

    private Path app(boolean appStore) throws Exception {
        var app = Files.createDirectories(tmp.resolve("Applications/Tailscale.app/Contents/MacOS"))
                .getParent().getParent();
        if (appStore) {
            var receipt = Files.createDirectories(app.resolve("Contents/_MASReceipt")).resolve("receipt");
            Files.writeString(receipt, "receipt");
        }
        return app;
    }

    @Test
    void theStandaloneAppIsReadOverLoopbackWithItsToken() throws Exception {
        try (var api = new FakeLocalApi(TOKEN).answer(STATUS, 200, status())
                .answer("/localapi/v0/whois?addr=100.64.0.2", 200, whois("nPHONE", 12, OWNER, 0, null))) {
            var dir = library(api.port(), TOKEN);
            var client = TailscaleClient.forMac(app(false), dir, NO_SOCKET);
            var status = client.status();
            assertEquals(HOST, status.dnsName());
            assertTrue(client.admits(status, PHONE));
        }
    }

    @Test
    void aWrongTokenAdmitsNobody() throws Exception {
        try (var api = new FakeLocalApi(TOKEN).answer(STATUS, 200, status())) {
            var client = StandaloneApp.client(app(false), library(api.port(), "not-the-token"), NO_SOCKET);
            assertEquals(Reason.FAILED, assertThrows(TailscaleUnavailable.class, client::status).reason());
            assertFalse(client.admits(null, PHONE));
        }
    }

    @Test
    void theCertificateAndItsStatusComeFromTheLocalApi() throws Exception {
        try (var api = new FakeLocalApi(TOKEN)
                .answer("/localapi/v0/cert-status/" + HOST, 200, "{\"Valid\":true}\n")
                .answer("/localapi/v0/cert/" + HOST + "?type=pair", 200, pemPair())) {
            var client = StandaloneApp.client(app(false), library(api.port(), TOKEN), NO_SOCKET);
            assertEquals(CertState.CACHED, client.certState(HOST));
            assertEquals("EC", client.certificate(HOST).key().getAlgorithm());
        }
    }

    @Test
    void aRefusedCertificateNamesNoLinuxStep() throws Exception {
        try (var api = new FakeLocalApi(TOKEN).answer("/localapi/v0/cert/" + HOST + "?type=pair", 403, "denied\n")) {
            var e = assertThrows(TailscaleUnavailable.class,
                    () -> StandaloneApp.client(app(false), library(api.port(), TOKEN), NO_SOCKET).certificate(HOST));
            assertEquals(Reason.NO_CERT_PERMISSION, e.reason());
            assertFalse(e.getMessage().contains("--operator"), e.getMessage());
            assertTrue(e.getMessage().contains("denied"), "Tailscale's own words say why: " + e.getMessage());
        }
    }

    @Test
    void aUserWhoIsNoAdministratorUsesTheReadOnlyToken() throws Exception {
        try (var api = new FakeLocalApi("read-only-proof").answer(STATUS, 200, status())
                .answer("/localapi/v0/whois?addr=100.64.0.2", 200, whois("nPHONE", 12, OWNER, 0, null))
                .answer("/localapi/v0/cert/" + HOST + "?type=pair", 403, "cert access denied\n")) {
            var dir = library(api.port(), TOKEN);
            unreadable(dir.resolve("sameuserproof-" + api.port()));
            var client = StandaloneApp.client(app(false), dir, NO_SOCKET);
            assertTrue(assertThrows(TailscaleUnavailable.class, client::status).getMessage().contains("permission denied"),
                    "an app that publishes no read-only token");

            Files.writeString(dir.resolve("sameuserproof-ro-" + api.port()), "read-only-proof\n");
            assertTrue(client.admits(client.status(), PHONE));
            var refused = assertThrows(TailscaleUnavailable.class, () -> client.certificate(HOST));
            assertEquals(Reason.NO_CERT_PERMISSION, refused.reason());
            assertTrue(refused.getMessage().contains("administrators"), refused.getMessage());
            assertEquals(TailscaleClient.CertAccess.ADMINISTRATORS_ONLY, client.certAccess(),
                    "the read-only token says so before the certificate is asked for");
        }
    }

    @Test
    void theAdministratorsTokenMayReadTheCertificateAndNothingIsAsked() throws Exception {
        try (var api = new FakeLocalApi(TOKEN)) {
            var client = StandaloneApp.client(app(false), library(api.port(), TOKEN), NO_SOCKET);
            assertEquals(TailscaleClient.CertAccess.ALLOWED, client.certAccess());
            assertEquals(List.of(), api.requested);
        }
    }

    /** Makes {@code file} what the administrators' token is to another user; skips the test for root. */
    private static void unreadable(Path file) throws Exception {
        Files.setPosixFilePermissions(file, java.util.Set.of());
        org.junit.jupiter.api.Assumptions.assumeFalse(Files.isReadable(file), "root reads every file");
    }

    @Test
    void anAppRemovedSinceIsAskedNothing() throws Exception {
        try (var api = new FakeLocalApi(TOKEN).answer(STATUS, 200, status())) {
            var app = app(false);
            var client = TailscaleClient.forMac(app, library(api.port(), TOKEN), NO_SOCKET);
            client.status();
            Files.move(app, tmp.resolve("Trash.app"));
            assertEquals(Reason.NOT_INSTALLED, assertThrows(TailscaleUnavailable.class, client::status).reason());
            assertEquals(1, api.count("/"), "the token its files still hold is not sent");
        }
    }

    @Test
    void theAppBeforeItsExtensionRanIsNotInstalled() throws Exception {
        var client = TailscaleClient.forMac(app(false), tmp.resolve("Library/Tailscale"), NO_SOCKET);
        assertEquals(Reason.NOT_INSTALLED, assertThrows(TailscaleUnavailable.class, client::status).reason());
    }

    @Test
    void aPortNobodyListensOnIsUnreachable() throws Exception {
        int port;
        try (var api = new FakeLocalApi(TOKEN)) {
            port = api.port();
        }
        var client = StandaloneApp.client(app(false), library(port, TOKEN), NO_SOCKET);
        assertEquals(Reason.UNREACHABLE, assertThrows(TailscaleUnavailable.class, client::status).reason());
    }

    @Test
    void anIpnportThatNamesNoPortIsRefused() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("Library/Tailscale"));
        for (var target : List.of("0", "65536", "-1", "80x", "../../etc/passwd", "")) {
            Files.deleteIfExists(dir.resolve("ipnport"));
            if (target.isEmpty()) Files.writeString(dir.resolve("ipnport"), "");
            else Files.createSymbolicLink(dir.resolve("ipnport"), Path.of(target));
            var e = assertThrows(TailscaleUnavailable.class, () -> StandaloneApp.locate(dir), target);
            assertEquals(Reason.FAILED, e.reason(), target);
        }
    }

    @Test
    void aMissingOrEmptyTokenIsRefused() throws Exception {
        var dir = library(41112, "");
        assertEquals(Reason.FAILED, assertThrows(TailscaleUnavailable.class, () -> StandaloneApp.locate(dir)).reason());
        Files.delete(dir.resolve("sameuserproof-41112"));
        assertEquals(Reason.UNREACHABLE, assertThrows(TailscaleUnavailable.class, () -> StandaloneApp.locate(dir)).reason());
    }

    @Test
    void anIpnportFileHoldingThePortIsReadToo() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("Library/Tailscale"));
        Files.writeString(dir.resolve("ipnport"), "41112\n");
        Files.writeString(dir.resolve("sameuserproof-41112"), TOKEN);
        var endpoint = StandaloneApp.locate(dir);
        assertEquals("127.0.0.1:41112", endpoint.where());
        assertEquals(TOKEN, endpoint.token());
        assertFalse(endpoint.toString().contains(TOKEN), "the token stays out of messages");
    }

    @Test
    void eachMacInstallGetsItsOwnClient() throws Exception {
        var dir = tmp.resolve("Library/Tailscale");
        assertInstanceOf(LocalApiClient.class, TailscaleClient.forMac(tmp.resolve("none.app"), dir, NO_SOCKET),
                "no app: Homebrew's tailscaled at its socket");
        assertInstanceOf(AppStoreCliClient.class, TailscaleClient.forMac(app(true), dir, NO_SOCKET));
        Files.delete(app(true).resolve("Contents/_MASReceipt/receipt"));
        assertInstanceOf(LocalApiClient.class, TailscaleClient.forMac(app(false), dir, NO_SOCKET));
        library(41112, TOKEN);
        var noApp = TailscaleClient.forMac(tmp.resolve("none.app"), dir, NO_SOCKET);
        assertEquals(Reason.NOT_INSTALLED, assertThrows(TailscaleUnavailable.class, noApp::status).reason(),
                "files a removed app left behind never send their token");
    }
}
