package dev.incusspawn.util;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * {@link BoundedHttp}'s response body, whose read fails when nothing arrives within {@code limit} (#3622): an HTTP
 * request's own timeout ends once the headers arrive. Only the wait for the server counts, never
 * the time the caller takes between two reads.
 */
final class StallLimited extends InputStream {
    private final InputStream body;
    private final Duration limit;
    private final String server;

    /** {@code server} names who went silent, as the start of the error's sentence. */
    StallLimited(InputStream body, Duration limit, String server) {
        this.body = body;
        this.limit = limit;
        this.server = server;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        var arrived = new CompletableFuture<Void>();
        // Closing the body is what ends a read blocked on it
        arrived.orTimeout(limit.toMillis(), TimeUnit.MILLISECONDS).whenComplete((v, stalled) -> {
            if (stalled != null) closeQuietly();
        });
        int n;
        try {
            n = body.read(b, off, len);
        } catch (IOException e) {
            throw arrived.complete(null) ? e : stalled();
        }
        if (!arrived.complete(null)) throw stalled();
        return n;
    }

    @Override
    public int read() throws IOException {
        var one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
    }

    private IOException stalled() {
        return new IOException(server + " sent nothing for " + limit.toSeconds()
                + " s, so isx stopped waiting for the rest of its answer");
    }

    private void closeQuietly() {
        try {
            body.close();
        } catch (IOException ignored) {
            // The read it was to end reports the stall
        }
    }

    @Override
    public void close() throws IOException {
        body.close();
    }
}
