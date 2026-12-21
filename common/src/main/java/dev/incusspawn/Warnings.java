package dev.incusspawn;

import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Warnings from code that has no caller to hand it a sink.
 * <p>
 * Taking a sink from the caller stays the first choice (see CLAUDE.md). This is for the rest:
 * code several layers below any command, such as the {@code ToolDefLoader} that
 * {@code ToolProxyResolver} builds for account validation, where threading a sink through every
 * caller would mean changing all of them. Such code calls {@link #warn}, which goes to the bound
 * {@link Output} like every other warning ({@link BuildOutput#bind}): stderr by default, the
 * TUI's warning log while the TUI draws.
 * <p>
 * Each output reports a distinct message once. The same definition is often loaded many times in
 * one command (every fresh loader re-reads it), and printing the same line each time helps nobody.
 * The memory belongs to the output, not the process: a build the TUI runs on the released
 * terminal must print a broken file's warning even though the TUI already logged it.
 */
public final class Warnings {

    /** What each output has reported; weak, so an output no longer bound takes its memory along. */
    private static final Map<Output, Set<String>> REPORTED = Collections.synchronizedMap(new WeakHashMap<>());

    /** Whether this thread's warnings are withheld ({@link #withheld}). */
    private static final ThreadLocal<Boolean> WITHHELD = ThreadLocal.withInitial(() -> false);

    /** Where this thread's warnings are kept instead of reported ({@link #collected}), or null. */
    private static final ThreadLocal<List<TerminalText>> COLLECTED = new ThreadLocal<>();

    /** Whether this thread's notices of a wait are collected too ({@link #collectedWithWaits}). */
    private static final ThreadLocal<Boolean> WAITS_COLLECTED = ThreadLocal.withInitial(() -> false);

    private Warnings() {}

    /**
     * Runs {@code work} with this thread's warnings added to {@code into} rather than reported, and
     * returns its result: for work on a thread of its own whose caller reports them later, in
     * sequence with its own lines, as a branch's SSH entry does ({@code RuntimeSetup.SshHostEntry}).
     * A notice of a wait still goes out at once ({@link #warnNow}).
     */
    public static <T> T collected(List<TerminalText> into, Supplier<T> work) {
        var outer = COLLECTED.get();
        COLLECTED.set(into);
        try {
            return work.get();
        } finally {
            COLLECTED.set(outer);
        }
    }

    /**
     * {@link #collected}, notices of a wait included: for work whose caller cannot print anything
     * while it runs, such as the host integrations beside a shell (#3376), where a notice drawn at
     * once would land on the agent's screen. Said later, such a notice describes a wait already over.
     */
    public static <T> T collectedWithWaits(List<TerminalText> into, Supplier<T> work) {
        boolean outer = WAITS_COLLECTED.get();
        WAITS_COLLECTED.set(true);
        try {
            return collected(into, work);
        } finally {
            WAITS_COLLECTED.set(outer);
        }
    }

    /**
     * Runs {@code work} with this thread's warnings withheld, and returns its result: for a check
     * that reads again what another command reports on, as the workshop resolves the proxy's tools,
     * whose problems the proxy itself warns about. Other threads report as before, where binding
     * a silent output ({@link BuildOutput#bind}) would silence every thread.
     */
    public static <T> T withheld(Supplier<T> work) {
        boolean outer = WITHHELD.get();
        WITHHELD.set(true);
        try {
            return work.get();
        } finally {
            WITHHELD.set(outer);
        }
    }

    /**
     * Report a warning, unless the bound output already reported the same message: each line of
     * {@code message} is shown on one line ({@link TerminalText#lines}), since a caller that hands
     * a String has not said which of it isx wrote.
     */
    public static void warn(String message) {
        if (message == null || message.isBlank()) return;
        warn(BuildOutput.current(), TerminalText.lines(message));
    }

    /** {@link #warn(String)} to {@code output}. */
    public static void warn(Output output, String message) {
        if (message == null || message.isBlank()) return;
        warn(output, TerminalText.lines(message));
    }

    /** Report a warning, unless the bound output already reported the same message (#3163). */
    public static void warn(TerminalText message) {
        warn(BuildOutput.current(), message);
    }

    /**
     * {@link #warn(TerminalText)} at once, even while this thread's warnings are {@link #collected}
     * (unless {@link #collectedWithWaits}):
     * for a notice of a wait that is going on, such as a host lock's "waiting", which said later
     * would describe a wait already over.
     */
    public static void warnNow(TerminalText message) {
        if (WAITS_COLLECTED.get()) {
            warn(message);
            return;
        }
        var collecting = COLLECTED.get();
        COLLECTED.remove();
        try {
            warn(BuildOutput.current(), message);
        } finally {
            if (collecting != null) COLLECTED.set(collecting);
        }
    }

    /**
     * Report a warning to {@code output}, unless it already reported the same message: to each of
     * its {@link Output#destinations()} that has not.
     */
    public static void warn(Output output, TerminalText message) {
        if (message == null || message.isBlank() || WITHHELD.get()) return;
        var collecting = COLLECTED.get();
        if (collecting != null) {
            collecting.add(message);
            return;
        }
        for (var destination : output.destinations()) {
            if (reported(destination).add(message.text())) {
                destination.warnAside(message);
            }
        }
    }

    /**
     * Let the bound output report every message again: for a long-running process that re-reads
     * definitions, as the proxy does on each config reload, or an explicit reload in the TUI, so a
     * problem still there is reported again rather than once per process.
     */
    public static void forgetReported() {
        forgetReported(BuildOutput.current());
    }

    /** Let {@code output} report every message again. */
    public static void forgetReported(Output output) {
        output.destinations().forEach(destination -> reported(destination).clear());
    }

    private static Set<String> reported(Output output) {
        return REPORTED.computeIfAbsent(output, o -> ConcurrentHashMap.newKeySet());
    }
}
