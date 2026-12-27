package dev.incusspawn.proxy;

import dev.incusspawn.config.RexConfig;
import dev.incusspawn.incus.CidrUtils;
import dev.incusspawn.tailscale.TailscaleCaller;
import dev.incusspawn.tailscale.TailscaleCertificate;
import dev.incusspawn.tailscale.TailscaleClient;
import dev.incusspawn.tailscale.TailscaleStatus;
import dev.incusspawn.tailscale.TailscaleUnavailable;
import dev.incusspawn.util.Eventually;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.incusspawn.DerEncoder.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The Rex bridge (#3393) against a fake Tailscale on loopback and a fake guest: the caller check
 * before TLS, the port from the address, the end of a stream on either side, teardown and the cap.
 */
class RexTailscaleBridgeTest {

    private static final String HOST = "host.tail1234.ts.net";
    private static final long OWNER = 42;
    private static final CidrUtils.Cidr SUBNET = CidrUtils.parseCidr("10.1.2.0/24");

    private final FakeTailscale tailscale = new FakeTailscale();
    private final List<InstanceRegistry.RexTarget> targets = new CopyOnWriteArrayList<>();
    private final List<RexTailscaleBridge> bridges = new ArrayList<>();
    private final List<AutoCloseable> closing = new ArrayList<>();
    /** What the bridge reads as the bridge's subnet; empty where it cannot be read. */
    private volatile Optional<CidrUtils.Cidr> subnet = Optional.of(SUBNET);
    private final AtomicInteger listings = new AtomicInteger();
    /** Every test connects from loopback, outside Tailscale's ranges, so the range check admits all. */
    private volatile java.util.function.Predicate<InetAddress> sources = caller -> true;
    /** Whether the registry's last listing failed. */
    private volatile boolean listingDown;

    @AfterEach
    void tearDown() throws Exception {
        bridges.forEach(RexTailscaleBridge::stop);
        for (var c : closing) c.close();
    }

    // ---- the port ----

    @Test
    void thePortIsTheRangesFirstPlusTheAddressesPositionInTheSubnet() {
        var range = new RexConfig.PortRange(41000, 41999);
        assertEquals(41002, RexTailscaleBridge.port(range, SUBNET, "10.1.2.2").getAsInt());
        assertEquals(41254, RexTailscaleBridge.port(range, SUBNET, "10.1.2.254").getAsInt());
        // Two instances, two addresses, two ports: the address is already unique per instance
        assertNotEquals(RexTailscaleBridge.port(range, SUBNET, "10.1.2.7"), RexTailscaleBridge.port(range, SUBNET, "10.1.2.8"));
    }

    @Test
    void anAddressBeyondTheRangeOrOutsideTheSubnetHasNoPort() {
        var small = new RexConfig.PortRange(41000, 41009);
        assertTrue(RexTailscaleBridge.port(small, SUBNET, "10.1.2.10").isEmpty());
        assertEquals(41009, RexTailscaleBridge.port(small, SUBNET, "10.1.2.9").getAsInt());
        assertTrue(RexTailscaleBridge.port(small, SUBNET, "10.9.9.3").isEmpty());
        assertTrue(RexTailscaleBridge.port(small, SUBNET, "fd00::3").isEmpty());
    }

    @Test
    void onlyTailscalesRangesAreAskedAbout() throws Exception {
        for (var inside : List.of("100.64.0.1", "100.127.255.254", "100.100.1.2", "fd7a:115c:a1e0::1",
                "fd7a:115c:a1e0:ab12::99", "::ffff:100.101.102.103")) {
            assertTrue(RexTailscaleBridge.inTailscaleRanges(InetAddress.getByName(inside)), inside);
        }
        for (var outside : List.of("100.63.255.255", "100.128.0.1", "10.1.2.5", "192.168.1.9", "127.0.0.1",
                "::1", "fd7a:115c:a1e1::1", "fd00::1", "::ffff:192.168.1.9")) {
            assertFalse(RexTailscaleBridge.inTailscaleRanges(InetAddress.getByName(outside)), outside);
        }
    }

    // ---- the caller, then TLS, then the guest ----

    @Test
    void aCallerOutsideTailscalesRangesIsClosedBeforeTailscaleIsAsked() throws Exception {
        var guest = new EchoGuest();
        sources = RexTailscaleBridge::inTailscaleRanges;
        var port = listenFor("dev", guest, RexConfig.Tailscale.ON);
        var statuses = tailscale.statuses.get();
        try (var raw = new Socket(InetAddress.getLoopbackAddress(), port)) {
            raw.setSoTimeout(5_000);
            assertEquals(-1, raw.getInputStream().read());
        }
        assertEquals(0, tailscale.whois.get(), "the caller was not asked of Tailscale");
        assertEquals(statuses, tailscale.statuses.get(), "nor was the host's status read");
        assertEquals(0, guest.relays.get());
    }

    @Test
    void aRefusedCallerIsClosedBeforeAnyOfItsBytesAreRead() throws Exception {
        var guest = new EchoGuest();
        var port = listenFor("dev", guest, RexConfig.Tailscale.ON);
        tailscale.admit = false;
        try (var raw = new Socket(InetAddress.getLoopbackAddress(), port)) {
            raw.setSoTimeout(5_000);
            // It sends nothing: the bridge decides from the address alone and closes
            assertEquals(-1, raw.getInputStream().read());
        }
        assertEquals(1, tailscale.whois.get(), "the caller was asked of Tailscale");
        assertEquals(0, guest.relays.get(), "nothing ran in the guest");
    }

    @Test
    void aHostTaggedSinceTheCertificateAdmitsNobody() throws Exception {
        var guest = new EchoGuest();
        var port = listenFor("dev", guest, RexConfig.Tailscale.ON);
        // The certificate and listener stay; the host's node no longer has a user owner
        tailscale.tagged = true;
        try (var raw = new Socket(InetAddress.getLoopbackAddress(), port)) {
            raw.setSoTimeout(5_000);
            assertEquals(-1, raw.getInputStream().read());
        }
        assertEquals(0, guest.relays.get(), "nothing ran in the guest");
    }

    @Test
    void anAdmittedCallerReachesTheInstanceOfThePortOverTls() throws Exception {
        var guest = new EchoGuest();
        var port = listenFor("dev", guest, RexConfig.Tailscale.ON);
        try (var tls = connect(port)) {
            assertEquals("http/1.1", tls.getApplicationProtocol());
            tls.getOutputStream().write("hello\n".getBytes(StandardCharsets.UTF_8));
            tls.getOutputStream().flush();
            assertEquals("HELLO\n", readLine(tls.getInputStream()));
        }
        assertEquals(List.of("dev"), guest.instances);
    }

    @Test
    void whenTheGuestEndsTheClientIsTold() throws Exception {
        GuestRelayStub guest = (instance, in, out) -> out.write("bye\n".getBytes(StandardCharsets.UTF_8));
        var port = listenFor("dev", guest, RexConfig.Tailscale.ON);
        try (var tls = connect(port)) {
            tls.setSoTimeout(5_000);
            var in = tls.getInputStream();
            assertEquals("bye\n", readLine(in));
            assertEquals(-1, readOrEnd(in));
        }
    }

    @Test
    void whenTheClientEndsTheGuestsInputEnds() throws Exception {
        var ended = new CountDownLatch(1);
        GuestRelayStub guest = (instance, in, out) -> {
            in.transferTo(OutputStream.nullOutputStream());
            ended.countDown();
        };
        var port = listenFor("dev", guest, RexConfig.Tailscale.ON);
        var tls = connect(port);
        tls.getOutputStream().write(1);
        tls.close();
        assertTrue(ended.await(5, TimeUnit.SECONDS), "the guest's relay saw its input end");
    }

    // ---- which instances get a listener ----

    @Test
    void aStoppedOrDestroyedInstanceLosesItsListenerAndConnections() throws Exception {
        var held = new CountDownLatch(1);
        var released = new CountDownLatch(1);
        GuestRelayStub guest = (instance, in, out) -> {
            held.countDown();
            try {
                in.transferTo(OutputStream.nullOutputStream());
            } finally {
                // A closed connection ends the read with an exception, as it ends an exec's input
                released.countDown();
            }
        };
        var port = listenFor("dev", guest, RexConfig.Tailscale.ON);
        var tls = connect(port);
        closing.add(tls);
        tls.getOutputStream().write(1);
        tls.getOutputStream().flush();
        assertTrue(held.await(5, TimeUnit.SECONDS));

        targets.clear();
        bridges.getLast().reconcileNow();

        assertEquals(java.util.Set.of(), bridges.getLast().listening());
        assertTrue(released.await(5, TimeUnit.SECONDS), "its connection was closed");
        assertThrows(IOException.class, () -> new Socket(InetAddress.getLoopbackAddress(), port).close());
    }

    @Test
    void anInstanceGoneFromTheListingIsNotRelayedBeforeItsListenerCloses() throws Exception {
        var guest = new EchoGuest();
        var port = listenFor("dev", guest, RexConfig.Tailscale.ON);
        // Destroyed and made again under its name at another address; the listener is not checked yet
        targets.clear();
        targets.add(new InstanceRegistry.RexTarget("dev", "10.1.2.77", true));
        try (var tls = connect(port)) {
            tls.setSoTimeout(5_000);
            tls.getOutputStream().write(1);
            tls.getOutputStream().flush();
            assertEquals(-1, readOrEnd(tls.getInputStream()));
        }
        assertEquals(0, guest.relays.get(), "nothing ran in the new instance");
    }

    @Test
    void nothingIsRelayedWhileTheListingCannotBeRead() throws Exception {
        var guest = new EchoGuest();
        var port = listenFor("dev", guest, RexConfig.Tailscale.ON);
        listingDown = true;
        try (var tls = connect(port)) {
            tls.setSoTimeout(5_000);
            tls.getOutputStream().write(1);
            tls.getOutputStream().flush();
            assertEquals(-1, readOrEnd(tls.getInputStream()));
        }
        assertEquals(0, guest.relays.get(), "the last good listing is not trusted for a new exec");
        assertEquals(1, bridges.getLast().listening().size(), "the listener stays through the failure");
    }

    @Test
    void aTickReadsTheListingAgainAfterOneFailedThoughTheEventStreamIsOpen() throws Exception {
        var reading = new CountDownLatch(1);
        var end = new CountDownLatch(1);
        java.util.function.Supplier<dev.incusspawn.incus.IncusEventStream> events = () -> new dev.incusspawn.incus.IncusEventStream() {
            @Override
            public String next() throws java.io.IOException {
                reading.countDown();
                try {
                    end.await();
                } catch (InterruptedException stopped) {
                    throw new java.io.IOException(stopped);
                }
                return null;
            }

            @Override
            public void close() {
                end.countDown();
            }
        };
        var bridge = bridge(new EchoGuest(), RexConfig.Tailscale.ON, freeBase(), events);
        targets.add(new InstanceRegistry.RexTarget("dev", "10.1.2.5", true));
        bridge.reconcileNow();
        assertTrue(reading.await(5, TimeUnit.SECONDS));
        bridge.reconcileNow();
        var before = listings.get();
        bridge.tickWithoutEvent();
        bridge.reconcileNow();
        assertEquals(before, listings.get(), "the open stream says when to read the listing");
        listingDown = true;
        bridge.tickWithoutEvent();
        bridge.reconcileNow();
        assertEquals(before + 1, listings.get(), "new connections are refused until a listing succeeds, so one is asked for");
    }

    @Test
    void aGuestWithoutTheRelayProgramIsWarnedAboutOnce() throws Exception {
        var relays = new AtomicInteger();
        RexTailscaleBridge.GuestRelay guest = (instance, in, out) -> {
            relays.incrementAndGet();
            return RexTailscaleBridge.COMMAND_NOT_FOUND;
        };
        var port = listenFor("dev", guest, RexConfig.Tailscale.ON);
        for (int i = 0; i < 2; i++) {
            try (var tls = connect(port)) {
                tls.setSoTimeout(5_000);
                tls.getOutputStream().write(1);
                tls.getOutputStream().flush();
                assertEquals(-1, readOrEnd(tls.getInputStream()));
            }
        }
        dev.incusspawn.util.Eventually.await("both relayed", () -> relays.get() == 2);
        assertTrue(bridges.getLast().said("no-socat:dev"));
    }

    @Test
    void aBridgeMovedUnderAServedInstanceIsReadAgain() throws Exception {
        var guest = new EchoGuest();
        var range = freeBase();
        var bridge = bridge(guest, RexConfig.Tailscale.ON, range);
        targets.add(new InstanceRegistry.RexTarget("dev", "10.1.2.5", true));
        bridge.reconcileNow();
        assertEquals(1, bridge.listening().size());
        // isx doctor moved the bridge, and on a Mac nothing restarts the proxy
        subnet = Optional.of(CidrUtils.parseCidr("10.9.9.0/24"));
        targets.clear();
        targets.add(new InstanceRegistry.RexTarget("dev", "10.9.9.5", true));
        bridge.reconcileNow();
        assertEquals(List.of("10.9.9.5"), bridge.listening().stream().map(RexTailscaleBridge.Key::bridged).toList(),
                "the subnet was read again: " + bridge.unbound());
    }

    @Test
    void aStreamThatEndsLeavesTheTickToReadTheListing() throws Exception {
        var opened = new AtomicInteger();
        var ended = new CountDownLatch(1);
        java.util.function.Supplier<dev.incusspawn.incus.IncusEventStream> events = () -> {
            if (opened.incrementAndGet() > 1) throw new IllegalStateException("Incus is gone");
            return new dev.incusspawn.incus.IncusEventStream() {
                @Override
                public String next() {
                    ended.countDown();
                    return null;
                }

                @Override
                public void close() {
                }
            };
        };
        var bridge = bridge(new EchoGuest(), RexConfig.Tailscale.ON, freeBase(), events);
        targets.add(new InstanceRegistry.RexTarget("dev", "10.1.2.5", true));
        bridge.reconcileNow();
        assertTrue(ended.await(5, TimeUnit.SECONDS));
        dev.incusspawn.util.Eventually.await("the ended stream is let go", () -> !bridge.watchingEvents());
        // The stream's opening asked for one listing; take it
        bridge.reconcileNow();
        var before = listings.get();
        bridge.tickWithoutEvent();
        bridge.reconcileNow();
        assertEquals(before + 1, listings.get(), "with no stream open, the tick read the listing");
    }

    @Test
    void aSubnetThatCannotBeReadClosesEveryListener() throws Exception {
        listenFor("dev", new EchoGuest(), RexConfig.Tailscale.ON);
        var bridge = bridges.getLast();
        subnet = Optional.empty();
        // A reload reads the subnet again
        bridge.configure(new RexConfig(RexConfig.Tailscale.ON, freeBase()));
        bridge.reconcileNow();
        assertEquals(java.util.Set.of(), bridge.listening());
    }

    @Test
    void aTickWithoutAnEventStreamReadsTheListing() throws Exception {
        listenFor("dev", new EchoGuest(), RexConfig.Tailscale.ON);
        var bridge = bridges.getLast();
        var before = listings.get();
        bridge.tickWithoutEvent();
        bridge.reconcileNow();
        assertEquals(before + 1, listings.get(), "no event stream is open in this test, so the tick read the listing");
        bridge.reconcileNow();
        assertEquals(before + 1, listings.get(), "a check without a tick reads it no more");
    }

    @Test
    void anInstanceBuiltWithoutTheRelayProgramGetsNoListener() throws Exception {
        var bridge = bridge(new EchoGuest(), RexConfig.Tailscale.ON, freeBase());
        targets.add(new InstanceRegistry.RexTarget("old", "10.1.2.5", false));
        bridge.reconcileNow();
        assertEquals(java.util.Set.of(), bridge.listening());
        assertEquals(0, tailscale.certificates.get(), "nothing to serve, so no certificate is asked for");
    }

    @Test
    void aPortAnotherProgramHoldsFailsThatListenerAlone() throws Exception {
        var base = freeBase();
        var bridge = bridge(new EchoGuest(), RexConfig.Tailscale.ON, base);
        var taken = new ServerSocket();
        closing.add(taken);
        taken.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), base.first() + 5));
        targets.add(new InstanceRegistry.RexTarget("blocked", "10.1.2.5", true));
        targets.add(new InstanceRegistry.RexTarget("free", "10.1.2.6", true));
        bridge.reconcileNow();
        assertEquals(List.of("free"), bridge.listening().stream().map(RexTailscaleBridge.Key::instance).toList());
        assertEquals(List.of("blocked"), bridge.unbound().keySet().stream().map(RexTailscaleBridge.Key::instance).toList());
    }

    /** What isx reads to show each instance's URL (#3394): published before the first instance, gone once nothing is served. */
    @Test
    void whatTheBridgeServesIsPublishedForIsxAndDeletedWhenItServesNothing(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var file = dir.resolve("rex-bridge");
        var range = freeBase();
        var bridge = bridge(new EchoGuest(), RexConfig.Tailscale.ON, range);
        bridge.publishTo(file);
        var serves = Optional.of(new dev.incusspawn.tailscale.RexBridgeState(HOST, SUBNET, range));

        bridge.reconcileNow();
        assertEquals(serves, dev.incusspawn.tailscale.RexBridgeState.read(file), "a first instance's first start can show its URL");
        assertEquals(0, tailscale.certificates.get(), "and no name was published for it");

        targets.add(new InstanceRegistry.RexTarget("dev", "10.1.2.5", true));
        bridge.reconcileNow();
        assertEquals(serves, dev.incusspawn.tailscale.RexBridgeState.read(file));
        assertEquals(serves.get().url("10.1.2.5").orElseThrow(), "https://" + HOST + ":" + (range.first() + 5));

        bridge.configure(new RexConfig(RexConfig.Tailscale.OFF, range));
        bridge.reconcileNow();
        assertFalse(java.nio.file.Files.exists(file), "rex.tailscale: false serves nothing");

        bridge.configure(new RexConfig(RexConfig.Tailscale.ON, range));
        bridge.reconcileNow();
        assertEquals(serves, dev.incusspawn.tailscale.RexBridgeState.read(file));
        bridge.stop();
        assertEquals(serves, dev.incusspawn.tailscale.RexBridgeState.read(file),
                "a restart serves the same again, so starts in between do not edit Rex down and back");
    }

    @Test
    void noUrlIsPublishedWhileTheCertificateIsRefusedSoAStopAndAStartDoNotFlipIt(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var file = dir.resolve("rex-bridge");
        var range = freeBase();
        var bridge = bridge(new EchoGuest(), RexConfig.Tailscale.ON, range);
        bridge.publishTo(file);
        tailscale.refuseCertificate = true;
        targets.add(new InstanceRegistry.RexTarget("dev", "10.1.2.5", true));
        bridge.reconcileNow();
        assertFalse(java.nio.file.Files.exists(file), "nothing is served without a certificate");

        // The instance stops: with no target the bridge asks for no certificate, and still publishes nothing
        targets.clear();
        bridge.reconcileNow();
        assertFalse(java.nio.file.Files.exists(file), "a URL the next start would show closes at once");

        // A fetch that succeeds publishes again
        tailscale.refuseCertificate = false;
        bridge.configure(new RexConfig(RexConfig.Tailscale.ON, range));
        targets.add(new InstanceRegistry.RexTarget("dev", "10.1.2.5", true));
        bridge.reconcileNow();
        assertTrue(java.nio.file.Files.exists(file));
    }

    @Test
    void aReloadOrAChangedStatusAfterARefusedCertificatePublishesAgain(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var file = dir.resolve("rex-bridge");
        var range = freeBase();
        var bridge = bridge(new EchoGuest(), RexConfig.Tailscale.ON, range);
        bridge.publishTo(file);
        tailscale.refuseCertificate = true;
        targets.add(new InstanceRegistry.RexTarget("dev", "10.1.2.5", true));
        bridge.reconcileNow();
        targets.clear();
        bridge.reconcileNow();
        assertFalse(java.nio.file.Files.exists(file));

        // A reload: the next new instance's first start is shown its URL
        bridge.configure(new RexConfig(RexConfig.Tailscale.ON, range));
        bridge.reconcileNow();
        assertTrue(java.nio.file.Files.exists(file), "a reload asks again");

        targets.add(new InstanceRegistry.RexTarget("dev", "10.1.2.5", true));
        bridge.reconcileNow();
        targets.clear();
        bridge.reconcileNow();
        assertFalse(java.nio.file.Files.exists(file), "refused again");

        // Tailscale stops and comes back with the status the certificate was refused under
        tailscale.installed = false;
        bridge.reconcileNow();
        tailscale.installed = true;
        // Looked at again once the retry interval has passed
        bridge.reconcile(System.currentTimeMillis() + 3_600_000);
        assertFalse(java.nio.file.Files.exists(file), "a Tailscale restart changes nothing the certificate needs");

        // HTTPS turned on in the tailnet changes the host's status
        tailscale.certDomains = List.of(HOST, "other." + HOST);
        bridge.reconcileNow();
        assertTrue(java.nio.file.Files.exists(file), "a changed status asks again");
    }

    @Test
    void aStateLeftByAnEarlierProxyIsDeletedByTheFirstCheckThatServesNothing(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var file = dir.resolve("rex-bridge");
        new dev.incusspawn.tailscale.RexBridgeState(HOST, SUBNET, RexConfig.DEFAULT_PORT_RANGE).write(file);
        var bridge = bridge(new EchoGuest(), RexConfig.Tailscale.OFF, freeBase());
        bridge.publishTo(file);
        bridge.reconcileNow();
        assertFalse(java.nio.file.Files.exists(file));
    }

    @Test
    void offAsksTailscaleNothing() throws Exception {
        var bridge = bridge(new EchoGuest(), RexConfig.Tailscale.OFF, freeBase());
        targets.add(new InstanceRegistry.RexTarget("dev", "10.1.2.5", true));
        bridge.reconcileNow();
        assertEquals(java.util.Set.of(), bridge.listening());
        assertEquals(0, tailscale.statuses.get());
        assertEquals(0, tailscale.certificates.get());
    }

    @Test
    void aTailscaleInstalledOrStartedAfterALookIsFoundOnTheNextRetry() throws Exception {
        tailscale.installed = false;
        var bridge = bridge(new EchoGuest(), RexConfig.Tailscale.AUTO, freeBase());
        targets.add(new InstanceRegistry.RexTarget("dev", "10.1.2.5", true));
        var now = System.currentTimeMillis();
        bridge.reconcile(now);
        bridge.reconcile(now + RexTailscaleBridge.RETRY_MILLIS - 1);
        assertEquals(1, tailscale.statuses.get(), "not asked again before the retry is due");
        assertEquals(java.util.Set.of(), bridge.listening());

        // A tailscaled the proxy looked for before it made its socket, at boot or in a restart.
        tailscale.installed = true;
        bridge.reconcile(now + RexTailscaleBridge.RETRY_MILLIS);
        assertEquals(1, bridge.listening().size(), "found without a reload");
    }

    @Test
    void theCertificateIsAskedForAgainOnceItsRefreshIsDue() throws Exception {
        var bridge = bridge(new EchoGuest(), RexConfig.Tailscale.ON, freeBase());
        targets.add(new InstanceRegistry.RexTarget("dev", "10.1.2.5", true));
        var now = System.currentTimeMillis();
        bridge.reconcile(now);
        bridge.reconcile(now + 1_000);
        assertEquals(1, tailscale.certificates.get(), "a valid certificate is kept");
        // The certificate lives 90 days from a day ago: its refresh is due past day 59
        bridge.reconcile(now + Duration.ofDays(61).toMillis());
        assertEquals(2, tailscale.certificates.get());
        assertEquals(1, bridge.listening().size());
    }

    @Test
    void aRenewalThatBringsTheSameCertificateIsNotAskedForOnEveryCheck() throws Exception {
        var bridge = bridge(new EchoGuest(), RexConfig.Tailscale.ON, freeBase());
        targets.add(new InstanceRegistry.RexTarget("dev", "10.1.2.5", true));
        var due = System.currentTimeMillis() + Duration.ofDays(61).toMillis();
        bridge.reconcile(due);
        bridge.reconcile(due + RexTailscaleBridge.TICK_MILLIS);
        bridge.reconcile(due + RexTailscaleBridge.RETRY_MILLIS * 2);
        assertEquals(1, tailscale.certificates.get(), "tailscaled has not renewed it yet");
        bridge.reconcile(due + RexTailscaleBridge.RENEWAL_RETRY_MILLIS);
        assertEquals(2, tailscale.certificates.get());
    }

    @Test
    void aRenamedHostGetsACertificateForItsNewName() throws Exception {
        listenFor("dev", new EchoGuest(), RexConfig.Tailscale.ON);
        assertEquals(1, tailscale.certificates.get());
        tailscale.name = "renamed.tail1234.ts.net";
        bridges.getLast().reconcileNow();
        assertEquals(2, tailscale.certificates.get());
        assertEquals(1, bridges.getLast().listening().size());
    }

    @Test
    void aStatusWithNoNameIsNotARename() throws Exception {
        listenFor("dev", new EchoGuest(), RexConfig.Tailscale.ON);
        tailscale.name = "";
        bridges.getLast().reconcileNow();
        assertEquals(1, tailscale.certificates.get(), "the certificate is kept");
        assertEquals(1, bridges.getLast().listening().size());
    }

    @Test
    void theNameComingBackAfterAStatusWithNoneIsNotARename() throws Exception {
        listenFor("dev", new EchoGuest(), RexConfig.Tailscale.ON);
        tailscale.name = "";
        bridges.getLast().reconcileNow();
        tailscale.name = HOST;
        bridges.getLast().reconcileNow();
        assertEquals(1, tailscale.certificates.get(), "the certificate is kept");
        assertEquals(1, bridges.getLast().listening().size());
    }

    @Test
    void aStampWriteAsksForTheListingOnlyWhileARexInstanceRuns() {
        var updated = "{\"type\":\"lifecycle\",\"metadata\":{\"action\":\"instance-updated\"}}";
        var restored = "{\"type\":\"lifecycle\",\"metadata\":{\"action\":\"instance-restored\"}}";
        var started = "{\"type\":\"lifecycle\",\"metadata\":{\"action\":\"instance-started\"}}";
        assertTrue(RexTailscaleBridge.onlyWhileServing(updated));
        assertTrue(RexTailscaleBridge.onlyWhileServing(restored));
        assertFalse(RexTailscaleBridge.onlyWhileServing(started), "a start can bring the first target");
    }

    @Test
    void oneUnansweredLookKeepsTheListenersAndASecondClosesThem() throws Exception {
        listenFor("dev", new EchoGuest(), RexConfig.Tailscale.ON);
        var bridge = bridges.getLast();
        tailscale.reachable = false;
        bridge.reconcileNow();
        assertEquals(1, bridge.listening().size(), "one status that timed out ends no connection");
        bridge.reconcileNow();
        assertEquals(java.util.Set.of(), bridge.listening());
    }

    @Test
    void aReloadDuringALookIsLookedAtAgain() throws Exception {
        var range = freeBase();
        var bridge = bridge(new EchoGuest(), RexConfig.Tailscale.AUTO, range);
        targets.add(new InstanceRegistry.RexTarget("dev", "10.1.2.5", true));
        tailscale.installed = false;
        tailscale.onStatus = () -> {
            tailscale.onStatus = () -> {};
            bridge.configure(new RexConfig(RexConfig.Tailscale.ON, range));
        };
        bridge.reconcileNow();
        tailscale.installed = true;
        bridge.reconcileNow();
        assertEquals(1, bridge.listening().size(), "the reload's look was not lost to the one under way");
    }

    @Test
    void aConnectionPastTheCapIsClosedOnceItWaitedTooLong() throws Exception {
        var relayed = new CountDownLatch(1);
        GuestRelayStub guest = (instance, in, out) -> {
            relayed.countDown();
            in.transferTo(OutputStream.nullOutputStream());
        };
        var base = freeBase();
        var bridge = new RexTailscaleBridge(tailscale, guest, () -> targets, listings::incrementAndGet, () -> subnet, null,
                caller -> true, () -> listingDown, 1, 100);
        bridges.add(bridge);
        bridge.configure(new RexConfig(RexConfig.Tailscale.ON, base));
        targets.add(new InstanceRegistry.RexTarget("dev", "10.1.2.5", true));
        bridge.reconcileNow();
        closing.add(connect(base.first() + 5));
        assertTrue(relayed.await(5, TimeUnit.SECONDS));
        try (var waiting = connect(base.first() + 5)) {
            // connect() set a read timeout, which would throw where the bridge's close ends the stream
            assertEquals(-1, waiting.getInputStream().read());
        }
    }

    @Test
    void pastTheCapAConnectionWaitsForOneToEnd() throws Exception {
        var inGuest = new AtomicInteger();
        var first = new CountDownLatch(1);
        var second = new CountDownLatch(1);
        GuestRelayStub guest = (instance, in, out) -> {
            if (inGuest.incrementAndGet() == 1) first.countDown(); else second.countDown();
            in.transferTo(OutputStream.nullOutputStream());
        };
        var base = freeBase();
        var bridge = new RexTailscaleBridge(tailscale, guest, () -> targets, listings::incrementAndGet, () -> subnet, null,
                caller -> true, () -> listingDown, 1);
        bridges.add(bridge);
        bridge.configure(new RexConfig(RexConfig.Tailscale.ON, base));
        targets.add(new InstanceRegistry.RexTarget("dev", "10.1.2.5", true));
        bridge.reconcileNow();
        var port = base.first() + 5;

        var one = connect(port);
        one.getOutputStream().write(1);
        one.getOutputStream().flush();
        assertTrue(first.await(5, TimeUnit.SECONDS));
        var two = connect(port);
        closing.add(two);
        two.getOutputStream().write(1);
        two.getOutputStream().flush();
        Eventually.await("the second to wait", bridge::connectionWaits);
        assertEquals(1, second.getCount(), "the second waits while the first is relayed");
        one.close();
        assertTrue(second.await(5, TimeUnit.SECONDS), "and is relayed once the first ends");
    }

    @Test
    void onlyLifecycleEventsThatChangeWhatRunsAskForTheListing() {
        assertTrue(RexTailscaleBridge.relevant("{\"type\":\"lifecycle\",\"metadata\":{\"action\":\"instance-started\"}}"));
        assertTrue(RexTailscaleBridge.relevant("{\"type\":\"lifecycle\",\"metadata\":{\"action\":\"instance-deleted\"}}"));
        assertFalse(RexTailscaleBridge.relevant("{\"type\":\"lifecycle\",\"metadata\":{\"action\":\"image-created\"}}"));
        assertFalse(RexTailscaleBridge.relevant("not json"));
    }

    @Test
    void aPausedInstanceIsFollowedAndSoIsItsResume() {
        // The listing has a paused instance as not running, so its resume must ask for the listing again
        for (var action : List.of("instance-paused", "instance-resumed", "instance-restored")) {
            assertTrue(RexTailscaleBridge.relevant("{\"type\":\"lifecycle\",\"metadata\":{\"action\":\"" + action + "\"}}"), action);
        }
    }

    @Test
    void triesToSubscribeGrowRarerUpToALimit() {
        var retry = RexTailscaleBridge.EVENTS_RETRY_MILLIS;
        assertEquals(retry * 2, RexTailscaleBridge.nextEventsRetry(retry));
        for (int i = 0; i < 20; i++) retry = RexTailscaleBridge.nextEventsRetry(retry);
        assertEquals(RexTailscaleBridge.EVENTS_RETRY_MAX_MILLIS, retry);
    }

    @Test
    void theGuestCommandIsAConstant() {
        assertEquals(List.of("socat", "-", "UNIX-CONNECT:/run/user/1000/rex/server.sock"), RexTailscaleBridge.GUEST_COMMAND);
    }

    /**
     * Closing a removed listener must not hold the bridge monitor: unrelated active listeners take
     * that monitor in {@code currentServed()} for every incoming TLS connection.
     */
    @Test
    void closingARemovedListenerDoesNotBlockConnectionsOnOtherListeners() throws Exception {
        var guest = new EchoGuest();
        var range = freeBase();
        var bridge = bridge(guest, RexConfig.Tailscale.ON, range);
        var a = new InstanceRegistry.RexTarget("a", "10.1.2.5", true);
        var b = new InstanceRegistry.RexTarget("b", "10.1.2.6", true);
        targets.add(a);
        targets.add(b);
        bridge.reconcileNow();
        assertEquals(2, bridge.listening().size());

        var closingEntered = new CountDownLatch(1);
        var releaseClose = new CountDownLatch(1);
        var heldLockDuringClose = new java.util.concurrent.atomic.AtomicBoolean();
        bridge.beforeCloseAll = () -> {
            heldLockDuringClose.set(Thread.holdsLock(bridge));
            closingEntered.countDown();
            try { releaseClose.await(10, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        };

        targets.remove(b);
        var reconciling = Thread.ofVirtual().start(bridge::reconcileNow);
        try {
            assertTrue(closingEntered.await(5, TimeUnit.SECONDS));
            assertFalse(heldLockDuringClose.get(), "closeAll must not run while holding the bridge monitor");
            try (var tls = connect(range.first() + 5)) {
                tls.setSoTimeout(3_000);
                tls.getOutputStream().write("hello\n".getBytes(StandardCharsets.UTF_8));
                tls.getOutputStream().flush();
                assertEquals("HELLO\n", readLine(tls.getInputStream()));
            }
        } finally {
            releaseClose.countDown();
            reconciling.join(5_000);
        }
    }

    // ---- helpers ----

    /** A guest relay written as a lambda, whose command exits 0. */
    @FunctionalInterface
    interface GuestRelayStub extends RexTailscaleBridge.GuestRelay {
        void run(String instance, InputStream in, OutputStream out) throws IOException;

        @Override
        default int relay(String instance, InputStream in, OutputStream out) throws IOException {
            run(instance, in, out);
            return 0;
        }
    }

    /** Upper-cases each line back, and records which instance each connection went to. */
    static final class EchoGuest implements RexTailscaleBridge.GuestRelay {
        final AtomicInteger relays = new AtomicInteger();
        final List<String> instances = new CopyOnWriteArrayList<>();

        @Override
        public int relay(String instance, InputStream in, OutputStream out) throws IOException {
            relays.incrementAndGet();
            instances.add(instance);
            int b;
            while ((b = in.read()) >= 0) {
                out.write(Character.toUpperCase(b));
            }
            return 0;
        }
    }

    private RexTailscaleBridge bridge(RexTailscaleBridge.GuestRelay guest, RexConfig.Tailscale mode, RexConfig.PortRange range) {
        return bridge(guest, mode, range, null);
    }

    private RexTailscaleBridge bridge(RexTailscaleBridge.GuestRelay guest, RexConfig.Tailscale mode, RexConfig.PortRange range,
                                      java.util.function.Supplier<dev.incusspawn.incus.IncusEventStream> events) {
        var bridge = new RexTailscaleBridge(tailscale, guest, () -> targets, listings::incrementAndGet, () -> subnet, events,
                caller -> sources.test(caller), () -> listingDown);
        bridges.add(bridge);
        bridge.configure(new RexConfig(mode, range));
        return bridge;
    }

    /** One instance at 10.1.2.5 served, returning its port. */
    private int listenFor(String instance, RexTailscaleBridge.GuestRelay guest, RexConfig.Tailscale mode) throws Exception {
        var range = freeBase();
        var bridge = bridge(guest, mode, range);
        targets.add(new InstanceRegistry.RexTarget(instance, "10.1.2.5", true));
        bridge.reconcileNow();
        assertEquals(1, bridge.listening().size(), "listening: " + bridge.unbound());
        return range.first() + 5;
    }

    /**
     * A range whose ports for 10.1.2.5 and 10.1.2.6 were both free a moment ago.
     * The base is drawn below every OS's ephemeral range (Linux from 32768, macOS from 49152),
     * so it never sits beside a port the OS just handed out (#3463).
     */
    private static RexConfig.PortRange freeBase() throws IOException {
        var random = ThreadLocalRandom.current();
        for (int attempt = 0; attempt < 200; attempt++) {
            var first = random.nextInt(10_000, 32_000 - 300);
            try (var five = new ServerSocket(first + 5, 1, InetAddress.getLoopbackAddress());
                 var six = new ServerSocket(first + 6, 1, InetAddress.getLoopbackAddress())) {
                return new RexConfig.PortRange(first, first + 300);
            } catch (IOException taken) {
                // try another
            }
        }
        throw new IOException("no free ports");
    }

    private SSLSocket connect(int port) throws Exception {
        var trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("host", tailscale.certificate.leaf());
        var tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trust);
        var context = SSLContext.getInstance("TLS");
        context.init(null, tmf.getTrustManagers(), null);
        var socket = (SSLSocket) context.getSocketFactory().createSocket(InetAddress.getLoopbackAddress(), port);
        var parameters = socket.getSSLParameters();
        parameters.setApplicationProtocols(new String[]{"http/1.1"});
        socket.setSSLParameters(parameters);
        socket.setSoTimeout(5_000);
        socket.startHandshake();
        return socket;
    }

    private static String readLine(InputStream in) throws IOException {
        var line = new StringBuilder();
        int b;
        while ((b = in.read()) >= 0) {
            line.append((char) b);
            if (b == '\n') break;
        }
        return line.toString();
    }

    /** -1 at the end of the stream, a TLS close included; a reset counts as an end too. */
    private static int readOrEnd(InputStream in) {
        try {
            return in.read();
        } catch (IOException ended) {
            return -1;
        }
    }

    /** The host's Tailscale on loopback: admits the owner's other device unless {@link #admit} is false. */
    static final class FakeTailscale implements TailscaleClient {
        final TailscaleCertificate certificate = selfSigned();
        final AtomicInteger statuses = new AtomicInteger();
        final AtomicInteger whois = new AtomicInteger();
        final AtomicInteger certificates = new AtomicInteger();
        volatile boolean admit = true;
        volatile boolean refuseCertificate;
        volatile boolean installed = true;
        volatile boolean tagged;
        volatile boolean reachable = true;
        volatile String name = HOST;
        /** The names the tailnet issues certificates for, or null for the host's own name. */
        volatile List<String> certDomains;
        /** Runs as a status is asked for, before its answer. */
        volatile Runnable onStatus = () -> {};

        @Override
        public TailscaleStatus status() throws TailscaleUnavailable {
            statuses.incrementAndGet();
            onStatus.run();
            if (!reachable) throw new TailscaleUnavailable(TailscaleUnavailable.Reason.UNREACHABLE, "no answer within 5 s");
            if (!installed) throw new TailscaleUnavailable(TailscaleUnavailable.Reason.NOT_INSTALLED, null);
            return new TailscaleStatus(true, List.of(InetAddress.getLoopbackAddress()), name, "nSELF", 11,
                    tagged ? 0 : OWNER, tagged ? "" : "owner@example.com", tagged, certDomains == null ? List.of(name) : certDomains);
        }

        @Override
        public Optional<TailscaleCaller> whois(InetAddress address) {
            whois.incrementAndGet();
            return admit ? Optional.of(new TailscaleCaller("nPHONE", 22, OWNER, 0, "owner@example.com", List.of()))
                    : Optional.empty();
        }

        @Override
        public CertState certState(String domain) {
            return CertState.CACHED;
        }

        @Override
        public TailscaleCertificate certificate(String domain) throws TailscaleUnavailable {
            certificates.incrementAndGet();
            if (refuseCertificate) throw new TailscaleUnavailable(TailscaleUnavailable.Reason.FAILED, "rate limited");
            return certificate;
        }
    }

    /** A P-384 certificate for {@link #HOST}, valid from a day ago for 90 days, as tailscaled's are. */
    static TailscaleCertificate selfSigned() {
        try {
            var generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp384r1"));
            var keys = generator.generateKeyPair();
            var now = System.currentTimeMillis();
            var subject = derDistinguishedName(HOST);
            var tbs = derSequence(concat(
                    derExplicit(0, derInteger(BigInteger.valueOf(2))),
                    derInteger(new BigInteger(64, new SecureRandom())),
                    sha384WithEcdsaAid(),
                    subject,
                    derSequence(concat(derUtcTime(new Date(now - 86_400_000L)), derUtcTime(new Date(now + 89L * 86_400_000L)))),
                    subject,
                    keys.getPublic().getEncoded()));
            var signature = Signature.getInstance("SHA384withECDSA");
            signature.initSign(keys.getPrivate());
            signature.update(tbs);
            var der = derSequence(concat(tbs, sha384WithEcdsaAid(), derBitString(signature.sign())));
            var cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new java.io.ByteArrayInputStream(der));
            return new TailscaleCertificate(keys.getPrivate(), List.of(cert));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
