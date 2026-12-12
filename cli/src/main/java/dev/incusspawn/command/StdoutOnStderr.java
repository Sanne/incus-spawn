package dev.incusspawn.command;

import dev.incusspawn.util.Subprocess;

import java.util.concurrent.Callable;

/**
 * Points {@code System.out} at stderr while a command in a machine format gets its answer
 * (#1036): stdout holds only its results, so whatever prints progress or notes on the way there
 * goes to stderr. A gate of {@code RawOutputGateTest}, as {@code StdioGuard} is for {@code isx mcp}.
 */
final class StdoutOnStderr {

    private StdoutOnStderr() {}

    /** Whether {@link #during} is running: a child handed the terminal must not write to stdout either. */
    private static volatile boolean active;

    static <T> T during(Callable<T> work) throws Exception {
        var out = System.out;
        var wasActive = active;
        System.setOut(System.err);
        active = true;
        try {
            return work.call();
        } finally {
            active = wasActive;
            System.setOut(out);
        }
    }

    /**
     * Hands a child the terminal, its stdout copied to stderr while {@link #during} runs: a child
     * given this process's streams ({@code sudo -v}, say) would otherwise write its output into the
     * results a script reads on stdout (#2075).
     */
    static Subprocess.Ready terminal(Subprocess.TerminalStage stage) {
        return active ? stage.relayed(System.out) : stage.wholeTerminal();
    }
}
