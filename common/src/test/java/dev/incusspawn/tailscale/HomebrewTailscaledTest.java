package dev.incusspawn.tailscale;

import dev.incusspawn.tailscale.TailscaleUnavailable.Reason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Set;

import static dev.incusspawn.tailscale.TailscaleFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/** Homebrew's tailscaled on macOS, through a fake LocalAPI at its socket and no Tailscale.app. */
class HomebrewTailscaledTest {

    @TempDir
    Path tmp;

    private static final String STATUS = "/localapi/v0/status?peers=false";
    private static final InetAddress PHONE = InetAddress.ofLiteral("100.64.0.2");

    private Path noApp() {
        return tmp.resolve("Applications/Tailscale.app");
    }

    private Path noLibrary() {
        return tmp.resolve("Library/Tailscale");
    }

    @Test
    void homebrewsTailscaledIsReadOnItsSocket() throws Exception {
        var socket = tmp.resolve("tailscaled.socket");
        try (var api = new FakeLocalApi(socket).answer(STATUS, 200, status())
                .answer("/localapi/v0/whois?addr=100.64.0.2", 200, whois("nPHONE", 12, OWNER, 0, null))) {
            var client = TailscaleClient.forMac(noApp(), noLibrary(), List.of(socket));
            var status = client.status();
            assertEquals(HOST, status.dnsName());
            assertTrue(client.admits(status, PHONE));
        }
    }

    @Test
    void noAppAndNoSocketIsNotInstalled() {
        var client = TailscaleClient.forMac(noApp(), noLibrary(), List.of(tmp.resolve("tailscaled.socket")));
        assertEquals(Reason.NOT_INSTALLED, assertThrows(TailscaleUnavailable.class, client::status).reason());
        assertFalse(client.admits(null, PHONE));
    }

    @Test
    void aSocketThatAppearsLaterIsFound() throws Exception {
        var socket = tmp.resolve("tailscaled.socket");
        var client = TailscaleClient.forMac(noApp(), noLibrary(), List.of(socket));
        assertThrows(TailscaleUnavailable.class, client::status);
        try (var api = new FakeLocalApi(socket).answer(STATUS, 200, status())) {
            assertEquals(HOST, client.status().dnsName(), "brew services started tailscaled after isx asked");
        }
    }

    @Test
    void aRefusedCertificateNamesTheOperatorStep() throws Exception {
        var socket = tmp.resolve("tailscaled.socket");
        try (var api = new FakeLocalApi(socket).answer("/localapi/v0/cert/" + HOST + "?type=pair", 403, "denied\n")) {
            var client = TailscaleClient.forMac(noApp(), noLibrary(), List.of(socket));
            var e = assertThrows(TailscaleUnavailable.class, () -> client.certificate(HOST));
            assertEquals(Reason.NO_CERT_PERMISSION, e.reason());
            assertTrue(e.getMessage().contains("--operator"), e.getMessage());
        }
    }

    @Test
    void aStandaloneAppThatHasNotStartedLeavesTheSocketToAnswer() throws Exception {
        var socket = tmp.resolve("tailscaled.socket");
        Files.createDirectories(noApp().resolve("Contents/MacOS"));
        try (var api = new FakeLocalApi(socket).answer(STATUS, 200, status())) {
            var client = TailscaleClient.forMac(noApp(), noLibrary(), List.of(socket));
            assertEquals(HOST, client.status().dnsName(), "Tailscale's own CLI falls back to the socket too");
        }
    }

    @Test
    void aStandaloneAppThatStartedIsAskedBeforeTheSocket() throws Exception {
        var socket = tmp.resolve("tailscaled.socket");
        Files.createDirectories(noApp().resolve("Contents/MacOS"));
        try (var brew = new FakeLocalApi(socket).answer(STATUS, 200, status());
             var app = new FakeLocalApi("fixture-proof").answer(STATUS, 200, status())) {
            var client = TailscaleClient.forMac(noApp(), library(app.port()), List.of(socket));
            assertEquals(HOST, client.status().dnsName());
            assertEquals(1, app.count("/"));
            assertEquals(0, brew.count("/"), "the app wins, as with Tailscale's own CLI");
        }
    }

    /** {@code /Library/Tailscale} naming {@code port}, with the token beside it. */
    private Path library(int port) throws Exception {
        var dir = Files.createDirectories(noLibrary());
        Files.createSymbolicLink(dir.resolve("ipnport"), Path.of(Integer.toString(port)));
        Files.writeString(dir.resolve("sameuserproof-" + port), "fixture-proof\n");
        return dir;
    }

    /** A loopback port nobody listens on: bound, then closed. */
    private static int closedPort() throws Exception {
        try (var server = new java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return server.getLocalPort();
        }
    }

    @Test
    void aQuitAppsStaleFilesLeaveTheSocketToAnswer() throws Exception {
        var socket = tmp.resolve("tailscaled.socket");
        Files.createDirectories(noApp().resolve("Contents/MacOS"));
        var dir = library(closedPort());
        try (var api = new FakeLocalApi(socket).answer(STATUS, 200, status())) {
            var client = TailscaleClient.forMac(noApp(), dir, List.of(socket));
            assertEquals(HOST, client.status().dnsName(), "Tailscale's CLI checks the port and asks the socket too");
        }
    }

    @Test
    void aQuitAppsStaleFilesWithNoSocketSayTheAppIsNotRunning() throws Exception {
        Files.createDirectories(noApp().resolve("Contents/MacOS"));
        var dir = library(closedPort());
        var client = TailscaleClient.forMac(noApp(), dir, List.of(tmp.resolve("tailscaled.socket")));
        assertEquals(Reason.UNREACHABLE, assertThrows(TailscaleUnavailable.class, client::status).reason());
    }

    @Test
    void aProofThatCannotBeReadLeavesTheSocketToAnswer() throws Exception {
        var socket = tmp.resolve("tailscaled.socket");
        Files.createDirectories(noApp().resolve("Contents/MacOS"));
        try (var app = new FakeLocalApi("fixture-proof");
             var api = new FakeLocalApi(socket).answer(STATUS, 200, status())) {
            var dir = library(app.port());
            Files.delete(dir.resolve("sameuserproof-" + app.port()));
            var client = TailscaleClient.forMac(noApp(), dir, List.of(socket));
            assertEquals(HOST, client.status().dnsName());
            assertEquals(0, app.count("/"), "no token reaches the app's port without its proof");
        }
    }

    @Test
    void anAppAloneIsNotProbedBeforeEachRequest() throws Exception {
        Files.createDirectories(noApp().resolve("Contents/MacOS"));
        try (var app = new FakeLocalApi("fixture-proof").answer(STATUS, 200, status())) {
            var client = TailscaleClient.forMac(noApp(), library(app.port()), List.of(tmp.resolve("tailscaled.socket")));
            client.status();
            assertEquals(1, app.connections(), "one connection: the request, with no port check before it");
        }
    }

    @Test
    void homebrewsStateDirectoryDoesNotHideItsSocket() throws Exception {
        var socket = tmp.resolve("tailscaled.socket");
        Files.createDirectories(noApp().resolve("Contents/MacOS"));
        var dir = Files.createDirectories(noLibrary());
        Files.setPosixFilePermissions(dir, Set.of());
        try (var api = new FakeLocalApi(socket).answer(STATUS, 200, status())) {
            assumeFalse(Files.isReadable(dir), "root reads every directory");
            var client = TailscaleClient.forMac(noApp(), dir, List.of(socket));
            assertEquals(HOST, client.status().dnsName(), "tailscaled keeps its state there, for root alone");
        } finally {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void aMoveBetweenTheAppAndHomebrewIsFollowed() throws Exception {
        var socket = tmp.resolve("tailscaled.socket");
        Files.createDirectories(noApp().resolve("Contents/MacOS"));
        try (var brew = new FakeLocalApi(socket).answer(STATUS, 200, status());
             var app = new FakeLocalApi("fixture-proof").answer(STATUS, 200, status())) {
            var dir = library(app.port());
            var client = TailscaleClient.forMac(noApp(), dir, List.of(socket));
            client.status();
            var trash = tmp.resolve("Trash.app");
            Files.move(noApp(), trash);
            client.status();
            assertEquals(1, app.count("/"), "a removed app is not asked");
            assertEquals(1, brew.count("/"), "Homebrew's tailscaled answers once the app is gone");

            var without = TailscaleClient.forMac(noApp(), dir, List.of(socket));
            Files.move(trash, noApp());
            without.status();
            assertEquals(2, app.count("/"), "an app installed since is asked");
        }
    }

    @Test
    void anAppStoreAppInstalledWhileIsxRunsLeavesTheSocketToAnswer() throws Exception {
        var socket = tmp.resolve("tailscaled.socket");
        var client = TailscaleClient.forMac(noApp(), noLibrary(), List.of(socket));
        Files.writeString(Files.createDirectories(noApp().resolve("Contents/_MASReceipt")).resolve("receipt"), "receipt");
        var e = assertThrows(TailscaleUnavailable.class, client::status);
        assertEquals(Reason.UNREACHABLE, e.reason(), "not \"not installed\": the app is there");
        assertTrue(e.getMessage().contains("isx proxy restart"), e.getMessage());
        try (var api = new FakeLocalApi(socket).answer(STATUS, 200, status())) {
            assertEquals(HOST, client.status().dnsName());
        }
    }
}
