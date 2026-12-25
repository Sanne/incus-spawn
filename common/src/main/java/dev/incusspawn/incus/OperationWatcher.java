package dev.incusspawn.incus;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * One {@code /1.0/events?type=operation} subscription that tells every exec of a fan-out when its
 * operation ended, in place of a {@code /wait} long-poll per exec (#2626). Each exec registers its
 * operation's id right after its post, before it opens its sockets: with {@code wait-for-websocket}
 * Incus starts the command only once they are connected, so the end cannot come first. An operation
 * that fails before that, or one nobody registered yet, is kept among the last few ends.
 *
 * <p>When the subscription ends, every waiter is told it is {@link #LOST} and goes back to
 * {@code /wait}, as does every exec registered after.
 */
final class OperationWatcher implements AutoCloseable {

    /** How an operation ended: its status, its own metadata (an exec's {@code return}) and Incus's reason when it failed. */
    record End(String status, JqValue metadata, String err) {}

    /** What {@link Waiter#await} answers once the subscription is gone: ask {@code /wait} instead. */
    static final End LOST = new End("", null, "");

    // Ends no waiter was registered for yet: bounded, since every client's operations are seen
    private static final int KEPT_ENDS = 256;

    private final IncusEventStream stream;
    // Read and changed only while holding unclaimed's monitor, as unclaimed is
    private final Map<String, CompletableFuture<End>> waiters = new HashMap<>();
    private final Map<String, End> unclaimed = new LinkedHashMap<>(16, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, End> eldest) {
            return size() > KEPT_ENDS;
        }
    };
    // Set under the same monitor, so no waiter is added after it; volatile for lost(), which takes no lock
    private volatile boolean lost;

    OperationWatcher(IncusEventStream stream) {
        this.stream = stream;
        Thread.ofVirtual().name("incus-operation-events").start(this::read);
    }

    /** Whether the subscription has ended: a new batch opens another. */
    boolean lost() { return lost; }

    /** Watch for the end of operation {@code id}; {@link Waiter#close} when done with it. */
    Waiter register(String id) {
        var future = new CompletableFuture<End>();
        synchronized (unclaimed) {
            var end = unclaimed.remove(id);
            if (end != null) future.complete(end);
            else if (lost) future.complete(LOST);
            else waiters.put(id, future);
        }
        return new Waiter(id, future);
    }

    /** For tests: number of active waiters still registered. */
    int waiterCount() {
        synchronized (unclaimed) {
            return waiters.size();
        }
    }

    final class Waiter implements AutoCloseable {
        private final String id;
        private final CompletableFuture<End> end;

        private Waiter(String id, CompletableFuture<End> end) {
            this.id = id;
            this.end = end;
        }

        /** The operation's end, {@link #LOST}, or null when it has not ended within {@code nanos}. */
        End await(long nanos) {
            try {
                return end.get(Math.max(nanos, 0), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IncusException("interrupted waiting for operation " + id);
            } catch (ExecutionException e) {
                return LOST; // never completed exceptionally; kept total
            }
        }

        @Override
        public void close() {
            synchronized (unclaimed) {
                waiters.remove(id, end);
            }
        }
    }

    private void read() {
        try {
            byte[] message;
            while ((message = stream.nextBytes()) != null) {
                End end;
                String id;
                try {
                    var event = JqValues.parseStrict(message);
                    if (!"operation".equals(event.pathText("type", ""))) continue;
                    var op = event.getField("metadata");
                    id = op.pathText("id", "");
                    var status = op.pathText("status", "");
                    if (id.isEmpty() || IncusApi.isUnfinished(status) || "Cancelling".equals(status)) continue;
                    end = new End(status, op.getField("metadata"), op.pathText("err", ""));
                } catch (RuntimeException unreadable) {
                    continue; // an event we cannot read ends nothing; its exec's limit still holds
                }
                CompletableFuture<End> waiter;
                synchronized (unclaimed) {
                    waiter = waiters.remove(id);
                    if (waiter == null) unclaimed.put(id, end);
                }
                if (waiter != null) waiter.complete(end);
            }
        } catch (IOException ignored) {
            // the subscription is gone: every waiter asks /wait instead
        } finally {
            List<CompletableFuture<End>> remaining;
            synchronized (unclaimed) {
                lost = true;
                remaining = new ArrayList<>(waiters.values());
                waiters.clear();
            }
            for (var waiter : remaining) waiter.complete(LOST);
            stream.close();
        }
    }

    @Override
    public void close() {
        stream.close(); // ends read(), which tells every waiter left
    }
}
