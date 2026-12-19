package dev.incusspawn.incus;

import static dev.incusspawn.util.TerminalText.lines;

import dev.incusspawn.util.BuildOutput;

import java.io.IOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.BiConsumer;

public final class FirewallDetector {

    private FirewallDetector() {}

    public sealed interface DetectionResult {
        record UseFirewalld(boolean needsStart) implements DetectionResult {}
        record UseUfw() implements DetectionResult {}
        record NeitherInstalled() implements DetectionResult {}
    }

    public static DetectionResult detect() {
        return decide(
                FirewalldCheck.isInstalled(), FirewalldCheck.isActive(),
                UfwCheck.isActive());
    }

    public static DetectionResult decide(boolean fwdInstalled, boolean fwdActive,
                                         boolean ufwActive) {
        if (fwdActive) return new DetectionResult.UseFirewalld(false);
        if (ufwActive) return new DetectionResult.UseUfw();
        if (fwdInstalled) return new DetectionResult.UseFirewalld(true);
        return new DetectionResult.NeitherInstalled();
    }

    /** A firewall that is installed but not running: the banner's title and why it matters. */
    record Stopped(String title, String diagnostic) {}

    /** What the check asks the host. A probe that could not run throws rather than answering. */
    interface Probes {
        FirewalldCheck.State firewalldState() throws IOException, InterruptedException;
        boolean ufwActive() throws IOException;
        boolean firewalldInstalled();
        boolean ufwInstalled();
    }

    private static final Probes HOST = new Probes() {
        @Override public FirewalldCheck.State firewalldState() throws IOException, InterruptedException {
            return FirewalldCheck.probeState();
        }
        @Override public boolean ufwActive() throws IOException { return UfwCheck.probeActive(); }
        @Override public boolean firewalldInstalled() { return FirewalldCheck.isInstalled(); }
        @Override public boolean ufwInstalled() { return UfwCheck.isInstalled(); }
    };

    /** The firewall that is installed but not running, or null when there is nothing to warn about. */
    static Stopped findStopped(Probes probes) throws IOException, InterruptedException {
        var firewalld = probes.firewalldState();
        if (firewalld == FirewalldCheck.State.ACTIVE || probes.ufwActive()) return null;
        if (probes.firewalldInstalled()) {
            return firewalld == FirewalldCheck.State.FAILED ? FirewalldCheck.CRASHED : FirewalldCheck.STOPPED;
        }
        if (probes.ufwInstalled()) return UfwCheck.STOPPED;
        return null;
    }

    public static String detectDiagnostic() {
        if (!dev.incusspawn.Platform.isLinux()) return null;
        try {
            var stopped = findStopped(HOST);
            return stopped == null ? null : stopped.diagnostic();
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * Warns, through {@code banner}, when a firewall is installed but not running: the TUI's, which
     * cannot print while it draws, puts the title and diagnostic in its warning log. It runs on
     * every branch and start and costs a {@code systemctl is-active firewalld}, so a check that
     * found nothing to warn about is not repeated for the life of the process (#870); a firewall
     * that stops later goes unreported until the next process. One that warned runs again, so a
     * user who starts the firewall from a long-running TUI stops being told it is stopped, and so
     * does one whose probe could not run.
     */
    public static boolean warnIfNotRunning(BiConsumer<String, String> banner) {
        if (!dev.incusspawn.Platform.isLinux()) return false;
        return BRANCH_CHECK.warnIfNotRunning(banner);
    }

    /**
     * {@link #warnIfNotRunning(BiConsumer)} split in two: the probe starts now, on a virtual thread, and
     * {@link Pending#warn()} waits for it and warns. A flow starts it before its other reads and
     * warns where it always did, so the probe's {@code systemctl} runs beside them (#3377).
     */
    public static Pending startCheck() {
        if (!dev.incusspawn.Platform.isLinux()) return Pending.NOTHING;
        return BRANCH_CHECK.start();
    }

    /** A check started by {@link #startCheck()}, warned of once. */
    @FunctionalInterface
    public interface Pending {
        /** A check that was not started: it warns of nothing. */
        Pending NOTHING = banner -> false;

        /** Waits for the probe, then warns as {@link #warnIfNotRunning(BiConsumer)} does; whether it did. */
        boolean warn(BiConsumer<String, String> banner);

        /** {@link #warn(BiConsumer)} as a banner on the terminal. */
        default boolean warn() {
            return warn((title, diagnostic) -> BuildOutput.warnBanner(lines(title), lines(diagnostic)));
        }
    }

    private static final Check BRANCH_CHECK = new Check(HOST);

    /** Remembers a check that found nothing to warn about; any other outcome runs again next time. */
    static final class Check {
        private final Probes probes;
        private volatile boolean quiet;

        Check(Probes probes) {
            this.probes = probes;
        }

        boolean warnIfNotRunning(BiConsumer<String, String> banner) {
            if (quiet) return false;
            Stopped stopped;
            try {
                stopped = findStopped(probes);
            } catch (IOException e) {
                return false; // no answer, so nothing to remember
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            return report(stopped, banner);
        }

        /** {@link #warnIfNotRunning(BiConsumer)} with the probe started now, on a virtual thread. */
        Pending start() {
            if (quiet) return Pending.NOTHING;
            var probe = new FutureTask<>(() -> findStopped(probes));
            Thread.ofVirtual().name("isx-firewall-check").start(probe);
            return banner -> {
                Stopped stopped;
                try {
                    stopped = probe.get();
                } catch (ExecutionException e) {
                    // As the synchronous check: a probe that could not run is no answer, anything else fails the caller
                    if (e.getCause() instanceof RuntimeException r) throw r;
                    if (e.getCause() instanceof Error err) throw err;
                    return false;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
                return report(stopped, banner);
            };
        }

        private boolean report(Stopped stopped, BiConsumer<String, String> banner) {
            if (stopped == null) {
                quiet = true;
                return false;
            }
            banner.accept(stopped.title(), stopped.diagnostic());
            return true;
        }
    }
}
