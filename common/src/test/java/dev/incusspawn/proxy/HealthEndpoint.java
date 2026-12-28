package dev.incusspawn.proxy;

import com.sun.net.httpserver.HttpServer;
import dev.incusspawn.BuildInfo;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

/**
 * A proxy's {@code /health} on {@code 127.0.0.1}, answering as a healthy proxy of this very build
 * (no drift), for a test that keeps {@link ProxyHealthCheck} in a flow it counts. The check asks
 * this endpoint's port until it is closed; a bridge at {@code 127.0.0.1} makes the gateway it.
 */
public final class HealthEndpoint implements AutoCloseable {

    private final HttpServer server;
    private final AtomicInteger asked = new AtomicInteger();
    private final CountDownLatch closed = new CountDownLatch(1);

    /** The first {@code unanswered} requests get no answer: they are held until the client leaves or this closes. */
    private HealthEndpoint(IntFunction<byte[]> answer, int unanswered) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> {
            int nth = asked.incrementAndGet();
            if (nth <= unanswered) {
                try {
                    closed.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                exchange.close();
                return;
            }
            var body = answer.apply(nth);
            exchange.sendResponseHeaders(body == null ? 503 : 200, body == null ? -1 : body.length);
            if (body != null) exchange.getResponseBody().write(body);
            exchange.close();
        });
        // A request does not wait for the one before it, which may never be answered
        server.setExecutor(task -> Thread.ofVirtual().start(task));
        server.start();
        ProxyHealthCheck.healthPort = server.getAddress().getPort();
        ProxyHealthCheck.invalidateCache();
    }

    public static HealthEndpoint serve() throws IOException {
        var info = BuildInfo.instance();
        return serving(("{\"status\":\"ok\",\"version\":\"" + info.version() + "\",\"gitSha\":\"" + info.gitSha()
                + "\",\"configDrifted\":false,\"dnsConfigured\":true}").getBytes(StandardCharsets.UTF_8));
    }

    /** As {@link #serve}, from a proxy that reports {@code pid}, as one does to a caller on the host. */
    public static HealthEndpoint reportingPid(long pid) throws IOException {
        var info = BuildInfo.instance();
        return serving(("{\"status\":\"ok\",\"version\":\"" + info.version() + "\",\"gitSha\":\"" + info.gitSha()
                + "\",\"configDrifted\":false,\"dnsConfigured\":true,\"pid\":" + pid + "}").getBytes(StandardCharsets.UTF_8));
    }

    /** As {@link #serve}, answering {@code body} with a 200. */
    public static HealthEndpoint serving(byte[] body) throws IOException {
        return new HealthEndpoint(nth -> body, 0);
    }

    /** As {@link #serving}, from the {@code nth} request on: those before it get no answer, as from a proxy on a busy host. */
    public static HealthEndpoint servingFromRequest(int nth, byte[] body) throws IOException {
        return new HealthEndpoint(any -> body, nth - 1);
    }

    /**
     * A proxy that just started: its {@code nth} answer is the first that says its DNS is set up,
     * and those numbered in {@code failed} are no healthy answer.
     */
    static HealthEndpoint dnsConfiguredFromAnswer(int nth, Integer... failed) throws IOException {
        var failures = Set.of(failed);
        return new HealthEndpoint(n -> failures.contains(n) ? null : ("{\"status\":\"ok\",\"dnsConfigured\":" + (n >= nth) + "}")
                .getBytes(StandardCharsets.UTF_8), 0);
    }

    /** How many times {@code /health} was asked. */
    public int asked() {
        return asked.get();
    }

    @Override
    public void close() {
        closed.countDown();
        server.stop(0);
        ProxyHealthCheck.healthPort = ProxyConfig.DEFAULT_HEALTH_PORT;
        ProxyHealthCheck.invalidateCache();
    }
}
