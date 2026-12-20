package dev.incusspawn.tailscale;

import dev.incusspawn.tailscale.TailscaleClient.CertState;
import dev.incusspawn.tailscale.TailscaleUnavailable.Reason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;

import static dev.incusspawn.tailscale.TailscaleFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The App Store Tailscale.app's CLI, played by a shell script that answers each subcommand from
 * files beside it and records the arguments it was given.
 */
class AppStoreCliClientTest {

    @TempDir
    Path dir;

    private static final InetAddress PHONE = InetAddress.ofLiteral("100.64.0.2");

    private Path app() throws Exception {
        var app = dir.resolve("Tailscale.app");
        var cli = AppStoreCliClient.cliOf(app);
        Files.createDirectories(cli.getParent());
        Files.writeString(cli, """
                #!/bin/sh
                here=$(dirname "$0")
                printf '%s\\n' "$*" >> "$here/args"
                printf '%s' "$TAILSCALE_BE_CLI" > "$here/be-cli"
                [ -f "$here/$1.out" ] && cat "$here/$1.out"
                [ -f "$here/$1.err" ] && cat "$here/$1.err" >&2
                [ -f "$here/$1.sleep" ] && sleep "$(cat "$here/$1.sleep")"
                [ -f "$here/$1.code" ] && exit "$(cat "$here/$1.code")"
                exit 0
                """);
        Files.setPosixFilePermissions(cli, PosixFilePermissions.fromString("rwx------"));
        return app;
    }

    private AppStoreCliClient client(Path app) {
        return new AppStoreCliClient(AppStoreCliClient.cliOf(app), Duration.ofSeconds(5), Duration.ofSeconds(5));
    }

    private static void answer(Path app, String subcommand, String stdout, String stderr, int code) throws Exception {
        var bin = AppStoreCliClient.cliOf(app).getParent();
        if (stdout != null) Files.writeString(bin.resolve(subcommand + ".out"), stdout);
        if (stderr != null) Files.writeString(bin.resolve(subcommand + ".err"), stderr);
        Files.writeString(bin.resolve(subcommand + ".code"), Integer.toString(code));
    }

    private static List<String> calls(Path app) throws Exception {
        return Files.readAllLines(AppStoreCliClient.cliOf(app).getParent().resolve("args"));
    }

    @Test
    void statusIsReadFromTheCliWithoutPeers() throws Exception {
        var app = app();
        answer(app, "status", status(), null, 0);
        var status = client(app).status();
        assertTrue(status.running());
        assertEquals(HOST, status.dnsName());
        assertEquals(OWNER, status.ownerUserId());
        assertTrue(status.httpsEnabled());
        assertEquals(2, status.addresses().size(), "both address families");
        assertEquals(List.of("status --json --peers=false"), calls(app));
    }

    @Test
    void theAppsExecutableIsToldToBeTheCli() throws Exception {
        var app = app();
        answer(app, "status", status(), null, 0);
        client(app).status();
        assertEquals("1", Files.readString(AppStoreCliClient.cliOf(app).getParent().resolve("be-cli")),
                "without it, a start outside a shell opens the app instead");
    }

    @Test
    void theOwnersOtherDeviceIsAdmitted() throws Exception {
        var app = app();
        answer(app, "status", status(), null, 0);
        answer(app, "whois", whois("nPHONE", 12, OWNER, 0, null), null, 0);
        var client = client(app);
        assertTrue(client.admits(client.status(), PHONE));
        assertEquals("whois --json 100.64.0.2", calls(app).getLast());
    }

    @Test
    void anotherUsersDeviceIsRefused() throws Exception {
        var app = app();
        answer(app, "status", status(), null, 0);
        answer(app, "whois", whois("nOTHER", 13, 77, 0, null), null, 0);
        var client = client(app);
        assertFalse(client.admits(client.status(), PHONE));
    }

    @Test
    void anAddressTailscaleDoesNotKnowIsNoNodeAndAdmitsNobody() throws Exception {
        var app = app();
        answer(app, "status", status(), null, 0);
        answer(app, "whois", null, "peer not found\n", 1);
        var client = client(app);
        assertTrue(client.whois(PHONE).isEmpty());
        assertFalse(client.admits(client.status(), PHONE));
    }

    @Test
    void anOlderCliWordingOfNoMatchIsNoNodeToo() throws Exception {
        var app = app();
        answer(app, "whois", null, "404 Not Found: no match for IP:port\n", 1);
        assertTrue(client(app).whois(PHONE).isEmpty());
    }

    @Test
    void anyOtherWhoisFailureThrowsAndAdmitsNobody() throws Exception {
        var app = app();
        answer(app, "status", status(), null, 0);
        answer(app, "whois", null, "something broke\n", 1);
        var client = client(app);
        var e = assertThrows(TailscaleUnavailable.class, () -> client.whois(PHONE));
        assertEquals(Reason.FAILED, e.reason());
        assertTrue(e.getMessage().contains("something broke"), e.getMessage());
        assertFalse(client.admits(client.status(), PHONE));
    }

    @Test
    void aWarningBeforeTheErrorDoesNotHideIt() throws Exception {
        var app = app();
        // As the real CLI 1.106.7 prints it, asked through a daemon of another version.
        answer(app, "whois", null, """
                Warning: client version "1.106.7-td2641f8fb" != tailscaled server version "1.106.6-1-tbd219a182"
                400 Bad Request: invalid 'addr' parameter
                """, 1);
        var e = assertThrows(TailscaleUnavailable.class, () -> client(app).whois(PHONE));
        assertTrue(e.getMessage().endsWith("whois exited 1 400 Bad Request: invalid 'addr' parameter"), e.getMessage());
    }

    @Test
    void tooMuchOnStderrIsNamedAsErrorsNotAsTheAnswer() throws Exception {
        var app = app();
        answer(app, "status", status(), "x".repeat(20 * 1024), 0);
        var e = assertThrows(TailscaleUnavailable.class, () -> client(app).status());
        assertEquals(Reason.FAILED, e.reason());
        assertTrue(e.getMessage().contains("bytes of errors"), e.getMessage());
    }

    @Test
    void anAppThatIsNotRunningIsUnreachable() throws Exception {
        var app = app();
        answer(app, "status", null,
                "failed to connect to local Tailscale service; is Tailscale running?\n", 1);
        var e = assertThrows(TailscaleUnavailable.class, () -> client(app).status());
        assertEquals(Reason.UNREACHABLE, e.reason());
    }

    @Test
    void aMissingAppIsNotInstalled() {
        var e = assertThrows(TailscaleUnavailable.class, () -> client(dir.resolve("Nowhere.app")).status());
        assertEquals(Reason.NOT_INSTALLED, e.reason());
    }

    @Test
    void aCliThatDoesNotAnswerInTimeIsUnreachable() throws Exception {
        var app = app();
        Files.writeString(AppStoreCliClient.cliOf(app).getParent().resolve("status.sleep"), "30");
        var client = new AppStoreCliClient(AppStoreCliClient.cliOf(app), Duration.ofMillis(300), Duration.ofSeconds(5));
        var e = assertThrows(TailscaleUnavailable.class, client::status);
        assertEquals(Reason.UNREACHABLE, e.reason());
    }

    @Test
    void theCertificateComesFromStdoutWithBothFilesWrittenThere() throws Exception {
        var app = app();
        answer(app, "cert", pemPair(), null, 0);
        var certificate = client(app).certificate(HOST);
        assertNotNull(certificate.key());
        assertEquals(1, certificate.chain().size());
        assertEquals("cert --cert-file=- --key-file=- " + HOST, calls(app).getLast());
    }

    @Test
    void aFailedCertificateNamesWhatTheCliSaid() throws Exception {
        var app = app();
        answer(app, "cert", null, "your Tailscale account does not support getting TLS certs\n", 1);
        var e = assertThrows(TailscaleUnavailable.class, () -> client(app).certificate(HOST));
        assertEquals(Reason.FAILED, e.reason());
        assertTrue(e.getMessage().contains("does not support getting TLS certs"), e.getMessage());
    }

    @Test
    void aNameThatIsNotTailscalesNeverReachesTheCli() throws Exception {
        var app = app();
        var client = client(app);
        assertThrows(TailscaleUnavailable.class, () -> client.certificate("--help"));
        assertThrows(TailscaleUnavailable.class, () -> client.certState("a b"));
        assertFalse(Files.exists(AppStoreCliClient.cliOf(app).getParent().resolve("args")));
    }

    @Test
    void certStateIsUnknownSoAStartSaysTheNameMayHaveBeenPublished() throws Exception {
        var app = app();
        assertEquals(CertState.UNKNOWN, client(app).certState(HOST));
        assertFalse(Files.exists(AppStoreCliClient.cliOf(app).getParent().resolve("args")),
                "the CLI is not asked");
    }

    @Test
    void onlyTheAppStoreBuildCarriesAReceipt() throws Exception {
        var app = app();
        assertFalse(AppStoreCliClient.isAppStoreBuild(app), "the standalone build has none");
        var receipt = app.resolve("Contents/_MASReceipt/receipt");
        Files.createDirectories(receipt.getParent());
        Files.writeString(receipt, "");
        assertTrue(AppStoreCliClient.isAppStoreBuild(app));
    }
}
