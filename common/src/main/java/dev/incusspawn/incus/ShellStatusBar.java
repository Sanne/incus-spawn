package dev.incusspawn.incus;

import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.tool.ActionContext;
import dev.incusspawn.tool.ShellMenu;
import dev.incusspawn.tool.ToolAction;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.Supplier;

public class ShellStatusBar {

    static final int BAR_LINES = 2;

    // Strings, not bytes: these are appended into the cached repaint's StringBuilder.
    private static final String SAVE_CURSOR = "\0337";
    private static final String RESTORE_CURSOR = "\0338";
    private static final byte[] CLEAR_SCREEN = "\033[2J".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CURSOR_HOME = "\033[1;1H".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] RESET_SCROLL_REGION = "\033[r".getBytes(StandardCharsets.US_ASCII);
    /**
     * {@link #BAR_LINES} indexes (IND, a line feed no tty setting turns into CR LF), then as many
     * rows up: room at the bottom, scrolling only what must, the cursor's column kept.
     */
    private static final byte[] MAKE_ROOM_FOR_BAR = ("\033D".repeat(BAR_LINES) + "\033[" + BAR_LINES + "A")
            .getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ERASE_BELOW = "\033[J".getBytes(StandardCharsets.US_ASCII);
    private static final String RESET_STYLE = "\033[0m";
    private static final String STYLE_REVERSE_VIDEO = "\033[0;7m";
    private static final String STYLE_DIM = "\033[0;2m";
    private static final String ERASE_LINE_RIGHT = "\033[K";
    /** CAN: aborts whatever escape sequence the terminal is in the middle of. */
    private static final byte[] CANCEL_SEQUENCE = "\030".getBytes(StandardCharsets.US_ASCII);
    private static final byte ESC = 0x1B;
    static final long FORCED_PAINT_DELAY_MS = 150;
    /**
     * Puts back what a program in the guest may have changed on the host terminal, for a session
     * that cut the program off, so that it resets nothing itself: the person left through the
     * menu, or the instance went away ({@link #sessionOver}). The
     * normal screen (1047, which unlike 1049 restores no cursor: right for a program that never
     * saved one), no
     * kitty or modifyOtherKeys key encoding, no mouse or focus reports, no bracketed paste, cursor
     * keys and keypad as a shell expects them, no synchronized update left open, a visible cursor,
     * default colours, the ASCII character set (a program that printed binary may have shifted to
     * line drawing) and line wrapping. The menu's reset entry writes it too.
     */
    static final String RESET_MODES = "\033[?1047l" + resetInput();
    /**
     * {@link #RESET_MODES} for a program that entered its full screen with 1049, as tmux and vim
     * do: leaving with 1049 also puts the cursor back where the person's own screen had it, so
     * what isx says next continues that screen and is not written over the middle of it.
     */
    static final String RESET_MODES_SAVED_SCREEN = "\033[?1049l" + resetInput();

    private static String resetInput() {
        return "\033[=0u\033[>4;0m"
                + "\033[?1000l\033[?1002l\033[?1003l\033[?1006l\033[?1004l\033[?2004l"
                + "\033[?1l\033>\033[?2026l\033[?25h\033[0m"
                + "\017\033(B\033[?7h";
    }

    /**
     * What the menu's own entry does to the session, which decides only its label: the end isx
     * makes is the same, closing its side of the connection, as a closed terminal does.
     */
    public enum Leave {
        /** The shell is in a zmx or tmux session, which keeps running. */
        DETACH("Detach"),
        /** A plain shell: it ends, and what runs in it is hung up. */
        DISCONNECT("Disconnect, ending this shell");

        private final String label;

        Leave(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    private final String instanceName;
    private String templateName;
    private final OutputStream out;
    private final Object lock = new Object();

    // Guarded by lock. The bar draws only between setup() and cleanup(): after cleanup nothing
    // may bring the scroll region or the bar back (a late frame, a flash timer, an action that
    // finishes after the session), and the TUI path keeps the JVM alive to see it.
    private boolean open;
    /** Whether {@link #sessionOver} gave the terminal back: nothing of the session's is written to it after. */
    private boolean over;
    private OutputBoundary childOutput = new OutputBoundary();
    /** A paint the user is waiting for, held back while the child's output stands inside a sequence. */
    private boolean userPaintPending;
    private boolean forcedPaintScheduled;
    /** The flash or hint timer; one at a time, and only the current one may act. */
    private Thread timer;
    private int width;
    private int height;
    /** Whether the scroll region and the bar are on the screen, to be taken off by a resize or cleanup. */
    private boolean drawn;

    private List<ToolAction> menuActions = List.of();
    private ActionContext actionContext;
    // Written under lock; volatile so the stdin thread can read menuActive without it.
    private volatile boolean menuActive = false;
    private volatile String flashMessage;
    private volatile String menuHint;
    /** The menu's own entry, or null for a bar that offers none. */
    private volatile Leave leave;
    /** Ends the connection the session is on; set for each connection before its input is read. */
    private volatile Runnable leaveHook;
    private volatile boolean left;
    /** Opens a second shell beside the session, null when or why it did not; null offers no such entry. */
    private volatile Supplier<String> secondShell;
    // Pre-encoded steady-state repaint of the bar's rows (the region and the cursor's save and
    // restore are written around it), invalidated under lock whenever size, menu, flash, or
    // context changes.
    private byte[] cachedRepaint;
    private String cachedInfoLine;
    /**
     * A sequence for the terminal that is not the bar's own drawing (the name for the clipboard),
     * written by the next paint, where the child's output stands between sequences. Guarded by lock.
     */
    private String pendingWrite;

    public ShellStatusBar(String instanceName, OutputStream out) {
        this.instanceName = instanceName;
        // Buffer all writes so child output + scroll region fixup + bar repaint
        // reach the terminal in one write syscall (one rendering frame).
        this.out = new BufferedOutputStream(out, 131072);
    }

    /**
     * The rows the shell gets. All of them on a terminal with no room for the bar below two rows
     * of the shell's own, where the bar stays off: some serial consoles and {@code script} ptys
     * report 0 rows, which would otherwise make a negative scroll region and cursor row, and a
     * terminal ignores a region of one row, so the shell's output would scroll the bar away.
     */
    public int effectiveHeight(int realHeight) {
        return fits(realHeight) ? realHeight - BAR_LINES : realHeight;
    }

    static boolean fits(int height) {
        return height > BAR_LINES + 1;
    }

    /** The menu's actions, as {@code ShellMenu.of} selected them: host-side, opted in. */
    public void setMenuActions(List<ToolAction> actions, ActionContext context) {
        synchronized (lock) {
            this.menuActions = actions != null ? actions : List.of();
            this.actionContext = context;
            this.templateName = context != null && !context.parent().isBlank() ? context.parent() : null;
            this.cachedInfoLine = buildInfoLine();
            this.cachedRepaint = null;
        }
    }

    public List<ToolAction> menuActions() {
        return menuActions;
    }

    /** Offers {@code leave} in the menu under {@link ShellMenu#LEAVE_KEY}; null offers no such entry. */
    public void setLeave(Leave leave) {
        synchronized (lock) {
            this.leave = leave;
            this.cachedRepaint = null;
        }
    }

    /**
     * Offers a second shell under {@link ShellMenu#SPLIT_KEY}, which {@code open} opens: null when
     * it did, else why not, for the bar to show. Null offers no such entry.
     */
    public void offerSecondShell(Supplier<String> open) {
        synchronized (lock) {
            this.secondShell = open;
            this.cachedRepaint = null;
        }
    }

    /** What ends the connection when the person leaves through the menu: each connection sets its own. */
    public void onLeave(Runnable hook) {
        this.leaveHook = hook;
    }

    /** Whether the person left through the menu: the session is over, and no reconnect follows. */
    public boolean left() {
        return left;
    }

    /** The entry the person left through, or null when the session ended another way. */
    public Leave leftThrough() {
        return left ? leave : null;
    }

    /**
     * Whether F12 is the bar's: whenever its menu has an entry, an action or its own for leaving,
     * which every shell isx opens has. Only a bar with neither leaves F12 to the shell.
     */
    public boolean interceptsF12() {
        return leave != null || !menuActions.isEmpty();
    }

    public boolean isMenuActive() {
        return menuActive;
    }

    /**
     * Start drawing, for a session (or a reconnect) whose output starts fresh. With
     * {@code clear}, a session that starts on a clean screen, the visible screen is cleared first
     * (#2569), once what is above the cursor has been scrolled into the scrollback (#3319). Without
     * it, a plain shell, what is above the cursor stays: the screen scrolls up by the bar's rows
     * only where the cursor stands on them, and the cursor stays on its line of text.
     */
    public void setup(int width, int height, boolean clear) {
        synchronized (lock) {
            if (over) return;
            open = true;
            // A reconnect's cleanup left the host terminal on the full screen a program entered
            // with 1049, and a reattach need not enter it again: leaving must still use 1049.
            childOutput = new OutputBoundary(childOutput);
            this.width = width;
            this.height = height;
            this.cachedRepaint = null;
            if (clear) emit(scrollAway(height));
            if (!clear && fits(height)) {
                // An index at the bottom row scrolls; elsewhere it only moves down. Coming back
                // up leaves the cursor's line above the bar's rows, which the region then excludes.
                // No region is set here: none before a session, and cleanup reset it before a reconnect.
                emit(MAKE_ROOM_FOR_BAR);
            } else if (clear && !fits(height)) {
                // No room for the bar, but an action's session still starts on a clean screen
                emit(CLEAR_SCREEN);
                emit(CURSOR_HOME);
                flush();
            }
            paintUnsync(clear);
        }
    }

    /**
     * Scrolls the rows above the cursor up out of the screen, into the terminal's scrollback.
     * An erase of the screen keeps nothing there in most terminals, and what the branch printed
     * (the checkouts that gained a remote) was lost with it (#3319). From column one of the
     * cursor's row, one index fewer than the screen's rows first moves down to the bottom and
     * then scrolls by exactly the rows above the cursor, so no blank row is added. It needs the
     * screen's own margins, which a session starts with: lines scrolled out of a region are lost.
     */
    static byte[] scrollAway(int height) {
        return ("\r" + "\033D".repeat(Math.max(0, height - 1))).getBytes(StandardCharsets.US_ASCII);
    }

    public void resize(int newWidth, int newHeight) {
        synchronized (lock) {
            this.width = newWidth;
            this.height = newHeight;
            this.cachedRepaint = null;
            // A resize resets the terminal's margins, and the child sets its own again in its
            // SIGWINCH redraw; until then the region is the bar's.
            childOutput.barRegion();
            if (!fits(newHeight)) {
                // No room to draw the menu: an open one would take keys the person cannot see
                menuActive = false;
                menuHint = null;
            }
            // Mid-sequence, a clear would land after the child's next frame -- its SIGWINCH
            // redraw -- and blank it. The child redraws anyway, so the region and bar suffice.
            paintUnsync(childOutput.atBoundary());
        }
    }

    /** Takes an answer to the guest, a fresh array it may keep. */
    @FunctionalInterface
    interface TerminalReply {
        void send(byte[] answer) throws IOException;
    }

    /**
     * Write a frame of the child's output to the terminal, then repaint the bar.
     * While the bar is open and fits, a size query in characters (CSI 18 t, or CSI 19 t for the
     * screen) is answered with the guest PTY's size through {@code reply}: its final byte is not
     * written, and a CAN cancels the prefix the terminal already has. The answers are sent once
     * the lock is released, so a guest that stops reading its input cannot hold up the bar.
     */
    void writeOutput(byte[] data, int off, int len, TerminalReply reply) throws IOException {
        List<byte[]> answers = null;
        synchronized (lock) {
            // The shutdown hook put the terminal back while the output loop still runs
            if (over) return;
            int end = off + len;
            while (off < end) {
                int query = childOutput.scanToSizeQuery(data, off, end);
                out.write(data, off, query - off);
                if (query == end) break;
                if (open && fits(height)) {
                    // The CSI prefix may already be on the terminal from a previous frame.
                    // Cancel it before its final byte could ask for the host's full height.
                    out.write(CANCEL_SEQUENCE);
                    if (answers == null) answers = new ArrayList<>(1);
                    answers.add(("\033[" + childOutput.sizeReport() + ";" + effectiveHeight(height)
                            + ";" + width + "t").getBytes(StandardCharsets.US_ASCII));
                } else {
                    out.write(data[query]);
                }
                off = query + 1;
            }
            // Every frame re-asserts the scroll region and the bar, which the child may have
            // reset or scrolled over.
            if (!paintUnsync(false)) flush();
        }
        if (answers != null) {
            for (byte[] answer : answers) reply.send(answer);
        }
    }

    /**
     * Draw the scroll region and the bar, leaving the cursor where the shell has it -- or, with
     * {@code clear}, clear the screen first (after a resize, the old bar rows may be anywhere).
     * Nothing once closed. A frame can end inside an escape sequence or a UTF-8 character, and
     * anything written there would cut it short, so while the child's output stands inside one
     * nothing is drawn: writeOutput paints again after every frame.
     *
     * @return true if the bar was painted and flushed
     */
    private boolean paintUnsync(boolean clear) {
        if (!open || !childOutput.atBoundary()) return false;
        userPaintPending = false;
        if (pendingWrite != null) {
            emit(pendingWrite);
            pendingWrite = null;
            if (!fits(height) && !drawn) flush();
        }
        if (!fits(height)) {
            if (drawn) {
                // Shrunk too far for the bar: give back the full screen. A resize clears it, as
                // any resize does, which takes the old bar's text with it; else the cursor is kept.
                if (clear) {
                    emit(RESET_SCROLL_REGION);
                    emit(CLEAR_SCREEN);
                    emit(CURSOR_HOME);
                } else {
                    emit(SAVE_CURSOR);
                    emit(RESET_SCROLL_REGION);
                    emit(RESTORE_CURSOR);
                }
                flush();
                drawn = false;
                return true;
            }
            return false;
        }
        drawn = true;
        if (clear) {
            emit(setScrollRegion(1, height - BAR_LINES));
            childOutput.barRegion();
            emit(CLEAR_SCREEN);
            emit(CURSOR_HOME);
            emit(SAVE_CURSOR);
            renderBarUnsync();
            emit(RESTORE_CURSOR);
        } else {
            emit(SAVE_CURSOR);
            // A region the child set lies within its rows, above the bar: replacing it would make
            // the child (tmux's panes, apt's progress line) scroll in the wrong place.
            if (!childOutput.childRegionWithin(height - BAR_LINES)) emit(setScrollRegion(1, height - BAR_LINES));
            var bar = cachedRepaint;
            if (bar == null) {
                bar = buildBarBytesUnsync();
                cachedRepaint = bar;
            }
            try {
                out.write(bar);
            } catch (IOException ignored) {}
            emit(RESTORE_CURSOR);
        }
        flush();
        return true;
    }

    /**
     * The bar's rows as one write, cached until what they show changes. The scroll region is not
     * in it: whether the bar sets one depends on the child's, frame by frame.
     */
    private byte[] buildBarBytesUnsync() {
        var sb = new StringBuilder(Math.max(256, width * 2 + 96));
        appendBarUnsync(sb);
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * A paint the user is waiting for: the menu, a hint, an action's result. Mid-sequence it
     * waits like any other, usually only for the next frame; but a child that went quiet inside
     * a sequence sends no next frame, so after {@link #FORCED_PAINT_DELAY_MS} it is drawn anyway
     * -- a key the user pressed must show, and a stuck sequence is broken already.
     */
    private void requestPaintUnsync() {
        if (!open) return;
        if (childOutput.atBoundary()) {
            paintUnsync(false);
            return;
        }
        userPaintPending = true;
        if (forcedPaintScheduled) return;
        forcedPaintScheduled = true;
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(FORCED_PAINT_DELAY_MS);
            } catch (InterruptedException e) {
                return;
            } finally {
                synchronized (lock) { forcedPaintScheduled = false; }
            }
            synchronized (lock) {
                if (!open || !userPaintPending) return;
                childOutput.ground(); // the bar's own sequences end the stuck one
                paintUnsync(false);
            }
        });
    }

    /** After {@code millis}, run {@code expire} under the lock -- unless replaced or cancelled first. */
    private void restartTimerUnsync(long millis, Runnable expire) {
        cancelTimerUnsync();
        var started = Thread.ofVirtual().unstarted(() -> {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                return;
            }
            synchronized (lock) {
                if (timer != Thread.currentThread()) return;
                timer = null;
                expire.run();
            }
        });
        timer = started;
        started.start();
    }

    private void cancelTimerUnsync() {
        if (timer != null) timer.interrupt();
        timer = null;
    }

    /**
     * Just enough of a terminal's parser to tell whether the child's output stream stands between
     * escape sequences and characters, across frames: ESC, CSI, string sequences (OSC, ended by
     * BEL or ST; DCS, APC, PM and SOS, ended by ST alone) and UTF-8 continuation bytes.
     * It also stops at each size query in characters (CSI 18 t and CSI 19 t), which the bar answers.
     */
    static final class OutputBoundary {
        private enum State { GROUND, ESC, CSI, OSC, STRING, STRING_ESC }

        private State state = State.GROUND;
        private int continuationBytes;
        /** The CSI being read: its first two parameters, which one, and whether it is not plain. */
        private int csiTop, csiBottom, csiParam;
        private boolean csiNotPlain;
        /** Whether the CSI being read has a private prefix, and whether its intermediate is {@code !}. */
        private boolean csiPrivate, csiBang;
        /** Whether its intermediate is {@code "}, whether it is DEC private ({@code ?}), and whether a parameter is 3. */
        private boolean csiQuote, csiQuestion, csiHas3;
        /** Whether a parameter is 1049, the full screen that saves the cursor on the way in. */
        private boolean csiHas1049;
        /** Whether the child is on the screen it entered with 1049 and has not left. */
        private boolean savedScreen;
        /** The {@link #mode} bits the CSI being read names. */
        private int csiModes;
        /**
         * The {@link #mode} bits the child changed and has not put back. Key encodings are not
         * among them: a program that sets one also sets a mode that is.
         */
        private int modesLeft;
        /** The parameter being read, to tell a 3 among several. */
        private int csiCurrent;
        /** Whether the ESC sequence being read has an intermediate byte: then {@code c} is not RIS. */
        private boolean escIntermediate;
        /**
         * Whether the child's last {@code CSI top;bottom r} set a bounded region of its own, which
         * lies within the guest's rows and so above the bar: then the bar leaves it alone. A
         * region with no bottom is the full screen, the bar's rows included, as is a reset.
         */
        private int childRegionBottom;

        /**
         * Whether the child's region is its own and ends within its {@code rows}: one reaching
         * the bar's rows (a child that has not yet seen a resize, or ignores its size) would
         * scroll the bar, so the bar takes the region back.
         */
        boolean childRegionWithin(int rows) {
            return childRegionBottom > 0 && childRegionBottom <= rows;
        }

        OutputBoundary() { }

        /** Output that starts afresh on the terminal as {@code before} left it: its screen and its modes. */
        OutputBoundary(OutputBoundary before) {
            this.savedScreen = before.savedScreen;
            this.modesLeft = before.modesLeft;
        }

        /** A bit for each DEC private mode {@link #RESET_MODES} puts back, 0 for any other. */
        private static int mode(int parameter) {
            return switch (parameter) {
                case 47, 1047, 1049 -> 1;
                // One bit: a terminal has one kind of mouse report on, and ending any ends it
                case 1000, 1002, 1003 -> 1 << 1;
                case 1004 -> 1 << 2;
                case 1006 -> 1 << 3;
                case 2004 -> 1 << 4;
                case 2026 -> 1 << 5;
                case 1 -> 1 << 6;
                case 7 -> WRAPPING;
                case 25 -> CURSOR;
                default -> 0;
            };
        }

        private static final int WRAPPING = 1 << 7;
        private static final int CURSOR = 1 << 8;
        /** The modes that are on until a program turns them off. */
        private static final int ON_BY_DEFAULT = WRAPPING | CURSOR;

        /** The child set ({@code h}) or reset ({@code l}) the modes the CSI just read names. */
        private void modesSet(boolean on) {
            int changed = on ? csiModes & ~ON_BY_DEFAULT : csiModes & ON_BY_DEFAULT;
            modesLeft = modesLeft & ~csiModes | changed;
        }

        /** Whether the child changed a mode of the terminal and has not put it back. */
        boolean leftModes() {
            return modesLeft != 0;
        }

        /** The bar replaced whatever region the child had. */
        void barRegion() {
            childRegionBottom = 0;
        }

        /** Back between sequences and characters, as after CAN: the bar's own output ended the stuck one. */
        void ground() {
            state = State.GROUND;
            continuationBytes = 0;
        }

        /** Whether the child entered a full screen with 1049 and is still on it. */
        boolean onSavedScreen() {
            return savedScreen;
        }

        boolean atBoundary() {
            return state == State.GROUND && continuationBytes == 0;
        }

        /** Scan to the final byte of the next size query and return its index, or {@code end} when there is none. */
        int scanToSizeQuery(byte[] data, int off, int end) {
            for (int i = off; i < end; i++) {
                int b = data[i] & 0xFF;
                if (state != State.GROUND && (b == 0x18 || b == 0x1A)) {
                    state = State.GROUND; // CAN and SUB abort any sequence
                    continue;
                }
                switch (state) {
                    case GROUND -> {
                        if (b == 0x1B) {
                            state = State.ESC;
                            escIntermediate = false;
                            continuationBytes = 0;
                        } else if ((b & 0xC0) == 0x80) {
                            if (continuationBytes > 0) continuationBytes--;
                        } else {
                            continuationBytes = b >= 0xF0 ? 3 : b >= 0xE0 ? 2 : b >= 0xC0 ? 1 : 0;
                        }
                    }
                    case ESC -> state = afterEscape(b);
                    case CSI -> {
                        if (b == 0x1B) { // starts a new sequence
                            state = State.ESC;
                            escIntermediate = false;
                        }
                        else if (b >= '0' && b <= '9') addDigit(b - '0');
                        else if (b == ';') {
                            endParameter();
                            csiParam++;
                        }
                        else if (b >= 0x3A && b <= 0x3F || b >= 0x20 && b <= 0x2F) {
                            if (b == '?' && !csiNotPlain) csiQuestion = true;
                            if (b >= 0x3C && b <= 0x3F) csiPrivate = true;
                            csiBang = b == '!' && !csiNotPlain;
                            csiQuote = b == '"' && !csiPrivate;
                            csiNotPlain = true;
                        }
                        else if (b >= 0x40 && b <= 0x7E) {
                            state = State.GROUND;
                            endParameter();
                            // DECSCL, which soft-resets like DECSTR, and DECCOLM, which resets the
                            // margins, give the terminal its full screen back too
                            if (b == 'p' && csiQuote) childRegionBottom = 0;
                            if ((b == 'h' || b == 'l') && csiQuestion && csiHas3) childRegionBottom = 0;
                            if (b == 't' && !csiNotPlain && csiParam == 0 && (csiTop == 18 || csiTop == 19)) return i;
                            if ((b == 'h' || b == 'l') && csiQuestion && csiHas1049) savedScreen = b == 'h';
                            if ((b == 'h' || b == 'l') && csiQuestion) modesSet(b == 'h');
                            if (b == 'r' && !csiNotPlain) regionSet();
                            // DECSTR, a soft reset, gives the terminal its full screen back
                            if (b == 'p' && csiBang && !csiPrivate) childRegionBottom = 0;
                        }
                    }
                    case OSC -> {
                        if (b == 0x07) state = State.GROUND;
                        else if (b == 0x1B) {
                            state = State.STRING_ESC;
                            escIntermediate = false;
                        }
                    }
                    case STRING -> {
                        if (b == 0x1B) {
                            state = State.STRING_ESC;
                            escIntermediate = false;
                        }
                    }
                    // ST ends the string; ESC and anything else aborts it and starts a sequence.
                    case STRING_ESC -> state = b == '\\' ? State.GROUND : afterEscape(b);
                }
            }
            return end;
        }

        /** The report's first parameter for the size query just stopped at: 8 for CSI 18 t, 9 for CSI 19 t. */
        int sizeReport() {
            return csiTop - 10;
        }

        private void endParameter() {
            if (csiCurrent == 3) csiHas3 = true;
            if (csiCurrent == 1049) csiHas1049 = true;
            csiModes |= mode(csiCurrent);
            csiCurrent = 0;
        }

        private void addDigit(int digit) {
            csiCurrent = Math.min(csiCurrent * 10 + digit, 100_000);
            // Capped: a value past any screen's height is as good as the cap
            if (csiParam == 0) csiTop = Math.min(csiTop * 10 + digit, 100_000);
            else if (csiParam == 1) csiBottom = Math.min(csiBottom * 10 + digit, 100_000);
        }

        /**
         * The child's {@code CSI top;bottom r}. A terminal ignores a region whose top is not above
         * its bottom, so that one changes nothing; a bottom left out is the screen's last row.
         */
        private void regionSet() {
            if (csiBottom == 0) childRegionBottom = 0;
            else if (Math.max(csiTop, 1) < csiBottom) childRegionBottom = csiBottom;
        }

        private State afterEscape(int b) {
            if (b == '[') {
                csiTop = csiBottom = csiParam = 0;
                csiNotPlain = csiPrivate = csiBang = csiQuote = csiQuestion = csiHas3 = csiHas1049 = false;
                csiCurrent = csiModes = 0;
            }
            // RIS, a full reset, gives the terminal its full screen back
            if (b == 'c' && !escIntermediate) {
                childRegionBottom = 0;
                savedScreen = false;
                modesLeft = 0;
            }
            if (b == 0x1B) escIntermediate = false;
            else if (b >= 0x20 && b <= 0x2F) escIntermediate = true;
            return switch (b) {
                case '[' -> State.CSI;
                case ']' -> State.OSC;
                case 'P', '_', '^', 'X' -> State.STRING;
                case 0x1B -> State.ESC;
                default -> b >= 0x20 && b <= 0x2F ? State.ESC : State.GROUND;
            };
        }
    }

    /**
     * Stop drawing, for good until the next {@link #setup}: erase the bar and give back the full
     * screen. Idempotent, since the shutdown hook and the session's end can both get here.
     */
    public void cleanup() {
        synchronized (lock) {
            if (!open) return;
            open = false;
            // A reconnect starts with a fresh input parser, which knows nothing of an open menu.
            menuActive = false;
            menuHint = null;
            flashMessage = null;
            cachedRepaint = null;
            userPaintPending = false;
            pendingWrite = null;
            cancelTimerUnsync();
            cancelOpenSequenceUnsync();
            if (left) {
                emit(resetModes());
                childOutput = new OutputBoundary();
            }
            // Erase both bar rows, and give back the full screen with the cursor where the
            // shell left it: resetting the scroll region homes the cursor, hence the save.
            if (drawn) {
                emit(SAVE_CURSOR);
                // A shrink mid-sequence can leave the bar drawn on a screen with no room for it:
                // its rows are not where height says, so only the region is given back
                if (fits(height)) {
                    emit("\033[" + (height - BAR_LINES + 1) + ";1H");
                    emit(ERASE_BELOW);
                }
                emit(RESET_SCROLL_REGION);
                emit(RESTORE_CURSOR);
                drawn = false;
            }
            flush();
        }
    }

    /** A child killed mid-sequence would swallow what follows into it. */
    private void cancelOpenSequenceUnsync() {
        if (childOutput.atBoundary()) return;
        emit(CANCEL_SEQUENCE);
        childOutput.ground();
    }

    /** What puts the terminal back from the screen the child is on. */
    private String resetModes() {
        return childOutput.onSavedScreen() ? RESET_MODES_SAVED_SCREEN : RESET_MODES;
    }

    /**
     * Once no reconnect follows: {@link #cleanup}, then puts the terminal back when the child was
     * cut off with modes still changed, as an agent is whose instance another isx destroys (#3599).
     * What isx says next then starts a line of its own, with what the program drew below the
     * cursor erased. Writes nothing after a child that put its modes back itself. Either way the
     * bar is done: when a signal ends isx, a frame that comes after this could set the modes again.
     * All under one lock, so no frame and no reconnect's {@link #setup} comes in between.
     */
    void sessionOver() {
        synchronized (lock) {
            cleanup();
            over = true;
            // A frame after an earlier cleanup may have ended inside one
            cancelOpenSequenceUnsync();
            if (childOutput.leftModes()) {
                emit(resetModes());
                emit("\r\n");
                emit(ERASE_BELOW);
                childOutput = new OutputBoundary();
            }
            flush();
        }
    }

    public void showMenu() {
        synchronized (lock) {
            // No room to draw it: an open menu would take keys the person cannot see
            if (!fits(height)) return;
            menuActive = true;
            menuHint = null;
            cachedRepaint = null;
            requestPaintUnsync();
        }
    }

    public void hideMenu() {
        synchronized (lock) {
            menuActive = false;
            menuHint = null;
            flashMessage = null;
            cachedRepaint = null;
            cancelTimerUnsync();
            requestPaintUnsync();
        }
    }

    public void handleMenuKey(byte key) {
        if (key == ESC) {
            hideMenu();
            return;
        }
        char ch = (char) (key & 0xFF);
        if (leave != null && Character.toLowerCase(ch) == ShellMenu.LEAVE_KEY) {
            hideMenu();
            left = true;
            var hook = leaveHook;
            if (hook != null) hook.run();
            return;
        }
        var split = secondShell;
        if (split != null && Character.toLowerCase(ch) == ShellMenu.SPLIT_KEY) {
            hideMenu();
            openSecondShell(split);
            return;
        }
        if (Character.toLowerCase(ch) == ShellMenu.RESET_KEY) {
            hideMenu();
            resetTerminal();
            return;
        }
        if (Character.toLowerCase(ch) == ShellMenu.COPY_KEY) {
            hideMenu();
            copyName();
            return;
        }
        for (var action : menuActions) {
            var shortcut = action.shortcut();
            if (shortcut.isPresent() && shortcut.get().length() == 1
                    && Character.toLowerCase(shortcut.get().charAt(0)) == Character.toLowerCase(ch)) {
                hideMenu();
                runAction(action);
                return;
            }
        }
        var sb = new StringBuilder("Press ");
        if (leave != null) sb.append(ShellMenu.LEAVE_KEY).append("/");
        for (var action : menuActions) {
            action.shortcut().ifPresent(s -> sb.append(s).append("/"));
        }
        if (split != null) sb.append(ShellMenu.SPLIT_KEY).append("/");
        sb.append(ShellMenu.RESET_KEY).append("/").append(ShellMenu.COPY_KEY);
        sb.append(" or Esc");
        synchronized (lock) {
            menuHint = sb.toString();
            cachedRepaint = null;
            requestPaintUnsync();
            restartTimerUnsync(1500, () -> {
                menuHint = null;
                cachedRepaint = null;
                if (menuActive) requestPaintUnsync();
            });
        }
    }

    /**
     * Puts back what a program left on the host terminal, for a session that goes on: the modes
     * {@link #RESET_MODES} names, after a CAN when the child's output stopped inside a sequence,
     * which would otherwise swallow what follows. A program still running mid-frame loses that
     * frame's sequence, which the person asked for by pressing the key on a broken screen. The
     * output is then read afresh, from the normal screen, and the bar takes its region back.
     */
    private void resetTerminal() {
        synchronized (lock) {
            if (!open) return;
            if (!childOutput.atBoundary()) emit(CANCEL_SEQUENCE);
            emit(resetModes());
            childOutput = new OutputBoundary();
            cachedRepaint = null;
        }
        showFlash("✓ Terminal reset", false);
    }

    /**
     * Sends the instance's name to the terminal's clipboard with OSC 52. A terminal may ignore it,
     * and nothing tells isx whether it did, so the flash says what was sent, never that it arrived.
     */
    private void copyName() {
        synchronized (lock) {
            if (!open) return;
            pendingWrite = clipboardSequence(instanceName);
        }
        showFlash("Sent " + instanceName + " to the terminal's clipboard, if it accepts OSC 52", false);
    }

    /** OSC 52 setting the clipboard to {@code text}. */
    static String clipboardSequence(String text) {
        return "\033]52;c;" + Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8)) + "\007";
    }

    /**
     * Opens the second shell off the stdin thread, as an action runs, and says how it went: the
     * new pane is where the person goes next, so success needs only a short flash.
     */
    Thread openSecondShell(Supplier<String> open) {
        return Thread.ofVirtual().start(() -> {
            var why = open.get();
            if (why == null) showFlash("✓ Second shell opened in a split", false);
            else showFlash("✗ " + why, true);
        });
    }

    /**
     * Run a menu action off the stdin thread -- opening a URL can wait seconds on a launcher, and
     * the shell must keep getting keystrokes meanwhile -- and without prompting: the session owns
     * the terminal, so an action that read from it would fight the shell for keystrokes.
     */
    Thread runAction(ToolAction action) {
        return Thread.ofVirtual().start(() -> flashResult(action));
    }

    private void flashResult(ToolAction action) {
        var result = action.executeWithoutPrompting(actionContext);
        if (result.success()) {
            showFlash("✓ " + action.label(), false);
        } else {
            showFlash("✗ " + result.message(), true);
        }
    }

    private void showFlash(String message, boolean isError) {
        synchronized (lock) {
            if (!open) return;
            // One row: an action's error can span several lines, and the first says what failed.
            flashMessage = SecretRedactor.scrubOwnText(message).lines().findFirst().orElse("");
            cachedRepaint = null;
            requestPaintUnsync();
            if (isError) {
                cancelTimerUnsync(); // an error stays until the menu is next used
            } else {
                restartTimerUnsync(3000, () -> {
                    flashMessage = null;
                    cachedRepaint = null;
                    if (!menuActive) requestPaintUnsync();
                });
            }
        }
    }

    private void renderBarUnsync() {
        var sb = new StringBuilder(Math.max(256, width * 2 + 64));
        appendBarUnsync(sb);
        emit(sb.toString());
    }

    private void appendBarUnsync(StringBuilder sb) {
        int topRow = height - BAR_LINES + 1;
        int bottomRow = height;

        if (menuActive) {
            appendMenuUnsync(sb, topRow, bottomRow);
            return;
        }

        // Top line: instance info + context (IP, network, repos)
        var info = cachedInfoLine != null ? cachedInfoLine : buildInfoLine();
        appendLine(sb, topRow, padLine(header(), info), true);

        // Bottom line: flash message or F12 hint
        String bottomContent;
        if (flashMessage != null) {
            bottomContent = " " + flashMessage;
        } else if (interceptsF12()) {
            bottomContent = " F12: Menu";
        } else {
            bottomContent = "";
        }
        appendLine(sb, bottomRow, bottomContent, false);
    }

    private String header() {
        return " isx " + instanceName + (templateName != null ? " [" + templateName + "]" : "");
    }

    private String buildInfoLine() {
        if (actionContext == null) return "";
        var parts = new java.util.ArrayList<String>(3);
        var ip = actionContext.ipv4();
        if (ip != null && !ip.isEmpty()) {
            parts.add(ip);
        }
        var mode = actionContext.networkMode();
        if (mode != null && !mode.isEmpty() && !"FULL".equalsIgnoreCase(mode)) {
            parts.add(mode.toLowerCase(java.util.Locale.ROOT));
        }
        var repos = actionContext.repos();
        if (!repos.isEmpty()) {
            if (repos.size() <= 3) {
                var joined = new StringBuilder();
                for (int i = 0; i < repos.size(); i++) {
                    if (i > 0) joined.append(", ");
                    joined.append(repos.get(i).name());
                }
                parts.add(joined.toString());
            } else {
                parts.add(repos.get(0).name() + " +" + (repos.size() - 1));
            }
        }
        return parts.isEmpty() ? "" : String.join("  ", parts) + " ";
    }

    private void appendMenuUnsync(StringBuilder sb, int topRow, int bottomRow) {
        // Top line: instance name
        appendLine(sb, topRow, padLine(header(), "[F12] Send F12  [Esc] Close "), true);

        // Bottom line: action shortcuts, or which keys work after a wrong one
        var hint = menuHint;
        if (hint != null) {
            appendLine(sb, bottomRow, " " + hint, true);
            return;
        }
        var actionsLine = new StringBuilder(" ");
        var offered = leave;
        // First, so a narrow terminal cuts a tool's action short and never this entry,
        // whose last words say whether the shell survives
        if (offered != null) {
            actionsLine.append("[").append(ShellMenu.LEAVE_KEY).append("] ").append(offered.label()).append("  ");
        }
        for (var action : menuActions) {
            var shortcut = action.shortcut();
            if (shortcut.isPresent()) {
                actionsLine.append("[").append(shortcut.get()).append("] ").append(action.label()).append("  ");
            }
        }
        // Last, so the actions a template chose to offer keep the room on a narrow terminal
        if (secondShell != null) actionsLine.append("[").append(ShellMenu.SPLIT_KEY).append("] Second shell  ");
        actionsLine.append("[").append(ShellMenu.RESET_KEY).append("] Reset terminal  ");
        actionsLine.append("[").append(ShellMenu.COPY_KEY).append("] Copy name");
        appendLine(sb, bottomRow, actionsLine.toString(), true);
    }

    /**
     * Terminal columns a code point takes: two for East Asian wide characters and emoji. Where
     * terminals disagree it errs wide, since a row counted too wide only ends early, while one
     * counted too narrow wraps and scrolls the screen.
     */
    static int columns(int codePoint) {
        int c = codePoint;
        boolean wide = (c >= 0x1100 && c <= 0x115F) || (c >= 0x2E80 && c <= 0xA4CF && c != 0x303F)
                || (c >= 0xAC00 && c <= 0xD7A3) || (c >= 0xF900 && c <= 0xFAFF)
                || (c >= 0xFE30 && c <= 0xFE4F) || (c >= 0xFF00 && c <= 0xFF60)
                || (c >= 0xFFE0 && c <= 0xFFE6) || (c >= 0x1F000 && c <= 0x1FAFF)
                || (c >= 0x20000 && c <= 0x3FFFD) || isWideBmpEmoji(c);
        return wide ? 2 : 1;
    }

    /** The emoji below U+1F000 that terminals draw two columns wide (Emoji_Presentation). */
    private static boolean isWideBmpEmoji(int c) {
        return switch (c) {
            case 0x231A, 0x231B, 0x23E9, 0x23EA, 0x23EB, 0x23EC, 0x23F0, 0x23F3, 0x25FD, 0x25FE,
                 0x2614, 0x2615, 0x267F, 0x2693, 0x26A1, 0x26AA, 0x26AB, 0x26BD, 0x26BE, 0x26C4,
                 0x26C5, 0x26CE, 0x26D4, 0x26EA, 0x26F2, 0x26F3, 0x26F5, 0x26FA, 0x26FD, 0x2705,
                 0x270A, 0x270B, 0x2728, 0x274C, 0x274E, 0x2753, 0x2754, 0x2755, 0x2757, 0x2795,
                 0x2796, 0x2797, 0x27B0, 0x27BF, 0x2B1B, 0x2B1C, 0x2B50, 0x2B55 -> true;
            default -> c >= 0x2648 && c <= 0x2653;
        };
    }

    static int columns(String s) {
        int total = 0;
        for (int i = 0, n = s.length(); i < n; ) {
            int c = s.codePointAt(i);
            total += columns(c);
            i += Character.charCount(c);
        }
        return total;
    }

    private String padLine(String left, String right) {
        int padding = width - columns(left) - columns(right);
        var content = new StringBuilder(left.length() + Math.max(0, padding) + right.length());
        content.append(left);
        if (padding > 0) {
            for (int i = 0; i < padding; i++) content.append(' ');
        }
        if (padding >= 0) {
            content.append(right);
        }
        return content.toString();
    }

    private void appendLine(StringBuilder sb, int row, String content, boolean highlight) {
        // Cut to the terminal's columns, never inside a character, so the row cannot wrap and
        // scroll the screen; control characters would move the cursor out of it, so they show
        // as spaces.
        sb.append("\033[").append(row).append(";1H");
        sb.append(highlight ? STYLE_REVERSE_VIDEO : STYLE_DIM);
        int used = 0;
        for (int i = 0, n = content.length(); i < n; ) {
            int c = content.codePointAt(i);
            i += Character.charCount(c);
            if (Character.isISOControl(c)) c = ' ';
            int w = columns(c);
            if (used + w > width) break;
            sb.appendCodePoint(c);
            used += w;
        }
        for (int i = used; i < width; i++) sb.append(' ');
        sb.append(RESET_STYLE).append(ERASE_LINE_RIGHT);
    }

    private void emit(byte[] seq) {
        try {
            out.write(seq);
        } catch (IOException ignored) {}
    }

    private void emit(String seq) {
        try {
            out.write(seq.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {}
    }

    private void flush() {
        try {
            out.flush();
        } catch (IOException ignored) {}
    }

    private static String setScrollRegion(int top, int bottom) {
        return "\033[" + top + ";" + bottom + "r";
    }
}
