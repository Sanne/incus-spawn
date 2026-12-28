package dev.incusspawn;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Map;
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
     *
     * <p>All of it is judged on one look at {@code path}, without following a link, so every answer
     * is about the same directory. The proxy asks this twice for each read of a sign-in session.
     */
    public static void require(Path path, Integer uid, Integer privateGroup, String who) throws IOException {
        var unix = path.getFileSystem().supportedFileAttributeViews().contains("unix");
        Map<String, Object> attrs;
        try {
            attrs = Files.readAttributes(path, unix ? UNIX_DIRECTORY_ATTRIBUTES : BASIC_DIRECTORY_ATTRIBUTES,
                    LinkOption.NOFOLLOW_LINKS);
        } catch (IOException unseen) {
            // Missing or not to be looked at: refused like anything else that is not a directory
            attrs = Map.of("isSymbolicLink", false, "isDirectory", false);
        }
        if ((Boolean) attrs.get("isSymbolicLink")) {
            throw new NotOwn("is under " + isALink(path, who));
        }
        if (!(Boolean) attrs.get("isDirectory")) {
            throw new NotOwn("is not in a directory: " + path + " is something else");
        }
        if (uid != null) {
            int owner = unix ? (Integer) attrs.get("uid") : uidOf(path);
            if (owner != uid) {
                throw new NotOwn("is in " + path + ", which belongs to uid " + owner + ", not to uid " + uid
                        + ", whom " + who + " runs as (chown it)");
            }
        }
        boolean groupWrite = false;
        boolean othersWrite = false;
        if (unix) {
            int mode = (Integer) attrs.get("mode");
            groupWrite = (mode & 0020) != 0 && (privateGroup == null || !privateGroup.equals(attrs.get("gid")));
            othersWrite = (mode & 0002) != 0;
        } else if (isPosix(path)) {
            var permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
            groupWrite = permissions.contains(PosixFilePermission.GROUP_WRITE);
            othersWrite = permissions.contains(PosixFilePermission.OTHERS_WRITE);
        }
        if (groupWrite || othersWrite) {
            throw new NotOwn("is in " + path + ", which others can write to (chmod go-w it)");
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
     * What one look at a file without following a link said: which file it is, when its content
     * last changed and when anything about it did, and its size. The change time ({@code ctime})
     * is there because nobody can set it: {@code cp -p} or {@code rsync --inplace -t} put back an
     * older file's content, size and mtime in the same inode, and only the change time moves.
     *
     * @param changed null where the file system has no {@code unix} view
     */
    public record FileFacts(Object fileKey, FileTime modified, FileTime changed, long size) {}

    /**
     * A file {@link #verifyOwnerOnly} accepted, and what it saw. Only that check makes one, so
     * {@link #read} cannot be reached for a file nobody checked.
     */
    public static final class CheckedFile {
        private final Path file;
        private final FileFacts facts;
        private final int maxBytes;

        private CheckedFile(Path file, FileFacts facts, int maxBytes) {
            this.file = file;
            this.facts = facts;
            this.maxBytes = maxBytes;
        }

        public FileFacts facts() {
            return facts;
        }

        /** The file's content, read without following a link and refused past the check's size limit. */
        public byte[] read() throws IOException {
            try (var channel = Files.newByteChannel(file, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                if (channel.size() > maxBytes) throw new NotOwn("is too large: more than " + maxBytes + " bytes");
                var bytes = ByteBuffer.allocate((int) channel.size());
                while (bytes.hasRemaining() && channel.read(bytes) >= 0) {
                    // read it all
                }
                return Arrays.copyOf(bytes.array(), bytes.position());
            }
        }
    }

    /**
     * That {@code file} is a regular file of {@code uid}'s (null: any), judged on the path without
     * following a link and before anything opens it: opening a FIFO blocks until something writes
     * to it. Only a directory {@link #require} accepted keeps it from being swapped afterwards.
     */
    public static void requireOwnFile(Path file, Integer uid, String who) throws IOException {
        ownFile(file, uid, who);
    }

    /**
     * {@link #requireOwnFile}, and that nobody but its owner can read or write {@code file} and it
     * holds at most {@code maxBytes}: checked in one look at it, without opening it. What it
     * returns reads the file.
     */
    public static CheckedFile verifyOwnerOnly(Path file, Integer uid, int maxBytes, String who) throws IOException {
        var attrs = ownFile(file, uid, who);
        var mode = (Integer) attrs.get("mode");
        boolean ownerOnly;
        if (mode != null) {
            ownerOnly = (mode & 0400) != 0 && (mode & 0177) == 0;
        } else if (isPosix(file)) {
            var permissions = Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS);
            ownerOnly = permissions.contains(PosixFilePermission.OWNER_READ) && OWNER_ONLY_FILE.containsAll(permissions);
        } else {
            ownerOnly = true;
        }
        if (!ownerOnly) throw new NotOwn("must be readable by its owner only (chmod 600 it)");
        long size = (Long) attrs.get("size");
        if (size > maxBytes) throw new NotOwn("is too large: more than " + maxBytes + " bytes");
        return new CheckedFile(file, new FileFacts(attrs.get("fileKey"), (FileTime) attrs.get("lastModifiedTime"),
                (FileTime) attrs.get("ctime"), size), maxBytes);
    }

    /**
     * The content of {@code file}, a file of {@code uid}'s ({@link #requireOwnFile}) that nobody
     * but its owner can read or write, and of at most {@code maxBytes}: read without following a
     * link. The one check every host secret isx keeps in a file goes through, so none drifts.
     */
    public static byte[] readOwnerOnly(Path file, Integer uid, int maxBytes, String who) throws IOException {
        return verifyOwnerOnly(file, uid, maxBytes, who).read();
    }

    /**
     * The attributes {@link #requireOwnFile} and {@link #verifyOwnerOnly} judge, in one look at
     * {@code file} without following a link, after checking it is a regular file of {@code uid}'s.
     * Names are listed rather than {@code unix:*}, which would look up the owner's and group's names.
     */
    private static Map<String, Object> ownFile(Path file, Integer uid, String who) throws IOException {
        var unix = file.getFileSystem().supportedFileAttributeViews().contains("unix");
        var attrs = Files.readAttributes(file, unix ? UNIX_FILE_ATTRIBUTES : BASIC_FILE_ATTRIBUTES,
                LinkOption.NOFOLLOW_LINKS);
        if ((Boolean) attrs.get("isSymbolicLink")) throw new NotOwn("is a link, not a regular file");
        if (!(Boolean) attrs.get("isRegularFile")) throw new NotOwn("is not a regular file");
        if (uid != null) {
            int owner = unix ? (Integer) attrs.get("uid") : uidOf(file);
            if (owner != uid) {
                throw new NotOwn("belongs to uid " + owner + ", not to uid " + uid + ", whom " + who + " runs as (chown it)");
            }
        }
        return attrs;
    }

    private static final String UNIX_DIRECTORY_ATTRIBUTES = "unix:isSymbolicLink,isDirectory,uid,gid,mode";
    private static final String BASIC_DIRECTORY_ATTRIBUTES = "basic:isSymbolicLink,isDirectory";

    private static final String UNIX_FILE_ATTRIBUTES =
            "unix:isSymbolicLink,isRegularFile,uid,mode,size,fileKey,lastModifiedTime,ctime";
    private static final String BASIC_FILE_ATTRIBUTES = "basic:isSymbolicLink,isRegularFile,size,fileKey,lastModifiedTime";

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
}
