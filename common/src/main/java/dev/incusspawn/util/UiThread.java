package dev.incusspawn.util;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Supplier;

/**
 * Marks the thread doing the TUI's work, a key's handling or a frame's drawing, so a test fails
 * when that work reaches a seam that blocks: an Incus request, a host or guest process, or a read
 * of {@code config.yaml} (#3359).
 * <p>
 * The check is for tests alone. It is on only when the test JVM sets {@link #PROPERTY}; anywhere
 * else {@link #CHECKED} is false, and the native image, which initializes this class at build
 * time, folds every call here down to the work it wraps. A person's TUI never fails or warns
 * because of it. See design/terminal.md "Nothing on the UI thread blocks".
 */
public final class UiThread {

    /** The system property surefire sets to turn the check on. */
    public static final String PROPERTY = "isx.test.ui-thread-check";

    /** Whether the check is on: only in a test JVM that set {@link #PROPERTY}. */
    public static final boolean CHECKED = Boolean.getBoolean(PROPERTY);

    /** Set while the current thread does the UI's work; null or false elsewhere. Never inherited. */
    private static final ThreadLocal<Boolean> MARKED = new ThreadLocal<>();

    /** What {@link #check} found, until a test takes it. */
    private static final Queue<IllegalStateException> REACHED = new ConcurrentLinkedQueue<>();

    private UiThread() {}

    /** Runs {@code work} as the UI's work: a seam that blocks fails inside it. */
    public static <T> T within(Supplier<T> work) {
        if (!CHECKED) return work.get();
        return with(Boolean.TRUE, work);
    }

    /**
     * {@code task} as a background seam runs it: off the UI thread, whichever thread runs it.
     * A test that swaps a seam's executor for one that runs in place then still counts the task's
     * reads as off the UI thread, as they are when a person runs the TUI.
     */
    public static Runnable leaving(Runnable task) {
        if (!CHECKED) return task;
        return () -> with(Boolean.FALSE, () -> {
            task.run();
            return null;
        });
    }

    /**
     * Runs {@code work}, which blocks on the UI thread on purpose; {@code why} says why that is
     * acceptable, for the reader of the call.
     */
    public static <T> T allowBlocking(String why, Supplier<T> work) {
        if (!CHECKED) return work.get();
        if (why == null || why.isBlank()) throw new IllegalArgumentException("say why the UI thread may block here");
        return with(Boolean.FALSE, work);
    }

    /**
     * Fails when the current thread is doing the UI's work: {@code seam} names what would block,
     * such as {@code "an Incus request"}, and {@code call} what was asked of it.
     */
    public static void check(String seam, String call) {
        if (CHECKED && Boolean.TRUE.equals(MARKED.get())) {
            var reached = new IllegalStateException("The TUI's UI thread reached " + seam + " (" + call + "): "
                    + "a key or a frame waits on it while it blocks, so read it off the UI thread "
                    + "or say why it may block with UiThread.allowBlocking");
            // Kept as well as thrown, since a key handler that catches it would hide it from the test
            REACHED.add(reached);
            throw reached;
        }
    }

    /**
     * Every time a seam failed on the UI thread since the last call, oldest first, and forgets them.
     * A test fails on any, even one a key handler caught.
     */
    public static List<IllegalStateException> takeReached() {
        var taken = new ArrayList<IllegalStateException>();
        for (IllegalStateException next; (next = REACHED.poll()) != null; ) taken.add(next);
        return taken;
    }

    private static <T> T with(Boolean mark, Supplier<T> work) {
        var before = MARKED.get();
        MARKED.set(mark);
        try {
            return work.get();
        } finally {
            if (before == null) MARKED.remove();
            else MARKED.set(before);
        }
    }
}
