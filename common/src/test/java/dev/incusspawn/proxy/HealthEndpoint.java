package dev.incusspawn.proxy;

import com.sun.net.httpserver.HttpServer;
import dev.incusspawn.BuildInfo;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A proxy's {@code /health} on {@code 127.0.0.1}, answering as a healthy proxy of this very build
 * (no drift), for a test that keeps {@link ProxyHealthCheck} in a flow it counts. The check asks
 * this endpoint's port until it is closed; a bridge at {@code 127.0.0.1} makes the gateway it.
 */
public final class HealthEndpoint implements AutoCloseable {

    private final HttpServer server;
    private final AtomicInteger asked = new AtomicInteger();

    private HealthEndpoint(byte[] body) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> {
            asked.incrementAndGet();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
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
        return new HealthEndpoint(body);
    }

    /** How many times {@code /health} was asked. */
    public int asked() {
        return asked.get();
    }

    @Override
    public void close() {
        server.stop(0);
        ProxyHealthCheck.healthPort = ProxyConfig.DEFAULT_HEALTH_PORT;
        ProxyHealthCheck.invalidateCache();
    }
}
