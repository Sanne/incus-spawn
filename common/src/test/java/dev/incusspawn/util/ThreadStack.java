package dev.incusspawn.util;

import java.util.stream.Stream;

/** Where a thread is, for a test that lets go of something only once another thread waits for it. */
public final class ThreadStack {

    private ThreadStack() {}

    /** Whether {@code thread} is now inside {@code type}'s method {@code method}, or something that calls. */
    public static boolean isIn(Thread thread, Class<?> type, String method) {
        return Stream.of(thread.getStackTrace())
                .anyMatch(frame -> frame.getClassName().equals(type.getName()) && frame.getMethodName().equals(method));
    }
}
