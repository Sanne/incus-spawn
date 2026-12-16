package dev.incusspawn.command;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * Moves a definition left invalid out of its loader's sight, so what the person typed is kept
 * where no build reads it: to {@code <file>.invalid}, or {@code .invalid-2} and on when taken.
 */
final class InvalidAside {

    private InvalidAside() {
    }

    /** Where {@code file} now is, or null when there is no file to move (deleted in the editor). */
    static Path move(Path file) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        var aside = file.resolveSibling(file.getFileName() + ".invalid");
        // Never over another file: one that appears after the check is skipped like one before it
        for (int i = 2; ; i++) {
            try {
                if (!Files.exists(aside, LinkOption.NOFOLLOW_LINKS)) {
                    Files.move(file, aside);
                    return aside;
                }
            } catch (FileAlreadyExistsException taken) {
                // try the next name
            }
            aside = file.resolveSibling(file.getFileName() + ".invalid-" + i);
        }
    }
}
