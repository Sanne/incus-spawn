package dev.incusspawn.proxy;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerRequest;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Reads and drops the rest of a request's body the proxy has answered without reading, then closes
 * its connection: once the body ends, once none has come for {@code idle} milliseconds, or {@code cap}
 * milliseconds after the answer however it keeps coming, so a client trickling bytes cannot hold the
 * connection. These are nginx's {@code lingering_timeout} and {@code lingering_time}. Closed with
 * some of the body unread, the connection is reset, and a client still sending loses the answer with
 * it (#1617, #1623). One timer checks the last read's time, rather than one per chunk.
 * <p>
 * It takes the request's handler, end handler and exception handler.
 */
final class LingeringClose {
    private final Vertx vertx;
    private final ProxyClock clock;
    private final AtomicLong readAt;
    private final Runnable close;
    private final long idle;
    private final long until;
    private long lastRead;
    private long timer;
    private boolean closed;

    /**
     * Runs {@code close} at once when no more of the body is to come: it has ended, or the client was
     * not yet told to send it ({@code bodyComing} false, an {@code Expect: 100-continue} never
     * answered); otherwise once the rest has been read, or the wait is over. {@code readAt} takes
     * {@code clock}'s reading at each read of the rest, which only tests look at.
     */
    static void after(Vertx vertx, ProxyClock clock, HttpServerRequest clientReq, boolean bodyComing, Runnable close,
                      long idle, long cap, AtomicLong readAt) {
        if (!bodyComing || clientReq.isEnded()) {
            close.run();
            return;
        }
        new LingeringClose(vertx, clock, clientReq, close, idle, cap, readAt);
    }

    private LingeringClose(Vertx vertx, ProxyClock clock, HttpServerRequest clientReq, Runnable close, long idle, long cap,
                           AtomicLong readAt) {
        this.vertx = vertx;
        this.clock = clock;
        this.readAt = readAt;
        this.close = close;
        this.idle = idle;
        lastRead = nowMillis();
        until = lastRead + cap;
        timer = clock.setTimer(vertx, Math.min(idle, cap), this::check);
        clientReq.handler(ignored -> read());
        clientReq.endHandler(v -> close());
        // The connection closed first: nothing is left to close
        clientReq.exceptionHandler(err -> {
            closed = true;
            clock.cancelTimer(vertx, timer);
        });
        clientReq.resume();
    }

    private void check(long id) {
        if (closed) return;
        var now = nowMillis();
        var next = Math.min(lastRead + idle, until);
        if (now >= next) close();
        else timer = clock.setTimer(vertx, next - now, this::check);
    }

    private void close() {
        if (closed) return;
        closed = true;
        clock.cancelTimer(vertx, timer);
        close.run();
    }

    private void read() {
        var now = clock.nanoTime();
        lastRead = now / 1_000_000;
        readAt.set(now);
    }

    private long nowMillis() {
        return clock.nanoTime() / 1_000_000;
    }
}
