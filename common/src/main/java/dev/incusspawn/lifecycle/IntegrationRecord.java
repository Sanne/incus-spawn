package dev.incusspawn.lifecycle;

import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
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
        } catch (IOException e) {
            throw HostFile.failure("write", file, e);
        }
        HostFile.at(file).durable().notFollowingLinks().ownerOnly().replace(content);
    }

    /**
     * The instances {@code records}, a directory of one file per instance name, holds a record of,
     * sorted. Its other files (a lock, orphans) have dot names, which no instance can have.
     */
    static List<String> names(Path records) throws IOException {
        if (!Files.isDirectory(records)) return List.of();
        try (var files = Files.list(records)) {
            return files.map(file -> file.getFileName().toString()).filter(InstanceName::isValid).sorted().toList();
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /**
     * Run {@code remove}, the removal of {@code name} from {@code tool}, one at a time for each tool: a destroy and
     * another's sweep of deleted instances may both want the same entry, and the second then finds
     * its record gone rather than asking the tool to remove it twice. Not the {@code .lock} of an
     * add, which can take as long as the guest does to answer.
     */
    static HostIntegration.Removal removing(Path records, InstanceName name, String tool, Output out,
                                            Supplier<HostIntegration.Removal> remove) {
        // Nothing recorded: no wait, and no warning, for another instance's removal
        if (!Files.exists(records.resolve(name.value()))) return remove.get();
        try (var lock = HostLock.acquireOrDegrade(records.resolve(".removing.lock"), "removing an instance from " + tool,
                waiting -> out.step(line(waiting)), unusable -> { })) {
            return remove.get();
        } catch (HostLock.HostLockException e) {
            out.warn(format("Could not remove %s from %s: %s", name, line(tool), lines(e.getMessage())));
            // Another removal holds it for longer than the wait: the next would wait as long
            return HostIntegration.Removal.NO_ANSWER;
        }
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
