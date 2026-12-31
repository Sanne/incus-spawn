package dev.incusspawn.util;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;

/**
 * Sends isx's own HTTP requests with a limit on every wait for the server (#3642):
 * {@code HttpRequest.timeout} alone ends once the headers arrive, so a server silent after them
 * would hold the caller for good. {@code BoundedHttpGateTest} keeps new requests here
 * (design/host-processes.md "isx's own HTTP requests limit the wait for the body").
 */
public final class BoundedHttp {

    private BoundedHttp() {}

    /**
     * Sends {@code request} and answers once its headers arrived. {@code limit} is how long the
     * server may take to answer, and then how long it may send nothing while the body is read.
     * {@code server} names it, as the start of the error's sentence.
     */
    public static Answer send(HttpClient client, HttpRequest.Builder request, Duration limit, String server)
            throws IOException, InterruptedException {
        var response = client.send(request.timeout(limit).build(), HttpResponse.BodyHandlers.ofInputStream());
        return new Answer(response, new StallLimited(response.body(), limit, server));
    }

    /** An answer whose body is still to be read; closing it lets go of what was not. */
    public static final class Answer implements AutoCloseable {
        private final HttpResponse<InputStream> response;
        private final InputStream body;

        private Answer(HttpResponse<InputStream> response, InputStream body) {
            this.response = response;
            this.body = body;
        }

        public int status() {
            return response.statusCode();
        }

        public Optional<String> header(String name) {
            return response.headers().firstValue(name);
        }

        /** The body as it arrives, each read failing when the server sends nothing within the limit. */
        public InputStream stream() {
            return body;
        }

        /** The whole body; {@code what} names it in the {@link BoundedRead.TooLargeException} past {@code maxBytes}. */
        public byte[] body(int maxBytes, String what) throws IOException, InterruptedException {
            try {
                return BoundedRead.readAll(body, maxBytes, what);
            } catch (IOException e) {
                throwIfInterrupted(e);
                throw e;
            }
        }

        /**
         * What arrives of the body, at most {@code maxBytes}: one that stalls or breaks off ends
         * there. For a caller the status already told what happened, to which the body adds detail.
         */
        public byte[] arrived(int maxBytes) throws InterruptedException {
            var arrived = new ByteArrayOutputStream();
            var buffer = new byte[8192];
            try {
                int n;
                while (arrived.size() < maxBytes
                        && (n = body.read(buffer, 0, Math.min(buffer.length, maxBytes - arrived.size()))) >= 0) {
                    arrived.write(buffer, 0, n);
                }
            } catch (IOException e) {
                throwIfInterrupted(e);
            }
            return arrived.toByteArray();
        }

        /** The JDK's body stream reports an interrupt as an IOException, with the thread's flag set again. */
        private static void throwIfInterrupted(IOException e) throws InterruptedException {
            if (!(e.getCause() instanceof InterruptedException)) return;
            Thread.interrupted();
            throw new InterruptedException(e.getMessage());
        }

        @Override
        public void close() throws IOException {
            body.close();
        }
    }
}
