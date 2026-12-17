package dev.incusspawn.proxy;

import dev.incusspawn.OwnDirectory;
import dev.incusspawn.util.HostFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Names the private Maven cache's partitions (#2312): one directory per credential the proxy
 * injects, so two accounts never share a cached copy, a confirmation or a single-flight key, and a
 * token replaced in an account starts a partition of its own. The name is an HMAC of the
 * namespace, header and value under a random key kept owner-only beside the partitions, so the
 * directory names do not let anyone who can list them test guesses at a weak password.
 */
final class PrivatePartitions {

    private static final String KEY_FILE = ".key";
    private static final int KEY_BYTES = 32;
    private static final Set<PosixFilePermission> OWNER_ONLY_DIR = PosixFilePermissions.fromString("rwx------");

    /** A temporary file an isx before {@link HostFile} made the key in: {@code .key}, digits, {@code .tmp}. */
    private static final Pattern OLDER_LEFTOVER = Pattern.compile("\\.key\\d+\\.tmp");

    private PrivatePartitions() {}

    /**
     * The temporary files an isx before {@link HostFile} left when killed after linking the key:
     * each is a second name for a key since deleted to rotate it, so that key stays on the disk.
     * Only once older than {@link HostFile#STALE_COPY}, as {@link HostFile#removeStaleLeftovers} does.
     */
    private static void removeOlderLeftovers(Path dir) throws IOException {
        var cutoff = System.currentTimeMillis() - HostFile.STALE_COPY.toMillis();
        try (var entries = Files.newDirectoryStream(dir, ".key*.tmp")) {
            for (var entry : entries) {
                if (!OLDER_LEFTOVER.matcher(entry.getFileName().toString()).matches()) continue;
                try {
                    if (Files.getLastModifiedTime(entry, LinkOption.NOFOLLOW_LINKS).toMillis() < cutoff) {
                        HostFile.delete(entry).under(dir).ifPresent();
                    }
                } catch (NoSuchFileException gone) {
                    // Removed by another proxy between the listing and the look
                }
            }
        }
    }

    /** The partition directory's name for {@code credential}: 32 hex characters. */
    static String of(byte[] key, ArtifactCacheHandler.Credential credential) {
        try {
            var mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
            for (var part : new String[] {credential.namespace(), credential.header(), credential.value()}) {
                mac.update(part.getBytes(StandardCharsets.UTF_8));
                mac.update((byte) 0);
            }
            return HexFormat.of().formatHex(mac.doFinal(), 0, 16);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    /**
     * The key in {@code dir}, created owner-only when there is none; null, said through {@code warn},
     * when it cannot be used. <strong>Blocks</strong> on the file system.
     */
    static byte[] loadOrCreateKey(Path dir, Consumer<String> warn) {
        try {
            var parent = dir.toAbsolutePath().getParent();
            Files.createDirectories(parent);
            // Probed here, never cached: the cache may be on another disk, whose uids are not the config's
            return loadOrCreateKey(dir, warn, HostRouteSecret.probedUid(parent));
        } catch (IOException | RuntimeException e) {
            warn.accept("Cannot use the private Maven cache's key: " + e.getMessage());
            return null;
        }
    }

    /**
     * As above, with {@code .private} and the key required to belong to {@code uid}: tests name
     * another. The Maven cache around {@code dir} is not checked, so it may be a link that puts it
     * on another disk, or writable by a shared group: {@code .private} is the proxy's user's alone
     * to change, so nothing in it can be swapped whatever its parent is.
     */
    static byte[] loadOrCreateKey(Path dir, Consumer<String> warn, Integer uid) {
        var file = dir.resolve(KEY_FILE);
        try {
            try {
                if (OwnDirectory.isPosix(dir)) {
                    Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(OWNER_ONLY_DIR));
                } else {
                    Files.createDirectory(dir);
                }
            } catch (FileAlreadyExistsException exists) {
                // Made earlier, or by another proxy just now: checked below like any existing one
            }
            if (Files.isSymbolicLink(dir)) throw new IOException(OwnDirectory.isALink(dir, "the proxy"));
            // Before the repair, which opens it: a FIFO there would block the open, and a file is no directory
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) throw new IOException(dir + " is not a directory");
            if (uid != null && OwnDirectory.uidOf(dir) != uid) {
                throw new IOException(dir + " belongs to uid " + OwnDirectory.uidOf(dir) + ", not to uid " + uid
                        + ", whom the proxy runs as (chown it)");
            }
            if (OwnDirectory.isPosix(dir)) {
                // Repaired before it is checked, never through a link
                Files.getFileAttributeView(dir, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                        .setPermissions(OWNER_ONLY_DIR);
            }
            OwnDirectory.require(dir, uid, null, "the proxy");
            // Made only on proof that nothing is there: a key this user cannot look at is refused, never replaced
            if (HostFile.isAbsent(file)) {
                var key = new byte[KEY_BYTES];
                new SecureRandom().nextBytes(key);
                // A crash after the link left a second name for a key that was since deleted
                HostFile.removeStaleLeftovers(file);
                removeOlderLeftovers(dir);
                // Linked into place, never replacing: of two proxies making it at once, both read the first
                HostFile.at(file).durable().notFollowingLinks().ownerOnly().createOnce(key);
            }
            byte[] key;
            try {
                key = OwnDirectory.readOwnerOnly(file, uid, KEY_BYTES, "the proxy");
            } catch (OwnDirectory.NotOwn e) {
                throw new IOException(file + " " + e.getMessage(), e);
            }
            if (key.length != KEY_BYTES) throw new IOException(file + " does not hold a key");
            return key;
        } catch (HostFile.Failure e) {
            // Its message names the file and the command that fixes it
            warn.accept(e.getMessage());
            return null;
        } catch (IOException | UnsupportedOperationException e) {
            warn.accept("Cannot use the private Maven cache's key: " + e.getMessage());
            return null;
        }
    }
}
