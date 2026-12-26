package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.git.GitPreparation;
import dev.incusspawn.lifecycle.TemplateLock;
import dev.incusspawn.tool.DownloadCache;
import dev.incusspawn.util.HostLock;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;

/**
 * The work other isx processes have under way in the cache directory, which a command that deletes
 * the cache refuses to delete under (#3616). The lock files stay either way ({@link LockFiles}).
 */
final class CacheUse {

    private CacheUse() {}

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
