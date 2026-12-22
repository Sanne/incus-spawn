package dev.incusspawn.proxy;

import dev.incusspawn.util.Eventually;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatGptSessionStoreTest {

    @TempDir
    Path root;

    private ChatGptSessionStore store() {
        return new ChatGptSessionStore(() -> root);
    }

    private static ChatGptSessionStore.Tokens tokens(String tag) {
        return new ChatGptSessionStore.Tokens("id-" + tag, "access-" + tag, "rt-" + tag, "acct");
    }

    @Test
    void aSaveThatFailsSaysWhatHostFileSaysWithNoClassNameInFront() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeFalse("root".equals(System.getProperty("user.name")),
                "root is refused nothing by a mode");
        var store = store();
        store.create("sso", tokens("a"));
        var dir = store.file("sso").getParent();
        // The account's directory refuses the save's temporary copy
        Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("r-x------"));
        try {
            var failed = assertThrows(java.io.UncheckedIOException.class, () -> store.create("sso", tokens("b")));
            assertTrue(failed.getMessage().startsWith("isx could not write "), failed.getMessage());
        } finally {
            Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        }
    }

    /** A session isx cannot look for is a failure, never "no session", which would ask the person to sign in again. */
    @Test
    void aSessionThatCannotBeLookedForIsAFailureNotNoSession() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeFalse("root".equals(System.getProperty("user.name")),
                "root is refused nothing by a mode");
        var store = store();
        store.create("sso", tokens("a"));
        Files.setPosixFilePermissions(root, java.util.Set.of());
        try {
            assertThrows(java.io.UncheckedIOException.class, () -> store.read("sso"));
        } finally {
            Files.setPosixFilePermissions(root, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        }
    }

    /** Its message reaches a warning and the proxy's log, and jjq's own quotes the piece it stopped at. */
    @Test
    void aMalformedSessionFileIsRefusedWithoutQuotingAToken() throws Exception {
        var store = store();
        store.create("sso", tokens("a"));
        Files.writeString(store.file("sso"), "{\"tokens\":{\"access_token\":s3cr3t}}");
        var refused = assertThrows(IllegalStateException.class, () -> store.read("sso"));
        assertTrue(refused.getMessage().endsWith("Invalid number at line 1, column 27"), refused.getMessage());
        assertFalse(refused.getMessage().contains("s3cr3t"), refused.getMessage());
        assertNull(refused.getCause());
    }

    @Test
    void aCopyACrashLeftBesideTheSessionIsRemovedBySavingOrRemovingIt() throws Exception {
        var store = store();
        store.create("sso", tokens("a"));
        var file = store.file("sso");
        var left = Files.writeString(file.resolveSibling(".session.json.123.tmp"), "tokens");
        store.create("sso", tokens("b"));
        assertFalse(Files.exists(left), "a save removes it");
        Files.writeString(left, "tokens");
        var earlier = Files.writeString(file.resolveSibling("session.json.tmp"), "tokens");
        store.remove("sso");
        assertFalse(Files.exists(left), "removing the session removes it");
        assertFalse(Files.exists(earlier), "and the copy an earlier isx named");
    }

    @Test
    void aSessionIsReadBackAndKeptFromOtherUsers() throws Exception {
        var store = store();
        var created = store.create("sso", tokens("a"));

        assertEquals(created, store.read("sso"));
        var file = store.file("sso");
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.getParent())));
        assertNull(store.read("other"));
    }

    @Test
    void aMissingSessionRootIsMadeSoOtherUsersCannotListItsAccounts() throws Exception {
        var config = root.resolve("config");
        var store = new ChatGptSessionStore(() -> config.resolve("openai"));
        store.create("sso", tokens("a"));

        for (var dir : new Path[] {config, config.resolve("openai")}) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)), dir.toString());
        }
    }

    @Test
    void aRefreshCommitsOnlyToTheSessionAndGenerationItStartedFrom() {
        var store = store();
        var session = store.create("sso", tokens("a"));

        assertTrue(store.beginRefresh(session));
        assertNotNull(store.read("sso").refreshing(), "the attempt is on disk before it is sent");
        assertEquals(SessionStore.Commit.COMMITTED, store.commit(session, tokens("b")));
        var after = store.read("sso");
        assertEquals(session.generation() + 1, after.generation());
        assertEquals(tokens("b"), after.tokens());
        assertNull(after.refreshing());

        // The same starting point again: another refresh landed first
        assertEquals(SessionStore.Commit.SUPERSEDED, store.commit(session, tokens("c")));
        assertEquals(tokens("b"), store.read("sso").tokens());
    }

    @Test
    void aSignInAgainSupersedesARefreshInFlight() {
        var store = store();
        var old = store.create("sso", tokens("a"));
        var renewed = store.create("sso", tokens("new"));

        assertNotEquals(old.sessionId(), renewed.sessionId());
        assertEquals(SessionStore.Commit.SUPERSEDED, store.commit(old, tokens("late")));
        assertEquals(renewed, store.read("sso"));
    }

    @Test
    void aRemovedSessionIsNeverRecreatedByALateRefresh() {
        var store = store();
        var session = store.create("sso", tokens("a"));
        store.remove("sso");

        assertEquals(SessionStore.Commit.GONE, store.commit(session, tokens("late")));
        assertNull(store.read("sso"));
        assertTrue(!store.beginRefresh(session));
    }

    @Test
    void anAbandonedRefreshClearsItsRecord() {
        var store = store();
        var session = store.create("sso", tokens("a"));
        store.beginRefresh(session);
        store.abandonRefresh(session);

        assertNull(store.read("sso").refreshing());
        assertEquals(session.generation(), store.read("sso").generation());
    }

    @Test
    void anInterruptedRefreshIsVisibleAfterARestart() {
        var session = store().create("sso", tokens("a"));
        store().beginRefresh(session);

        assertNotNull(store().read("sso").refreshing(), "a new store, as after a proxy restart, still sees it");
    }

    @Test
    void tokensNeverPrint() {
        assertTrue(!tokens("a").toString().contains("rt-a"));
    }

    /** A rename keeps the session as it was, and a refresh begun under the old name finds it gone. */
    @Test
    void moveKeepsTheSessionUnderTheNewName() {
        var store = store();
        var created = store.create("work", tokens("a"));
        store.create("home", tokens("stale"));
        assertTrue(store.move("work", "home"));
        assertNull(store.read("work"));
        var moved = store.read("home");
        assertEquals(created.sessionId(), moved.sessionId());
        assertEquals(created.generation(), moved.generation());
        assertEquals(tokens("a"), moved.tokens());
        assertEquals(SessionStore.Commit.GONE, store.commit(created, tokens("b")));
        assertFalse(store.move("absent", "elsewhere"));
    }

    @Test
    void moveToSameAccountKeepsSessionIntactAndReportsPresence() {
        var store = store();
        var created = store.create("work", tokens("a"));
        assertTrue(store.move("work", "work"));
        assertEquals(created, store.read("work"));
        assertFalse(store.move("absent", "absent"));
        assertNull(store.read("absent"));
    }

    @Test
    void concurrentOppositeMovesDoNotDeadlock() throws Exception {
        var store = store();
        var created = store.create("alpha", tokens("a"));
        var ready = new java.util.concurrent.CountDownLatch(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var forward = pool.submit(() -> {
                ready.countDown();
                start.await();
                for (int i = 0; i < 40; i++) store.move("alpha", "beta");
                return null;
            });
            var reverse = pool.submit(() -> {
                ready.countDown();
                start.await();
                for (int i = 0; i < 40; i++) store.move("beta", "alpha");
                return null;
            });
            assertTrue(ready.await(10, java.util.concurrent.TimeUnit.SECONDS));
            start.countDown();
            forward.get(10, java.util.concurrent.TimeUnit.SECONDS);
            reverse.get(10, java.util.concurrent.TimeUnit.SECONDS);
        }
        var alpha = store.read("alpha");
        var beta = store.read("beta");
        assertTrue((alpha == null) ^ (beta == null), "session must exist under exactly one account");
        var remaining = alpha != null ? alpha : beta;
        assertEquals(created.sessionId(), remaining.sessionId());
        assertEquals(tokens("a"), remaining.tokens());
    }

    @Test
    void readAndWriteRejectSymlinksLoosePermissionsAndWrongOwner() throws Exception {
        var store = store();
        store.create("sso", tokens("a"));
        var file = store.file("sso");
        var accountDir = file.getParent();

        // Loose file permissions (0644) must be rejected on read.
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        org.junit.jupiter.api.Assertions.assertThrows(java.io.UncheckedIOException.class, () -> store.read("sso"));
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        assertNotNull(store.read("sso"));

        // Wrong owner UID must be rejected by verifyFile.
        var uid = dev.incusspawn.OwnDirectory.uidOf(file);
        org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
                () -> SessionStore.verifyFile(root, accountDir, file, uid + 1));

        // Symlinked session.json must be rejected without following.
        var target = Files.writeString(root.resolve("elsewhere.json"), "{}");
        Files.delete(file);
        Files.createSymbolicLink(file, target);
        org.junit.jupiter.api.Assertions.assertThrows(java.io.UncheckedIOException.class, () -> store.read("sso"));
        Files.delete(file);

        // Symlinked lock file must be rejected before opening.
        var lockFile = accountDir.resolve("lock");
        Files.deleteIfExists(lockFile);
        Files.createSymbolicLink(lockFile, target);
        org.junit.jupiter.api.Assertions.assertThrows(java.io.UncheckedIOException.class,
                () -> store.create("sso", tokens("b")));
        Files.delete(lockFile);

        // Symlinked root directory must be rejected on both read and write.
        var linkRoot = root.resolve("root-link");
        Files.createSymbolicLink(linkRoot, accountDir);
        var linkedStore = new ChatGptSessionStore(() -> linkRoot);
        org.junit.jupiter.api.Assertions.assertThrows(java.io.UncheckedIOException.class, () -> linkedStore.read("sso"));
        org.junit.jupiter.api.Assertions.assertThrows(java.io.UncheckedIOException.class,
                () -> linkedStore.create("sso", tokens("c")));
    }

    @Test
    void readKeepsTheDecodedSessionOnlyWhileItsFileIsUnchanged() throws Exception {
        var store = settledStore();
        var created = store.create("cached", tokens("v1"));

        var first = store.read("cached");
        assertEquals(created, first);
        assertSame(first, store.read("cached"), "an unchanged session.json is not decoded again");

        // Another process's refresh renames a new file over it.
        var external = new ChatGptSessionStore(() -> root);
        assertEquals(SessionStore.Commit.COMMITTED, external.commit(created, tokens("v2")));
        assertEquals("access-v2", store.read("cached").tokens().accessToken());

        // Widening the cached file's permissions still fails closed.
        var sessionFile = store.file("cached");
        Files.setPosixFilePermissions(sessionFile, PosixFilePermissions.fromString("rw-r--r--"));
        assertThrows(java.io.UncheckedIOException.class, () -> store.read("cached"));
    }

    @Test
    void readDoesNotKeepASessionWhoseFileChangedJustNow() throws Exception {
        var writer = new ChatGptSessionStore(() -> root);
        writer.create("fresh", tokens("v1"));
        var changed = ctime(writer.file("fresh"));
        var store = new ChatGptSessionStore(() -> root, () -> changed.toInstant().plus(SessionStore.SETTLED));
        var first = store.read("fresh");
        assertNotSame(first, store.read("fresh"), "a file written within the timestamp tick is read again");
    }

    @Test
    void readSeesAnInPlaceRewriteThatKeepsTheSizeAndPutsTheMtimeBack() throws Exception {
        var store = settledStore();
        store.create("cached", tokens("v1"));
        var sessionFile = store.file("cached");
        var older = Files.readAllBytes(sessionFile);

        store.commit(store.read("cached"), tokens("v2"));
        assertEquals("access-v2", store.read("cached").tokens().accessToken());
        var cached = Files.readAttributes(sessionFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);

        // The settle window is off in this store, so the rewrite must land in a later timestamp tick than the commit
        var cachedChange = ctime(sessionFile);
        var probe = root.resolve("tick-probe");
        Eventually.await("a write's change time to pass the cached file's", () -> {
            Files.writeString(probe, "tick");
            return ctime(probe).compareTo(cachedChange) > 0;
        });

        // What `cp -p` or `rsync --inplace -t` of an older copy leaves: the cached file's inode, size and mtime
        Files.write(sessionFile, older, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
        Files.setLastModifiedTime(sessionFile, cached.lastModifiedTime());
        var rewritten = Files.readAttributes(sessionFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        assertEquals(cached.fileKey(), rewritten.fileKey());
        assertEquals(cached.size(), rewritten.size(), "the two sessions encode to the same length");
        assertEquals(cached.lastModifiedTime(), rewritten.lastModifiedTime());

        assertEquals("access-v1", store.read("cached").tokens().accessToken(),
                "only the change time tells the rewrite apart, and it is read");
    }

    /** A store that keeps a decoded session at once, its settle window already past. */
    private ChatGptSessionStore settledStore() {
        return new ChatGptSessionStore(() -> root, () -> Instant.now().plus(SessionStore.SETTLED).plusSeconds(1));
    }

    private static FileTime ctime(Path file) throws java.io.IOException {
        return (FileTime) Files.getAttribute(file, "unix:ctime", LinkOption.NOFOLLOW_LINKS);
    }
}
