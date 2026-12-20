package dev.incusspawn.tailscale;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * tailscaled's LocalAPI as a Unix socket, or a loopback port wanting a token, serving canned answers
 * by path, refusing a request without tailscaled's Host header or the token as tailscaled does
 * (its {@code localapi.Handler}: the header first, 401 without a token and 403 for a wrong one).
 */
final class FakeLocalApi implements AutoCloseable {

    record Answer(int code, String body, boolean chunked) {}

    private final Path socket;
    private final String token;
    private final ServerSocketChannel server;
    private final Map<String, Answer> answers = new ConcurrentHashMap<>();
    final List<String> requested = new CopyOnWriteArrayList<>();
    private final java.util.concurrent.atomic.AtomicInteger connections = new java.util.concurrent.atomic.AtomicInteger();
    private final Thread acceptor;

    FakeLocalApi(Path socket) throws IOException {
        this.socket = socket;
        this.token = null;
        server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        server.bind(UnixDomainSocketAddress.of(socket));
        acceptor = Thread.ofVirtual().start(this::serve);
    }

    /** A LocalAPI on a free loopback port, as the standalone macOS app serves it, wanting {@code token}. */
    FakeLocalApi(String token) throws IOException {
        this.socket = null;
        this.token = token;
        server = ServerSocketChannel.open(StandardProtocolFamily.INET);
        server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        acceptor = Thread.ofVirtual().start(this::serve);
    }

    /** The loopback port this server listens on. */
    int port() throws IOException {
        return ((InetSocketAddress) server.getLocalAddress()).getPort();
    }

    FakeLocalApi answer(String path, int code, String body) {
        answers.put(path, new Answer(code, body, false));
        return this;
    }

    FakeLocalApi answerChunked(String path, int code, String body) {
        answers.put(path, new Answer(code, body, true));
        return this;
    }

    /** A client of this server, with short deadlines. */
    TailscaleClient client() {
        return new LocalApiClient(List.of(socket), Duration.ofSeconds(5), Duration.ofSeconds(5));
    }

    /** How many connections were accepted, a request's or not. */
    int connections() {
        return connections.get();
    }

    /** How many requests asked for {@code pathPrefix}. */
    long count(String pathPrefix) {
        return requested.stream().filter(p -> p.startsWith(pathPrefix)).count();
    }

    private void serve() {
        while (server.isOpen()) {
            try (var channel = server.accept()) {
                connections.incrementAndGet();
                handle(channel);
            } catch (IOException closed) {
                return;
            }
        }
    }

    private void handle(SocketChannel channel) throws IOException {
        var head = new ByteArrayOutputStream();
        var buffer = ByteBuffer.allocate(4096);
        while (!head.toString(StandardCharsets.ISO_8859_1).contains("\r\n\r\n")) {
            buffer.clear();
            if (channel.read(buffer) < 0) return;
            head.write(buffer.array(), 0, buffer.position());
        }
        var lines = head.toString(StandardCharsets.ISO_8859_1).split("\n");
        var path = lines[0].split(" ")[1];
        requested.add(path);
        var hostOk = false;
        var tokenOk = token == null;
        var tokenSent = false;
        var basic = token == null ? null
                : Base64.getEncoder().encodeToString((":" + token).getBytes(StandardCharsets.UTF_8));
        for (var line : lines) {
            if (line.strip().equalsIgnoreCase("Host: local-tailscaled.sock")) hostOk = true;
            int colon = line.indexOf(':');
            if (basic != null && colon > 0 && line.substring(0, colon).strip().equalsIgnoreCase("Authorization")
                    && line.substring(colon + 1).strip().regionMatches(true, 0, "Basic ", 0, 6)) {
                tokenSent = true;
                tokenOk = line.substring(colon + 1).strip().substring(6).equals(basic);
            }
        }
        var answer = !hostOk ? new Answer(403, "invalid localapi request\n", false)
                : !tokenOk ? tokenSent ? new Answer(403, "bad password\n", false) : new Answer(401, "auth required\n", false)
                : answers.getOrDefault(path, new Answer(404, "404 page not found\n", false));
        var body = answer.body.getBytes(StandardCharsets.UTF_8);
        var out = new ByteArrayOutputStream();
        out.writeBytes(("HTTP/1.1 " + answer.code + " X\r\n").getBytes(StandardCharsets.US_ASCII));
        if (answer.chunked) {
            out.writeBytes("Transfer-Encoding: chunked\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            int half = body.length / 2;
            for (var part : List.of(java.util.Arrays.copyOfRange(body, 0, half), java.util.Arrays.copyOfRange(body, half, body.length))) {
                if (part.length == 0) continue;
                out.writeBytes((Integer.toHexString(part.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
                out.writeBytes(part);
                out.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
            }
            out.writeBytes("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        } else {
            out.writeBytes(("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.writeBytes(body);
        }
        var bytes = ByteBuffer.wrap(out.toByteArray());
        while (bytes.hasRemaining()) channel.write(bytes);
    }

    @Override
    public void close() throws IOException {
        server.close();
        try {
            acceptor.join(Duration.ofSeconds(5));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
