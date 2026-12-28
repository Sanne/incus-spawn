package dev.incusspawn.tui;

import dev.incusspawn.tool.ActionResult;

import java.util.ArrayDeque;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * The TUI's one-line message, and what waits for it (#3776). Nothing writes it but these methods, each
 * of which says what kind of message it takes, so none is overwritten by accident before it was seen:
 * <ul>
 * <li>{@link #answer}: what the key just pressed did, or why it did nothing. Any later message may replace it.
 * <li>{@link #hold}: news that came with no key of its own. It stays until the next key.
 * <li>{@link #fail}: what the person asked for failed. It stays until a key that came after a frame showed it.
 * <li>{@link #show}: what ended in the background. It waits behind a line that stays.
 * <li>{@link #offer}: news shown elsewhere too. It takes only a free line.
 * </ul>
 * design/terminal.md "A cheap refresh path" says why. UI thread only.
 */
final class StatusLine {
    /** What is on the line; null when it is free. */
    private ActionResult line;
    /** Whether {@link #line} stays until the next key though it is no failure and no text to copy (#1497). */
    private boolean held;
    /**
     * What waits for the line, shown one per key. A failure and text to copy each keep their place;
     * of the other messages, one that waits last is replaced by the next.
     */
    private final ArrayDeque<ActionResult> waiting = new ArrayDeque<>();
    /** The last {@link #line} a frame drew with the tables in front. */
    private ActionResult drawn;
    /** The warning announcement on the line, which a newer one may replace. */
    private String announcement;
    /** Told the text of a failure, or text to copy, that a key ended. */
    private final Consumer<String> seen;

    StatusLine(Consumer<String> seen) {
        this.seen = seen;
    }

    String message() {
        return line == null ? null : line.message();
    }

    /** Whether the line shows a failure that a key has not yet ended. */
    boolean showsFailure() {
        return line != null && !line.success();
    }

    /** Whether the line shows text the person is to copy by hand, which is shown with nothing redacted. */
    boolean showsTextToCopy() {
        return line != null && line.toCopy();
    }

    /** Whether the line shows a failure or text to copy, which only a key in the tables ends. */
    boolean showsKept() {
        return line != null && mustBeSeen(line);
    }

    /** Whether a new message waits for a key: the line stays, or others wait already. */
    boolean stays() {
        return held || showsKept() || !waiting.isEmpty();
    }

    /** Whether nothing is on the line and nothing waits for it. */
    boolean isFree() {
        return !stays() && line == null;
    }

    /** Whether the line is free for a warning announcement: empty, or showing an older one. */
    boolean canAnnounce() {
        return isFree() || (!stays() && line.message().equals(announcement));
    }

    /** Losing {@code result} unseen would lose something the person needs. */
    static boolean mustBeSeen(ActionResult result) {
        return !result.success() || result.toCopy();
    }

    // --- Writing ---

    /** What the key just pressed did, or why it did nothing: pressing it again would say it again. */
    void answer(String message) {
        // No key has been pressed since the line was held: this answers an earlier one
        if (held) waitForKey(ActionResult.ok(message));
        else displace(ActionResult.ok(message));
    }

    /** What the person asked for failed. */
    void fail(String message) {
        var failure = ActionResult.error(message);
        if (held) waitForKey(failure);
        else displace(failure);
    }

    /** News that came with no key of its own, such as why a dialog closed: on the line now, until the next key. */
    void hold(String message) {
        // The same words are a failure already, which stays longer
        if (showsKept() && message.equals(message())) return;
        displace(ActionResult.ok(message));
        held = true;
    }

    /** Announces warnings, which the header counts too. */
    void announce(String message) {
        displace(ActionResult.ok(message));
        announcement = message;
    }

    /** Shows {@code message} if the line is free; whether it did. */
    boolean offer(String message) {
        if (!isFree()) return false;
        put(ActionResult.ok(message));
        return true;
    }

    /** What ended or began with no key of its own: on the line, or behind one that stays. */
    void show(ActionResult result) {
        if (stays()) waitForKey(result);
        else put(result);
    }

    /** Shows {@code result}, in place of the messages {@code ended} matches. */
    void show(ActionResult result, Predicate<String> ended) {
        if (!replace(result, ended)) show(result);
    }

    /**
     * What {@code ended} matches is no longer true now that {@code result} is known, such as that
     * something runs or that an earlier try failed: it waits no longer, and on the line
     * {@code result} takes its place, even when others wait.
     *
     * @return whether {@code result} is on the line now
     */
    boolean replace(ActionResult result, Predicate<String> ended) {
        waiting.removeIf(other -> ended.test(other.message()));
        if (held || !ended.test(message())) return false;
        waiting.remove(result);
        put(result);
        return true;
    }

    /** Takes back what {@code ended} matches, which is no longer true, when no message says so in its place. */
    void withdraw(Predicate<String> ended) {
        waiting.removeIf(other -> ended.test(other.message()));
        if (showsKept() && ended.test(line.message())) release();
    }

    /** Has {@code result} wait for a key, whatever the line shows. */
    void waitForKey(ActionResult result) {
        // Shown again, the same text would look as if the key had done nothing
        if (mustBeSeen(result) && (result.equals(line) || waiting.contains(result))) return;
        var last = waiting.peekLast();
        if (last != null && !mustBeSeen(last) && !mustBeSeen(result)) waiting.removeLast();
        waiting.add(result);
    }

    // --- Keys and frames ---

    /** A frame showed the line with the tables in front. */
    void drawn() {
        drawn = line;
    }

    /**
     * A key in the tables was pressed. Several can arrive between two frames, so a failure or text to
     * copy that no frame has shown stays.
     */
    void key() {
        if (!showsKept() || line == drawn) release();
    }

    /** The line was seen: what waited behind it takes it, if anything did. */
    void release() {
        var ended = showsKept() ? line.message() : null;
        put(waiting.poll());
        if (ended != null) seen.accept(ended);
    }

    /** Takes every failure and text to copy still on the line or waiting, for the terminal once the TUI has quit. */
    List<ActionResult> takeUnseen() {
        // No key ended the one on the line: it may have gone there just now, never drawn
        if (line != null) waiting.addFirst(line);
        put(null);
        var unseen = waiting.stream().filter(StatusLine::mustBeSeen).toList();
        waiting.clear();
        return unseen;
    }

    /** Puts {@code result} on the line now; what stayed there shows again after the next key. */
    private void displace(ActionResult result) {
        if (held || showsKept()) {
            if (result.message().equals(line.message())) return;
            waiting.addFirst(line);
        }
        put(result);
    }

    private void put(ActionResult result) {
        line = result == null || result.message() == null ? null : result;
        held = false;
    }
}
