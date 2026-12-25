package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.git.GitPreparation;
import dev.incusspawn.lifecycle.TemplateLock;
import dev.incusspawn.tool.DownloadCache;
import dev.incusspawn.util.HostLock;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * What other isx processes have in the cache directory, for the commands that delete it (#3616):
 * the lock files, which always stay, and the work under way, which such a command refuses to
 * delete under.
 */
final class CacheUse {

    private CacheUse() {}

    /**
     * Where the lock files in {@code dirs} are. A lock file deleted while a process holds it lets
     * the next one lock a new file of the same name, and both go on as if each held the lock alone.
     * Those that are not there yet are named too: a process may make and hold one during the delete.
     * So the directories leading to them stay, empty.
     */
    static List<Path> lockFiles(Collection<Path> dirs) {
        if (!dirs.contains(Environment.cacheDir())) return List.of();
        var locks = new ArrayList<Path>();
        locks.add(Environment.lockDir());
        locks.add(DownloadCache.lockDir());
        locks.addAll(GitPreparation.lockFiles());
        return locks;
    }

    /** What isx is doing with the cache right now, worded to follow "isx is ", or null when nothing. */
    static String current() throws IOException {
        var builds = TemplateLock.buildsInProgress();
        if (!builds.isEmpty()) return "building or updating " + String.join(", ", builds);
        if (GitPreparation.inUse()) return "preparing a Git repository for a build";
        // One a build fetches ahead of taking its template's lock, or the VM's appliance
        if (!HostLock.heldIn(DownloadCache.lockDir()).isEmpty()) return "downloading a file to the cache";
        return null;
    }

    /** Throws, saying why, when {@code dirs} hold the cache and something is using it. */
    static void refuseWhileInUse(Collection<Path> dirs) throws IOException {
        if (!dirs.contains(Environment.cacheDir())) return;
        var use = current();
        if (use != null) {
            throw new IllegalStateException("isx is " + use + ", which needs the cache this deletes."
                    + "\nNothing was deleted. Run this again once that is done.");
        }
    }
}
