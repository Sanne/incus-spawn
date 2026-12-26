package dev.incusspawn.config;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.number;

import dev.incusspawn.Warnings;
import dev.incusspawn.incus.IncusClient.ReadyTimeouts;

import java.time.Duration;
import java.util.Map;

/**
 * {@code ready-timeouts:} in config.yaml: how long {@code waitForReady} waits
 * for a container or VM to answer exec, and how long {@code isx proxy install}
 * and {@code isx proxy start} wait for the proxy to become healthy.
 * Durations are written {@code 30s}, {@code 2m}, {@code 5m}; a blank or
 * unreadable value means the built-in default.
 *
 * <pre>{@code
 * ready-timeouts:
 *   container: 60s
 *   vm: 3m
 *   proxy: 30s
 * }</pre>
 *
 * <p>Read from the raw YAML value rather than bound by Jackson: a mistyped section
 * must not fail the whole config.yaml.
 */
public record ReadyTimeoutsConfig(String container, String vm, String proxy) {

    static ReadyTimeoutsConfig of(Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof Map<?, ?> map)) return new ReadyTimeoutsConfig(null, null, null);
        return new ReadyTimeoutsConfig(scalar(map.get("container")), scalar(map.get("vm")),
                scalar(map.get("proxy")));
    }

    private static String scalar(Object value) {
        return value instanceof String || value instanceof Number ? String.valueOf(value) : null;
    }

    /** Load from config.yaml; returns {@link ReadyTimeouts#DEFAULT} when absent or unreadable. */
    public static ReadyTimeouts fromConfig() {
        try {
            return resolvedFrom(SpawnConfig.load());
        } catch (Exception e) {
            return ReadyTimeouts.DEFAULT;
        }
    }

    /** What {@code config} sets; {@link ReadyTimeouts#DEFAULT} when it sets none. */
    public static ReadyTimeouts resolvedFrom(SpawnConfig config) {
        var timeouts = config.readyTimeouts();
        return timeouts != null ? timeouts.resolve() : ReadyTimeouts.DEFAULT;
    }

    /** Resolve to a {@link ReadyTimeouts}, filling in defaults for unset values. */
    public ReadyTimeouts resolve() {
        var d = ReadyTimeouts.DEFAULT;
        return new ReadyTimeouts(
                or(ArtifactCacheConfig.parseDuration(container), d.container()),
                or(ArtifactCacheConfig.parseDuration(vm), d.vm()),
                d.agentFailureGrace(),
                d.consoleCheckInterval(),
                d.gatedProbeInterval());
    }

    /**
     * The proxy start/install timeout in seconds, or {@code defaultSeconds} when
     * unset. Warns when a value is present but unreadable.
     */
    public int proxySeconds(int defaultSeconds) {
        if (proxy == null) return defaultSeconds;
        var parsed = ArtifactCacheConfig.parseDuration(proxy);
        if (parsed == null) {
            Warnings.warn(format("ready-timeouts.proxy in config.yaml is '%s', which is not a duration,"
                    + " so isx waits the default %ss. Write it with a unit: 30s, 1m or 2h.", line(proxy), number(defaultSeconds)));
            return defaultSeconds;
        }
        long seconds = parsed.toSeconds();
        if (seconds <= 0) return defaultSeconds;
        if (seconds > Integer.MAX_VALUE) return defaultSeconds;
        return (int) seconds;
    }

    /**
     * The proxy start/install timeout in seconds from config.yaml, or
     * {@code defaultSeconds} when absent, unreadable, or config fails to load.
     */
    public static int proxySecondsFromConfig(int defaultSeconds) {
        try {
            var config = SpawnConfig.load().readyTimeouts();
            return config != null ? config.proxySeconds(defaultSeconds) : defaultSeconds;
        } catch (Exception e) {
            return defaultSeconds;
        }
    }

    private static Duration or(Duration parsed, Duration fallback) {
        return parsed != null ? parsed : fallback;
    }
}
