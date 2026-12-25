package dev.incusspawn.tui;

import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.command.BaseCommand;
import dev.incusspawn.command.WorkshopDesk;
import dev.incusspawn.command.WorkshopDesk.Session;
import dev.incusspawn.command.WorkshopDesk.Summary;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.workshop.StagingStore;
import dev.incusspawn.workshop.WorkshopManifest.PendingReadRequest;
import dev.incusspawn.workshop.WorkshopManifest.ReadTier;
import dev.tamboui.layout.Constraint;
import dev.tamboui.layout.Layout;
import dev.tamboui.layout.Rect;
import dev.tamboui.style.Color;
import dev.tamboui.style.Style;
import dev.tamboui.terminal.Frame;
import dev.tamboui.text.CharWidth;
import dev.tamboui.text.Line;
import dev.tamboui.text.Span;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import dev.tamboui.widgets.block.Block;
import dev.tamboui.widgets.block.BorderType;
import dev.tamboui.widgets.block.Borders;
import dev.tamboui.widgets.paragraph.Paragraph;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The {@code v} dialog: what the workshop sessions proposed and asked to read, reviewed while their
 * agents work in another terminal (#3340). Its list names each session with something waiting and
 * each kept workshop, whose view starts with how to return to it and end it (#3478), and
 * a session shows its read requests first, one at a time, then its files with their diffs, what they
 * reach on the host and what the check found, as {@code isx workshop review} shows them.
 *
 * <p>Every read and write of the staging store runs through {@link Host#work}, off the UI thread,
 * and its result comes back through {@link Host#onUi}. The TUI's poll hands each new {@link
 * Summary} to {@link #update}, which reads the open session again when the agent changed it. Every
 * text a session holds was written by the agent and is shown through {@link OutputFormat#oneLine}.
 */
final class WorkshopModal {

    /** The browse-mode key that opens this dialog, also named in the header's workshop badge. */
    static final String KEY = "v";

    private static final int MAX_WIDTH = 100;

    /** What the dialog needs of the TUI. */
    interface Host {
        /** Runs {@code task}, which reads or writes the staging store, off the UI thread. */
        void work(Runnable task);

        /** Runs {@code task} on the UI thread, and draws again. */
        void onUi(Runnable task);

        /** A save wrote or deleted definition files: the templates are read again. */
        void definitionsChanged();

        /**
         * A save asked to build {@code templates}: the dialog closes and the build takes the
         * terminal. Once it succeeded, {@code after} opens the dialog again ({@link #openAfterBuild}).
         */
        void build(List<String> templates, AfterSave after);

        /** A save asked to build {@code templates}, but the dialog it was asked in is no longer shown. */
        void buildNotStarted(List<String> templates);

        /**
         * The name that {@code instance}, recorded with the id {@code recordedId} (null for none), has now,
         * or null when it no longer runs session {@code id}: asks Incus, so only inside {@link #work}.
         */
        String instanceNow(String instance, String id, String recordedId);

        /**
         * Destroys {@code instance} if it still runs session {@code id}, as {@link #instanceNow} asks,
         * then removes the session, off the UI thread. {@code done} runs on the UI thread with how it went.
         */
        void endWorkshop(String instance, String id, String recordedId, Consumer<End> done);

        /** The end a person agreed to failed with {@code why}, but its dialog is no longer shown. */
        void endFailed(String instance, String why);
    }

    /**
     * How the end of a workshop went: {@code failure} says why the instance was not destroyed, or is
     * null; {@code renamedTo} is the name it was found to have then, or null;
     * {@code destroyed} says isx destroyed it, false when it no longer ran this workshop, such
     * as another instance that took the name; {@code sessionKept} says the agent staged or asked for something just before it went.
     */
    record End(String failure, String renamedTo, boolean destroyed, boolean sessionKept) {}

    /**
     * What a save of session {@code sessionId} left on the host, for the steps that use it:
     * {@code shadowed} names what the working directory's project defines in its place, and
     * {@code built} says the templates are built.
     */
    record AfterSave(String sessionId, List<String> wrote, List<String> templates, List<String> tools,
                     List<String> shadowed, boolean built) {}

    private enum Kind { OK, WARN, ERROR, PLAIN }

    private record Said(Kind kind, String text) {
        Said {
            // It may quote what a program printed, as an exception's message does
            text = SecretRedactor.scrubOwnText(text);
        }
    }

    private final ModalRenderer modal;
    private final TuiTheme theme;
    private final WorkshopDesk desk;
    private final Host host;

    private Summary summary = Summary.EMPTY;
    /** The session shown, or null on the list. */
    private Session session;
    /** The id of the session being shown or read. */
    private String sessionId;
    /** Whether the list had several sessions when this one was opened from it, so Esc goes back to it. */
    private boolean fromList;
    private int listCursor;
    /** The list's first line on screen, moved only as far as keeps the cursor's row shown. */
    private int listOffset;
    /** The lines the cursor's row takes in the list, set by {@link #listLines}. */
    private int cursorFirst;
    private int cursorLast;
    private int scrollOffset;
    /** What the work under way is, shown with a spinner; null when nothing runs. */
    private String busy;
    /** Bumped by each read of a session: only the latest is shown. */
    private long reading;
    /** Whether the discard is waiting for its yes. */
    private boolean confirmingDiscard;
    /**
     * Set while a save waits for its own yes to the proxy rules a tool changes (#3341): whether that
     * save builds. The session shown stays as it is meanwhile, so the yes is to what was shown.
     */
    private Boolean confirmingProxy;
    /** Which of the session's proxy changes the person is asked about now: each takes its own yes. */
    private int proxyAsked;
    /** What the last save wrote, while nothing waits in the session since: its next steps are shown. */
    private AfterSave saved;
    /** Set by a save until the session is read again: with nothing left waiting, the end is asked about. */
    private boolean endDue;
    /**
     * Whether the end of the workshop is waiting for its answer, which Enter takes as a yes (#3488),
     * unless {@link #recordedName} is set.
     */
    private boolean confirmingEnd;
    /**
     * The name the session recorded, when the end would destroy an instance with another one, else null.
     * The id cannot tell the renamed workshop from an imported backup of it, so Enter then keeps it.
     */
    private String recordedName;
    /**
     * Whether that question was drawn with every line that says what the end destroys, scrolled to
     * where the terminal is short: an Enter typed before, such as during a build, does not answer it.
     */
    private boolean endDrawn;
    /** How many of the content's lines, from the first, were drawn since the question came. */
    private int endSeen;
    /** The content's lines up to the last that says what the end destroys, set by {@link #savedLines}. */
    private int endLines;
    /** Whether the workshop shown has ended, so its session is not read again. */
    private boolean ended;
    /** The last frame's screen height and text width, which decide whether the proxy question was drawn whole. */
    private int drawnHeight = Integer.MAX_VALUE;
    private int drawnTextWidth = MAX_WIDTH - 4;
    /** The session whose last read failed, so the poll does not read it again until it changes. */
    private String readFailedFor;
    private final List<Said> said = new ArrayList<>();
    /** Read requests the person chose to decide later while the dialog is open, by kind and name. */
    private final Set<String> later = new HashSet<>();

    WorkshopModal(ModalRenderer modal, TuiTheme theme, WorkshopDesk desk, Host host) {
        this.modal = modal;
        this.theme = theme;
        this.desk = desk;
        this.host = host;
    }

    // ── state ────────────────────────────────────────────────────────────────

    /**
     * Called when the dialog opens: the only session with work at once, whatever else is kept, or
     * the only one there is; else the list. Esc goes back to the list when it holds others.
     */
    void open(Summary waiting) {
        reset(waiting);
        var sessions = waiting.sessions();
        if (sessions.size() == 1 || sessions.stream().filter(WorkshopDesk.Waiting::hasWork).count() == 1) {
            // Those with work come first
            show(sessions.getFirst().sessionId(), sessions.size() > 1);
        }
    }

    /** Called when the build a save asked for succeeded: the save's session, to ask about its end. */
    void openAfterBuild(Summary waiting, AfterSave after) {
        reset(waiting);
        show(after.sessionId(), false, () -> {
            saved = after;
            endDue = true;
            say(Kind.OK, "Built " + String.join(", ", after.templates()));
        });
    }

    private void reset(Summary waiting) {
        // A read still under way from the dialog's last opening must not land in this one
        ++reading;
        readFailedFor = null;
        summary = waiting;
        session = null;
        sessionId = null;
        fromList = false;
        listCursor = 0;
        listOffset = 0;
        scrollOffset = 0;
        busy = null;
        confirmingDiscard = false;
        confirmingProxy = null;
        said.clear();
        later.clear();
        forgetSave();
    }

    private void forgetSave() {
        saved = null;
        endDue = false;
        confirmingEnd = false;
        recordedName = null;
        endDrawn = false;
        endSeen = 0;
        ended = false;
    }

    /** The sessions as the TUI's poll found them; the open session is read again when it changed. */
    void update(Summary waiting) {
        var pointed = listCursor < summary.sessions().size() ? summary.sessions().get(listCursor).sessionId() : null;
        summary = waiting;
        // The order changes when a kept session gets work: the cursor stays on its session
        var there = pointed == null ? null : waiting.find(pointed);
        listCursor = there != null ? waiting.sessions().indexOf(there)
                : Math.min(listCursor, Math.max(0, waiting.sessions().size() - 1));
        if (session == null || busy != null || confirmingDiscard || confirmingProxy != null || ended) return;
        var now = waiting.find(session.id());
        if (confirmingEnd) {
            // The agent asked for more: the workshop is not over. A poll from before the save is older,
            // and a kept session has an entry with nothing waiting.
            if (now == null || !now.hasWork() || !now.updatedAt().isAfter(session.updatedAt())) return;
            confirmingEnd = false;
        }
        // A session that could not be read is read again only once the poll sees it change
        if (now == null && session.id().equals(readFailedFor)) return;
        // A session left with nothing waiting has no entry: shown as it is now, once
        boolean changed = now == null
                ? !(session.reads().isEmpty() && session.proposals().isEmpty())
                : !now.updatedAt().equals(session.updatedAt());
        if (changed) read(session.id(), "Reading the session again: the agent changed it");
    }

    /** The session shown, for a test. */
    Session session() {
        return session;
    }

    boolean isBusy() {
        return busy != null;
    }

    private void show(String id, boolean fromList) {
        show(id, fromList, () -> { });
    }

    /** Shows session {@code id}; {@code before} sets what its first read is to follow up on. */
    private void show(String id, boolean fromList, Runnable before) {
        this.fromList = fromList;
        later.clear();
        said.clear();
        scrollOffset = 0;
        forgetSave();
        before.run();
        read(id, "Reading the session");
    }

    private void read(String id, String what) {
        long mine = ++reading;
        sessionId = id;
        busy = what;
        boolean asksEnd = endDue;
        endDue = false;
        host.work(() -> {
            Session read = null;
            String failed = null;
            String now = null;
            String over = null;
            try {
                try {
                    read = desk.read(id);
                } catch (NoSuchFileException e) {
                    // Ended elsewhere since the save, such as by its launcher during the build: no fault
                    if (!asksEnd) throw e;
                    read = WorkshopDesk.removed(id);
                    over = "The workshop has already ended.";
                }
                if (asksEnd && over == null && nothingWaits(read)) {
                    now = host.instanceNow(read.instance(), id, read.instanceId());
                    // Its instance is gone and nothing is left to review: the session goes too, as in the launcher
                    if (now == null) {
                        if (desk.end(id)) over = "The workshop's instance no longer exists, so the workshop has ended.";
                        // The agent staged or asked for something since the read above: shown, not passed over
                        else read = desk.read(id);
                    }
                }
            } catch (IOException | RuntimeException | Error e) {
                failed = "The session could not be read: " + BaseCommand.failure(e);
            }
            var shown = read;
            var why = failed;
            var heldBy = now;
            var endedWhy = over;
            host.onUi(() -> {
                if (mine != reading) return;
                busy = null;
                if (shown != null) {
                    var listed = summary.find(id);
                    session = listed == null ? shown : shown.onInstance(listed.instance());
                    // Asked of Incus just now, so newer than the listing
                    if (heldBy != null) session = session.onInstance(heldBy);
                    if (!nothingWaits(shown)) saved = null;
                    confirmingEnd = heldBy != null;
                    recordedName = heldBy == null || heldBy.equals(shown.instance()) ? null : shown.instance();
                    endDrawn = false;
                    endSeen = 0;
                    if (heldBy != null) scrollOffset = 0;
                    if (endedWhy != null) {
                        ended = true;
                        say(Kind.PLAIN, endedWhy);
                    }
                }
                readFailedFor = why == null ? null : id;
                if (why != null && !said.contains(new Said(Kind.ERROR, why))) say(Kind.ERROR, why);
                // A session never shown has nothing to fall back on: the list shows why, and Enter tries again
                if (session == null) sessionId = null;
            });
        });
    }

    private static boolean nothingWaits(Session session) {
        return session.reads().isEmpty() && session.proposals().isEmpty();
    }

    /** Runs {@code write}, then reads the session again; {@code done} says how it went, on the UI thread. */
    private void write(String what, Write write) {
        var id = session.id();
        // Going back to the list, closing or opening the dialog again moves this on
        long shown = reading;
        busy = what;
        said.clear();
        forgetSave();
        host.work(() -> {
            List<Said> outcome;
            try {
                outcome = write.run();
            } catch (IllegalArgumentException refused) {
                outcome = List.of(new Said(Kind.ERROR, BaseCommand.failure(refused)));
            } catch (IOException | RuntimeException | Error e) {
                outcome = List.of(new Said(Kind.ERROR, "The session could not be written: " + BaseCommand.failure(e)));
            }
            var result = outcome;
            host.onUi(() -> {
                // The dialog moved on: its messages and its spinner are another session's now
                if (shown != reading) return;
                busy = null;
                said.addAll(result);
                read(id, "Reading the session again");
            });
        });
    }

    @FunctionalInterface
    private interface Write {
        List<Said> run() throws IOException;
    }

    private void say(Kind kind, String text) {
        said.add(new Said(kind, text));
    }

    /** The read request asked now: the first one not left for later. */
    private PendingReadRequest currentRead() {
        if (session == null) return null;
        for (var request : session.reads()) if (!later.contains(keyOf(request))) return request;
        return null;
    }

    private static String keyOf(PendingReadRequest request) {
        return request.kind().wireName() + ":" + request.name();
    }

    // ── keys ─────────────────────────────────────────────────────────────────

    /** Handles a key; false means close the dialog. */
    boolean handleKey(KeyEvent key) {
        if (confirmingDiscard) {
            if (key.isChar('y') || key.isChar('Y')) {
                confirmingDiscard = false;
                discard();
            } else if (key.isKey(KeyCode.ESCAPE) || key.isChar('n') || key.isChar('N') || key.isKey(KeyCode.ENTER)) {
                confirmingDiscard = false;
            }
            return true;
        }
        if (confirmingProxy != null) {
            boolean build = confirmingProxy;
            if (key.isChar('y') || key.isChar('Y')) {
                // A yes covers only what was drawn: a question cut off by the screen's height takes none
                if (!proxyQuestionFits()) return true;
                // A yes covers the one change shown; the save waits for a yes to every one
                if (++proxyAsked < session.proxyChanges().size()) return true;
                confirmingProxy = null;
                save(build, true);
            } else if (key.isKey(KeyCode.ESCAPE) || key.isChar('n') || key.isChar('N') || key.isKey(KeyCode.ENTER)) {
                confirmingProxy = null;
                said.clear();
                say(Kind.WARN, "Nothing was written: the proxy rules were not confirmed."
                        + " Pick the other files with 'isx workshop review " + StagingStore.shortId(session.id()) + "', or ask the agent"
                        + " to leave out the 'proxy:' section.");
            }
            return true;
        }
        if (confirmingEnd) {
            boolean enter = key.isKey(KeyCode.ENTER);
            if (key.isKey(KeyCode.ESCAPE) || key.isChar('n') || key.isChar('N')
                    || enter && endDrawn && recordedName != null) {
                confirmingEnd = false;
                said.clear();
                sayKept();
            } else if (enter || key.isChar('y') || key.isChar('Y')) {
                if (endDrawn) end();
            } else {
                scroll(key);
                // A jump stops at the first line not drawn yet: past it, ↓ would never reach the skipped lines
                if (!endDrawn) scrollOffset = Math.min(scrollOffset, endSeen);
            }
            return true;
        }
        if (key.isKey(KeyCode.ESCAPE) || key.isCtrlC() || key.isChar(KEY.charAt(0))) {
            if (session != null && fromList && !key.isChar(KEY.charAt(0)) && !key.isCtrlC()) {
                session = null;
                sessionId = null;
                ++reading;
                busy = null;
                said.clear();
                forgetSave();
                return true;
            }
            // A save that ends after this must not start its build from under another dialog
            ++reading;
            return false;
        }
        if (scroll(key)) return true;
        if (session == null) return sessionId != null || handleListKey(key);
        // One thing at a time: a key while the session is read or written waits for it
        if (busy != null) return true;
        var request = currentRead();
        if (request != null) return handleReadKey(key, request);
        if (key.isChar('s')) save(false, false);
        else if (key.isChar('b')) save(true, false);
        else if (key.isChar('x') && !session.proposals().isEmpty()) confirmingDiscard = true;
        return true;
    }

    private boolean scroll(KeyEvent key) {
        if (session == null) return false;
        if (key.isKey(KeyCode.DOWN) || key.isChar('j')) scrollOffset++;
        else if (key.isKey(KeyCode.UP) || key.isChar('k')) scrollOffset = Math.max(0, scrollOffset - 1);
        else if (key.isKey(KeyCode.PAGE_DOWN)) scrollOffset += 10;
        else if (key.isKey(KeyCode.PAGE_UP)) scrollOffset = Math.max(0, scrollOffset - 10);
        else if (key.isKey(KeyCode.HOME) || key.isChar('g')) scrollOffset = 0;
        else if (key.isKey(KeyCode.END) || key.isChar('G')) scrollOffset = Integer.MAX_VALUE; // capped during render
        else return false;
        return true;
    }

    private boolean handleListKey(KeyEvent key) {
        int count = summary.sessions().size();
        if (key.isKey(KeyCode.DOWN) || key.isChar('j')) {
            if (listCursor < count - 1) listCursor++;
        } else if (key.isKey(KeyCode.UP) || key.isChar('k')) {
            if (listCursor > 0) listCursor--;
        } else if (key.isKey(KeyCode.ENTER) && count > 0) {
            show(summary.sessions().get(listCursor).sessionId(), true);
        }
        return true;
    }

    private boolean handleReadKey(KeyEvent key, PendingReadRequest request) {
        var id = session.id();
        var name = OutputFormat.oneLine(request.name());
        if (key.isChar('a')) {
            write("Allowing the file", () -> {
                desk.allow(id, request);
                return List.of(new Said(Kind.OK, "The agent may read " + name));
            });
        } else if (key.isChar('A') && session.tier() != ReadTier.FULL) {
            write("Allowing every file", () -> {
                desk.allowEvery(id, request);
                return List.of(new Said(Kind.OK, "The agent may read every template and tool file in this session"));
            });
        } else if (key.isChar('d')) {
            write("Denying the read", () -> {
                desk.deny(id, request);
                return List.of(new Said(Kind.OK, "Denied reading " + name));
            });
        } else if (key.isChar('l')) {
            later.add(keyOf(request));
            said.clear();
        }
        return true;
    }

    /**
     * Saves what the session shows; one whose tools change the host's proxy rules first asks for
     * their own yes, and {@code proxyConfirmed} says the person gave it to the rules shown.
     */
    private void save(boolean thenBuild, boolean proxyConfirmed) {
        if (session.proposals().isEmpty()) return;
        if (session.hasErrors()) {
            said.clear();
            say(Kind.ERROR, "The proposals have errors, so they cannot be saved as they are."
                    + " Ask the agent to fix them, or edit or pick them with 'isx workshop review " + StagingStore.shortId(session.id()) + "'.");
            return;
        }
        if (!proxyConfirmed && !session.proxyChanges().isEmpty()) {
            said.clear();
            confirmingProxy = thenBuild;
            proxyAsked = 0;
            return;
        }
        var shown = session;
        // Going back to the list, closing or opening the dialog again moves this on
        long asked = reading;
        write(thenBuild ? "Saving the files to build them" : "Saving the files", () -> {
            var result = desk.save(shown, thenBuild, proxyConfirmed);
            var out = new ArrayList<Said>();
            switch (result) {
                case WorkshopDesk.Refused refused -> {
                    out.add(new Said(Kind.ERROR, refused.why()));
                    refused.details().forEach(d -> out.add(new Said(Kind.PLAIN, d)));
                }
                case WorkshopDesk.Written written -> {
                    if (!written.wrote().isEmpty()) out.add(new Said(Kind.OK, "Wrote " + String.join(", ", written.wrote())));
                    if (!written.deleted().isEmpty()) out.add(new Said(Kind.OK, "Deleted " + String.join(", ", written.deleted())));
                    if (written.warning() != null) out.add(new Said(Kind.WARN, written.warning()));
                    for (var root : written.checkouts()) {
                        out.add(new Said(Kind.PLAIN, "The changes in " + root + " are ready for 'git diff' and 'git commit'."));
                    }
                    if (thenBuild && !written.shadowed().isEmpty()) {
                        out.add(new Said(Kind.WARN, "The files are written, but they were not built: the project in the"
                                + " directory isx started in has its own " + String.join(", ", written.shadowed())
                                + ", which a build there would use in place of what you approved. Run 'isx build "
                                + String.join(" ", written.build()) + "' from another directory to build the files you approved."));
                        // The end is not asked about then, so what still runs is said here
                        var now = host.instanceNow(shown.instance(), shown.id(), shown.instanceId());
                        if (now != null) out.addAll(kept(shown.onInstance(now), openElsewhere(shown.id())));
                    }
                    host.onUi(() -> {
                        host.definitionsChanged();
                        boolean builds = !written.build().isEmpty() && written.shadowed().isEmpty();
                        var after = new AfterSave(shown.id(), written.wrote(), written.templates(), written.tools(),
                                written.shadowed(), builds);
                        if (builds && asked == reading) {
                            host.build(written.build(), after);
                        } else if (builds) {
                            host.buildNotStarted(written.build());
                        } else if (asked == reading) {
                            saved = after;
                            // A build refused has built nothing yet: the next steps show, and the workshop goes on
                            endDue = !thenBuild || written.build().isEmpty();
                        }
                    });
                }
            }
            return out;
        });
    }

    /** Destroys the workshop's instance and removes its session: the yes to {@link #confirmingEnd}. */
    private void end() {
        confirmingEnd = false;
        var instance = session.instance();
        long shown = reading;
        busy = "Destroying " + OutputFormat.oneLine(instance);
        said.clear();
        scrollOffset = 0;
        var id = session.id();
        host.endWorkshop(instance, id, session.instanceId(), end -> {
            if (shown != reading) {
                if (end.failure() != null) host.endFailed(instance, end.failure());
                return;
            }
            busy = null;
            if (end.failure() != null) {
                say(Kind.ERROR, instance + " was not destroyed: " + end.failure());
                // The commands name the instance as it is now
                if (end.renamedTo() != null) session = session.onInstance(end.renamedTo());
                sayKept();
                return;
            }
            ended = true;
            if (end.destroyed()) {
                say(Kind.OK, (end.sessionKept() ? "" : "Workshop ended, and ") + instance + " is destroyed");
            } else {
                say(Kind.OK, "Workshop ended");
                say(Kind.PLAIN, "isx did not destroy " + instance + ": it no longer runs this workshop, or no longer exists.");
            }
            if (end.sessionKept()) {
                say(Kind.WARN, "The agent proposed or asked for something just before, which is still on the host."
                        + " This shows it: isx workshop review " + StagingStore.shortId(id));
            }
        });
    }

    /**
     * Says {@link #kept} of the session shown. Whether a terminal has it is asked now, off the UI
     * thread: the question to end it may have waited while that terminal closed, or another opened.
     */
    private void sayKept() {
        var kept = session;
        // Going back to the list, closing or opening the dialog again moves this on
        long shown = reading;
        busy = "Checking whether a terminal has the workshop open";
        host.work(() -> {
            boolean open = openElsewhere(kept.id());
            host.onUi(() -> {
                if (shown != reading) return;
                busy = null;
                said.addAll(kept(kept, open));
            });
        });
    }

    /** Whether a terminal has the workshop open. Never throws: after a save, a failure here would say that nothing was written. */
    private boolean openElsewhere(String id) {
        try {
            return desk.isOpen(id);
        } catch (RuntimeException | Error e) {
            // Said as not open: --resume refuses all the same while a terminal has it
            return false;
        }
    }

    /**
     * That the instance is kept, and how to return to it and end it. While it is {@code open} in a
     * terminal, {@code --resume} is refused, so that terminal comes first.
     */
    private static List<Said> kept(Session session, boolean open) {
        // Without a recorded name, the session's short id, which both commands take too
        var name = OutputFormat.oneLine(WorkshopDesk.label(session.instance(), session.id()));
        var said = new ArrayList<Said>();
        said.add(new Said(Kind.PLAIN, name + " is kept, with its agent and your conversation."));
        if (open) said.add(new Said(Kind.PLAIN, "Its agent is open in another terminal: go on there."));
        said.add(new Said(Kind.PLAIN, (open ? "Once you closed that terminal, return to it: " : "Return to it: ")
                + "isx workshop --resume " + name));
        said.add(new Said(Kind.PLAIN, "End it later: isx workshop review --discard " + StagingStore.shortId(session.id())));
        return said;
    }

    private void discard() {
        var shown = session;
        write("Discarding the proposals", () -> {
            var restaged = desk.discard(shown);
            var out = new ArrayList<Said>();
            out.add(new Said(Kind.OK, "Discarded the proposals"));
            if (!restaged.isEmpty()) {
                out.add(new Said(Kind.WARN, "The agent staged these again after they were shown, so they stay: "
                        + String.join(", ", restaged)));
            }
            return out;
        });
    }

    // ── drawing ──────────────────────────────────────────────────────────────

    void render(Frame frame, Rect screen) {
        int width = Math.min(MAX_WIDTH, screen.width() - 4);
        int textWidth = width - 4; // borders and horizontal padding
        drawnHeight = screen.height();
        drawnTextWidth = textWidth;
        var content = session == null ? listLines(textWidth) : sessionLines(textWidth - 1);
        var foot = footLines(textWidth);
        if (confirmingProxy != null && !proxyQuestionFits()) {
            foot = new ArrayList<>();
            foot(foot, textWidth, Glyphs.WARNING + " ", colour(modal.warn()),
                    "The proxy question is taller than this terminal: make it taller to read it all and answer, or press n.");
        }
        int wanted = content.size() + foot.size() + (foot.isEmpty() ? 0 : 1) + 4;
        int height = Math.min(wanted, screen.height() - 2);
        var area = ModalRenderer.centerRect(screen, width, height);
        var title = session == null && sessionId == null ? " Workshop sessions " : " Workshop " + OutputFormat.oneLine(label()) + " ";
        var block = Block.builder()
                .borders(Borders.ALL).borderType(BorderType.ROUNDED)
                .title(modal.styledTitle(title, modal.accent()))
                .borderStyle(Style.EMPTY.fg(modal.border()))
                .style(Style.EMPTY.bg(modal.bg()))
                .padding(dev.tamboui.layout.Padding.horizontal(1))
                .build();
        modal.renderBlock(frame, block, area);
        var inner = block.inner(area);
        var rows = Layout.vertical()
                .constraints(Constraint.fill(), Constraint.length(foot.isEmpty() ? 0 : foot.size() + 1),
                        Constraint.length(1), Constraint.length(1))
                .split(inner);
        if (session == null) {
            int visible = rows.get(0).height();
            if (cursorFirst < listOffset) listOffset = cursorFirst;
            else if (cursorLast >= listOffset + visible) listOffset = cursorLast - visible + 1;
            listOffset = modal.renderScrollableContent(frame, rows.get(0), content, Math.max(0, listOffset));
        } else {
            scrollOffset = modal.renderScrollableContent(frame, rows.get(0), content, scrollOffset);
        }
        if (confirmingEnd) {
            // Only what follows the lines already seen counts, so a jump to the end skips nothing
            if (scrollOffset <= endSeen) endSeen = Math.max(endSeen, scrollOffset + rows.get(0).height());
            endDrawn |= endSeen >= endLines;
        }
        if (!foot.isEmpty()) {
            var footArea = new Rect(rows.get(1).x(), rows.get(1).y() + 1, rows.get(1).width(), foot.size());
            frame.renderWidget(Paragraph.from(dev.tamboui.text.Text.from(foot)), footArea);
        }
        frame.renderWidget(Paragraph.from(Line.from(hints())), rows.get(3));
    }

    /** The name of the workshop shown: its instance's, which the instances table shows too. */
    private String label() {
        if (session != null) return WorkshopDesk.label(session.instance(), session.id());
        var waiting = summary.find(sessionId);
        return WorkshopDesk.label(waiting == null ? null : waiting.instance(), sessionId);
    }

    private Style text() {
        return Style.EMPTY.fg(modal.fg()).bg(modal.bg());
    }

    private Style dim() {
        return Style.EMPTY.fg(theme.textDim()).bg(modal.bg());
    }

    private Style faint() {
        return Style.EMPTY.fg(theme.textFaint()).bg(modal.bg());
    }

    private Style colour(Color colour) {
        return Style.EMPTY.fg(colour).bg(modal.bg());
    }

    private List<Line> listLines(int width) {
        var lines = new ArrayList<Line>();
        if (sessionId != null) return lines;
        if (summary.sessions().isEmpty()) {
            lines.add(Line.styled("Nothing is waiting for review in any workshop session.", dim()));
            return lines;
        }
        lines.add(Line.styled("Which workshop session should be reviewed?", text()));
        lines.add(Line.styled("", text()));
        for (int i = 0; i < summary.sessions().size(); i++) {
            var waiting = summary.sessions().get(i);
            var parts = new ArrayList<String>();
            if (waiting.proposals() > 0) parts.add(waiting.proposals() + (waiting.proposals() == 1 ? " proposal" : " proposals"));
            if (waiting.readRequests() > 0) {
                parts.add(waiting.readRequests() + (waiting.readRequests() == 1 ? " read request" : " read requests"));
            }
            if (waiting.kept()) parts.add("kept");
            var row = OutputFormat.oneLine(WorkshopDesk.label(waiting.instance(), waiting.sessionId())) + ": " + String.join(", ", parts);
            boolean current = i == listCursor;
            var wrapped = ModalRenderer.wrapText(row, width - 2);
            if (current) {
                cursorFirst = lines.size();
                cursorLast = lines.size() + wrapped.size() - 1;
            }
            for (int j = 0; j < wrapped.size(); j++) {
                lines.add(Line.from(
                        Span.styled(current && j == 0 ? Glyphs.CURSOR + " " : "  ", colour(modal.accent())),
                        Span.styled(wrapped.get(j), current ? Style.EMPTY.fg(theme.focusedLabel()).bg(modal.bg()) : text())));
            }
        }
        return lines;
    }

    private void wrapped(List<Line> lines, String text, Style style, String indent) {
        for (var piece : ModalRenderer.wrapText(text, widthFor(indent))) {
            lines.add(Line.styled(indent + piece, style));
        }
    }

    /** The width the session's lines wrap to, set by {@link #sessionLines}. */
    private int lineWidth;

    private int widthFor(String indent) {
        return Math.max(10, lineWidth - CharWidth.of(indent));
    }

    private List<Line> sessionLines(int width) {
        lineWidth = width;
        var lines = new ArrayList<Line>();
        if (session == null) return lines;
        if (saved != null) {
            savedLines(lines);
            return lines;
        }
        var listed = summary.find(session.id());
        if (!ended && listed != null && listed.kept()) {
            for (var kept : kept(session, false)) wrapped(lines, kept.text(), dim(), "");
            lines.add(Line.styled("", text()));
        }
        var request = currentRead();
        if (request != null) {
            int waiting = (int) session.reads().stream().filter(r -> !later.contains(keyOf(r))).count();
            lines.add(Line.styled(waiting == 1 ? "Read request" : "Read request, 1 of " + waiting, colour(theme.statusWarning())));
            wrapped(lines, "The agent asked to read the " + OutputFormat.oneLine(request.layer()) + " definition of "
                    + OutputFormat.oneLine(request.name()) + ", which this session may not read yet.", text(), "  ");
            if (request.path() != null && !request.path().isBlank()) {
                wrapped(lines, "File: " + OutputFormat.oneLine(WorkshopDesk.shownPath(request.path())), text(), "  ");
            }
            if (!request.reason().isBlank()) {
                wrapped(lines, "The agent says: " + OutputFormat.oneLine(request.reason()), text(), "  ");
            }
            lines.add(Line.styled("", text()));
        } else if (session.proposals().isEmpty()) {
            lines.add(Line.styled(session.reads().isEmpty() ? "Nothing is waiting in this session."
                    : "The read requests wait for later; nothing is staged in this session.", dim()));
        }
        for (var proposal : session.proposals()) {
            proposalLines(lines, proposal);
            lines.add(Line.styled("", text()));
        }
        for (var error : session.errors()) findingLines(lines, Glyphs.FAILED, theme.statusFailure(), error);
        for (var warning : session.warnings()) findingLines(lines, Glyphs.WARNING, theme.statusWarning(), warning);
        if (!session.widening().isEmpty()) {
            findingLines(lines, Glyphs.WARNING, theme.statusWarning(),
                    (session.widening().size() == 1 ? "One proposal reaches" : "These proposals reach")
                            + " more of the host than before: " + OutputFormat.oneLine(String.join(", ", session.widening()))
                            + ". Read each 'Host reach' above before you save them.");
        }
        if (session.hasErrors()) {
            findingLines(lines, Glyphs.WARNING, theme.statusWarning(),
                    "The proposals have errors, so they cannot be saved as they are.");
        }
        while (!lines.isEmpty() && lines.getLast().width() == 0) lines.removeLast();
        return lines;
    }

    /** After a save with nothing left waiting: what the end would destroy and keep, while it is asked, then how to use the files. */
    private void savedLines(List<Line> lines) {
        if (confirmingEnd) {
            var instance = OutputFormat.oneLine(session.instance());
            // The build or the save said what it did: it leads, since the question takes the foot
            for (var line : saidLines(lineWidth)) lines.add(line);
            lines.add(Line.styled("", text()));
            if (recordedName != null) {
                wrapped(lines, "This workshop was " + OutputFormat.oneLine(recordedName) + ". " + instance + " is either that instance"
                        + " under a new name, or a backup of it that you imported. isx cannot tell which.", colour(modal.warn()), "");
                lines.add(Line.styled("", text()));
            }
            lines.add(Line.styled("Ending the workshop destroys:", colour(modal.warn())));
            wrapped(lines, instance + ", with its agent and your conversation with it. An agent still open in another terminal stops.", text(), "  ");
            wrapped(lines, "Every file that is only in " + instance + ", such as commits you did not push.", text(), "  ");
            endLines = lines.size();
            lines.add(Line.styled("It keeps:", text()));
            wrapped(lines, saved.wrote().isEmpty() ? "Your templates and tools, which are on the host."
                    : "What you saved, which is on the host: " + listed(saved.wrote(), "") + ".", text(), "  ");
        }
        if (!saved.templates().isEmpty()) {
            if (!lines.isEmpty()) lines.add(Line.styled("", text()));
            var names = listed(saved.templates(), "");
            boolean one = saved.templates().size() == 1;
            wrapped(lines, saved.shadowed().isEmpty() ? "To use " + names + ":"
                    : "To use " + names + ", run these outside this project's directory, which has its own "
                            + listed(saved.shadowed(), "") + ":", text(), "");
            if (!saved.built()) {
                wrapped(lines, (one ? "Build it: " : "Build them: ") + "isx build "
                        + OutputFormat.oneLine(String.join(" ", saved.templates())), text(), "  ");
            }
            for (var template : saved.templates()) {
                wrapped(lines, (saved.built() ? "Make an instance: " : "Then make an instance: ")
                        + OutputFormat.oneLine(WorkshopDesk.branchCommand(template)), text(), "  ");
            }
            // The TUI's own keys take the project's definition of the name, so they are not offered then
            if (saved.shadowed().isEmpty()) {
                wrapped(lines, saved.built() ? "Or select it in the templates table: F4 branches it."
                        : "Or select it in the templates table: F5 builds it, then F4 branches it.", dim(), "  ");
            }
        }
        if (!saved.tools().isEmpty()) {
            if (!lines.isEmpty()) lines.add(Line.styled("", text()));
            boolean one = saved.tools().size() == 1;
            wrapped(lines, "A build installs " + listed(saved.tools(), "") + " in templates that list " + (one ? "it" : "them")
                    + " under 'tools:'. To add " + (one ? "it" : "them") + " to one: isx templates edit <template>", text(), "");
        }
        if (lines.isEmpty()) lines.add(Line.styled("Nothing is waiting in this session.", dim()));
    }

    private void proposalLines(List<Line> lines, WorkshopDesk.Proposal proposal) {
        lines.add(Line.from(
                Span.styled(proposal.operation() + " ", Style.EMPTY.bold().fg(modal.fg()).bg(modal.bg())),
                Span.styled(OutputFormat.oneLine(proposal.entry().name()), Style.EMPTY.bold().fg(modal.fg()).bg(modal.bg())),
                Span.styled(proposal.refused() ? "" : "  " + proposal.place(), dim())));
        wrapped(lines, "File: " + OutputFormat.oneLine(proposal.file()), text(), "  ");
        if (proposal.refused()) findingLines(lines, Glyphs.FAILED, theme.statusFailure(), proposal.place());
        if (!proposal.entry().summary().isBlank()) {
            wrapped(lines, "The agent says: " + OutputFormat.oneLine(proposal.entry().summary()), text(), "  ");
        }
        if (proposal.leadIsFinding()) findingLines(lines, Glyphs.WARNING, theme.statusWarning(), proposal.lead());
        else wrapped(lines, proposal.lead(), dim(), "  ");
        if (proposal.note() != null) wrapped(lines, OutputFormat.oneLine(proposal.note()), dim(), "  ");
        for (var change : proposal.lines()) contentLines(lines, change);
        var reach = proposal.reach();
        if (!reach.after().isEmpty() || !reach.removed().isEmpty()) {
            lines.add(reach.hasNewReach()
                    ? Line.styled("  " + Glyphs.WARNING + " Host reach, more than before:", colour(theme.statusWarning()))
                    : Line.styled("  Host reach:", dim()));
            for (var r : reach.added()) {
                wrapped(lines, "+ new: " + OutputFormat.oneLine(WorkshopDesk.describe(r)), colour(theme.statusWarning()), "    ");
            }
            for (var r : reach.unchanged()) wrapped(lines, "│ " + OutputFormat.oneLine(WorkshopDesk.describe(r)), text(), "    ");
            for (var r : reach.removed()) {
                wrapped(lines, "- removed: " + OutputFormat.oneLine(WorkshopDesk.describe(r)), dim(), "    ");
            }
        }
        for (var error : proposal.errors()) findingLines(lines, Glyphs.FAILED, theme.statusFailure(), "Error: " + error);
        for (var finding : proposal.findings()) findingLines(lines, Glyphs.WARNING, theme.statusWarning(), finding);
    }

    /** One line of a file or a diff behind its mark, cut into pieces that each keep the mark. */
    private void contentLines(List<Line> lines, WorkshopDesk.Line change) {
        var safe = OutputFormat.oneLine(change.text());
        var gutter = switch (change.mark()) {
            case '+' -> "+ ";
            case '-' -> "- ";
            case '@' -> "@@ ";
            default -> "│ ";
        };
        var style = switch (change.mark()) {
            case '-', '@' -> dim();
            default -> text();
        };
        var gutterStyle = change.mark() == ' ' ? faint() : style.bold();
        if (change.mark() == '@') {
            lines.add(Line.from(Span.styled("    " + gutter, gutterStyle), Span.styled(safe + " @@", style)));
            return;
        }
        int room = widthFor("    " + gutter);
        var cps = safe.codePoints().toArray();
        if (cps.length == 0) {
            lines.add(Line.styled("    " + gutter, gutterStyle));
            return;
        }
        for (int from = 0; from < cps.length; ) {
            int to = from;
            int cells = 0;
            while (to < cps.length && cells + CharWidth.of(new String(cps, to, 1)) <= room) {
                cells += CharWidth.of(new String(cps, to, 1));
                to++;
            }
            if (to == from) to = from + 1;
            lines.add(Line.from(Span.styled("    " + gutter, gutterStyle), Span.styled(new String(cps, from, to - from), style)));
            from = to;
        }
    }

    private void findingLines(List<Line> lines, String glyph, Color colour, String text) {
        var pieces = ModalRenderer.wrapText(OutputFormat.oneLine(text), widthFor("    "));
        for (int i = 0; i < pieces.size(); i++) {
            lines.add(Line.from(
                    Span.styled(i == 0 ? "  " + glyph + " " : "    ", colour(colour)),
                    Span.styled(pieces.get(i), i == 0 ? colour(colour) : text())));
        }
    }

    private static String listed(List<String> items, String empty) {
        return OutputFormat.oneLine(items.isEmpty() ? empty : String.join(", ", items));
    }

    /**
     * Whether the proxy question, as the last frame's width lays it out, fits the last frame's
     * height above the hints, so a yes is given only to rules that were drawn.
     */
    private boolean proxyQuestionFits() {
        return footLines(drawnTextWidth).size() + 5 <= drawnHeight - 2;
    }

    /** What the last action said, the work under way, or the discard's question, above the keys. */
    private List<Line> footLines(int width) {
        var lines = new ArrayList<Line>();
        if (busy != null) {
            lines.add(Line.from(Span.styled(modal.spinner() + " ", colour(theme.statusWarning())), Span.styled(busy, dim())));
            return lines;
        }
        if (confirmingDiscard) {
            int count = session.proposals().size();
            lines.add(Line.styled(count == 1 ? "Discard this proposal?" : "Discard these " + count + " proposals?",
                    colour(modal.warn())));
            return lines;
        }
        if (confirmingProxy != null) {
            var changes = session.proxyChanges();
            if (proxyAsked < changes.size()) {
                var change = changes.get(proxyAsked);
                var after = change.after();
                foot(lines, width, Glyphs.WARNING + " ", colour(modal.warn()), "Let the host's proxy add your credentials for "
                        + listed(change.tools(), "") + "?");
                if (!after.isEmpty()) {
                    foot(lines, width, "  ", text(), "Requests for: " + listed(after.shownDomains(), "no domain"));
                    foot(lines, width, "  ", text(), "From your accounts of: " + listed(after.namespaces(), "no account"));
                    if (!after.borrowed().isEmpty()) {
                        foot(lines, width, "  ", colour(theme.statusWarning()), "It reads credentials another tool owns: "
                                + listed(after.borrowed(), ""));
                    }
                }
                if (!change.before().isEmpty()) {
                    foot(lines, width, "  ", dim(), (after.isEmpty() ? "Its rules, which this removes, covered requests for: "
                            : "Before this change, requests for: ") + listed(change.before().shownDomains(), "no domain"));
                }
                change.broughtForward().forEach((tool, proxy) -> {
                    foot(lines, width, "  ", colour(theme.statusWarning()), "The rules of the tool " + OutputFormat.oneLine(tool)
                            + " may then take effect: requests for " + listed(proxy.shownDomains(), "no domain")
                            + ", from your accounts of " + listed(proxy.namespaces(), "no account"));
                    if (!proxy.borrowed().isEmpty()) {
                        foot(lines, width, "  ", colour(theme.statusWarning()), OutputFormat.oneLine(tool)
                                + " reads credentials another tool owns: " + listed(proxy.borrowed(), ""));
                    }
                });
            }
            return lines;
        }
        if (confirmingEnd) {
            foot(lines, width, "", colour(modal.warn()),
                    recordedName == null ? "End the workshop and destroy " + OutputFormat.oneLine(session.instance()) + "? (Y/n)"
                            : "End the workshop " + OutputFormat.oneLine(recordedName) + " and destroy "
                                    + OutputFormat.oneLine(session.instance()) + "? (y/N)");
            return lines;
        }
        return saidLines(width);
    }

    private List<Line> saidLines(int width) {
        var lines = new ArrayList<Line>();
        for (var s : said) {
            var glyph = switch (s.kind()) {
                case OK -> Glyphs.DONE + " ";
                case WARN -> Glyphs.WARNING + " ";
                case ERROR -> Glyphs.FAILED + " ";
                case PLAIN -> "  ";
            };
            var style = switch (s.kind()) {
                case OK -> colour(theme.statusSuccess());
                case WARN -> colour(theme.statusWarning());
                case ERROR -> colour(theme.statusFailure());
                case PLAIN -> text();
            };
            var pieces = ModalRenderer.wrapText(OutputFormat.oneLine(s.text()), Math.max(10, width - 2));
            for (int i = 0; i < pieces.size(); i++) {
                lines.add(Line.from(Span.styled(i == 0 ? glyph : "  ", style),
                        Span.styled(pieces.get(i), i == 0 ? style : text())));
            }
        }
        return lines;
    }

    /** {@code text} broken to the foot's width, its first piece behind {@code lead}. */
    private void foot(List<Line> lines, int width, String lead, Style style, String text) {
        var pieces = ModalRenderer.wrapText(text, Math.max(10, width - 2));
        for (int i = 0; i < pieces.size(); i++) {
            lines.add(Line.from(Span.styled(i == 0 ? lead : "  ", style), Span.styled(pieces.get(i), style)));
        }
    }

    private List<Span> hints() {
        var hints = new ArrayList<Span>();
        if (confirmingProxy != null) {
            modal.addKey(hints, "y", "Add them");
            modal.addKey(hints, "n", "Write nothing");
            return hints;
        }
        if (confirmingDiscard) {
            modal.addKey(hints, "y", "Discard");
            modal.addKey(hints, "n", session.proposals().size() == 1 ? "Keep it" : "Keep them");
            return hints;
        }
        if (confirmingEnd) {
            if (endDrawn) modal.addKey(hints, recordedName == null ? "Y/Enter" : "y", "End and destroy");
            else modal.addKey(hints, "↓", "Read what it destroys, to answer");
            modal.addKey(hints, endDrawn && recordedName != null ? "N/Enter" : "n", "Keep it");
            return hints;
        }
        if (session == null) {
            if (sessionId == null && !summary.sessions().isEmpty()) modal.addKey(hints, "Enter", "Review");
            modal.addKey(hints, "Esc", "Close");
            return hints;
        }
        if (busy == null) {
            if (currentRead() != null) {
                modal.addKey(hints, "a", "Allow");
                if (session.tier() != ReadTier.FULL) modal.addKey(hints, "A", "Allow every file");
                modal.addKey(hints, "d", "Deny");
                modal.addKey(hints, "l", "Later");
            } else if (!session.proposals().isEmpty()) {
                modal.addKey(hints, "s", "Save");
                modal.addKey(hints, "b", "Save and build");
                modal.addKey(hints, "x", "Discard");
            }
        }
        modal.addKey(hints, "Esc", fromList ? "Back" : "Close");
        return hints;
    }
}
