package dev.incusspawn.incus;

/**
 * Detect the host terminal’s F12 and kitty F12 events in raw shell input.
 *
 * <p>In normal mode, all non-F12 input passes through unchanged. Partial escape
 * sequences are buffered across {@code feed()} calls and flushed when they turn
 * out not to be F12.
 *
 * <p>In menu mode (toggled by the caller), bare Escape closes the menu and
 * printable ASCII bytes are returned as shortcut candidates. CSI sequences
 * (arrow keys etc.) are silently consumed so they don't leak to the container.
 */
public class EscapeSequenceParser {

    /**
     * One parse event. {@code consumed} is how many of the fed bytes it accounts for: after an
     * F12 or a menu key the rest of the read is left unparsed, and the caller feeds it again.
     */
    public record Result(byte[] toForward, boolean f12Detected, byte menuKey, int consumed) {

        static Result forward(byte[] data, int len, int consumed) {
            var copy = new byte[len];
            System.arraycopy(data, 0, copy, 0, len);
            return new Result(copy, false, (byte) 0, consumed);
        }

        static Result f12(byte[] before, int len, int consumed) {
            var copy = new byte[len];
            System.arraycopy(before, 0, copy, 0, len);
            return new Result(copy, true, (byte) 0, consumed);
        }

        static Result menu(byte key, int consumed) {
            return new Result(new byte[0], false, key, consumed);
        }
    }

    private enum State { NORMAL, ESC, CSI, SS3, HOST }

    private State state = State.NORMAL;
    private final byte[] hostF12;
    private final byte[] pending;

    public EscapeSequenceParser() {
        this(new byte[0]);
    }

    EscapeSequenceParser(byte[] hostF12) {
        this.hostF12 = hostF12;
        pending = new byte[Math.max(12, hostF12.length)];
    }

    static EscapeSequenceParser forHost(String term) {
        if (term != null && !term.isBlank()) {
            try {
                var process = new ProcessBuilder("tput", "-T", term, "kf12")
                        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                try (var stdout = process.getInputStream()) {
                    if (process.waitFor(250, java.util.concurrent.TimeUnit.MILLISECONDS)
                            && process.exitValue() == 0) {
                        var key = stdout.readNBytes(65);
                        if (key.length >= 3 && key.length <= 64 && key[0] == 0x1b) {
                            return new EscapeSequenceParser(key);
                        }
                    }
                } finally {
                    process.destroyForcibly();
                }
            } catch (java.io.IOException ignored) {
                // The built-in F12 encodings also work on hosts without tput.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return new EscapeSequenceParser();
    }
    private int pendingLen = 0;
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
        if (len == 0) return Result.forward(new byte[0], 0, 0);

        var out = new byte[menuMode ? 0 : len + pendingLen];
        int outLen = 0;
        for (int i = off; i < off + len; i++) {
            int b = data[i] & 0xff;
            if (state == State.NORMAL) {
                if (b == 0x1b) {
                    pending[pendingLen++] = data[i];
                    state = State.ESC;
                } else if (!menuMode) {
                    out[outLen++] = data[i];
                } else if (b >= 0x20 && b <= 0x7e) {
                    return Result.menu(data[i], i + 1 - off);
                }
                continue;
            }

            boolean hostPrefix = matchesHostPrefix(data[i]);
            if (hostPrefix && pendingLen + 1 == hostF12.length) {
                reset();
                return Result.f12(out, outLen, i + 1 - off);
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
            if (hostPrefix) {
                pending[pendingLen++] = data[i];
                state = State.HOST;
                continue;
            }
            if (state == State.ESC && menuMode) {
                if (b == 'O') {
                    state = State.SS3;
                    continue;
                }
                reset();
                return Result.menu((byte) 0x1b, i - off);
            }
            if (state == State.CSI) {
                int event = f12Event(data[i]);
                if (event != 0) {
                    reset();
                    if (event == 1) return Result.f12(out, outLen, i + 1 - off);
                    continue;
                }
                if (menuMode && b == 'u') {
                    byte shortcut = kittyMenuKey();
                    if (shortcut != 0) {
                        reset();
                        return Result.menu(shortcut, i + 1 - off);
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
            if (menuMode) return Result.menu((byte) 0x1b, len);
            out[outLen++] = 0x1b;
        }
        return Result.forward(out, outLen, len);
    }

    private void reset() {
        state = State.NORMAL;
        pendingLen = 0;
    }

    private boolean matchesHostPrefix(byte next) {
        return pendingLen < hostF12.length && hostF12[pendingLen] == next
                && java.util.Arrays.equals(pending, 0, pendingLen, hostF12, 0, pendingLen);
    }

    /** Kitty event type (press, repeat, release), or zero for input belonging to the guest. */
    private int f12Event(byte finalByte) {
        // The menu discards parameters beyond the buffer. A full buffer cannot be a match.
        if (finalByte != '~' || pendingLen < 4 || pendingLen == pending.length) return 0;
        if (pending[2] != '2' || pending[3] != '4') return 0;
        return unmodifiedEvent(4);
    }

    /** Escape and printable ASCII shortcuts when the guest requests encoded key presses. */
    private byte kittyMenuKey() {
        if (pendingLen == pending.length) return 0;
        int key = 0;
        int pos = 2;
        while (pos < pendingLen && pending[pos] >= '0' && pending[pos] <= '9') {
            key = key * 10 + pending[pos++] - '0';
            if (key > 126) return 0;
        }
        if (key != 27 && key < 32) return 0;
        return unmodifiedEvent(pos) == 1 ? (byte) key : 0;
    }

    private int unmodifiedEvent(int pos) {
        if (pos == pendingLen) return 1;
        if (pending[pos++] != ';') return 0;

        int start = pos;
        int modifiers = 0;
        while (pos < pendingLen && pending[pos] >= '0' && pending[pos] <= '9') {
            modifiers = modifiers * 10 + pending[pos++] - '0';
            if (modifiers > 193) return 0;
        }
        // Kitty adds one to the modifier mask. Caps Lock and Num Lock do not change the binding.
        if (pos != start && ((modifiers - 1) & ~(64 | 128)) != 0) return 0;
        if (pos == pendingLen) return 1;
        if (pos + 2 != pendingLen || pending[pos] != ':') return 0;
        int event = pending[pos + 1] - '0';
        return event >= 1 && event <= 3 ? event : 0;
    }
}
