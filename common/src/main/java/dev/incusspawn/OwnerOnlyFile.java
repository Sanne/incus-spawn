package dev.incusspawn;

import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;

/**
 * Replaces a file that holds secrets, such as {@code config.yaml}, whole and owner-only. The new
 * content goes to a {@code 0600} temporary file beside the target, which is then renamed over it,
 * so no reader sees a half-written file and no byte is ever readable by another user.
 */
public final class OwnerOnlyFile {

    /** As many links as Linux follows before it gives up with ELOOP. */
    static final int MAX_LINKS = 40;

    private OwnerOnlyFile() {}

    /** Writes the new content to the temporary file it is given. */
    @FunctionalInterface
    public interface Writer {
        void write(Path temp) throws IOException;
    }

    /**
     * Replaces {@code file} with what {@code writer} writes. Through a link, as a dotfiles setup
     * has it, the link's target is replaced and the link stays a link, a dangling one included.
     * A chain of more than {@link #MAX_LINKS} links, a cycle included, fails rather than loops.
     */
    public static void replace(Path file, String tempPrefix, Writer writer) throws IOException {
        var target = file;
        // readSymbolicLink, not toRealPath: a dangling link (dotfiles not checked out yet) stays one.
        for (int links = 0; Files.isSymbolicLink(target); links++) {
            if (links == MAX_LINKS) {
                throw new FileSystemException(file.toString(), null, "Too many levels of symbolic links");
            }
            target = target.resolveSibling(Files.readSymbolicLink(target));
        }
        // A bare relative name has no parent: its directory is the working one.
        target = target.toAbsolutePath();
        var dir = OwnDirectory.create(target.getParent());
        // A file system without POSIX modes (rare under a home) has no other user to keep out.
        var temp = dir.getFileSystem().supportedFileAttributeViews().contains("posix")
                ? Files.createTempFile(dir, tempPrefix, ".tmp",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                : Files.createTempFile(dir, tempPrefix, ".tmp");
        try {
            writer.write(temp);
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
