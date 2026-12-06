package dev.incusspawn.incus;

/**
 * Detect legacy F12 and kitty key events in raw shell input.
 *
 * <p>In normal mode, guest input passes through unchanged. Partial escape
 * sequences are buffered across {@code feed()} calls and flushed when they turn
 * out not to be F12.
 *
 * <p>In menu mode (toggled by the caller), bare Escape closes the menu and
 * printable ASCII bytes are returned as shortcut candidates. CSI sequences
 * (arrow keys etc.) are silently consumed so they don't leak to the container.
 */
public class EscapeSequenceParser {

    private static final byte[] EMPTY = new byte[0];

    /**
     * One parse event. {@code consumed} is how many of the fed bytes it accounts for: after an
     * F12 or a menu key the rest of the read is left unparsed, and the caller feeds it again.
     */
    public record Result(byte[] toForward, boolean f12Detected, byte menuKey, int consumed) {

        static Result forward(byte[] data, int len, int consumed) {
            if (len == 0) return new Result(EMPTY, false, (byte) 0, consumed);
            if (len == data.length) return new Result(data, false, (byte) 0, consumed);
            var copy = new byte[len];
            System.arraycopy(data, 0, copy, 0, len);
            return new Result(copy, false, (byte) 0, consumed);
        }

        static Result f12(byte[] before, int len, int consumed) {
            if (len == 0) return new Result(EMPTY, true, (byte) 0, consumed);
            var copy = new byte[len];
            System.arraycopy(before, 0, copy, 0, len);
            return new Result(copy, true, (byte) 0, consumed);
        }

        static Result menu(byte key, int consumed) {
            return new Result(EMPTY, false, key, consumed);
        }
    }

    private enum State { NORMAL, ESC, CSI, SS3 }

    private State state = State.NORMAL;
    private final byte[] pending = new byte[64];
    // Several keys can be down when a shortcut closes the menu.
    private final boolean[] menuPress = new boolean[127];
    private boolean menuOwnsF12;
    /** The bytes of the last F12 press taken out of the input, for {@link #giveF12Back}. */
    private byte[] lastF12 = new byte[0];
    /** The slot in {@link #menuPress} of the last key the menu took, for {@link #forgetMenuKey}. */
    private int lastMenuPress = -1;
    private int pendingLen = 0;
    // Kitty's modifier bits of the last event kittyEvent read, less Caps Lock and Num Lock.
    private int eventModifiers;
    private static final int SHIFT = 1;
    private static final int LOCKS = 64 | 128;
    private boolean menuMode = false;

    public void setMenuMode(boolean menuMode) {
        this.menuMode = menuMode;
        if (menuMode) {
            state = State.NORMAL;
            pendingLen = 0;
        }
    }

    public boolean isMenuMode() {
        return menuMode;
    }

    /**
     * The last key the menu took, now the shell's: its repeats and release are the shell's too.
     * A Shift+key press is held under the key, not the shifted character the menu was given.
     */
    public void forgetMenuKey() {
        if (lastMenuPress >= 0) menuPress[lastMenuPress] = false;
        lastMenuPress = -1;
    }

    /**
     * The bytes of a sequence the parser holds unfinished, as typed: while the menu has the
     * keyboard they are not forwarded, so a menu that closes meanwhile hands them to the shell.
     */
    public byte[] heldBytes() {
        var held = new byte[pendingLen + (state == State.SS3 ? 1 : 0)];
        System.arraycopy(pending, 0, held, 0, pendingLen);
        if (state == State.SS3) held[pendingLen] = 'O';
        return held;
    }

    /** Drop the unfinished sequence, whose bytes the caller forwarded itself. */
    public void dropHeld() {
        reset();
    }

    /**
     * The last F12 press, for the shell after all, when the menu could not open: its repeats and
     * release are then the shell's too, as with any F12 the menu does not own.
     */
    public byte[] giveF12Back() {
        menuOwnsF12 = false;
        return lastF12.clone();
    }

    /**
     * Feed raw input bytes and return the parse result. May be called with
     * partial reads — the parser buffers a split CSI sequence across calls.
     *
     * <p>Returns exactly one event per call. When F12 or a menu key is found
     * mid-buffer, the bytes before it are returned in {@code toForward} and
     * {@link Result#consumed()} stops after it: the caller feeds the rest again.
     *
     * <p>A read that ends in a bare ESC is the Escape key, not the start of a
     * sequence: terminals write a whole key sequence at once, and holding the
     * ESC back would delay it until the next keystroke.
     */
    public Result feed(byte[] data, int off, int len) {
        if (len == 0) return new Result(EMPTY, false, (byte) 0, 0);

        // Fast path: plain typing/pastes in normal mode with no ESC byte avoid a double copy.
        if (!menuMode && state == State.NORMAL) {
            boolean hasEsc = false;
            int end = off + len;
            for (int i = off; i < end; i++) {
                if (data[i] == 0x1b) {
                    hasEsc = true;
                    break;
                }
            }
            if (!hasEsc) {
                for (int i = off; i < end; i++) {
                    int b = data[i] & 0xff;
                    if (b >= 32 && b < menuPress.length) menuPress[b] = false;
                }
                var copy = new byte[len];
                System.arraycopy(data, off, copy, 0, len);
                return new Result(copy, false, (byte) 0, len);
            }
        }

        var out = menuMode ? EMPTY : new byte[len + pendingLen];
        int outLen = 0;
        for (int i = off; i < off + len; i++) {
            int b = data[i] & 0xff;
            if (state == State.NORMAL) {
                if (b == 0x1b) {
                    pending[pendingLen++] = data[i];
                    state = State.ESC;
                } else if (!menuMode) {
                    if (b >= 32 && b < menuPress.length) menuPress[b] = false;
                    out[outLen++] = data[i];
                } else if (b >= 0x20 && b <= 0x7e) {
                    return menuKey(data[i], i + 1 - off);
                }
                continue;
            }

            if (state == State.ESC && b == '[') {
                pending[pendingLen++] = data[i];
                state = State.CSI;
                continue;
            }
            if (state == State.CSI && b >= 0x30 && b <= 0x3f && pendingLen < pending.length) {
                pending[pendingLen++] = data[i];
                continue;
            }
            if (state == State.ESC && menuMode) {
                if (b == 'O') {
                    state = State.SS3;
                    continue;
                }
                reset();
                return menuKey((byte) 0x1b, i - off);
            }
            if (b == 0x1b && state != State.ESC) {
                // No sequence carries an ESC inside CSI or SS3: the aborted one is forwarded and a new one starts.
                // ESC ESC stays one key, since an Alt prefix makes Alt+F12 ESC ESC [24~ and it is the guest's.
                if (!menuMode) {
                    System.arraycopy(pending, 0, out, outLen, pendingLen);
                    outLen += pendingLen;
                }
                pending[0] = data[i];
                pendingLen = 1;
                state = State.ESC;
                continue;
            }
            if (state == State.CSI) {
                int event = f12Event(data[i]);
                if (Math.abs(event) == 1) {
                    menuOwnsF12 = event == 1;
                    if (menuOwnsF12) {
                        lastF12 = new byte[pendingLen + 1];
                        System.arraycopy(pending, 0, lastF12, 0, pendingLen);
                        lastF12[pendingLen] = data[i];
                        reset();
                        return Result.f12(out, outLen, i + 1 - off);
                    }
                } else if (event != 0 && menuOwnsF12) {
                    if (event == 3) menuOwnsF12 = false;
                    reset();
                    continue;
                }
                if (event != 0 && menuMode) {
                    // A guest-owned F12 event can arrive while the menu has the keyboard.
                    pending[pendingLen++] = data[i];
                    // A copy: forward() hands back a full array as is, and pending is reused
                    var result = Result.forward(java.util.Arrays.copyOf(pending, pendingLen), pendingLen, i + 1 - off);
                    reset();
                    return result;
                }
                if (b == 'u' && pendingLen < pending.length) {
                    int pos = 2;
                    int key = 0;
                    while (pos < pendingLen && isDigit(pending[pos]) && key <= 126) {
                        key = key * 10 + pending[pos++] - '0';
                    }
                    // Kitty REPORT_ALTERNATE_KEYS appends up to two :shifted[:base] sub-parameters.
                    int altFields = 0;
                    int shifted = 0;
                    while (pos < pendingLen && pending[pos] == ':' && altFields < 2) {
                        pos++;
                        altFields++;
                        while (pos < pendingLen && isDigit(pending[pos])) {
                            if (altFields == 1 && shifted <= 126) shifted = shifted * 10 + pending[pos] - '0';
                            pos++;
                        }
                    }
                    if (key == 27 || (key >= 32 && key <= 126)) {
                        int keyEvent = kittyEvent(pos, true);
                        if (keyEvent == 1 && menuMode) {
                            reset();
                            return menuKey((byte) key, i + 1 - off);
                        }
                        if (keyEvent == -1 && menuMode && eventModifiers == SHIFT
                                && shifted >= 32 && shifted <= 126) {
                            // Shift+key: the shortcut is the shifted character, the release comes for the key.
                            reset();
                            menuPress[key] = true;
                            lastMenuPress = key;
                            return Result.menu((byte) shifted, i + 1 - off);
                        }
                        if (menuPress[key] && (keyEvent == 3 || Math.abs(keyEvent) == 2)) {
                            if (keyEvent == 3) menuPress[key] = false;
                            reset();
                            continue;
                        }
                        if (Math.abs(keyEvent) == 1) menuPress[key] = false;
                    }
                }
                if (menuMode && pendingLen == pending.length && b >= 0x30 && b <= 0x3f) {
                    // Consume the whole overlong sequence while the menu owns the keyboard.
                    continue;
                }
            }
            if (!menuMode) {
                System.arraycopy(pending, 0, out, outLen, pendingLen);
                outLen += pendingLen;
                out[outLen++] = data[i];
            }
            reset();
        }

        if (state == State.ESC) {
            reset();
            if (menuMode) return menuKey((byte) 0x1b, len);
            out[outLen++] = 0x1b;
        }
        return Result.forward(out, outLen, len);
    }

    private Result menuKey(byte key, int consumed) {
        menuPress[key] = true;
        lastMenuPress = key;
        return Result.menu(key, consumed);
    }

    private void reset() {
        state = State.NORMAL;
        pendingLen = 0;
    }

    /** Kitty event type (press, repeat, release), with the sign used by kittyEvent, or zero for another sequence. */
    private int f12Event(byte finalByte) {
        // The menu discards parameters beyond the buffer. A full buffer cannot be a match.
        if (finalByte != '~' || pendingLen < 4 || pendingLen == pending.length) return 0;
        if (pending[2] != '2' || pending[3] != '4') return 0;
        return kittyEvent(4, false);
    }

    private static boolean isDigit(byte b) {
        return b >= '0' && b <= '9';
    }

    /** Modified presses and repeats are negative. A release belongs to the key regardless of modifiers. */
    private int kittyEvent(int pos, boolean allowsText) {
        eventModifiers = 0;
        if (pos == pendingLen) return 1;
        if (pending[pos++] != ';') return 0;
        int modifiers = 1;
        if (pos < pendingLen && isDigit(pending[pos])) {
            modifiers = 0;
            while (pos < pendingLen && isDigit(pending[pos])) {
                modifiers = modifiers * 10 + pending[pos++] - '0';
                if (modifiers > 256) return 0;
            }
            if (modifiers == 0) return 0;
        }
        int event = 1;
        if (pos < pendingLen && pending[pos] == ':') {
            if (++pos == pendingLen) return 0;
            event = pending[pos++] - '0';
            if (event < 1 || event > 3) return 0;
        }
        if (pos < pendingLen && !(allowsText && pending[pos] == ';')) return 0;
        eventModifiers = (modifiers - 1) & ~LOCKS;
        boolean plain = eventModifiers == 0;
        return plain || event == 3 ? event : -event;
    }
}
