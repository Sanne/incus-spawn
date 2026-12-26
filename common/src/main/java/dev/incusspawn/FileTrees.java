package dev.incusspawn;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiPredicate;

/** Recursive file-tree operations. */
public final class FileTrees {

    private static final Set<PosixFilePermission> OWNER_ACCESS =
            EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);

    private FileTrees() {}

    /**
     * Delete a directory tree. Symlinks are removed, never followed, so nothing
     * outside the tree is touched. A missing tree is not an error. An entry that
     * cannot be read or deleted does not stop the rest from being deleted; the
     * first such failure is thrown at the end.
     */
    public static void delete(Path root) throws IOException {
        delete(root, List.of());
    }

    /**
     * {@link #delete(Path)}, leaving each of {@code keep} as it is, with everything under it and
     * the directories that lead to it. The paths are compared as given, so they are written the
     * way {@code root} is: absolute and normalized.
     */
    public static void delete(Path root, Collection<Path> keep) throws IOException {
        delete(root, keep, false, LEAVE_NONE);
    }

    /**
     * {@link #deleteQuietly}, first giving each directory of the tree its owner's read, write and
     * search, so a tree unpacked from an archive with read-only directories goes too. Only
     * directories are changed: a file in the tree may be a hard link, whose mode is another file's.
     */
    public static void deleteQuietlyGivingOwnerWrite(Path root) {
        try {
            deleteGivingOwnerWrite(root, List.of());
        } catch (IOException ignored) {
            // best effort
        }
    }

    /**
     * {@link #delete(Path, Collection)}, first giving each directory it deletes its owner's read,
     * write and search, as {@link #deleteQuietlyGivingOwnerWrite} does. A directory that stays,
     * one of {@code keep} or one leading to it, keeps its mode.
     */
    public static void deleteGivingOwnerWrite(Path root, Collection<Path> keep) throws IOException {
        delete(root, keep, true, LEAVE_NONE);
    }

    /**
     * {@link #deleteGivingOwnerWrite}, also leaving each file that {@code leave} accepts when the
     * delete reaches it, and the directories that lead to it: one made since {@code keep} was
     * listed stays too.
     */
    public static void deleteGivingOwnerWrite(Path root, Collection<Path> keep,
                                              BiPredicate<Path, BasicFileAttributes> leave) throws IOException {
        delete(root, new ArrayList<>(keep), true, leave);
    }

    private static final BiPredicate<Path, BasicFileAttributes> LEAVE_NONE = (file, attrs) -> false;

    /** Adds what {@code leave} accepts to {@code keep}, which is then a list of the caller's own. */
    private static void delete(Path root, Collection<Path> keep, boolean ownerWrite,
                               BiPredicate<Path, BasicFileAttributes> leave) throws IOException {
        if (keep.contains(root)) return;
        if (Files.isSymbolicLink(root)) {
            // The link goes, whatever it points to stays
            Files.deleteIfExists(root);
            return;
        }
        if (!Files.isDirectory(root)) return;
        var failures = new ArrayList<IOException>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (keep.contains(dir)) return FileVisitResult.SKIP_SUBTREE;
                if (ownerWrite && !leadsToAny(dir, keep)) giveOwnerAccess(dir);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (keep.contains(file)) return FileVisitResult.CONTINUE;
                if (leave.test(file, attrs)) keep.add(file);
                else deleteOrRecord(file, failures);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                // A directory without its owner's read or search fails to open before
                // preVisitDirectory sees it: given them, it is walked on its own
                if (ownerWrite && Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)
                        && !leadsToAny(file, keep) && giveOwnerAccess(file)) {
                    try {
                        delete(file, keep, true, leave);
                    } catch (IOException e) {
                        failures.add(e);
                    }
                    return FileVisitResult.CONTINUE;
                }
                failures.add(exc);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                if (exc != null) failures.add(exc);
                if (!leadsToAny(dir, keep)) deleteOrRecord(dir, failures);
                return FileVisitResult.CONTINUE;
            }
        });
        if (!failures.isEmpty()) throw failures.getFirst();
    }

    /** Whether one of {@code paths} is {@code dir} or lies under it. */
    public static boolean leadsToAny(Path dir, Collection<Path> paths) {
        for (var path : paths) {
            if (path.startsWith(dir)) return true;
        }
        return false;
    }

    /**
     * Adds the owner's read, write and search to {@code dir}, when its filesystem has POSIX modes.
     * Whether its mode changed.
     */
    public static boolean giveOwnerAccess(Path dir) {
        try {
            var mode = Files.getPosixFilePermissions(dir, LinkOption.NOFOLLOW_LINKS);
            if (mode.containsAll(OWNER_ACCESS)) return false;
            mode.addAll(OWNER_ACCESS);
            Files.setPosixFilePermissions(dir, mode);
            return true;
        } catch (IOException | UnsupportedOperationException e) {
            // Deleted as it is; a failure shows below
            return false;
        }
    }

    private static void deleteOrRecord(Path path, List<IOException> failures) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            failures.add(e);
        }
    }

    /** {@link #delete}, for disposable directories where a leftover is harmless. */
    public static void deleteQuietly(Path root) {
        try {
            delete(root);
        } catch (IOException ignored) {
            // best effort
        }
    }
}
