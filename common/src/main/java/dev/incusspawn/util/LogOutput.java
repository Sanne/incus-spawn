package dev.incusspawn.util;

import java.util.Collection;
import java.util.function.Consumer;

/**
 * An {@link Output} for a daemon's log ({@link Output#logTo}): a progress line becomes an info
 * line, a note a note line, a diagnostic a warning line ({@link Output#message}, as every output
 * that is not a terminal makes it), each line of a message its own. A live step's redraws have
 * nothing a log keeps, so only its start is a line, and what it found once done.
 */
final class LogOutput implements Output {

    private final Consumer<String> info;
    private final Consumer<String> notes;
    private final Consumer<String> warn;

    LogOutput(Consumer<String> info, Consumer<String> notes, Consumer<String> warn) {
        this.info = info;
        this.notes = notes;
        this.warn = warn;
    }

    private static void lines(Consumer<String> sink, TerminalText msg) {
        lines(sink, TerminalText.textOf(msg));
    }

    private static void lines(Consumer<String> sink, String msg) {
        if (msg == null || msg.isBlank()) return;
        BuildOutput.safeLines(msg.strip()).lines().forEach(sink);
    }

    @Override public void warn(TerminalText msg, TerminalText... details) {
        var text = Output.message(TerminalText.textOf(msg), TerminalText.texts(details));
        if (text != null) text.lines().forEach(warn);
    }

    private Block logBlock() {
        return Block.of(msg -> lines(info, msg), () -> {});
    }

    @Override public void note(TerminalText msg) { lines(notes, msg); }
    @Override public Block header(TerminalText msg, TerminalText detail) { lines(info, detail == null ? TerminalText.textOf(msg) : msg.text() + " " + detail.text()); return logBlock(); }
    @Override public Block buildHeader(TerminalText name, int index, int total) { lines(info, "Building " + TerminalText.textOf(name)); return logBlock(); }
    @Override public Block branchHeader(TerminalText name, TerminalText source) { lines(info, TerminalText.textOf(name) + " <- " + TerminalText.textOf(source)); return logBlock(); }
    @Override public Block section(TerminalText msg) { lines(info, msg); return logBlock(); }
    @Override public void step(TerminalText msg) { lines(info, msg); }
    @Override public void stepNote(TerminalText msg) { lines(info, msg); }
    @Override public void ok(TerminalText msg) { lines(info, msg); }
    @Override public void list(Collection<TerminalText> items) { lines(info, TerminalText.join(", ", items)); }
    @Override public void stepStart(TerminalText msg) { lines(info, msg); }
    /** What a step found, such as a verified tool's version: the log keeps it, under the step's start. */
    @Override public void stepDone(TerminalText detail) { lines(info, detail); }
}
