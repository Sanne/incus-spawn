package dev.incusspawn.proxy;

import dev.incusspawn.util.Eventually;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.http.RequestOptions;

import java.net.ServerSocket;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The proxy's single-flight DNS cache. The lookup is held open on a latch so each test
 * controls exactly when it finishes relative to the other callers.
 */
class DnsCacheTest {

    static Vertx vertx;

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void stopVertx() throws Exception {
        if (vertx != null) {
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /** A proxy whose lookups count themselves and wait for {@link #release}. */
    static class GatedProxy extends MitmProxy {
        final AtomicInteger lookups = new AtomicInteger();
        final CountDownLatch release = new CountDownLatch(1);
        volatile List<String> answer = List.of("192.0.2.1");
        volatile boolean fail;

        GatedProxy() {
            super(vertx, "127.0.0.1", 0, 0, "127.0.0.1",
                    new ProxyCredentials("", "", false, "", "", List.of()));
        }

        @Override
        List<String> lookupHost(String host) throws Exception {
            lookups.incrementAndGet();
            assertTrue(release.await(5, TimeUnit.SECONDS), "lookup was never released");
            if (fail) throw new UnknownHostException(host);
            return answer;
        }
    }

    private static <T> T await(Future<T> f) throws Exception {
        return f.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void concurrentCallersShareOneLookupAndItIsCached() throws Exception {
        var proxy = new GatedProxy();
        var first = proxy.upstream.resolveHost("example.test");
        var second = proxy.upstream.resolveHost("example.test");
        proxy.release.countDown();

        assertEquals("192.0.2.1", await(first));
        assertEquals("192.0.2.1", await(second));
        assertEquals("192.0.2.1", await(proxy.upstream.resolveHost("example.test")));
        assertEquals(1, proxy.lookups.get(), "One lookup must serve every caller until it expires");
    }

    @Test
    void lookupFinishingAfterAnOverrideDoesNotReplaceIt() throws Exception {
        var proxy = new GatedProxy();
        var pending = proxy.upstream.resolveHost("example.test");
        proxy.upstream.overrideDns("example.test", "198.51.100.7");
        proxy.release.countDown();

        assertEquals("192.0.2.1", await(pending), "Callers already waiting get the lookup's answer");
        assertEquals("198.51.100.7", await(proxy.upstream.resolveHost("example.test")),
                "The override was written after the lookup started, so it must win");
    }

    @Test
    void failedLookupAfterAnOverrideDoesNotDropIt() throws Exception {
        var proxy = new GatedProxy();
        proxy.fail = true;
        var pending = proxy.upstream.resolveHost("example.test");
        proxy.upstream.overrideDns("example.test", "198.51.100.7");
        proxy.release.countDown();

        assertThrows(Exception.class, () -> await(pending));
        assertEquals("198.51.100.7", await(proxy.upstream.resolveHost("example.test")));
        assertEquals(1, proxy.lookups.get());
    }

    /**
     * A client may ask for any name under an intercepted domain. A burst of them, with a resolver that
     * does not answer, must leave every shared worker free for the disk work of other instances' cache
     * hits, and must not hold up the lookup of a configured name (#3644).
     */
    @Test
    void aBurstOfNamesThatHangLeavesTheWorkersAndConfiguredNamesAlone() throws Exception {
        var hang = new CountDownLatch(1);
        var hanging = new AtomicInteger();
        var proxy = new GatedProxy() {
            @Override
            List<String> lookupHost(String host) throws Exception {
                if (host.equals("api.anthropic.com")) return List.of("192.0.2.9");
                hanging.incrementAndGet();
                assertTrue(hang.await(20, TimeUnit.SECONDS), "lookup was never released");
                return List.of("192.0.2.1");
            }
        };
        var clock = new AdvancingClock();
        proxy.upstream.clock = clock;
        var workers = VertxOptions.DEFAULT_WORKER_POOL_SIZE;
        var workersRunning = new CountDownLatch(workers);
        try {
            var burst = new ArrayList<Future<String>>();
            for (int i = 0; i < 2 * workers; i++) burst.add(proxy.upstream.resolveHost("h" + i + ".api.anthropic.com"));
            Eventually.await("the first ones are looked up", () -> hanging.get() >= Upstream.CLIENT_NAMED_LOOKUPS_AT_ONCE);

            for (int i = 0; i < workers; i++) {
                vertx.executeBlocking(() -> {
                    workersRunning.countDown();
                    return workersRunning.await(10, TimeUnit.SECONDS);
                }, false);
            }
            assertTrue(workersRunning.await(10, TimeUnit.SECONDS), "no lookup holds a shared worker");
            assertEquals("192.0.2.9", await(proxy.upstream.resolveHost("api.anthropic.com")));

            // Those still waiting when a client would have given up connecting are not looked up any more
            clock.advance(Duration.ofMillis(proxy.upstream.connectTimeoutMillis + 1));
            hang.countDown();
            for (int i = 0; i < burst.size(); i++) {
                var lookup = burst.get(i);
                if (i < Upstream.CLIENT_NAMED_LOOKUPS_AT_ONCE) assertEquals("192.0.2.1", await(lookup));
                else assertThrows(Exception.class, () -> await(lookup));
            }
            assertEquals(Upstream.CLIENT_NAMED_LOOKUPS_AT_ONCE, hanging.get());
        } finally {
            hang.countDown();
        }
    }

    /**
     * api.github.com is under an intercepted wildcard and not a configured name itself. Once DNS has
     * answered for such a host, names that hang do not hold up its later lookups, an HTTP request's or
     * a WebSocket's, even after a refresh of it failed.
     */
    @Test
    void aHostDnsHasAnsweredForIsNotHeldUpByNamesThatHang() throws Exception {
        var real = "real.api.anthropic.com";
        var hang = new CountDownLatch(1);
        var hanging = new AtomicInteger();
        var proxy = new GatedProxy() {
            @Override
            List<String> lookupHost(String host) throws Exception {
                if (host.equals(real)) {
                    if (fail) throw new UnknownHostException(host);
                    return List.of("192.0.2.9");
                }
                hanging.incrementAndGet();
                assertTrue(hang.await(20, TimeUnit.SECONDS), "lookup was never released");
                return List.of("192.0.2.1");
            }
        };
        proxy.upstream.dnsCacheTtlMillis = 0;
        try {
            assertEquals("192.0.2.9", await(proxy.upstream.resolveHost(real)));
            proxy.fail = true;
            assertThrows(Exception.class, () -> await(proxy.upstream.resolveHost(real)));
            proxy.fail = false;

            for (int i = 0; i < Upstream.CLIENT_NAMED_LOOKUPS_AT_ONCE; i++) proxy.upstream.resolveHost("h" + i + ".api.anthropic.com");
            Eventually.await("every thread for made-up names is held", () -> hanging.get() == Upstream.CLIENT_NAMED_LOOKUPS_AT_ONCE);
            assertEquals("192.0.2.9", await(proxy.upstream.resolveHost(real)));
            assertEquals(List.of("192.0.2.9"), await(proxy.upstream.lookUp(real)));
        } finally {
            hang.countDown();
        }
    }

    /**
     * quay.io redirects to cdn01.quay.io: a redirect's host is not a made-up name, though it is under an
     * intercepted domain, even while a client that asked for that same name still waits for its lookup.
     */
    @Test
    void aRedirectsHostUnderAnInterceptedDomainIsNotHeldUpByNamesThatHang() throws Exception {
        var hang = new CountDownLatch(1);
        var hanging = new AtomicInteger();
        var lookedUp = new CountDownLatch(1);
        var proxy = new GatedProxy() {
            @Override
            List<String> lookupHost(String host) throws Exception {
                if (host.equals("cdn.api.anthropic.com")) {
                    lookedUp.countDown();
                    throw new UnknownHostException(host);
                }
                hanging.incrementAndGet();
                assertTrue(hang.await(20, TimeUnit.SECONDS), "lookup was never released");
                return List.of("192.0.2.1");
            }
        };
        try {
            for (int i = 0; i < Upstream.CLIENT_NAMED_LOOKUPS_AT_ONCE; i++) proxy.upstream.resolveHost("h" + i + ".api.anthropic.com");
            Eventually.await("every thread for made-up names is held", () -> hanging.get() == Upstream.CLIENT_NAMED_LOOKUPS_AT_ONCE);
            var asked = proxy.upstream.resolveHost("cdn.api.anthropic.com");
            assertFalse(asked.isComplete());
            var options = new RequestOptions().setHost("cdn.api.anthropic.com").setPort(443);
            assertThrows(Exception.class, () -> await(proxy.upstream.requestToGivenHost(null, options)));
            assertEquals(0, lookedUp.getCount(), "the redirect's host was looked up while the others hang");
        } finally {
            hang.countDown();
        }
    }

    @Test
    void failedLookupIsNotCached() throws Exception {
        var proxy = new GatedProxy();
        proxy.fail = true;
        proxy.release.countDown();
        assertThrows(Exception.class, () -> await(proxy.upstream.resolveHost("example.test")));

        proxy.fail = false;
        assertEquals("192.0.2.1", await(proxy.upstream.resolveHost("example.test")));
        assertEquals(2, proxy.lookups.get(), "A failure must be retried, not served from the cache");
    }

    @Test
    void refreshKeepsTheAddressInUseWhileDnsStillListsIt() throws Exception {
        var proxy = new GatedProxy();
        proxy.upstream.dnsCacheTtlMillis = 0;
        proxy.release.countDown();
        proxy.answer = List.of("192.0.2.1", "192.0.2.2");
        assertEquals("192.0.2.1", await(proxy.upstream.resolveHost("example.test")));

        proxy.answer = List.of("192.0.2.2", "192.0.2.1");
        assertEquals("192.0.2.1", await(proxy.upstream.resolveHost("example.test")),
                "A reordered answer must not move the host off a warm connection");

        proxy.answer = List.of("192.0.2.2", "192.0.2.3");
        assertEquals("192.0.2.2", await(proxy.upstream.resolveHost("example.test")),
                "Once DNS stops listing the address, the first one listed is taken");
        assertEquals(3, proxy.lookups.get());
    }

    @Test
    void failedConnectDropsTheCachedAddress() throws Exception {
        var proxy = new GatedProxy();
        proxy.release.countDown();
        proxy.answer = List.of("127.0.0.1", "127.0.0.2");
        assertEquals("127.0.0.1", await(proxy.upstream.resolveHost("example.test")));

        int closedPort;
        try (var socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        proxy.upstream.createClients();
        try {
            var options = new RequestOptions().setHost("example.test").setPort(closedPort);
            assertThrows(Exception.class, () -> await(proxy.upstream.requestWithAsyncDns(options)));
        } finally {
            proxy.upstream.closeClients();
        }

        proxy.answer = List.of("127.0.0.2", "127.0.0.1");
        assertEquals("127.0.0.2", await(proxy.upstream.resolveHost("example.test")),
                "An address that refused a connection must be resolved again, not kept");
        assertEquals(2, proxy.lookups.get());
    }

    @Test
    void failedConnectDuringARefreshIsNotKept() throws Exception {
        var proxy = new GatedProxy();
        proxy.upstream.dnsCacheTtlMillis = 0;
        proxy.upstream.overrideDns("example.test", "127.0.0.1");
        var refreshing = proxy.upstream.resolveHost("example.test");
        // A request that got 127.0.0.1 before the entry expired fails to connect now
        proxy.upstream.forgetAddress("example.test", "127.0.0.1");
        proxy.answer = List.of("127.0.0.2", "127.0.0.1");
        proxy.release.countDown();

        assertEquals("127.0.0.2", await(refreshing),
                "The refresh must not keep an address that failed while it was in flight");
    }

    @Test
    void failedConnectToAnotherAddressDuringARefreshKeepsTheAddressInUse() throws Exception {
        var proxy = new GatedProxy();
        proxy.upstream.dnsCacheTtlMillis = 0;
        proxy.upstream.overrideDns("example.test", "127.0.0.1");
        var refreshing = proxy.upstream.resolveHost("example.test");
        proxy.upstream.forgetAddress("example.test", "127.0.0.2");
        proxy.answer = List.of("127.0.0.2", "127.0.0.1");
        proxy.release.countDown();

        assertEquals("127.0.0.1", await(refreshing));
    }

    @Test
    void theCacheHoldsAtMostItsBoundOfHosts() throws Exception {
        var proxy = new GatedProxy();
        proxy.release.countDown();
        proxy.upstream.maxDnsHosts = 8;
        for (int i = 0; i < 100; i++) await(proxy.upstream.resolveHost("h" + i + ".example.test"));
        assertTrue(proxy.upstream.dnsHosts() <= 8,
                "Every name a client asks for under a wildcard must not stay for good: " + proxy.upstream.dnsHosts());
        assertEquals("192.0.2.1", await(proxy.upstream.resolveHost("h99.example.test")));
    }

    @Test
    void pruningLeavesALookupInFlight() throws Exception {
        var proxy = new GatedProxy();
        proxy.upstream.maxDnsHosts = 4;
        var pending = proxy.upstream.resolveHost("slow.example.test");
        for (int i = 0; i < 3; i++) proxy.upstream.overrideDns("h" + i + ".example.test", "198.51.100.7");
        // A new name over the bound prunes while slow.example.test is still being looked up
        var next = proxy.upstream.resolveHost("next.example.test");
        proxy.release.countDown();
        assertEquals("192.0.2.1", await(pending));
        assertEquals("192.0.2.1", await(next));
        assertEquals("192.0.2.1", await(proxy.upstream.resolveHost("slow.example.test")));
        assertEquals(2, proxy.lookups.get(), "The lookup in flight was kept, and its answer cached");
    }

    @Test
    void theMismatchCacheHoldsAtMostItsBoundOfInstances() {
        var proxy = new GatedProxy();
        for (int i = 0; i < MitmProxy.MAX_CACHED_MISMATCHES * 3; i++) {
            proxy.refuseIfUnservable(new dev.incusspawn.proxy.InstanceRegistry.InstanceAccounts(
                    "box-" + i, java.util.Map.of("claude", "work"), java.util.Map.of()), "api.anthropic.com");
        }
        assertTrue(proxy.cachedMismatches() <= MitmProxy.MAX_CACHED_MISMATCHES,
                "An instance branched and destroyed must not stay cached until a reload: " + proxy.cachedMismatches());
    }
}
