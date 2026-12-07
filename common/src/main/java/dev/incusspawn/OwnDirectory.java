package dev.incusspawn;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Set;

/**
 * Whether a directory is one user's alone to change: theirs, a real directory and not a link,
 * and writable by nobody else. Only then can nothing in it be swapped, for a link or anything
 * else, between a check and what follows it.
 */
public final class OwnDirectory {

    /** rw-------: a file nobody but its owner can read or write. */
    public static final Set<PosixFilePermission> OWNER_ONLY_FILE = PosixFilePermissions.fromString("rw-------");

    private OwnDirectory() {}

    /**
     * Why a directory is not one's own, as a phrase about what is in it ("is in ..., which ..."),
     * or why a file is not, as a phrase about the file ("is a link, ...").
     */
    public static final class NotOwn extends IOException {
        NotOwn(String reason) {
            super(reason);
        }
    }

    /**
     * That {@code path} is a directory of {@code uid}'s that nobody else can write to. Group write
     * is accepted only when the directory's group is {@code privateGroup}, by number; null accepts
     * none. {@code who} names the process that checks, in what it is told to do.
     */
    public static void require(Path path, Integer uid, Integer privateGroup, String who) throws IOException {
        if (Files.isSymbolicLink(path)) {
            throw new NotOwn("is under " + isALink(path, who));
        }
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new NotOwn("is not in a directory: " + path + " is something else");
        }
        if (uid != null && uidOf(path) != uid) {
            throw new NotOwn("is in " + path + ", which belongs to uid " + uidOf(path) + ", not to uid " + uid
                    + ", whom " + who + " runs as (chown it)");
        }
        if (isPosix(path)) {
            var permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
            var groupWrite = permissions.contains(PosixFilePermission.GROUP_WRITE)
                    && (privateGroup == null || !privateGroup.equals(gidOf(path)));
            if (groupWrite || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
                throw new NotOwn("is in " + path + ", which others can write to (chmod go-w it)");
            }
        }
    }

    /**
     * Makes {@code dir}, with its parents, when it is missing, writable by its owner alone whatever
     * the umask: a umask of 002, which Ubuntu and Fedora give a user with a private group, would
     * otherwise make it group-writable, which {@link #require} refuses unless its gid is the uid
     * (#2136). Each missing parent is made the same way, and the umask still narrows them further.
     * An existing directory, or a link to one, is left as it is, to be checked rather than
     * repaired; anything else there fails, as {@link Files#createDirectories} does.
     */
    public static Path create(Path dir) throws IOException {
        return create(dir, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    /**
     * As {@link #create(Path)}, but each directory it makes is its owner's alone to list too
     * (0700): for one whose entry names say something, such as which accounts hold a session.
     */
    public static Path createPrivate(Path dir) throws IOException {
        return create(dir, PosixFilePermissions.fromString("rwx------"));
    }

    private static Path create(Path dir, Set<PosixFilePermission> mode) throws IOException {
        if (Files.isDirectory(dir)) return dir;
        var parent = dir.toAbsolutePath().getParent();
        if (parent != null) create(parent, mode);
        try {
            if (isPosix(dir)) {
                Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(mode));
            } else {
                Files.createDirectory(dir);
            }
        } catch (FileAlreadyExistsException raced) {
            // another isx made it: left as it is, like any existing one
            if (!Files.isDirectory(dir)) throw raced;
        }
        return dir;
    }

    /**
     * That {@code file} is a regular file of {@code uid}'s (null: any), judged on the path without
     * following a link and before anything opens it: opening a FIFO blocks until something writes
     * to it. Only a directory {@link #require} accepted keeps it from being swapped afterwards.
     */
    public static void requireOwnFile(Path file, Integer uid, String who) throws IOException {
        if (Files.isSymbolicLink(file)) throw new NotOwn("is a link, not a regular file");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new NotOwn("is not a regular file");
        if (uid != null && uidOf(file) != uid) {
            throw new NotOwn("belongs to uid " + uidOf(file) + ", not to uid " + uid + ", whom " + who + " runs as (chown it)");
        }
    }

    /**
     * Verifies that {@code file} is a regular file of {@code uid}'s, readable by its owner only,
     * and of at most {@code maxBytes}, returning its {@link BasicFileAttributes} without following
     * links or opening the file. Callers that cache parsed contents by {@code (fileKey, mtime, size)}
     * run this before accepting a cache hit so permission widenings or symlink swaps still fail closed.
     */
    public static BasicFileAttributes verifyOwnerOnly(Path file, Integer uid, int maxBytes, String who) throws IOException {
        var attrs = isPosix(file)
                ? Files.readAttributes(file, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                : Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isSymbolicLink()) throw new NotOwn("is a link, not a regular file");
        if (!attrs.isRegularFile()) throw new NotOwn("is not a regular file");
        if (uid != null && uidOf(file) != uid) {
            throw new NotOwn("belongs to uid " + uidOf(file) + ", not to uid " + uid + ", whom " + who + " runs as (chown it)");
        }
        if (attrs instanceof PosixFileAttributes posix) {
            var permissions = posix.permissions();
            boolean ownerRead = false;
            for (var p : permissions) {
                if (p == PosixFilePermission.OWNER_READ) ownerRead = true;
                else if (!OWNER_ONLY_FILE.contains(p)) {
                    throw new NotOwn("must be readable by its owner only (chmod 600 it)");
                }
            }
            if (!ownerRead) {
                throw new NotOwn("must be readable by its owner only (chmod 600 it)");
            }
        }
        if (attrs.size() > maxBytes) throw new NotOwn("is too large: more than " + maxBytes + " bytes");
        return attrs;
    }

    /**
     * The content of {@code file}, a file of {@code uid}'s ({@link #requireOwnFile}) that nobody
     * but its owner can read or write, and of at most {@code maxBytes}: read without following a
     * link. The one check every host secret isx keeps in a file goes through, so none drifts.
     */
    public static byte[] readOwnerOnly(Path file, Integer uid, int maxBytes, String who) throws IOException {
        verifyOwnerOnly(file, uid, maxBytes, who);
        try (var channel = Files.newByteChannel(file, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
            if (channel.size() > maxBytes) throw new NotOwn("is too large: more than " + maxBytes + " bytes");
            var bytes = ByteBuffer.allocate((int) channel.size());
            while (bytes.hasRemaining() && channel.read(bytes) >= 0) {
                // read it all
            }
            return Arrays.copyOf(bytes.array(), bytes.position());
        }
    }

    /** Whether {@code path}'s file system has POSIX permissions. */
    public static boolean isPosix(Path path) {
        return path.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    /** That {@code link} is one, and what to do. Never toRealPath: a dangling link gets this too. */
    public static String isALink(Path link, String who) {
        String target;
        try {
            target = String.valueOf(Files.readSymbolicLink(link));
        } catch (IOException e) {
            target = "an unreadable target";
        }
        return link + ", which is a link (to " + target + "): " + who + " checks the real directory only, so make "
                + link + " that directory";
    }

    /**
     * The uid this process runs as, from the owner of {@code /proc/self}: no
     * fork, and an error rather than a guess where it cannot be read (Linux only).
     */
    public static int processUid() throws IOException {
        return (Integer) Files.getAttribute(Path.of("/proc/self"), "unix:uid");
    }

    public static int uidOf(Path path) throws IOException {
        return (Integer) Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS);
    }

    private static int gidOf(Path path) throws IOException {
        return (Integer) Files.getAttribute(path, "unix:gid", LinkOption.NOFOLLOW_LINKS);
    }
}
