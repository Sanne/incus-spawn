package dev.incusspawn.util;

import java.io.OutputStream;
import java.io.PrintStream;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Where isx's messages go: the one seam between the code that reports and whoever owns the
 * terminal (#1703). Code reports through {@link BuildOutput}'s static methods, which hand each
 * message to the bound output ({@link BuildOutput#bind}); the owner of the terminal binds once.
 * The CLI keeps the default, a {@link TerminalOutput}. The TUI binds {@link #diagnosticsTo} its
 * warning log while it draws and {@link #copying} it from a terminal it has released; {@code isx
 * mcp} binds a terminal on stderr alone, and the proxy its own log.
 *
 * <p>The vocabulary is what isx already prints. Progress (headers, groups, steps, live steps,
 * lists) and notes mean something only on a terminal, so an output that is not one ignores them by
 * default. Diagnostics never are: {@link #stepWarn} and {@link #warnBanner} default to
 * {@link #warn}, and {@link #stepFail} reports through {@link #stepWarn}, so an output that implements only that one method still receives
 * every warning and error.
 */
public interface Output {

    // Each message is text that is safe to draw (#3163): an output implements these, and code calls
    // them with any text built at run time. A detail, a header's or a group's, and a live step's
    // result may be null for none.

    /** A warning, with any lines of advice under it. Blank messages are skipped by every output. */
    void warn(TerminalText msg, TerminalText... details);

    default void warn(TerminalText msg) {
        warn(msg, new TerminalText[0]);
    }

    /** A warning whose advice is isx's own wording: a gate holds each detail to a constant. */
    default void warn(TerminalText msg, String... details) {
        warn(msg, TerminalText.givenAll(details));
    }

    /**
     * Why a command failed, with any lines of advice under it: a terminal prints it as an error,
     * on stderr. Off a terminal it is a diagnostic like any warning.
     */
    default void error(TerminalText msg, TerminalText... details) {
        warn(msg, details);
    }

    default void error(TerminalText msg) {
        error(msg, new TerminalText[0]);
    }

    /** Why a command failed, with advice in isx's own wording: a gate holds each detail to a constant. */
    default void error(TerminalText msg, String... details) {
        error(msg, TerminalText.givenAll(details));
    }

    /**
     * A warning raised beside a command's flow rather than in it, by code with no caller to hand
     * it a sink ({@code Warnings}): a terminal prints it on stderr alone, so a query command's
     * stdout still holds only its results.
     */
    default void warnAside(TerminalText msg) {
        warn(msg);
    }

    /** A warning about the step above. */
    default void stepWarn(TerminalText msg) {
        warn(msg);
    }

    /** A warning that must stand out: a title and its lines. */
    default void warnBanner(TerminalText title, TerminalText... lines) {
        warn(title, lines);
    }

    /** Fail the live step, then report {@code msg} as a warning about it. */
    default void stepFail(TerminalText msg) {
        stepBreak();
        stepWarn(msg);
    }

    /** An informational line beside the warnings; not a warning, so not kept off a terminal. */
    default void note(TerminalText msg) {}

    default Block header(TerminalText msg, TerminalText detail) {
        return Block.noop();
    }

    default Block buildHeader(TerminalText name, int index, int total) {
        return Block.noop();
    }

    default Block branchHeader(TerminalText name, TerminalText source) {
        return Block.noop();
    }

    default Block section(TerminalText msg) {
        return Block.noop();
    }

    /** Open a titled group of steps, indented under it until the returned group is closed. */
    default Group group(TerminalText title, TerminalText detail) {
        return Group.of(this, () -> {});
    }

    /** The indent of a step line at the current nesting; empty off a terminal. */
    default String indent() {
        return "";
    }

    default void step(TerminalText msg) {}

    default void stepNote(TerminalText msg) {}

    /**
     * A line of diagnostics gathered after a failure, such as a container's status or its LXC
     * log: a {@link #note} wherever a person reads the whole report. An output that shows
     * outcomes and logs details ({@link #detailsLogged}) sends it to the log alone and never
     * replays it before the warning that follows, since it is what a person hands on, not what
     * they act on (#2528).
     */
    default void failureDetail(TerminalText msg) { note(msg); }

    default void ok(TerminalText msg) {}

    /** {@code items}, each one line, comma separated under what they belong to. Typed alone: a list is never constant wording. */
    default void list(Collection<TerminalText> items) {}

    /**
     * A block the caller laid out itself, drawn as given at column 0 on stdout: {@code isx
     * init}'s banner, step boxes and closing box. Not a result, and nothing off a terminal.
     */
    default void frame(TerminalText... lines) {}

    /** A blank line, none when one just ended the block above: spaces a question from the answer before it. */
    default void gap() {}

    /** A question, at the step indent, with no line end: its answer is typed after it ({@code Prompts}). */
    default void prompt(TerminalText question) {}

    /**
     * The terminal window's title, set by an escape: only on a terminal, where {@code NO_COLOR}
     * does not stop it, since a title is no colour. It is written as one line
     * ({@link OutputFormat#oneLine}), since a {@link TerminalText} may hold line feeds and isx's colour.
     */
    default void windowTitle(TerminalText title) {}

    /**
     * Saves the window's title on the terminal's title stack, then sets {@code title} as
     * {@link #windowTitle} does: a session that owns the window for a while, which
     * {@link #popWindowTitle} ends. Each push is paired with one pop.
     */
    default void pushWindowTitle(TerminalText title) {}

    /**
     * Ends what {@link #pushWindowTitle} began: clears the title, then restores the one the push
     * saved. A terminal without a title stack ignores the restore and is left with no title.
     */
    default void popWindowTitle() {}

    /**
     * Where the command's answer goes: a status report, a table, a script's records
     * ({@link OutputFormat}), each line as given. A terminal's is its stdout, which holds results
     * alone; an output that is not a terminal has none, so by default what is written is dropped.
     * Ask for it where the answer is written: a terminal's is the stream it holds at that moment,
     * guarded by a live step only when the step started first.
     */
    default PrintStream results() {
        return DISCARD;
    }

    default void stepStart(TerminalText msg) {}

    /**
     * What the live step is doing right now, read again each time its line is drawn, so a value
     * that keeps changing (a download's rate and time left) needs no call per change. A terminal
     * draws what it reads as one line. Code outside the gate's list hands {@link BuildOutput} a
     * {@code Supplier<String>}, which has no overload here: the two would erase to one method.
     */
    default void stepProgress(Supplier<TerminalText> detail) {}

    /** Complete the live step, with a result shown beside it when {@code detail} is not null. */
    default void stepDone(TerminalText detail) {}

    /** Complete the live step, with no result beside it. */
    default void stepDone() {
        stepDone((TerminalText) null);
    }

    default void stepBreak() {}

    default void releaseTerminal() {}

    default void abandonStep() {}

    /**
     * The live step alone failed, and the code that started it goes on: a ✗ for it, if one is live,
     * where {@link #abandonStep}, the exception path, also ends every step it superseded. For code
     * whose work starts no step of its own, so the live step is its own.
     */
    default void abandonOwnStep() {
        abandonStep();
    }

    /**
     * The outputs that remember what {@code Warnings} reported through this one: itself, unless
     * it only passes messages on, so a warning the TUI's log already holds is not added again by a
     * build that copies its warnings there.
     */
    default List<Output> destinations() {
        return List.of(this);
    }

    // The same messages as strings, for isx's own constant wording: TerminalTextGateTest refuses any
    // other argument (#3163). Each hands its text on exactly as given to the TerminalText method
    // above, so an output never overrides one (OutputBindingTest).

    default void warn(String msg, String... details) {
        warn(TerminalText.given(msg), TerminalText.givenAll(details));
    }

    default void error(String msg, String... details) {
        error(TerminalText.given(msg), TerminalText.givenAll(details));
    }

    default void warnAside(String msg) {
        warnAside(TerminalText.given(msg));
    }

    default void stepWarn(String msg) {
        stepWarn(TerminalText.given(msg));
    }

    default void warnBanner(String title, String... lines) {
        warnBanner(TerminalText.given(title), TerminalText.givenAll(lines));
    }

    default void stepFail(String msg) {
        stepFail(TerminalText.given(msg));
    }

    default void note(String msg) {
        note(TerminalText.given(msg));
    }

    default Block header(String msg, String detail) {
        return header(TerminalText.given(msg), TerminalText.given(detail));
    }

    default Block branchHeader(String name, String source) {
        return branchHeader(TerminalText.given(name), TerminalText.given(source));
    }

    default Block section(String msg) {
        return section(TerminalText.given(msg));
    }

    default Group group(String title, String detail) {
        return group(TerminalText.given(title), TerminalText.given(detail));
    }

    default void step(String msg) {
        step(TerminalText.given(msg));
    }

    default void stepNote(String msg) {
        stepNote(TerminalText.given(msg));
    }

    default void failureDetail(String msg) {
        failureDetail(TerminalText.given(msg));
    }

    default void ok(String msg) {
        ok(TerminalText.given(msg));
    }

    default void stepStart(String msg) {
        stepStart(TerminalText.given(msg));
    }

    default void stepDone(String detail) {
        stepDone(TerminalText.given(detail));
    }

    default Block buildHeader(String name, int index, int total) {
        return buildHeader(TerminalText.given(name), index, total);
    }

    default void frame(String... lines) {
        frame(TerminalText.givenAll(lines));
    }

    default void prompt(String question) {
        prompt(TerminalText.given(question));
    }

    default void windowTitle(String title) {
        windowTitle(TerminalText.given(title));
    }

    default void pushWindowTitle(String title) {
        pushWindowTitle(TerminalText.given(title));
    }

    /** What {@link #results()} is off a terminal. */
    PrintStream DISCARD = new PrintStream(OutputStream.nullOutputStream());

    /**
     * A {@link #group} being printed, and the handle its lines are written through (#1935):
     * a line that belongs to the section is written by the code that holds the section, so it
     * cannot land between two sections. Each method writes to the output that opened the group;
     * closing it returns to the enclosing indent.
     */
    final class Group implements AutoCloseable {
        private final Output out;
        private final Runnable end;

        private Group(Output out, Runnable end) {
            this.out = out;
            this.end = end;
        }

        /** A group opened on {@code out}, which {@code end} closes. */
        public static Group of(Output out, Runnable end) {
            return new Group(out, end);
        }

        /** {@code opened}, a group another output opened for {@code out}, written through {@code out}. */
        public static Group on(Output out, Group opened) {
            return new Group(out, opened::close);
        }

        @Override
        public void close() {
            end.run();
        }

        public void step(TerminalText msg) { out.step(msg); }

        public void stepStart(TerminalText msg) { out.stepStart(msg); }

        public void stepProgress(Supplier<TerminalText> detail) { out.stepProgress(detail); }

        /** What the live step is doing now, a fixed text. */
        public void stepProgress(TerminalText detail) { out.stepProgress(() -> detail); }

        public void stepDone() { out.stepDone(); }

        public void stepDone(TerminalText detail) { out.stepDone(detail); }

        public void stepBreak() { out.stepBreak(); }

        public void stepNote(TerminalText msg) { out.stepNote(msg); }

        public void stepWarn(TerminalText msg) { out.stepWarn(msg); }

        public void note(TerminalText msg) { out.note(msg); }

        public void ok(TerminalText msg) { out.ok(msg); }

        public void list(Collection<TerminalText> items) { out.list(items); }

        /** A group nested in this one. */
        public Group group(TerminalText title, TerminalText detail) { return out.group(title, detail); }
    }

    /**
     * A top-level operation block opened by {@link #header}, {@link #buildHeader},
     * {@link #branchHeader} or {@link #section}. Calling {@link #success} closes the block with a
     * column-2 {@code ✓} line; closing the block without calling {@code success} ends it cleanly
     * (on failure, early return, or an operation that prints no closing line).
     *
     * <p>Because {@code success} lives only on {@code Block}, a command cannot print a column-2
     * closing line without first opening a block at column 2 with its header or section.
     */
    interface Block extends AutoCloseable {

        /**
         * Close the block with a green {@code ✓} and bold message at the header's column, after a
         * blank line, worded like any {@code ✓} line ({@code "tpl-dev built"}, no period).
         *
         * @throws IllegalStateException if this block was already closed or already succeeded
         */
        void success(TerminalText msg);

        /** {@link #success(TerminalText)} from code the gate does not hold yet: its text as given (#3163). */
        default void success(String msg) {
            success(TerminalText.given(msg));
        }

        @Override
        void close();

        /**
         * A block backed by a single-use success callback and a close callback. Calling
         * {@link #success} twice or after {@link #close} throws {@link IllegalStateException};
         * {@link #close} is idempotent so try-with-resources closes cleanly after {@link #success}.
         */
        static Block of(Consumer<TerminalText> onSuccess, Runnable onClose) {
            return new Block() {
                private final java.util.concurrent.atomic.AtomicBoolean closed =
                        new java.util.concurrent.atomic.AtomicBoolean();

                @Override
                public void success(TerminalText msg) {
                    if (!closed.compareAndSet(false, true)) {
                        throw new IllegalStateException("output block already closed");
                    }
                    try {
                        onSuccess.accept(msg);
                    } finally {
                        onClose.run();
                    }
                }

                @Override
                public void close() {
                    if (closed.compareAndSet(false, true)) {
                        onClose.run();
                    }
                }
            };
        }

        /** A no-op block for outputs that drop progress, still enforcing single-use closing. */
        static Block noop() {
            return of(msg -> {}, () -> {});
        }
    }

    /**
     * A daemon's log: progress to {@code info}, notes to {@code notes}, diagnostics to
     * {@code warn}, one line each, safe to keep. For the proxy, whose shared code reports its
     * progress as any command does; a note (a request's debug line) is kept apart from progress,
     * which a lifecycle log keeps.
     */
    static Output logTo(Consumer<String> info, Consumer<String> notes, Consumer<String> warn) {
        return new LogOutput(info, notes, warn);
    }

    /**
     * An output that is not a terminal: each diagnostic reaches {@code sink} as one message, its
     * lines made safe ({@link OutputFormat#oneLine}) since they can quote template text, and
     * everything else is dropped. For the TUI while it draws, a pre-TUI hold, a daemon's log.
     */
    static Output diagnosticsTo(Consumer<String> sink) {
        return (msg, details) -> {
            var text = message(TerminalText.textOf(msg), TerminalText.texts(details));
            if (text != null) sink.accept(text);
        };
    }

    /**
     * Everything to {@code terminal}, and every warning also to {@code log}: for a terminal the
     * TUI has released to a build or a branch, which it will then draw over. A failed step is not
     * copied: whoever called it reports the failure, as the TUI's status line does.
     */
    static Output copying(Output terminal, Output log) {
        return new CopyingOutput(terminal, log, true);
    }

    /**
     * Everything to {@code terminal}, but what {@code Warnings} reports to {@code log} alone: for
     * the window before the TUI opens, whose notices are held for its log, while a warning about
     * a step still prints under it.
     */
    static Output holding(Output terminal, Output log) {
        return new CopyingOutput(terminal, log, false);
    }

    /**
     * {@code terminal}'s outcomes, warnings and questions, with each step line, note and list
     * written to {@code log} instead, and shown on {@code terminal} only before a warning, an
     * error or a question that follows it: for the first run's block of setup (#2528).
     */
    static Output detailsLogged(Output terminal, Consumer<String> log) {
        return new DetailsLoggedOutput(terminal, log);
    }

    /**
     * Everything to {@code target}, omitting a nested {@link #header} that repeats {@code header}
     * with no detail: for a command that already opened a block with that header around shared code
     * that opens its own when called standalone (such as {@code isx start}).
     */
    static Output underHeader(Output target, TerminalText header) {
        return new ForwardingOutput() {
            @Override Output delegate() { return target; }
            @Override public Block header(TerminalText msg, TerminalText detail) {
                return detail == null && msg != null && header.text().equals(msg.text()) ? Block.noop() : super.header(msg, detail);
            }
        };
    }

    /** {@code msg} and its {@code details} as one message, each line made safe; null when {@code msg} is blank. */
    static String message(String msg, String... details) {
        var text = BuildOutput.warningText(msg);
        if (text == null) return null;
        return Stream.concat(Stream.of(text), Arrays.stream(details))
                .map(BuildOutput::safeLines)
                // A blank line spaces a terminal's banner; a log keeps the text alone
                .filter(line -> !line.isBlank())
                .collect(Collectors.joining("\n"));
    }
}
