package dev.incusspawn.lifecycle;

import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.lines;

/**
 * Writes what a host integration recorded of an instance: the machine or host it added, or one
 * it could not remove yet. Each is a record isx cannot learn again, since the tool holds no
 * stamp of which entries isx made, so it is written whole and durably, and is its owner's alone.
 * A link at its name is replaced, never followed: none has a reason to be one.
 */
final class IntegrationRecord {
    private IntegrationRecord() {}

    static void write(Path file, String content) throws IOException {
        try {
            Files.createDirectories(file.getParent());
            // A crash's copies: no lock serializes every writer of a record, so only old ones go
            HostFile.removeStaleLeftovers(file);
        } catch (IOException e) {
            throw HostFile.failure("write", file, e);
        }
        HostFile.at(file).durable().notFollowingLinks().ownerOnly().replace(content);
    }

    /**
     * Warns that {@code what} failed because of {@code e}. A record that could not be written is
     * its {@link HostFile.Failure}'s message whole, as the first detail, since that names the file
     * and what fixes it; any other failure is said after a colon, as before.
     */
    static void warn(Output out, Exception e, TerminalText what, TerminalText... advice) {
        if (e instanceof HostFile.Failure failure) {
            var details = new ArrayList<TerminalText>();
            details.add(lines(failure.getMessage()));
            details.addAll(List.of(advice));
            out.warn(format("%s.", what), details.toArray(TerminalText[]::new));
        } else {
            out.warn(format("%s: %s", what, lines(e.getMessage())), advice);
        }
    }
}
