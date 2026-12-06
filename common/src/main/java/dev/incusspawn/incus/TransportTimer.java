package dev.incusspawn.incus;

import java.util.concurrent.ScheduledThreadPoolExecutor;

/**
 * The one scheduler for request deadlines and keepalive ticks: {@link UnixSocketTransport},
 * {@link IncusApi}'s keepalive and {@code VmAgentClient} share it, instead of a sleeping thread
 * per request or exec.
 */
public final class TransportTimer {

    // Lazily started at runtime so native-image build never spawns a scheduler thread in the image heap.
    private static volatile ScheduledThreadPoolExecutor timer;

    private TransportTimer() {}

    public static ScheduledThreadPoolExecutor shared() {
        var t = timer;
        if (t != null) return t;
        synchronized (TransportTimer.class) {
            t = timer;
            if (t == null) {
                var exec = new ScheduledThreadPoolExecutor(1, r -> {
                    var thread = new Thread(r, "isx-transport-timers");
                    thread.setDaemon(true);
                    return thread;
                });
                exec.setRemoveOnCancelPolicy(true);
                timer = t = exec;
            }
            return t;
        }
    }
}
