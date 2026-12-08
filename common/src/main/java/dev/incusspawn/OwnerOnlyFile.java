package dev.incusspawn;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;

/**
 * Replaces a file that holds secrets, such as {@code config.yaml}, whole and owner-only. The new
 * content goes to a {@code 0600} temporary file beside the target, which is then renamed over it,
 * so no reader sees a half-written file and no byte is ever readable by another user. The
 * temporary file reaches the disk before the rename and the directory after it, so a power loss
 * leaves the old file or the new one, never an empty one. A file that is made again when it is
 * lost, such as a proxy leaf certificate, is written by {@link #replaceUnsynced} without the syncs.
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
        replace(file, tempPrefix, writer, true);
    }

    /**
     * As {@link #replace}, but neither the temporary file nor the directory is synced: a power loss
     * can leave the file empty. Only for a file its reader makes again when it is unusable, such as
     * the proxy's leaf certificates, which are written inside a TLS handshake.
     */
    public static void replaceUnsynced(Path file, String tempPrefix, Writer writer) throws IOException {
        replace(file, tempPrefix, writer, false);
    }

    private static void replace(Path file, String tempPrefix, Writer writer, boolean durable) throws IOException {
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
            if (durable) {
                forceFile(temp);
            }
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            if (durable) {
                forceDirectory(dir);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /** Writes {@code file}'s content and metadata to the disk, as {@code fsync} does. */
    public static void forceFile(Path file) throws IOException {
        try (var channel = FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    /**
     * Writes {@code dir}'s entries to the disk, so a rename into it survives a power loss. A file
     * system that does not sync directories (EINVAL) is let be: the rename has happened, and only
     * its durability is then the file system's own. Any other error, such as EIO from a failing
     * disk, is thrown, so a save that may not last does not read as one that will.
     */
    public static void forceDirectory(Path dir) throws IOException {
        try (var channel = FileChannel.open(dir, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        } catch (IOException e) {
            if (!isUnsupportedSync(e)) {
                throw e;
            }
        }
    }

    /**
     * Whether {@code e} is fsync's EINVAL, a file system that does not sync this kind of file.
     * The JDK reports it only as the C library's message; under a locale that translates it, the
     * error is thrown, which fails safe.
     */
    static boolean isUnsupportedSync(IOException e) {
        return !(e instanceof FileSystemException) && EINVAL_MESSAGE.equals(e.getMessage());
    }

    private static final String EINVAL_MESSAGE = "Invalid argument";
}
