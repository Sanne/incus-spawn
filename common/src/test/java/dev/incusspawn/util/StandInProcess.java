package dev.incusspawn.util;

import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A real process that stands in for another program by its name, such as the VM's launcher, and only waits.
 * It is returned once the kernel shows it as what it stands in for, so a test may read it at once.
 * Each moment before that was a flaky test of its own (#2684, #3823), so a test starts such a process here (#3829).
 *
 * <p>The program is a copy of the shell on Linux, where a process is known by the file it runs (not of
 * {@code sleep}: Ubuntu 26.04's is one multi-call binary, which exits at once under another name).
 * On macOS it is a link to {@code sleep}: a copied system binary is killed on exec there, and a process
 * is known by the path it was started as.
 */
public final class StandInProcess {

    private StandInProcess() {}

    /**
     * Starts {@code program}, put in place unless an earlier stand-in already runs from it.
     * {@code arguments} are ones the process only carries, for code that knows it by them. The macOS
     * stand-in cannot carry any, so a test that passes some is for Linux alone.
     */
    public static Process waiting(Path program, String... arguments) throws IOException {
        if (OS.MAC.isCurrentOs()) {
            if (arguments.length > 0) throw new IllegalArgumentException("sleep cannot carry " + List.of(arguments));
            if (!Files.exists(program)) Files.createSymbolicLink(program, Path.of("/bin/sleep"));
            return start(new ProcessBuilder(program.toString(), "60"));
        }
        if (!Files.exists(program)) Files.copy(Path.of("/bin/sh").toRealPath(), program);
        var command = new ArrayList<>(List.of(program.toString(), "-c", "read x", program.getFileName().toString()));
        command.addAll(List.of(arguments));
        return start(new ProcessBuilder(command));
    }

    /**
     * Starts a program just copied into place, and returns once its arguments can be read or it exited.
     *
     * <p>A process another test thread forks while the copy is still open for writing holds that
     * descriptor until its own exec, so this exec can fail with ETXTBSY for that short while and is
     * tried again (#2684). {@code start()} then returns when the exec closed its descriptors, a moment
     * before the kernel shows the new program's arguments (#3823).
     */
    static Process start(ProcessBuilder builder) throws IOException {
        return start(builder, () -> {});
    }

    /** As above, running {@code busy} after each try the kernel refused with ETXTBSY. */
    static Process start(ProcessBuilder builder, AutoCloseable busy) throws IOException {
        var command = builder.command();
        var arguments = command.subList(1, command.size());
        try {
            var process = Eventually.poll(command.getFirst() + " to start, no longer text file busy",
                    () -> {
                        var started = startUnlessBusy(builder);
                        if (started == null) busy.close();
                        return started;
                    });
            if (!Eventually.holdsWithin(Eventually.DEFAULT_TIMEOUT, () -> !process.isAlive()
                    || process.info().arguments().map(Arrays::asList).filter(arguments::equals).isPresent())) {
                process.destroyForcibly();
                throw new AssertionError("the arguments of " + command + " never became readable");
            }
            return process;
        } catch (IOException | RuntimeException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while starting " + command, e);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Process startUnlessBusy(ProcessBuilder builder) throws IOException {
        try {
            return builder.start();
        } catch (IOException e) {
            for (Throwable t = e; t != null; t = t.getCause()) {
                var message = t.getMessage();
                if (message != null && (message.contains("error: 26") || message.contains("error=26"))) return null;
            }
            throw e;
        }
    }
}
