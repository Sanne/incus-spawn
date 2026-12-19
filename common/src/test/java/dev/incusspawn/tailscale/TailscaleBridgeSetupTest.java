package dev.incusspawn.tailscale;

import dev.incusspawn.config.RexConfig.Tailscale;
import dev.incusspawn.tailscale.TailscaleBridgeSetup.Off;
import dev.incusspawn.tailscale.TailscaleBridgeSetup.Ready;
import dev.incusspawn.tailscale.TailscaleBridgeSetup.Unavailable;
import dev.incusspawn.tailscale.TailscaleUnavailable.Reason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static dev.incusspawn.tailscale.TailscaleFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/** What {@code rex.tailscale} asks of the host's Tailscale, and when a name is published. */
class TailscaleBridgeSetupTest {

    @TempDir
    Path dir;

    private static final String STATUS = "/localapi/v0/status?peers=false";
    private static final String CERT_STATUS = "/localapi/v0/cert-status/" + HOST;
    private static final String CERT = "/localapi/v0/cert/" + HOST + "?type=pair";

    private FakeLocalApi api() throws Exception {
        return new FakeLocalApi(dir.resolve("tailscaled.sock"));
    }

    @Test
    void httpsOffAsksForNoCertificate() throws Exception {
        try (var api = api().answer(STATUS, 200, status("Running", OWNER, null, false)).answer(CERT, 200, pemPair())) {
            var outcome = TailscaleBridgeSetup.prepare(Tailscale.AUTO, api.client());
            assertEquals(Reason.HTTPS_DISABLED, assertInstanceOf(Unavailable.class, outcome).reason());
            assertEquals(List.of(STATUS), api.requested, "neither cert-status nor cert is asked for");
        }
    }

    @Test
    void aCachedCertificateIsUsedAndPublishesNothing() throws Exception {
        try (var api = api().answer(STATUS, 200, status())
                .answer(CERT_STATUS, 200, "{\"Valid\":true}\n").answer(CERT, 200, pemPair())) {
            var ready = assertInstanceOf(Ready.class, TailscaleBridgeSetup.prepare(Tailscale.AUTO, api.client()));
            assertEquals(Optional.empty(), ready.published());
            assertEquals(HOST, ready.status().dnsName());
        }
    }

    @Test
    void anExpiredCertificateIsRenewedAndPublishesNothingNew() throws Exception {
        try (var api = api().answer(STATUS, 200, status())
                .answer(CERT_STATUS, 200, "{\"Error\":\"expired\",\"Expired\":true}\n").answer(CERT, 200, pemPair())) {
            var ready = assertInstanceOf(Ready.class, TailscaleBridgeSetup.prepare(Tailscale.AUTO, api.client()));
            assertEquals(Optional.empty(), ready.published());
        }
    }

    @Test
    void aMissingCertificateIsCreatedAndSaysTheNameWasPublished() throws Exception {
        try (var api = api().answer(STATUS, 200, status())
                .answer(CERT_STATUS, 200, "{\"Error\":\"no cert\",\"Missing\":true}\n").answer(CERT, 200, pemPair())) {
            var ready = assertInstanceOf(Ready.class, TailscaleBridgeSetup.prepare(Tailscale.AUTO, api.client()));
            assertEquals(Optional.of(HOST), ready.published());
            assertEquals(List.of(STATUS, CERT_STATUS, CERT), api.requested);
        }
    }

    @Test
    void aTailscaledWithoutCertStatusIsTakenAsPublishing() throws Exception {
        try (var api = api().answer(STATUS, 200, status()).answer(CERT, 200, pemPair())) {
            var ready = assertInstanceOf(Ready.class, TailscaleBridgeSetup.prepare(Tailscale.AUTO, api.client()));
            assertEquals(Optional.of(HOST), ready.published(), "isx cannot tell, so it says so");
        }
    }

    @Test
    void offAsksTailscaleNothing() throws Exception {
        try (var api = api().answer(STATUS, 200, status())) {
            assertInstanceOf(Off.class, TailscaleBridgeSetup.prepare(Tailscale.OFF, api.client()));
            assertEquals(List.of(), api.requested);
        }
    }

    @Test
    void autoIsSilentWhereTrueReports() throws Exception {
        try (var api = api().answer(STATUS, 200, status("Stopped", OWNER, null, true))) {
            var auto = assertInstanceOf(Unavailable.class, TailscaleBridgeSetup.prepare(Tailscale.AUTO, api.client()));
            assertEquals(Reason.STOPPED, auto.reason());
            assertFalse(auto.report());
            var on = assertInstanceOf(Unavailable.class, TailscaleBridgeSetup.prepare(Tailscale.ON, api.client()));
            assertEquals(Reason.STOPPED, on.reason());
            assertTrue(on.report());
        }
    }

    @Test
    void aTaggedHostIsNotOwned() throws Exception {
        try (var api = api().answer(STATUS, 200, status("Running", OWNER, "tag:server", true))) {
            var outcome = TailscaleBridgeSetup.prepare(Tailscale.AUTO, api.client());
            assertEquals(Reason.NOT_OWNED, assertInstanceOf(Unavailable.class, outcome).reason());
        }
    }

    @Test
    void noPermissionToReadTheCertificateIsNamed() throws Exception {
        try (var api = api().answer(STATUS, 200, status())
                .answer(CERT_STATUS, 200, "{\"Valid\":true}\n").answer(CERT, 403, "cert access denied\n")) {
            var outcome = TailscaleBridgeSetup.prepare(Tailscale.AUTO, api.client());
            assertEquals(Reason.NO_CERT_PERMISSION, assertInstanceOf(Unavailable.class, outcome).reason());
        }
    }

    @Test
    void tailscaleNotInstalledIsNamed() {
        var client = new LocalApiClient(Optional::empty, Duration.ofSeconds(1), Duration.ofSeconds(1));
        var outcome = TailscaleBridgeSetup.prepare(Tailscale.ON, client);
        assertEquals(Reason.NOT_INSTALLED, assertInstanceOf(Unavailable.class, outcome).reason());
    }
}
