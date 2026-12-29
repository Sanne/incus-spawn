package dev.incusspawn.util;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Where a shell stand-in waits for the test, rather than sleeping for a guessed time (#3788): a named pipe the script
 * reads a line from. The test holds both of its ends open, so {@link #open} never blocks and is not lost when it comes
 * before the script gets there. Closing it lets every script still waiting go on, and removes the pipe, since one that
 * comes to it later would wait for ever to open it: so none outlives a failed test.
 */
public final class ShellGate implements AutoCloseable {

    private final Path path;
    private final RandomAccessFile pipe;

    /** Makes the pipe at {@code path}, where nothing may be yet. */
    public ShellGate(Path path) {
        this.path = path;
        Subprocess.probe(List.of("mkfifo", path.toString())).run().orThrow(IllegalStateException::new);
        try {
            pipe = new RandomAccessFile(path.toFile(), "rw");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The shell command that waits until the gate is opened for it. */
    public String await() {
        return "read -r _ < \"" + path + "\"";
    }

    /** Lets one script go on, the one that waits or the next that will. */
    public void open() {
        try {
            pipe.write("\n".getBytes(StandardCharsets.US_ASCII));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() throws IOException {
        try {
            Files.deleteIfExists(path);
        } finally {
            pipe.close();
        }
    }
}
