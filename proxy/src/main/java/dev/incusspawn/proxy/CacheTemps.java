package dev.incusspawn.proxy;

import dev.incusspawn.util.HostFile;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The temporary files the registry, Maven, Gradle and npm caches write beside the file each will
 * become, and the sweep of those a killed proxy left (#3624). Both take the names from
 * {@link Kind}, so a cache cannot write one the sweep does not know.
 * {@link ConfirmedCacheStore} has its own, removed by its eviction.
 */
final class CacheTemps {

    private CacheTemps() {}

    /** What a temporary file is for; its name is the prefix, digits and {@code .tmp}. */
    enum Kind {
        DOWNLOAD("dl-"), GUNZIPPED("gz-"), M2_COPY("m2-"), SIDECAR("sc-"), TAG("tag-");

        private final String prefix;

        Kind(String prefix) {
            this.prefix = prefix;
        }
    }

    private static final Pattern NAME = Pattern.compile(
            Arrays.stream(Kind.values()).map(kind -> Pattern.quote(kind.prefix)).collect(Collectors.joining("|", "(?:", ")"))
                    + "[0-9]+\\.tmp");

    /** A new, empty temporary file in {@code dir}, which exists. */
    static Path create(Path dir, Kind kind) throws IOException {
        return Files.createTempFile(dir, kind.prefix, ".tmp");
    }

    /**
     * Deletes the temporary files under {@code roots} that nobody has written to for
     * {@link HostFile#STALE_COPY}; for a {@link Kind#SIDECAR} its ctime says so too, since its
     * modification time is set back to its artifact's confirmation before it is renamed.
     * <strong>Blocks</strong> while it walks the caches.
     * What cannot be read or deleted is warned about, and the rest is still swept. A root may be a
     * link to another disk; no link inside one is followed.
     */
    static void sweep(List<Path> roots, Instant now) {
        var cutoff = now.minus(HostFile.STALE_COPY);
        for (var root : roots) {
            try {
                sweep(root.toRealPath(), cutoff);
            } catch (NoSuchFileException none) {
                // No cache there yet
            } catch (IOException e) {
                ProxyLog.warn("Could not look for unfinished downloads in " + root + ": " + e.getMessage());
            }
        }
    }

    private static void sweep(Path root, Instant cutoff) throws IOException {
        var swept = new Object() { int files; long bytes; };
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                // Being deleted whole meanwhile (ArtifactCacheHandler.deleteTrash)
                return dir.equals(root.resolve(ArtifactCacheHandler.CASE_APART_TRASH))
                        ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (!attrs.isRegularFile() || !NAME.matcher(file.getFileName().toString()).matches()
                        || attrs.lastModifiedTime().toInstant().isAfter(cutoff)) {
                    return FileVisitResult.CONTINUE;
                }
                try {
                    if (file.getFileName().toString().startsWith(Kind.SIDECAR.prefix) && changedAfter(file, cutoff)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (HostFile.delete(file).under(root).ifPresent()) {
                        swept.files++;
                        swept.bytes += attrs.size();
                    }
                } catch (HostFile.Failure e) {
                    ProxyLog.warn(e.getMessage());
                } catch (IOException e) {
                    return visitFileFailed(file, e);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException e) {
                // Gone meanwhile: a download that ended, or isx clean cache
                if (!(e instanceof NoSuchFileException)) {
                    ProxyLog.warn("Could not look for unfinished downloads in " + file + ": " + e.getMessage());
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException e) {
                return e == null ? FileVisitResult.CONTINUE : visitFileFailed(dir, e);
            }
        });
        if (swept.files > 0) {
            ProxyLog.info("Deleted " + swept.files + (swept.files == 1 ? " file" : " files")
                    + " left by unfinished downloads in " + root + " ("
                    + ArtifactCacheHandler.formatSize(swept.bytes) + ")");
        }
    }

    /** By the ctime, which every write and {@code setLastModifiedTime} renews and nothing sets back. */
    private static boolean changedAfter(Path file, Instant cutoff) throws IOException {
        var changed = (FileTime) Files.getAttribute(file, "unix:ctime", LinkOption.NOFOLLOW_LINKS);
        return changed.toInstant().isAfter(cutoff);
    }
}
