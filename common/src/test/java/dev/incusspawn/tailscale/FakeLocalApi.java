package dev.incusspawn.tailscale;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * tailscaled's LocalAPI as a Unix socket serving canned answers by path, refusing a request
 * without tailscaled's Host header as tailscaled does.
 */
final class FakeLocalApi implements AutoCloseable {

    record Answer(int code, String body, boolean chunked) {}

    private final Path socket;
    private final ServerSocketChannel server;
    private final Map<String, Answer> answers = new ConcurrentHashMap<>();
    final List<String> requested = new CopyOnWriteArrayList<>();
    private final Thread acceptor;

    FakeLocalApi(Path socket) throws IOException {
        this.socket = socket;
        server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        server.bind(UnixDomainSocketAddress.of(socket));
        acceptor = Thread.ofVirtual().start(this::serve);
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
        return new LocalApiClient(() -> Optional.of(socket), Duration.ofSeconds(5), Duration.ofSeconds(5));
    }

    /** How many requests asked for {@code pathPrefix}. */
    long count(String pathPrefix) {
        return requested.stream().filter(p -> p.startsWith(pathPrefix)).count();
    }

    private void serve() {
        while (server.isOpen()) {
            try (var channel = server.accept()) {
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
        for (var line : lines) {
            if (line.strip().equalsIgnoreCase("Host: local-tailscaled.sock")) hostOk = true;
        }
        var answer = !hostOk ? new Answer(403, "invalid localapi request\n", false)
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
