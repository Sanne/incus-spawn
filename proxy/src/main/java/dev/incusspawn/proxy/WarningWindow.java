package dev.incusspawn.proxy;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Rate-limits a warning a guest can repeat at will: each key is logged once per five-minute
 * window, up to {@link #LIMIT} keys a window. A burst can suppress warnings for five minutes,
 * never for the proxy's whole lifetime.
 */
final class WarningWindow {
    static final int LIMIT = 256;
    static final long WINDOW_NANOS = TimeUnit.MINUTES.toNanos(5);
    private final Set<String> warned = new HashSet<>();
    private long startedAt;

    synchronized boolean shouldLog(String key, long now) {
        if (warned.isEmpty() || now - startedAt >= WINDOW_NANOS) {
            warned.clear();
            startedAt = now;
        }
        return warned.size() < LIMIT && warned.add(key);
    }
}
