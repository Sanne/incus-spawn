package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.git.GitPreparation;
import dev.incusspawn.lifecycle.ZmxSocketForward;
import dev.incusspawn.tool.DownloadCache;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.HostLock;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * isx's lock files in the directories a reset or a clean removes, which always stay (#3616, #3702).
 * A lock file deleted while a process holds it lets the next one lock a new file of the same name,
 * and both go on as if each held the lock alone.
 *
 * <p>In the state and config directories a lock file is known by {@link HostLock#isLockFile}, so
 * a new lock needs no entry here. The cache also holds what others wrote, unpacked archives and Git
 * repositories, where Git leaves empty {@code .lock} files of its own when it is killed. So there
 * the lock files are known by where they are.
 */
final class LockFiles {

    private LockFiles() {}

    /**
     * What stays of {@code dirs} for the locks: the lock files there now, and in the cache where
     * they go, made yet or not, since a process may make and hold one during the delete.
     */
    static List<Path> in(Collection<Path> dirs) {
        var locks = new ArrayList<Path>();
        for (var dir : dirs) {
            if (isCache(dir)) {
                locks.add(Environment.lockDir());
                locks.add(DownloadCache.lockDir());
                locks.addAll(GitPreparation.lockFiles());
            } else {
                find(dir, locks);
            }
        }
        return locks;
    }

    /** Deletes {@code dir}, one of isx's own, but for {@code keep} and the lock files, one made since {@link #in} included. */
    static void deleteAround(Path dir, Collection<Path> keep) throws HostFile.Failure {
        // A killed build's extraction beside the download cache may hold read-only directories
        var delete = HostFile.delete(dir).insideOwnDirectory();
        if (isCache(dir)) delete.treeGivingOwnerWrite(keep);
        else delete.treeLeaving(keep, LockFiles::isLock);
    }

    private static boolean isCache(Path dir) {
        return dir.equals(Environment.cacheDir());
    }

    /**
     * Never in the instances' zmx directories: each is mounted writable in its instance, which could
     * leave any number of such files there, and isx keeps no lock there.
     */
    private static boolean isLock(Path file, BasicFileAttributes attrs) {
        return HostLock.isLockFile(file, attrs) && !file.startsWith(ZmxSocketForward.instancesDir());
    }

    private static void find(Path dir, List<Path> locks) {
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (isLock(file, attrs)) locks.add(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path sub, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // What could not be read is looked at again when the delete reaches it
        }
    }
}
