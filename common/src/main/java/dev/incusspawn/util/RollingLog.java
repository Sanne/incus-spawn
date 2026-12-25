package dev.incusspawn.util;

import dev.incusspawn.Warnings;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;

/**
 * A text log that rolls over at a size: once the file reaches {@code maxBytes} it is renamed to
 * {@code <name>.1} and each older one moves up a number, the one at {@code kept} replaced by the one
 * moving onto it, so the log never holds much more than {@code (kept + 1) * maxBytes}.
 * Several processes may append at once (each {@code isx mcp} session writes its own lines).
 * Only a rollover takes a lock, on the sibling {@code <name>.lock}, and rolls only if the file is
 * still full under it, so two processes that find it full together roll it once and lose no line.
 * A caller that finds the lock held does not wait: the holder is rolling, so it appends.
 * An append to a file that is not full takes no lock.
 * Where the lock file cannot be locked at all (a home on NFS without lockd) it warns and rolls
 * without the lock, and two rollovers at once can then replace the newest older file.
 * Where the rollover fails it warns and appends without rolling, and the file grows past its
 * size until a later rollover; so does a file whose lock a stuck process keeps.
 */
public final class RollingLog {

    private RollingLog() {}

    /** Append {@code line} and a line break to {@code file}, rolling it over first once it is {@code maxBytes} or more. */
    public static void append(Path file, String line, long maxBytes, int kept) throws IOException {
        // getBytes replaces what UTF-8 cannot encode (a lone surrogate), where writeString would throw and lose the line
        append(file, ByteBuffer.wrap((line + System.lineSeparator()).getBytes(StandardCharsets.UTF_8)), maxBytes, kept);
    }

    /** As above for {@code bytes} as they are, such as a daemon's console output; none only makes the file, or rolls a full one. */
    public static void append(Path file, ByteBuffer bytes, long maxBytes, int kept) throws IOException {
        if (kept < 1) throw new IllegalArgumentException("kept must be at least 1, was " + kept);
        // A set interrupt would close the write's channel and lose the line: cleared for the whole
        // append, so no channel below sees it, and restored after
        boolean interrupted = Thread.interrupted();
        try {
            // A check first: createDirectories on a directory that is there fails a mkdir and throws inside
            if (!Files.isDirectory(file.getParent())) Files.createDirectories(file.getParent());
            // The size is read from the open channel, with no second stat of the path. The channel is
            // never kept between lines: once another process rolls the file, it would write into <name>.1
            var channel = openForAppend(file);
            try {
                if (channel.size() >= maxBytes) {
                    channel.close();
                    try {
                        rollUnlessRolled(file, maxBytes, kept);
                    } catch (IOException e) {
                        // A rollover that fails must not cost the line: write it to the full file, one line over
                        Warnings.warn(TerminalText.format("Could not roll over %s, appending without rolling: %s",
                                TerminalText.line(file), TerminalText.line(e.getMessage())));
                    }
                    channel = openForAppend(file);
                }
                while (bytes.hasRemaining()) channel.write(bytes);
            } finally {
                channel.close();
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** {@code file}'s {@code n}th older generation, {@code <name>.<n>}. */
    public static Path older(Path file, int n) {
        return file.resolveSibling(file.getFileName() + "." + n);
    }

    private static FileChannel openForAppend(Path file) throws IOException {
        return FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
    }

    /** Roll {@code file}, found full, unless another process holds the lock or has rolled it since. */
    static void rollUnlessRolled(Path file, long maxBytes, int kept) throws IOException {
        HostLock lock;
        try {
            // No wait: the holder is rolling this very file, and a stuck one must not hold up every append
            lock = HostLock.acquireOrDegrade(file.resolveSibling(file.getFileName() + ".lock"),
                    "rolling over " + file.getFileName(), message -> {}, degraded -> Warnings.warn(TerminalText.lines(degraded)), Duration.ZERO);
        } catch (HostLock.HostLockException e) {
            return;
        }
        try (lock) {
            // Another process may have rolled it since it was found full: its fresh file is not full
            if (isFull(file, maxBytes)) shift(file, kept, oldest -> {});
        }
    }

    private static boolean isFull(Path file, long maxBytes) throws IOException {
        try {
            return Files.size(file) >= maxBytes;
        } catch (NoSuchFileException e) {
            return false;
        }
    }

    /** What a caller does with the oldest file before {@link #shift} replaces it, such as keep its sums. */
    @FunctionalInterface
    public interface BeforeReplacing {
        void accept(Path oldest) throws IOException;
    }

    /**
     * Moves {@code file} to {@code <name>.1} and each older file up a number, the one at {@code kept}
     * replaced, so a file is removed only by the one moving onto it.
     * Only the files below the lowest gap move: a rollover retried after it failed halfway finds
     * the gap it left, wherever it is, and removes nothing more.
     * {@code beforeReplacing} is given the oldest file only when it is there and the shift is about
     * to replace it; when it throws, nothing moves.
     */
    public static void shift(Path file, int kept, BeforeReplacing beforeReplacing) throws IOException {
        int top = kept;
        for (int n = 1; n < kept; n++) {
            if (!Files.exists(older(file, n))) {
                top = n;
                break;
            }
        }
        if (top == kept && Files.exists(older(file, kept))) beforeReplacing.accept(older(file, kept));
        for (int n = top - 1; n >= 1; n--) {
            moveIfThere(older(file, n), older(file, n + 1));
        }
        moveIfThere(file, older(file, 1));
    }

    private static void moveIfThere(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (NoSuchFileException e) {
            // a gap in the numbering: nothing to move
        }
    }
}
