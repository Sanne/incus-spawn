package dev.incusspawn.lifecycle;

import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * An output that holds what work on another thread reports, for its caller to {@link #replayOn}
 * the output it owns once the work is done: only the caller's thread draws on the terminal, and
 * nothing is printed while a shell holds it. Holds the steps, notes and warnings host integrations
 * report; live steps, headers and groups are not held.
 */
final class HeldOutput implements Output {

    private final List<Consumer<Output>> held = new ArrayList<>();

    @Override
    public synchronized void warn(TerminalText msg, TerminalText... details) {
        held.add(out -> out.warn(msg, details));
    }

    @Override
    public synchronized void error(TerminalText msg, TerminalText... details) {
        held.add(out -> out.error(msg, details));
    }

    @Override
    public synchronized void warnAside(TerminalText msg) {
        held.add(out -> out.warnAside(msg));
    }

    @Override
    public synchronized void stepWarn(TerminalText msg) {
        held.add(out -> out.stepWarn(msg));
    }

    @Override
    public synchronized void warnBanner(TerminalText title, TerminalText... lines) {
        held.add(out -> out.warnBanner(title, lines));
    }

    @Override
    public synchronized void note(TerminalText msg) {
        held.add(out -> out.note(msg));
    }

    @Override
    public synchronized void step(TerminalText msg) {
        held.add(out -> out.step(msg));
    }

    @Override
    public synchronized void stepNote(TerminalText msg) {
        held.add(out -> out.stepNote(msg));
    }

    @Override
    public synchronized void ok(TerminalText msg) {
        held.add(out -> out.ok(msg));
    }

    /**
     * A list whose {@code add} holds a warning in order with the rest, for
     * {@link dev.incusspawn.Warnings#collected}: what code below the work warns of without an output.
     */
    List<TerminalText> warnings() {
        return new java.util.AbstractList<>() {
            @Override
            public boolean add(TerminalText warning) {
                warn(warning);
                return true;
            }

            @Override
            public TerminalText get(int index) {
                throw new UnsupportedOperationException("held, not read back");
            }

            @Override
            public int size() {
                return 0;
            }
        };
    }

    /** Report on {@code out} what was held, in order. */
    synchronized void replayOn(Output out) {
        held.forEach(message -> message.accept(out));
        held.clear();
    }
}
