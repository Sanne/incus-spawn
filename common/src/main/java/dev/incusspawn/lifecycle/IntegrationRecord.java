package dev.incusspawn.lifecycle;

import dev.incusspawn.util.HostFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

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
}
