package dev.incusspawn.proxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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

        // Wrong owner UID must be rejected by readVerified.
        var uid = dev.incusspawn.OwnDirectory.uidOf(file);
        org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
                () -> SessionStore.readVerified(root, accountDir, file, uid + 1));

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
    void readCachesUnchangedFileWhileRevalidatingPermissionsAndUpdates() throws Exception {
        var store = new ChatGptSessionStore(() -> root);
        var created = store.create("cached", tokens("v1"));

        var first = store.read("cached");
        var second = store.read("cached");
        assertEquals(created, first);
        assertEquals(created, second);
        assertEquals(1, store.parseCount.get(), "unchanged session.json should parse only once");

        // External atomic replacement (e.g. another process refreshing) changes fileKey and invalidates cache.
        var external = new ChatGptSessionStore(() -> root);
        assertEquals(SessionStore.Commit.COMMITTED, external.commit(created, tokens("v2")));
        var updated = store.read("cached");
        assertEquals("access-v2", updated.tokens().accessToken());
        assertEquals(2, store.parseCount.get(), "replaced session.json must re-parse");

        // Widening permissions on the cached file must still fail closed even though fileKey/mtime/size match.
        var sessionFile = store.file("cached");
        Files.setPosixFilePermissions(sessionFile,
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
        org.junit.jupiter.api.Assertions.assertThrows(java.io.UncheckedIOException.class,
                () -> store.read("cached"));
    }
}
