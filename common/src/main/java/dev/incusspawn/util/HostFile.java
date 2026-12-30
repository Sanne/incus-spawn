package dev.incusspawn.util;

import dev.incusspawn.OwnDirectory;
import dev.incusspawn.incus.Container;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystemLoopException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;

/**
 * The one way isx writes and reads a file of its own on the host (#3114, design/host-files.md).
 *
 * <p>A write goes through stages, each a choice the caller makes where the call is, so leaving
 * one out does not compile: {@code HostFile.at(file)}, then how long it must last
 * ({@link Durability#durable()} or {@link Durability#remadeWhenLost()}), then whether a link at
 * its name is followed ({@link Links#followingLinks()} or {@link Links#notFollowingLinks()}), then
 * its mode ({@link Mode#ownerOnly()}, {@link Mode#readable()} or {@link Mode#executable()}), and
 * last whether it replaces what is there ({@link Write#replace}) or is made only once
 * ({@link Write#createOnce}). The content always goes to a temporary file beside the target,
 * made with its final mode, so no reader ever sees half of it or a wider mode than the caller
 * chose. Each write first deletes the copies a killed one left of the same file
 * ({@link #removeStaleLeftovers}).
 *
 * <p>A read never takes "cannot read" for "missing": {@link #readIfPresent} answers empty only
 * when the file is absent, and {@link #isAbsent} is true only then too.
 *
 * <p>A delete says why the path is isx's to delete before it can say what goes ({@link #delete}):
 * inside one of isx's own directories, made by the same code, or for a reason named beside what
 * isx looked at, which must still be there.
 *
 * <p>Every failure is a {@link Failure}, whose message names the file, says what refused in the
 * person's terms, and, where a command fixes it, gives that command shell-quoted
 * ({@link #advice}). Callers never word their own chown or chmod advice.
 */
public final class HostFile {

    /** As many links as Linux follows before it gives up with ELOOP. */
    static final int MAX_LINKS = 40;

    private HostFile() {}

    /** Writes the new content to the stream it is given; the stream is closed by {@link HostFile}. */
    @FunctionalInterface
    public interface Content {
        void writeTo(OutputStream out) throws IOException;
    }

    /** Starts a write of {@code file}. */
    public static Durability at(Path file) {
        return new Builder(file);
    }

    /** The first stage: how long the written file must last. */
    public interface Durability {
        /**
         * The file reaches the disk before it is renamed into place, and the directory after, so a
         * power loss leaves the old file or the new one, never an empty one. For every file
         * something relies on: a configuration, a secret, a unit another program starts.
         */
        Links durable();

        /**
         * Neither the file nor its directory is synced, so a power loss can leave it empty. Only
         * for a file whose reader makes it again when it is unusable, such as a proxy leaf
         * certificate or a cached answer.
         */
        Links remadeWhenLost();
    }

    /** The second stage: what a link at the file's name means. */
    public interface Links {
        /**
         * A link is followed to its end and the end is written, so a dotfiles-managed file stays a
         * link, a dangling one included; the directories on the way are made when missing.
         */
        Mode followingLinks();

        /**
         * A link at the name is never followed: a replace puts a file in its place and a create
         * fails on it. The directory must already exist and is never made. For a directory isx
         * does not trust, such as a project's {@code .incus-spawn/}.
         */
        Mode notFollowingLinks();
    }

    /** The third stage: the file's mode, given to the temporary file when it is made. */
    public interface Mode {
        /** 0600: a secret, or anything only its owner reads. */
        Write ownerOnly();

        /** 0644: a public key, a systemd unit, a launchd plist. */
        Write readable();

        /** 0755: a script another program runs. */
        Write executable();
    }

    /** The last stage: how the file lands. */
    public interface Write {
        /** Replaces the file whole with {@code content}, or makes it. */
        void replace(Content content) throws Failure;

        default void replace(String content) throws Failure {
            replace(content.getBytes(StandardCharsets.UTF_8));
        }

        default void replace(byte[] content) throws Failure {
            replace(out -> out.write(content));
        }

        /**
         * Makes the file with {@code content} unless something is already at its name, which it
         * never replaces ({@code link(2)}): the first of two writers wins and both read the same
         * file afterwards. True when this call made it.
         */
        boolean createOnce(Content content) throws Failure;

        default boolean createOnce(String content) throws Failure {
            return createOnce(content.getBytes(StandardCharsets.UTF_8));
        }

        default boolean createOnce(byte[] content) throws Failure {
            return createOnce(out -> out.write(content));
        }

        /**
         * As {@link #createOnce(Content)}, for content another program wrote, such as an archive
         * {@code tar} made: {@code scratch}, a regular file beside the target that only this
         * caller writes to, is given the chosen mode, synced when durable, and linked into place
         * itself, never copied, so the content is never on the disk twice. Its own name is
         * deleted whatever happens. True when this call made the file.
         */
        boolean createOnceFrom(Path scratch) throws Failure;
    }

    /**
     * A file isx could not write or read. Its message is whole: the file, what refused, and the
     * command that fixes it when there is one ({@link #fix()}).
     */
    public static final class Failure extends IOException {
        private final Path file;
        private final String fix;

        Failure(String message, Path file, String fix, IOException cause) {
            super(message, cause);
            this.file = file;
            this.fix = fix;
        }

        /** The file isx could not write or read. */
        public Path file() {
            return file;
        }

        /** The shell command that fixes it, or null when no command does. */
        public String fix() {
            return fix;
        }
    }

    /**
     * {@code file}'s content, or empty when nothing is at its name. Any other failure, a file
     * this user cannot read and a link whose target is missing included, is thrown with its
     * advice, never answered as absent: a dotfiles link whose checkout is not there yet is not a
     * file to make again.
     */
    public static Optional<byte[]> readIfPresent(Path file) throws Failure {
        try {
            return Optional.of(Files.readAllBytes(file));
        } catch (NoSuchFileException absent) {
            if (isAbsent(file)) return Optional.empty();
            if (Files.isSymbolicLink(file)) {
                throw failure("read", file, new FileSystemException(file.toString(), null, DANGLING));
            }
            // Made between the read and the look: read again, once
            try {
                return Optional.of(Files.readAllBytes(file));
            } catch (IOException again) {
                throw failure("read", file, again);
            }
        } catch (IOException e) {
            throw failure("read", file, e);
        }
    }

    /** As {@link #readIfPresent}, decoded as UTF-8. */
    public static Optional<String> readStringIfPresent(Path file) throws Failure {
        return readIfPresent(file).map(bytes -> new String(bytes, StandardCharsets.UTF_8));
    }

    /**
     * Whether nothing is at {@code file}'s name, a dangling link counting as something: the proof
     * a caller needs before it makes again a file others rely on. Unlike {@link Files#exists},
     * which answers false when it cannot tell, a failure to look is thrown with its advice.
     */
    public static boolean isAbsent(Path file) throws Failure {
        try {
            Files.readAttributes(file, "basic:isRegularFile", LinkOption.NOFOLLOW_LINKS);
            return false;
        } catch (NoSuchFileException absent) {
            requireNoDanglingDirectory(file);
            return true;
        } catch (IOException e) {
            throw failure("look at", file, e);
        }
    }

    /**
     * That the missing part of {@code file}'s path is really missing: the nearest directory on it
     * that is there is not a link whose target is missing, as {@code ~/.config/incus-spawn} is
     * when it links to a dotfiles checkout not there yet. Such a file is the person's, elsewhere,
     * and never one to make again.
     */
    private static void requireNoDanglingDirectory(Path file) throws Failure {
        var dir = file.toAbsolutePath().getParent();
        while (dir != null && !statable(dir)) dir = dir.getParent();
        if (dir == null || !Files.isSymbolicLink(dir)) return;
        try {
            Files.readAttributes(dir, "basic:isDirectory");
        } catch (NoSuchFileException dangling) {
            throw failure("read", file, new FileSystemException(dir.toString(), null, DANGLING));
        } catch (IOException e) {
            throw failure("look at", file, e);
        }
    }

    /**
     * That this user can read {@code file}, for a read another program does, such as
     * {@code ssh-keygen}, whose own failure would not say why. The one place an {@code access(2)}
     * check goes before a read: where Java reads, its {@link AccessDeniedException} answers.
     */
    public static void requireReadable(Path file) throws Failure {
        if (Files.isReadable(file)) return;
        if (isAbsent(file)) throw failure("read", file, new NoSuchFileException(file.toString()));
        try {
            // Followed, and absent only on NoSuchFileException: Files.exists answers false when it cannot tell
            Files.readAttributes(file, "basic:isRegularFile");
        } catch (NoSuchFileException dangling) {
            throw failure("read", file, new FileSystemException(file.toString(), null, DANGLING));
        } catch (IOException e) {
            throw failure("read", file, e);
        }
        throw failure("read", file, new AccessDeniedException(file.toString()));
    }

    /**
     * What to say when {@code verb}ing {@code file} failed with {@code e}: the file, what
     * refused, and the command that fixes it. The one place isx words that advice.
     */
    public static Failure failure(String verb, Path file, IOException e) {
        if (e instanceof Failure already) return already;
        var advice = advice(file, e);
        var message = new StringBuilder("isx could not ").append(verb).append(' ').append(shown(file))
                .append(": ").append(advice.reason()).append('.');
        if (advice.fix() != null) {
            message.append(" Run ").append(advice.fix()).append(" to ").append(advice.fixDoes()).append('.');
        }
        return new Failure(message.toString(), file, advice.fix(), e);
    }

    /**
     * {@code file} as the person knows it: its directory resolved when it can be, so a link
     * followed to {@code a/../../b} reads as {@code b}'s real path. Its own name is kept, since
     * the file may be missing.
     */
    private static Path shown(Path file) {
        var dir = file.toAbsolutePath().getParent();
        if (dir == null) return file;
        try {
            return dir.toRealPath().resolve(file.getFileName());
        } catch (IOException | SecurityException unknown) {
            return file;
        }
    }

    /**
     * What refused and what fixes it.
     *
     * @param reason  in the person's terms, as a clause: "permission denied in ..., which root owns"
     * @param fix     a shell command, its paths quoted, or null when none fixes it
     * @param fixDoes what the command does, as an infinitive: "make it yours again"
     */
    record Advice(String reason, String fix, String fixDoes) {}

    /** The advice for {@code e}, thrown while working on {@code file}. */
    static Advice advice(Path file, IOException e) {
        if (e instanceof AccessDeniedException denied) {
            return accessAdvice(file, denied);
        }
        if (e instanceof FileAlreadyExistsException there && there.getFile() != null) {
            return directoryInTheWay(file, Path.of(there.getFile()));
        }
        if (e instanceof NoSuchFileException) {
            var dir = file.toAbsolutePath().getParent();
            if (dir != null && !statable(dir)) return new Advice("its directory " + dir + " does not exist", null, null);
            return new Advice("it does not exist", null, null);
        }
        if (e instanceof NotDirectoryException) {
            return new Advice("a part of its path is not a directory", null, null);
        }
        if (e instanceof FileSystemLoopException) {
            return new Advice("its path goes round a loop of links", null, null);
        }
        var reason = e instanceof FileSystemException fs && fs.getReason() != null ? fs.getReason() : e.getMessage();
        // The JDK words a kernel ELOOP "... or unable to access attributes of symbolic link"
        if (reason != null && reason.startsWith("Too many levels of symbolic links")) {
            return new Advice("its path goes through too many links, or round a loop of them", null, null);
        }
        if (reason != null) {
            switch (reason) {
                case "No space left on device", "Disk quota exceeded" -> {
                    return new Advice("the file system it is on is full", null, null);
                }
                case "Read-only file system" -> {
                    return new Advice("the file system it is on is read-only", null, null);
                }
                case "Input/output error" -> {
                    return new Advice("the disk reported an input/output error", null, null);
                }
                case LINK_REFUSED -> {
                    return new Advice("it is a link, which isx does not write through here", null, null);
                }
                case DANGLING -> {
                    var link = e instanceof FileSystemException named && named.getFile() != null ? Path.of(named.getFile()) : file;
                    return new Advice(danglingReason(file, link), null, null);
                }
                default -> {
                    // A C library message isx does not word, such as one a locale translated, as it is
                }
            }
        }
        return new Advice(reason == null ? e.getClass().getSimpleName() : reason, null, null);
    }

    /**
     * What is at {@code at}, a directory on {@code file}'s path that could not be made because
     * something is at its name: most often a link whose target this user cannot reach, such as a
     * linked {@code ~/.config/incus-spawn} inside a directory that refuses, or one whose target is
     * missing.
     */
    private static Advice directoryInTheWay(Path file, Path at) {
        if (Files.isSymbolicLink(at)) {
            try {
                Files.readAttributes(at, "basic:isDirectory");
            } catch (AccessDeniedException denied) {
                return accessAdvice(at, denied);
            } catch (NoSuchFileException dangling) {
                return new Advice(danglingReason(file, at), null, null);
            } catch (IOException unknown) {
                // said below, as for anything else in the way
            }
        }
        return new Advice("its directory " + at + " is not a directory", null, null);
    }

    /**
     * Who refused: the file when it is there and the denial names it, else its directory, which
     * refused making or renaming a file in it. Then one of three answers: another user owns it, so
     * sudo chown; this user owns it and its mode refuses, so chmod; or the mode allows it, so an
     * ACL or a security policy refused and neither command helps.
     */
    private static Advice accessAdvice(Path file, AccessDeniedException denied) {
        var named = denied.getFile() == null ? file : Path.of(denied.getFile());
        // A file that cannot even be looked at is behind a directory that refuses: the nearest one
        // this user can look at, since one that is missing or behind it says nothing
        var subject = refusing(named.equals(file) && statable(file) ? file : file.toAbsolutePath().getParent());
        if (subject == null) subject = file;
        var directory = Files.isDirectory(subject, LinkOption.NOFOLLOW_LINKS);
        var where = directory ? "permission denied in " + subject : "permission denied";
        var quoted = Container.shellQuote(subject.toString());
        var chmod = "chmod " + (directory ? "u+rwx " : "u+rw ") + quoted;
        String owner;
        try {
            owner = Files.getOwner(subject, LinkOption.NOFOLLOW_LINKS).getName();
        } catch (IOException | UnsupportedOperationException unknown) {
            owner = null;
        }
        var me = System.getProperty("user.name");
        if (owner != null && owner.equals(me)) {
            if (!ownerAllows(subject, directory)) {
                return new Advice(where + ", which you own", chmod, "let isx use it again");
            }
            return new Advice(where + ", which you own and whose mode allows it: "
                    + "an ACL or a security policy such as SELinux refused", null, null);
        }
        var owned = where + (owner != null ? ", which " + owner + " owns" : "");
        // Taking over what another user owns is advice only for isx's own files, in the home; a link
        // can lead anywhere, /root or another user's home included, which are never this user's to take
        // Unresolved, it is not known to be outside the home either, so the message does not say so
        if (!insideHome(subject)) {
            return new Advice(owned + (isReal(subject) ? " and which is outside your home" : ""), null, null);
        }
        return new Advice(owned, "sudo chown \"$USER\" " + quoted + " && " + chmod, "make it yours again");
    }

    /**
     * Whether {@code path} is in this user's home, both compared by their real paths. A path that
     * does not resolve, such as one {@link #refusing} gave up on after a loop of links, is not: its
     * written form, {@code ..} and links included, can lead anywhere.
     */
    static boolean insideHome(Path path) {
        var home = Path.of(System.getProperty("user.home")).toAbsolutePath();
        try {
            home = home.toRealPath();
        } catch (IOException | SecurityException unknown) {
            // compared as it is written
        }
        // A home at the root, as a system account may have, would take in every path; checked once
        // resolved, since a home written as /home/.. or linked to / is the root too
        if (home.getNameCount() == 0) return false;
        try {
            return path.toRealPath().startsWith(home);
        } catch (IOException | SecurityException unresolved) {
            return false;
        }
    }

    /** Whether {@code path} is its own real path, as {@link #refusing} gives one it could resolve. */
    private static boolean isReal(Path path) {
        try {
            return path.toRealPath().equals(path);
        } catch (IOException | SecurityException unresolved) {
            return false;
        }
    }

    /**
     * What refused, starting from {@code start}: the nearest entry on its path this user can look
     * at, by its real path, so the command names the path the person knows, never "a/../../b". A
     * link's own owner and mode refuse nothing, so a link whose end cannot be reached is followed
     * one hop at a time, to the nearest entry on its target's path that can be looked at. Null when
     * nothing on the path can be looked at.
     */
    private static Path refusing(Path start) {
        var at = start == null ? null : start.toAbsolutePath();
        for (int links = 0; at != null; links++) {
            while (at != null && !statable(at)) at = at.getParent();
            if (at == null) return null;
            try {
                return at.toRealPath();
            } catch (IOException | SecurityException unreachable) {
                if (!Files.isSymbolicLink(at) || links == MAX_LINKS) return at;
                try {
                    at = at.resolveSibling(Files.readSymbolicLink(at)).toAbsolutePath();
                } catch (IOException | UnsupportedOperationException unknown) {
                    return at;
                }
            }
        }
        return null;
    }

    /** Whether the mode lets the owner read and write the file, or make files in the directory. */
    private static boolean ownerAllows(Path subject, boolean directory) {
        try {
            var mode = Files.getPosixFilePermissions(subject, LinkOption.NOFOLLOW_LINKS);
            return mode.contains(PosixFilePermission.OWNER_READ) && mode.contains(PosixFilePermission.OWNER_WRITE)
                    && (!directory || mode.contains(PosixFilePermission.OWNER_EXECUTE));
        } catch (IOException | UnsupportedOperationException unknown) {
            // Unknown: the chmod stays the advice, which does no harm when the mode already allowed it
            return false;
        }
    }

    /** The reason {@code createOnce} gives a link at a name it does not follow. */
    private static final String LINK_REFUSED = "link refused";

    /** The reason {@link #readIfPresent} gives a link whose target is missing. */
    private static final String DANGLING = "dangling link";

    private static String danglingReason(Path file, Path link) {
        var subject = link.equals(file) ? "it is a link" : "its directory " + link + " is a link";
        try {
            return subject + " to " + Files.readSymbolicLink(link) + ", which does not exist";
        } catch (IOException | UnsupportedOperationException unknown) {
            return subject + " whose target does not exist";
        }
    }

    /** Whether something is at {@code path}'s name and this user can look at it. */
    private static boolean statable(Path path) {
        try {
            Files.readAttributes(path, "basic:isRegularFile", LinkOption.NOFOLLOW_LINKS);
            return true;
        } catch (IOException unknown) {
            return false;
        }
    }

    /**
     * Starts a delete of {@code path} (#3194, design/host-files.md "A delete says why the path is
     * isx's"). The first stage says why it is isx's to delete, so a delete that cannot say does not
     * compile: {@link Why#insideOwnDirectory()}, {@link Why#madeHere()},
     * {@link Why#under(Path)} or {@link Why#because(String, Seen)}. A link at the name is deleted itself, never its target.
     */
    public static Why delete(Path path) {
        return new Deletion(path);
    }

    /** The first stage of a delete: why the path is isx's to delete. */
    public interface Why {
        /**
         * It is in one of isx's own directories, its configuration, cache, state or data
         * directory, or is one of them. Checked on the real path of the directory it is in, just
         * before the delete, so a link on the way cannot lead the delete outside; anything else is
         * refused with a {@link Failure}. Inside the configuration directory this is not enough
         * for a file isx cannot make again, such as the SSH key: that one says
         * {@link #because(String, Seen)}.
         */
        Delete insideOwnDirectory();

        /**
         * The same code made it, just before: a temporary or scratch file or directory, a copy a
         * crash would leave, or a file a flow made and then gave up on. Not checked; the caller's
         * code is the proof.
         */
        Delete madeHere();

        /**
         * It is under {@code root}, a directory the caller keeps for isx, such as a cache's or a
         * store's root, that the caller made or was given by code that did. Checked on the path's
         * spelling alone, with no file system access: it must hold no {@code ..} and lie strictly
         * under {@code root}, else the delete is refused with a {@link Failure}. This
         * is the cheap form of {@link #insideOwnDirectory()} for deletes at a high rate, such as a
         * cache's eviction, and for a root a test may put anywhere; unlike it, a link on the way
         * inside {@code root} is not noticed.
         */
        Delete under(Path root);

        /**
         * Anything else: {@code why} it is safe, in a person's terms, and {@code seen}, what isx
         * looked at when it decided ({@link #look}). The entry is deleted only while it is still
         * that one: anything else at its name, a file made where none was included, is refused with
         * a {@link Failure} that says {@code why} and that it changed.
         */
        Delete because(String why, Seen seen);
    }

    /** The last stage of a delete: the entry, or the tree under it. */
    public interface Delete {
        /**
         * Deletes the entry at the name: a file, a link, or an empty directory. True when something
         * was there.
         */
        boolean ifPresent() throws Failure;

        /** As {@link #ifPresent}, a failure ignored: for a leftover whose staying is harmless. */
        default boolean quietly() {
            try {
                return ifPresent();
            } catch (Failure leftOver) {
                return false;
            }
        }

        /**
         * Deletes the directory tree at the name, leaving each of {@code keep} (absolute and
         * normalized, spelled the way the path is) with what is under it and the directories that
         * lead to it. Links are removed, never followed. An entry that cannot go does not stop the
         * rest; the first failure is thrown at the end.
         */
        void tree(Collection<Path> keep) throws Failure;

        default void tree() throws Failure {
            tree(List.of());
        }

        /**
         * As {@link #tree(Collection)}, first giving each directory it deletes its owner's read,
         * write and search, so a tree unpacked with read-only directories goes too.
         */
        void treeGivingOwnerWrite(Collection<Path> keep) throws Failure;

        /**
         * As {@link #treeGivingOwnerWrite}, also leaving each file that {@code leave} accepts and
         * the directories that lead to it, one made while the delete runs included (#3702).
         */
        void treeLeaving(Collection<Path> keep, BiPredicate<Path, BasicFileAttributes> leave) throws Failure;

        /** As {@link #treeGivingOwnerWrite}, keeping nothing, a failure ignored: for a staging tree unpacked from an archive. */
        default void treeQuietlyGivingOwnerWrite() {
            try {
                treeGivingOwnerWrite(List.of());
            } catch (Failure leftOver) {
                // best effort
            }
        }

        /** As {@link #tree()}, a failure ignored. */
        default void treeQuietly() {
            try {
                tree();
            } catch (Failure leftOver) {
                // best effort
            }
        }
    }

    /**
     * What was at a name when isx looked, for {@link Why#because}: whether something was, a link or
     * not, and the file's identity, size and time of change. Equal only when nothing at the name
     * has changed.
     */
    public record Seen(Path path, boolean present, boolean link, Object fileKey, long size, long modifiedNanos) {}

    /** What is at {@code path}'s name now, a link not followed. */
    public static Seen look(Path path) throws Failure {
        try {
            var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return new Seen(path, true, attributes.isSymbolicLink(), attributes.fileKey(), attributes.size(),
                    attributes.lastModifiedTime().to(java.util.concurrent.TimeUnit.NANOSECONDS));
        } catch (NoSuchFileException absent) {
            return new Seen(path, false, false, null, 0, 0);
        } catch (IOException e) {
            throw failure("look at", path, e);
        }
    }

    /** The reason a delete outside isx's own directories gives. */
    private static final String NOT_OWN = "not isx's own";

    /** The reason a delete outside the root it named gives. */
    private static final String NOT_UNDER = "not under its root";

    /** The reason a delete of an entry that changed since isx looked gives. */
    private static final String CHANGED = "changed";

    /**
     * Isx's own directories, which {@link Why#insideOwnDirectory()} may delete in: the
     * configuration, cache, state and data directories {@link dev.incusspawn.Environment} names.
     */
    static List<Path> ownDirectories() {
        return List.of(dev.incusspawn.Environment.configDir(), dev.incusspawn.Environment.cacheDir(),
                dev.incusspawn.Environment.vmStateDir(), dev.incusspawn.Environment.dataDir());
    }

    /**
     * Whether {@code path} is in one of {@link #ownDirectories()} or is one: the real path of the
     * directory it is in, with its own name, lies under one's real path, or is that directory's own
     * name, a link included. Empty when the directory it is in is not there, so nothing is at its
     * name to delete.
     */
    static Optional<Boolean> inOwnDirectory(Path path) throws IOException {
        var absolute = path.toAbsolutePath();
        var name = absolute.getFileName();
        Path spelled;
        try {
            spelled = name == null || name.toString().equals(".") || name.toString().equals("..")
                    ? absolute.toRealPath()
                    : absolute.getParent().toRealPath().resolve(name);
        } catch (NoSuchFileException absent) {
            return Optional.empty();
        }
        for (var own : ownDirectories()) {
            var ownAbsolute = own.toAbsolutePath();
            try {
                if (spelled.equals(ownAbsolute.getParent().toRealPath().resolve(ownAbsolute.getFileName()))) {
                    return Optional.of(true);
                }
                var real = ownAbsolute.toRealPath();
                // A directory at the root would take in every path
                if (real.getNameCount() > 0 && spelled.startsWith(real)) return Optional.of(true);
            } catch (NoSuchFileException absent) {
                // Nothing is under a directory that is not there
            }
        }
        return Optional.of(false);
    }

    private static final class Deletion implements Why, Delete {
        private final Path path;
        private boolean own;
        /** The root a delete {@link #under} named and the path is not under, or null. */
        private Path outside;
        private String why;
        private Seen seen;

        Deletion(Path path) {
            this.path = path;
        }

        @Override public Delete insideOwnDirectory() { own = true; return this; }
        @Override public Delete madeHere() { return this; }

        @Override
        public Delete under(Path root) {
            var base = root.toAbsolutePath().normalize();
            var spelled = path.toAbsolutePath().normalize();
            // A .. is refused, not resolved: the delete runs on the path as spelled, where the
            // system follows a link before the .. after it
            boolean dotDot = false;
            for (var element : path) dotDot |= element.toString().equals("..");
            if (dotDot || spelled.equals(base) || !spelled.startsWith(base)) outside = base;
            return this;
        }

        @Override
        public Delete because(String why, Seen seen) {
            if (why == null || why.isBlank()) throw new IllegalArgumentException("a delete because names why");
            if (!seen.path().equals(path)) throw new IllegalArgumentException(seen.path() + " is not " + path);
            this.why = why;
            this.seen = seen;
            return this;
        }

        /** Whether there may be something to delete; refuses what is not isx's to delete. */
        private boolean allowed() throws Failure {
            try {
                if (outside != null) throw new FileSystemException(path.toString(), outside.toString(), NOT_UNDER);
                if (own) {
                    var inside = inOwnDirectory(path);
                    if (inside.isEmpty()) return false;
                    if (!inside.get()) throw new FileSystemException(path.toString(), null, NOT_OWN);
                }
                if (seen != null && !seen.equals(look(path))) {
                    throw new FileSystemException(path.toString(), null, CHANGED);
                }
                return true;
            } catch (IOException e) {
                throw deleteFailure(e);
            }
        }

        private Failure deleteFailure(IOException e) {
            if (e instanceof Failure already) return already;
            var reason = e instanceof FileSystemException fs ? fs.getReason() : null;
            if (NOT_OWN.equals(reason)) {
                return new Failure("isx did not delete " + path + ": it is not in isx's own directories.",
                        path, null, e);
            }
            if (NOT_UNDER.equals(reason)) {
                return new Failure("isx did not delete " + path + ": it is not under " + outside + ".", path, null, e);
            }
            if (CHANGED.equals(reason)) {
                return new Failure("isx did not delete " + path + ", which it deletes only because " + why
                        + ": it changed since isx looked at it.", path, null, e);
            }
            return failure("delete", path, e);
        }

        @Override
        public boolean ifPresent() throws Failure {
            if (!allowed()) return false;
            try {
                return Files.deleteIfExists(path);
            } catch (IOException e) {
                throw deleteFailure(e);
            }
        }

        @Override
        public void tree(Collection<Path> keep) throws Failure {
            tree(() -> dev.incusspawn.FileTrees.delete(path, keep));
        }

        @Override
        public void treeGivingOwnerWrite(Collection<Path> keep) throws Failure {
            tree(() -> dev.incusspawn.FileTrees.deleteGivingOwnerWrite(path, keep));
        }

        @Override
        public void treeLeaving(Collection<Path> keep, BiPredicate<Path, BasicFileAttributes> leave) throws Failure {
            tree(() -> dev.incusspawn.FileTrees.deleteGivingOwnerWrite(path, keep, leave));
        }

        private interface TreeDelete {
            void run() throws IOException;
        }

        private void tree(TreeDelete delete) throws Failure {
            if (!allowed()) return;
            try {
                delete.run();
            } catch (IOException e) {
                var file = e instanceof FileSystemException fs && fs.getFile() != null ? Path.of(fs.getFile()) : path;
                throw failure("delete", file, e);
            }
        }
    }

    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rw-------");
    private static final Set<PosixFilePermission> READABLE = PosixFilePermissions.fromString("rw-r--r--");
    private static final Set<PosixFilePermission> EXECUTABLE = PosixFilePermissions.fromString("rwxr-xr-x");

    private static final class Builder implements Durability, Links, Mode, Write {
        private final Path file;
        private boolean durable;
        private boolean follow;
        private Set<PosixFilePermission> mode;

        Builder(Path file) {
            this.file = file;
        }

        @Override public Links durable() { durable = true; return this; }
        @Override public Links remadeWhenLost() { durable = false; return this; }
        @Override public Mode followingLinks() { follow = true; return this; }
        @Override public Mode notFollowingLinks() { follow = false; return this; }
        @Override public Write ownerOnly() { mode = OWNER_ONLY; return this; }
        @Override public Write readable() { mode = READABLE; return this; }
        @Override public Write executable() { mode = EXECUTABLE; return this; }

        @Override
        public void replace(Content content) throws Failure {
            var target = target();
            try {
                var temp = written(target, content);
                try {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    if (durable) forceDirectory(target.getParent().toRealPath());
                } finally {
                    Files.deleteIfExists(temp);
                }
            } catch (IOException e) {
                throw failure("write", target, e);
            }
        }

        @Override
        public boolean createOnce(Content content) throws Failure {
            var target = target();
            try {
                return linked(target, written(target, content));
            } catch (IOException e) {
                throw failure("write", target, e);
            }
        }

        @Override
        public boolean createOnceFrom(Path scratch) throws Failure {
            Path target;
            try {
                target = target();
            } catch (Failure e) {
                // Its own name goes whatever happens, a target that cannot be resolved included
                try {
                    Files.deleteIfExists(scratch);
                } catch (IOException left) {
                    e.addSuppressed(left);
                }
                throw e;
            }
            try {
                try {
                    var attributes = Files.readAttributes(scratch, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!attributes.isRegularFile()) {
                        throw new FileSystemException(scratch.toString(), null, "it is not a regular file");
                    }
                    if (!scratch.toAbsolutePath().getParent().equals(target.getParent())) {
                        throw new FileSystemException(scratch.toString(), null, "it is not beside " + target);
                    }
                    if (OwnDirectory.isPosix(target.getParent())) {
                        Files.getFileAttributeView(scratch, PosixFileAttributeView.class,
                                LinkOption.NOFOLLOW_LINKS).setPermissions(mode);
                    }
                    if (durable) {
                        try (var channel = FileChannel.open(scratch, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                            channel.force(true);
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    Files.deleteIfExists(scratch);
                    throw e;
                }
                return linked(target, scratch);
            } catch (IOException e) {
                throw failure("write", target, e);
            }
        }

        /**
         * Links {@code temp}, whole and with its mode, into place as {@code target} and deletes
         * its own name whatever happens; true when it landed, false when something was there.
         */
        private boolean linked(Path target, Path temp) throws IOException {
            try {
                // link(2) never replaces, and never follows a link at the new name
                Files.createLink(target, temp);
            } catch (FileAlreadyExistsException there) {
                // A link where links are not followed is not another writer's file: it is refused
                if (!follow && Files.isSymbolicLink(target)) {
                    throw new FileSystemException(target.toString(), null, LINK_REFUSED);
                }
                return false;
            } catch (UnsupportedOperationException noLinks) {
                throw new FileSystemException(target.toString(), null, "the file system it is on has no hard links");
            } catch (FileSystemException refused) {
                // link(2)'s EPERM, which the JDK does not map: the file system has no hard links
                if (!(refused instanceof AccessDeniedException) && "Operation not permitted".equals(refused.getReason())) {
                    throw new FileSystemException(target.toString(), null, "the file system it is on has no hard links");
                }
                throw refused;
            } finally {
                Files.deleteIfExists(temp);
            }
            if (durable) forceDirectory(target.getParent().toRealPath());
            return true;
        }

        /** The name to write: the link chain's end when links are followed, absolute either way. */
        private Path target() throws Failure {
            var target = file;
            if (follow) {
                try {
                    // readSymbolicLink, not toRealPath: a dangling link (dotfiles not checked out yet) stays one
                    for (int links = 0; Files.isSymbolicLink(target); links++) {
                        if (links == MAX_LINKS) {
                            throw new FileSystemException(file.toString(), null, "Too many levels of symbolic links");
                        }
                        target = target.resolveSibling(Files.readSymbolicLink(target));
                    }
                } catch (IOException e) {
                    throw failure("write", file, e);
                }
            }
            // A bare relative name has no parent: its directory is the working one
            return target.toAbsolutePath();
        }

        /** A temporary file beside {@code target}, with the chosen mode from its creation, holding the content. */
        private Path written(Path target, Content content) throws IOException {
            var dir = target.getParent();
            if (follow) OwnDirectory.create(dir);
            try {
                removeStaleLeftovers(target);
            } catch (IOException left) {
                // Left for the next write: a crash's copy never stops this one
            }
            var prefix = temporaryPrefix(target);
            // A file system without POSIX modes (rare under a home) has no other user to keep out
            var posix = OwnDirectory.isPosix(dir);
            var temp = posix
                    ? Files.createTempFile(dir, prefix, ".tmp", PosixFilePermissions.asFileAttribute(OWNER_ONLY))
                    : Files.createTempFile(dir, prefix, ".tmp");
            try {
                // Widened past the umask before a byte is written; never narrower than 0600 meanwhile
                if (posix && mode != OWNER_ONLY) Files.setPosixFilePermissions(temp, mode);
                try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    var out = keptOpen(Channels.newOutputStream(channel));
                    content.writeTo(out);
                    out.flush();
                    if (durable) channel.force(true);
                }
                return temp;
            } catch (IOException | RuntimeException e) {
                Files.deleteIfExists(temp);
                throw e;
            }
        }
    }

    /**
     * {@code out}, whose {@code close()} only flushes: a writer that closes the stream it is given,
     * as Jackson does by default, would otherwise close the channel before it is synced.
     */
    private static OutputStream keptOpen(OutputStream out) {
        return new java.io.FilterOutputStream(out) {
            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                out.write(b, off, len);
            }

            @Override
            public void close() throws IOException {
                flush();
            }
        };
    }

    /**
     * The most bytes a temporary copy's prefix takes: a name holds at most 255 (NAME_MAX), and
     * {@link Files#createTempFile} adds up to 20 digits and the {@code .tmp} suffix.
     */
    private static final int PREFIX_BYTES = 200;

    /**
     * How a temporary copy of {@code file} beside it starts; each ends in digits and {@code .tmp}.
     * A name too long to leave room for those is shortened and given a digest of the whole name,
     * so a file whose own name fits is still written, and two long names never share a prefix.
     */
    static String temporaryPrefix(Path file) {
        var name = file.getFileName().toString();
        var whole = "." + name + ".";
        // A shortened prefix takes PREFIX_BYTES less at most 3 (a character cut whole), so a whole one
        // stays shorter: no file can be named so that its prefix is another file's shortened one
        if (whole.getBytes(StandardCharsets.UTF_8).length <= PREFIX_BYTES - 4) return whole;
        var digest = HexFormat.of().formatHex(sha256(name), 0, 8);
        var room = PREFIX_BYTES - ".".length() - "~".length() - digest.length() - ".".length();
        var kept = new StringBuilder();
        var used = 0;
        for (var i = 0; i < name.length(); ) {
            var codePoint = name.codePointAt(i);
            var bytes = new String(Character.toChars(codePoint)).getBytes(StandardCharsets.UTF_8).length;
            if (used + bytes > room) break;
            kept.appendCodePoint(codePoint);
            used += bytes;
            i += Character.charCount(codePoint);
        }
        return "." + kept + "~" + digest + ".";
    }

    private static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every Java runtime has SHA-256", e);
        }
    }

    /** Whether {@code name} is one {@link Files#createTempFile} made from {@code prefix}: digits, then {@code .tmp}. */
    static boolean isTemporaryCopy(String name, String prefix) {
        if (name.length() <= prefix.length() + ".tmp".length()) return false;
        if (!name.startsWith(prefix) || !name.endsWith(".tmp")) return false;
        var digits = name.substring(prefix.length(), name.length() - ".tmp".length());
        return !digits.isEmpty() && digits.chars().allMatch(c -> c >= '0' && c <= '9');
    }

    /**
     * Deletes the temporary copies of {@code file} that writes a crash cut off left beside it,
     * which hold what was being written, such as a session's tokens. Only for a caller that holds
     * the lock every write of {@code file} takes, so no write under way loses its copy; a link at
     * the directory is never followed. A copy is matched by its literal name, never by a pattern
     * built from the file's name, so another file's copies are never taken. The copies are looked
     * for beside {@code file} itself, so this is for a file written {@code notFollowingLinks()}: a
     * write that follows a link leaves its copy beside the link's target. One copy that cannot go
     * does not keep the others: every one is tried, and the first failure is thrown after.
     */
    public static void removeLeftovers(Path file) throws IOException {
        removeLeftovers(file, null);
    }

    /**
     * How old a temporary copy must be before {@link #removeStaleLeftovers} takes it for a
     * crash's: no write of a small file runs this long, so a copy younger than this may be
     * another process's write under way.
     */
    public static final Duration STALE_COPY = Duration.ofHours(1);

    /**
     * As {@link #removeLeftovers(Path)}, for a caller that no lock serializes with the other
     * writers of {@code file}, such as two proxies making the same secret: only a copy last
     * modified at least {@link #STALE_COPY} ago is deleted, so a write under way elsewhere keeps
     * its copy. A {@link Write#createOnce} cut off after its link leaves a second name for the
     * file it made, which deleting the file to make a new one would leave on disk.
     * Every write does this for its own file, as well as it can; a caller asks only when a copy that
     * cannot go must stop it, or when it may end without writing.
     */
    public static void removeStaleLeftovers(Path file) throws IOException {
        removeLeftovers(file, STALE_COPY);
    }

    private static void removeLeftovers(Path file, Duration olderThan) throws IOException {
        var dir = file.toAbsolutePath().getParent();
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return;
        var prefix = temporaryPrefix(file);
        IOException first = null;
        try (var entries = Files.newDirectoryStream(dir)) {
            for (var entry : entries) {
                if (!isTemporaryCopy(entry.getFileName().toString(), prefix)) continue;
                try {
                    if (olderThan == null || Files.getLastModifiedTime(entry, LinkOption.NOFOLLOW_LINKS).toMillis()
                            <= System.currentTimeMillis() - olderThan.toMillis()) {
                        Files.deleteIfExists(entry);
                    }
                } catch (NoSuchFileException finished) {
                    // Its write ended and removed it between the listing and the look
                } catch (IOException e) {
                    if (first == null) first = e;
                    else first.addSuppressed(e);
                }
            }
        } catch (DirectoryIteratorException e) {
            // How a listing that fails part way says so: unchecked, it would end the write that swept
            if (first != null) e.getCause().addSuppressed(first);
            throw e.getCause();
        }
        if (first != null) throw first;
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
