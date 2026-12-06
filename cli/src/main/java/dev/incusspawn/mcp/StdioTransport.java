package dev.incusspawn.mcp;

import dev.incusspawn.util.ByteLines;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** The stdio transport: one JSON-RPC message per line, UTF-8, in both directions. */
final class StdioTransport implements McpTransport {

    private final ByteLines in;
    private final OutputStream out;

    StdioTransport(InputStream in, OutputStream out) {
        this.in = new ByteLines(in);
        this.out = out;
    }

    @Override
    public byte[] read() throws IOException {
        byte[] line;
        do {
            line = in.next();
        } while (line != null && ByteLines.isBlank(line));
        return line;
    }

    @Override
    public void send(String json) throws IOException {
        // Messages must not contain embedded newlines; compact JSON output never does.
        var encoded = json.getBytes(StandardCharsets.UTF_8);
        // One write: the stream is an unbuffered FileOutputStream, so each write is a syscall.
        var bytes = java.util.Arrays.copyOf(encoded, encoded.length + 1);
        bytes[encoded.length] = '\n';
        synchronized (out) {
            out.write(bytes);
            out.flush();
        }
    }
}
