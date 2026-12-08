package dev.incusspawn.proxy;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerResponse;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Serves a file the proxy keeps on the host's disk without opening it on the event loop.
 * Vert.x's {@code sendFile(String)} resolves the path, opens it and reads its length on the
 * calling thread, which for a response is the event loop every MITM connection shares: a slow
 * disk or a busy filesystem there holds up every instance's traffic. So a cache opens its copy
 * on a worker ({@link #open}, or in a worker step of its own) and hands the open channel to
 * {@link #send}, which closes it once the response is done with it.
 */
final class CachedFile {

    /** Opens a stored file for reading; a test replaces it to see which thread opens. */
    interface Opener {
        FileChannel open(Path file) throws IOException;
    }

    static final Opener READ = file -> FileChannel.open(file, StandardOpenOption.READ);

    static volatile Opener opener = READ;

    private CachedFile() {}

    /** Opens {@code file} on the calling thread, which must be a worker, never the event loop. */
    static FileChannel openHere(Path file) throws IOException {
        return opener.open(file);
    }

    /** Opens {@code file} on an unordered worker; the future completes on the caller's context. */
    static Future<FileChannel> open(Vertx vertx, Path file) {
        return vertx.executeBlocking(() -> openHere(file), false);
    }

    /**
     * Sends {@code length} bytes of {@code channel} from {@code offset} ({@link Long#MAX_VALUE}
     * for the rest of it) and closes the channel when the send ends, whichever way it ends.
     * Vert.x leaves a channel it was handed open, so this is the one place that closes it.
     */
    static Future<Void> send(HttpServerResponse resp, FileChannel channel, long offset, long length) {
        Future<Void> sent;
        try {
            sent = resp.sendFile(channel, offset, length);
        } catch (RuntimeException e) {
            // A response already ended throws instead of failing its future
            closeQuietly(channel);
            return Future.failedFuture(e);
        }
        return sent.andThen(ar -> closeQuietly(channel));
    }

    static void closeQuietly(FileChannel channel) {
        try {
            channel.close();
        } catch (IOException ignored) {
            // Read-only: nothing is lost
        }
    }
}
