package dev.incusspawn.util;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

/**
 * A terminal that shows outcomes and keeps the details in a log ({@link Output#detailsLogged}):
 * for the block of plumbing a first run of {@code isx init} prints (#2528). A step line, a note,
 * a step note and a list go to the log alone, while live steps, {@code ok} lines, warnings, errors
 * and questions reach the terminal as they would.
 *
 * <p>A detail is held, not dropped: when a warning, an error or a question follows before the
 * next outcome, the details held since that outcome are shown first, since they are what the
 * person reads the warning or answers the question by. An outcome ({@code ok}, a live step's end)
 * forgets them, so the screen shows one line for it, and the step notes right under it, which
 * say what it means.
 *
 * <p>A {@link #failureDetail} goes to the log and is never held: a failed build's container status
 * and LXC log ran to twenty lines wider than the first run's frame, replayed before the warning
 * that named the saved report, above a closing box that said "Fix the error above".
 */
final class DetailsLoggedOutput extends ForwardingOutput {

    private final Output terminal;
    private final Consumer<String> log;
    /** What was logged since the last outcome, in order: each entry shows itself on the terminal. */
    private final List<Runnable> held = new ArrayList<>();
    /** Whether the last line was an outcome, whose step notes are its own and shown under it. */
    private boolean afterOutcome;
    /** Whether a live step is currently running, so abandoning it on block close replays held details. */
    private boolean liveStep;

    DetailsLoggedOutput(Output terminal, Consumer<String> log) {
        this.terminal = terminal;
        this.log = log;
    }

    @Override
    Output delegate() {
        return terminal;
    }

    private void hold(TerminalText msg, Runnable show) {
        if (msg == null) return;
        afterOutcome = false;
        // A blank line is held, not logged: a list of choices a question shows is spaced by them
        if (!msg.isBlank()) log(msg.text());
        held.add(show);
    }

    /** {@code msg} in the log, a line to a line, each made safe. */
    private void log(String msg) {
        BuildOutput.safeLines(msg.strip()).lines().forEach(log);
    }

    /** Shows what was held, before a message the person acts on. */
    private void showHeld() {
        var shown = List.copyOf(held);
        held.clear();
        shown.forEach(Runnable::run);
    }

    @Override public void step(TerminalText msg) { hold(msg, () -> terminal.step(msg)); }
    @Override public void note(TerminalText msg) { hold(msg, () -> terminal.note(msg)); }
    @Override public void stepNote(TerminalText msg) {
        // A note right under an outcome says what it means, as the token's "isx keeps it" does
        if (afterOutcome) terminal.stepNote(msg);
        else hold(msg, () -> terminal.stepNote(msg));
    }
    // Logged and not held: nothing replays it before the next warning
    @Override public void failureDetail(TerminalText msg) {
        if (msg != null && !msg.isBlank()) log(msg.text());
    }
    @Override public void list(Collection<String> items) {
        hold(TerminalText.lines(String.join(", ", items)), () -> terminal.list(items));
    }

    @Override public void ok(TerminalText msg) { held.clear(); afterOutcome = true; terminal.ok(msg); }
    // A gap after held details keeps its place among them, before the question they lead to
    @Override public void gap() {
        if (held.isEmpty()) terminal.gap();
        else held.add(terminal::gap);
    }

    private Block wrapBlock(Block inner) {
        return Block.of(msg -> {
            held.clear();
            afterOutcome = true;
            liveStep = false;
            inner.success(msg);
        }, () -> {
            inner.close();
            if (liveStep) {
                liveStep = false;
                showHeld();
            }
        });
    }

    // A new header starts what the next warning is read by: the details before it are another's
    @Override public Block header(TerminalText msg, TerminalText detail) {
        held.clear();
        afterOutcome = false;
        return wrapBlock(terminal.header(msg, detail));
    }
    @Override public Block buildHeader(TerminalText name, int index, int total) {
        held.clear();
        afterOutcome = false;
        return wrapBlock(terminal.buildHeader(name, index, total));
    }
    @Override public Block branchHeader(TerminalText name, TerminalText source) {
        held.clear();
        afterOutcome = false;
        return wrapBlock(terminal.branchHeader(name, source));
    }
    @Override public Block section(TerminalText msg) {
        held.clear();
        afterOutcome = false;
        return wrapBlock(terminal.section(msg));
    }
    @Override public void stepDone(TerminalText detail) { held.clear(); afterOutcome = true; liveStep = false; terminal.stepDone(detail); }

    // A live step's ✗ is followed by what its own command printed, not by the lines before it
    @Override public void stepStart(TerminalText msg) { held.clear(); afterOutcome = false; liveStep = true; terminal.stepStart(msg); }
    @Override public void stepBreak() { afterOutcome = false; liveStep = false; terminal.stepBreak(); }
    @Override public Group group(TerminalText title, TerminalText detail) { afterOutcome = false; return Group.on(this, terminal.group(title, detail)); }

    @Override public void warn(TerminalText msg, TerminalText... details) { showHeld(); terminal.warn(msg, details); }
    @Override public void error(TerminalText msg, TerminalText... details) { showHeld(); terminal.error(msg, details); }
    @Override public void warnAside(TerminalText msg) { showHeld(); terminal.warnAside(msg); }
    @Override public void stepWarn(TerminalText msg) { showHeld(); terminal.stepWarn(msg); }
    @Override public void warnBanner(TerminalText title, TerminalText... lines) { showHeld(); terminal.warnBanner(title, lines); }
    @Override public void stepFail(TerminalText msg) { liveStep = false; showHeld(); terminal.stepFail(msg); }
    @Override public void prompt(TerminalText question) { showHeld(); terminal.prompt(question); }
    @Override public void frame(TerminalText... lines) { showHeld(); terminal.frame(lines); }
    // A live step that failed: its ✗, then what its command printed
    @Override public void abandonStep() { liveStep = false; terminal.abandonStep(); showHeld(); }
    @Override public void abandonOwnStep() { liveStep = false; terminal.abandonOwnStep(); showHeld(); }
}
