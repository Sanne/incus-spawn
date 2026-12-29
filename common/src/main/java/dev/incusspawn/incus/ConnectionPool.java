package dev.incusspawn.incus;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Process-wide keep-alive connection cache for the request path.
 *
 * Usually holds a single warm connection that sequential calls reuse; grows on demand under
 * momentary concurrency (up to {@link #MAX_IDLE}) and evicts connections idle longer than
 * {@link #IDLE_TTL_NANOS} — well under the forwarder's -T 180 so a parked connection is never
 * reaped out from under us, and under incusd's own 30s {@code IdleTimeout}, which closes idle
 * keep-alive connections from its side (a close a lossy tunnel, as vfkit's was, may never deliver to us).
 *
 * It is a CACHE, never a bottleneck: {@link #borrow} returns null on a miss and the caller
 * opens a fresh (overflow) connection; {@link #release} parks a live connection if there is
 * room, otherwise closes it. The real concurrency ceiling stays the transport's fail-open
 * connection semaphore. Long-poll GET /wait requests use the pool too; because a borrowed
 * connection leaves the idle set, a long-poll can't monopolize it — a concurrent call just
 * overflows to a fresh connection.
 */
final class ConnectionPool {

    static final int MAX_IDLE = 4;
    static final long IDLE_TTL_NANOS = 5_000_000_000L; // 5s

    private static final ConnectionPool INSTANCE = new ConnectionPool();

    static ConnectionPool global() { return INSTANCE; }

    private final Map<String, Deque<KeepAliveConnection>> idle = new HashMap<>();
    private final long idleTtlNanos;
    private final LongSupplier nanoTime;
    private java.util.concurrent.ScheduledFuture<?> reaper;

    ConnectionPool() {
        this(IDLE_TTL_NANOS, System::nanoTime);
    }

    /** Test seam: a short TTL, for a test of the timer that closes an expired connection. */
    ConnectionPool(long idleTtlNanos) {
        this(idleTtlNanos, System::nanoTime);
    }

    /** Test seam: a clock the test moves past the TTL. The timer that closes idle connections stays in real time. */
    ConnectionPool(LongSupplier nanoTime) {
        this(IDLE_TTL_NANOS, nanoTime);
    }

    private ConnectionPool(long idleTtlNanos, LongSupplier nanoTime) {
        this.idleTtlNanos = idleTtlNanos;
        this.nanoTime = nanoTime;
    }

    /** A warm, non-expired connection for the path, or null if none is cached. */
    synchronized KeepAliveConnection borrow(String socketPath) {
        var q = idle.get(socketPath);
        if (q == null) return null;
        long now = nanoTime.getAsLong();
        while (!q.isEmpty()) {
            var c = q.pollFirst();
            if (c.healthy() && (now - c.idleSinceNanos()) < idleTtlNanos) {
                return c; // optimistic — the caller finds one the server closed while idle
            }
            c.close(); // dead or expired
        }
        return null;
    }

    /** Park a live connection for reuse if there is room, otherwise close it. */
    synchronized void release(KeepAliveConnection c) {
        if (!c.healthy()) {
            c.close();
            return;
        }
        var q = idle.computeIfAbsent(c.socketPath(), k -> new ArrayDeque<>());
        long now = nanoTime.getAsLong();
        // Reclaim slots held by dead/expired parked connections first, so a fresh healthy
        // connection is never dropped in favour of stale ones sitting in a full deque.
        pruneExpired(q, now);
        if (q.size() >= MAX_IDLE) {
            c.close(); // overflow beyond the retention cap — don't hoard
            return;
        }
        c.markIdle(now);
        q.addLast(c);
        scheduleReapLocked(now);
    }

    private void scheduleReapLocked(long now) {
        if (reaper != null) return;
        long earliest = earliestIdleLocked();
        if (earliest == Long.MAX_VALUE) return;
        long delayNanos = Math.max(1_000_000L, (earliest + idleTtlNanos) - now);
        reaper = TransportTimer.shared().schedule(this::reap, delayNanos, java.util.concurrent.TimeUnit.NANOSECONDS);
    }

    private long earliestIdleLocked() {
        long earliest = Long.MAX_VALUE;
        for (var q : idle.values()) {
            if (!q.isEmpty()) {
                long first = q.peekFirst().idleSinceNanos();
                if (first < earliest) earliest = first;
            }
        }
        return earliest;
    }

    private synchronized void reap() {
        reaper = null;
        long now = nanoTime.getAsLong();
        var it = idle.values().iterator();
        while (it.hasNext()) {
            var q = it.next();
            pruneExpired(q, now);
            if (q.isEmpty()) it.remove();
        }
        scheduleReapLocked(now);
    }

    private void pruneExpired(Deque<KeepAliveConnection> q, long now) {
        q.removeIf(k -> {
            boolean expired = !k.healthy() || (now - k.idleSinceNanos()) >= idleTtlNanos;
            if (expired) k.close();
            return expired;
        });
    }

    /**
     * Closes every parked connection, of every path. A test that counts open connections calls it
     * first, or one another test parked is reaped in the middle of the count (#3427).
     */
    synchronized void closeIdle() {
        for (var q : idle.values()) {
            for (var c : q) c.close();
        }
        idle.clear();
    }

    /** Number of parked (idle) connections for a path — for tests/diagnostics. */
    synchronized int idleCount(String socketPath) {
        var q = idle.get(socketPath);
        return q == null ? 0 : q.size();
    }
}
