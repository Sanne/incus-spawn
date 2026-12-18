package dev.incusspawn.workshop;

import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.workshop.DestinationPolicy.DestinationPolicyException;
import dev.incusspawn.workshop.DestinationPolicy.Layer;
import dev.incusspawn.workshop.DestinationPolicy.ResolvedTarget;
import dev.incusspawn.workshop.StagingStore.StagingLimitException;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import dev.incusspawn.workshop.WorkshopManifest.Operation;
import dev.incusspawn.workshop.WorkshopManifest.PendingReadRequest;
import dev.incusspawn.workshop.WorkshopManifest.ReadTier;
import dev.incusspawn.workshop.WorkshopManifest.StagedEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(IsolatedHome.class)
class StagingStoreTest {

    private static final Instant T0 = Instant.parse("2026-12-18T10:00:00Z");

    @Test
    void manifestPersistenceRoundTripsAllFieldsAndOwnerOnlyMode(@TempDir Path root) throws IOException {
        var clock = Clock.fixed(T0, ZoneOffset.UTC);
        var store = new StagingStore(root, StagingStore.DEFAULT_MAX_ENTRY_BYTES, StagingStore.DEFAULT_MAX_ENTRIES, clock);

        var created = store.createSession("sess-01", ReadTier.METADATA, "ws-1", "tpl-agent", "https://example.org/repo.git");
        assertEquals("sess-01", created.metadata().sessionId());
        assertEquals(ReadTier.METADATA, created.readTier());
        assertEquals("ws-1", created.metadata().instanceName());
        assertEquals("tpl-agent", created.metadata().baseTemplate());
        assertEquals("https://example.org/repo.git", created.metadata().workspaceRepo());
        assertEquals(List.of("sess-01"), store.listSessions());

        var manifestFile = store.sessionDir("sess-01").resolve(StagingStore.MANIFEST_FILENAME);
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(manifestFile)));

        // Record pending read, approve one, keep another pending.
        store.recordPendingRead("sess-01", new PendingReadRequest(
                DefinitionKind.TEMPLATE, "tpl-work", "user", "/home/u/.config/incus-spawn/images/tpl-work.yaml",
                "Inspect packages", T0));
        store.recordPendingRead("sess-01", new PendingReadRequest(
                DefinitionKind.TEMPLATE, "tpl-secret", "search-path", "/home/u/templates/images/tpl-secret.yaml",
                "Inspect parent", T0));
        store.approveRead("sess-01", DefinitionKind.TEMPLATE, "tpl-work",
                "/home/u/.config/incus-spawn/images/tpl-work.yaml");

        // Stage create, edit, built-in override edit and delete.
        var imagesDir = root.resolve("images");
        store.stageCreate("sess-01", DefinitionKind.TEMPLATE, "tpl-new",
                new ResolvedTarget(imagesDir.resolve("tpl-new.yaml"), imagesDir, Layer.USER, false, null),
                "name: tpl-new\nparent: tpl-minimal\n", "Create new template");
        store.stageEdit("sess-01", DefinitionKind.TEMPLATE, "tpl-existing",
                new ResolvedTarget(imagesDir.resolve("tpl-existing.yaml"), imagesDir, Layer.SEARCH_PATH, false, "a".repeat(64)),
                "name: tpl-existing\nparent: tpl-new\n", "Reparent existing template");
        store.stageEdit("sess-01", DefinitionKind.TEMPLATE, "tpl-java",
                new ResolvedTarget(imagesDir.resolve("java.yaml"), imagesDir, Layer.USER, true, null),
                "name: tpl-java\nparent: tpl-dev\n", "Override built-in");
        store.stageDelete("sess-01", DefinitionKind.TEMPLATE, "tpl-old",
                new ResolvedTarget(imagesDir.resolve("tpl-old.yaml"), imagesDir, Layer.USER, false, "b".repeat(64)),
                "Remove obsolete template");

        var loaded = store.loadRequired("sess-01");
        assertEquals(WorkshopManifest.CURRENT_VERSION, loaded.version());
        assertEquals(ReadTier.METADATA, loaded.readTier());
        assertEquals(1, loaded.readAllowlist().size());
        assertEquals("tpl-work", loaded.readAllowlist().getFirst().name());
        assertEquals(1, loaded.pendingReadRequests().size());
        assertEquals("tpl-secret", loaded.pendingReadRequests().getFirst().name());
        assertEquals(4, loaded.stagedEntries().size());

        var createEntry = loaded.findEntry("template:tpl-new").orElseThrow();
        assertEquals(Operation.CREATE, createEntry.operation());
        assertFalse(createEntry.overridesBuiltIn());
        assertNull(createEntry.baseSha256());
        assertTrue(createEntry.candidateYaml().startsWith("# yaml-language-server: $schema=https://isx.run/schema/template.json\n"));
        assertEquals("Create new template", createEntry.summary());

        var editEntry = loaded.findEntry(DefinitionKind.TEMPLATE, "tpl-existing").orElseThrow();
        assertEquals(Operation.EDIT, editEntry.operation());
        assertEquals("a".repeat(64), editEntry.baseSha256());

        var overrideEntry = loaded.findEntry(DefinitionKind.TEMPLATE, "tpl-java").orElseThrow();
        assertTrue(overrideEntry.overridesBuiltIn());
        assertNull(overrideEntry.baseSha256());

        var deleteEntry = loaded.findEntry(DefinitionKind.TEMPLATE, "tpl-old").orElseThrow();
        assertEquals(Operation.DELETE, deleteEntry.operation());
        assertNull(deleteEntry.candidateYaml());
        assertEquals("b".repeat(64), deleteEntry.baseSha256());

        // Deny remaining pending read, update YAML, unstage one, discard whole session.
        store.denyRead("sess-01", DefinitionKind.TEMPLATE, "tpl-secret");
        assertTrue(store.loadRequired("sess-01").pendingReadRequests().isEmpty());

        store.updateCandidateYaml("sess-01", "template:tpl-new", "name: tpl-new\ndescription: edited\n");
        assertTrue(store.loadRequired("sess-01").findEntry("template:tpl-new").orElseThrow()
                .candidateYaml().contains("description: edited"));

        assertTrue(store.unstage("sess-01", "template:tpl-old"));
        assertFalse(store.unstage("sess-01", "template:tpl-old"));
        assertEquals(3, store.loadRequired("sess-01").stagedEntries().size());

        store.setReadTier("sess-01", ReadTier.FULL);
        assertEquals(ReadTier.FULL, store.loadRequired("sess-01").readTier());

        store.discardSession("sess-01");
        assertTrue(store.load("sess-01").isEmpty());
        assertFalse(Files.exists(store.sessionDir("sess-01")));
    }

    @Test
    void enforcesPerFileByteCapAndStagedEntryCountCap(@TempDir Path root) throws IOException {
        var store = new StagingStore(root, 128, 2);
        store.createSession("caps", ReadTier.BUILTIN, null, null, null);
        var dir = root.resolve("images");

        // Oversized YAML refused before touching manifest.
        var bigYaml = "name: tpl-big\ndescription: \"" + "x".repeat(200) + "\"\n";
        assertThrows(StagingLimitException.class, () -> store.stageCreate("caps", DefinitionKind.TEMPLATE, "tpl-big",
                new ResolvedTarget(dir.resolve("tpl-big.yaml"), dir, Layer.USER, false, null), bigYaml, "too big"));
        assertTrue(store.loadRequired("caps").stagedEntries().isEmpty());

        // Oversized summary refused.
        var bigSummary = "s".repeat(StagingStore.DEFAULT_MAX_SUMMARY_BYTES + 1);
        assertThrows(StagingLimitException.class, () -> store.stageCreate("caps", DefinitionKind.TEMPLATE, "tpl-a",
                new ResolvedTarget(dir.resolve("tpl-a.yaml"), dir, Layer.USER, false, null), "name: tpl-a\n", bigSummary));

        // Fill up to entry count cap (2).
        store.stageCreate("caps", DefinitionKind.TEMPLATE, "tpl-a",
                new ResolvedTarget(dir.resolve("tpl-a.yaml"), dir, Layer.USER, false, null), "name: tpl-a\n", "a");
        store.stageCreate("caps", DefinitionKind.TEMPLATE, "tpl-b",
                new ResolvedTarget(dir.resolve("tpl-b.yaml"), dir, Layer.USER, false, null), "name: tpl-b\n", "b");

        // Third distinct entry refused.
        assertThrows(StagingLimitException.class, () -> store.stageCreate("caps", DefinitionKind.TEMPLATE, "tpl-c",
                new ResolvedTarget(dir.resolve("tpl-c.yaml"), dir, Layer.USER, false, null), "name: tpl-c\n", "c"));

        // Re-staging an already staged entry replaces in place and stays within cap.
        store.stageCreate("caps", DefinitionKind.TEMPLATE, "tpl-a",
                new ResolvedTarget(dir.resolve("tpl-a.yaml"), dir, Layer.USER, false, null), "name: tpl-a\n", "updated");
        assertEquals(2, store.loadRequired("caps").stagedEntries().size());
        assertEquals("updated", store.loadRequired("caps").findEntry("template:tpl-a").orElseThrow().summary());
    }

    @Test
    void refusesPathTraversalInSessionIdAndDefinitionNames(@TempDir Path root) throws IOException {
        var store = new StagingStore(root);
        for (var badSession : List.of("", "../escape", "a/b", "a\\b", ".hidden", "-leading", "has space")) {
            assertThrows(IllegalArgumentException.class,
                    () -> store.createSession(badSession, ReadTier.BUILTIN, null, null, null),
                    "should refuse session id: " + badSession);
        }

        store.createSession("valid-session", ReadTier.BUILTIN, null, null, null);
        var dir = root.resolve("images");
        for (var badName : List.of("", "../evil", "/etc/passwd", "sub/tpl", "a\\b", "~/tpl", "-bad", "bad-", "12345",
                "a".repeat(64))) {
            assertThrows(DestinationPolicyException.class,
                    () -> store.stageCreate("valid-session", DefinitionKind.TEMPLATE, badName,
                            new ResolvedTarget(dir.resolve("x.yaml"), dir, Layer.USER, false, null),
                            "name: tpl-x\n", "bad"),
                    "should refuse name: " + badName);
        }
    }

    @Test
    void rejectsDuplicateCreateAndCorruptManifest(@TempDir Path root) throws IOException {
        var store = new StagingStore(root);
        store.createSession("dup", ReadTier.BUILTIN, null, null, null);
        assertThrows(IllegalStateException.class, () -> store.createSession("dup", ReadTier.BUILTIN, null, null, null));

        var corruptDir = root.resolve("corrupt");
        Files.createDirectories(corruptDir);
        Files.writeString(corruptDir.resolve(StagingStore.MANIFEST_FILENAME), "{not-valid-json");
        assertThrows(IOException.class, () -> store.load("corrupt"));
    }

    @Test
    void capsTheAgentSuppliedReadRequestAndTheAllowlist(@TempDir Path root) throws IOException {
        var store = new StagingStore(root);
        store.createSession("caps", ReadTier.METADATA, null, null, null);
        assertThrows(StagingLimitException.class, () -> store.recordPendingRead("caps", new PendingReadRequest(
                DefinitionKind.TEMPLATE, "tpl-a", "user", "/p", "r".repeat(StagingStore.MAX_REASON_BYTES + 1), T0)));
        assertThrows(StagingLimitException.class, () -> store.recordPendingRead("caps", new PendingReadRequest(
                DefinitionKind.TEMPLATE, "tpl-a", "l".repeat(StagingStore.MAX_LABEL_BYTES + 1), "/p", "why", T0)));
        assertThrows(StagingLimitException.class, () -> store.recordPendingRead("caps", new PendingReadRequest(
                DefinitionKind.TEMPLATE, "tpl-a", "user", "/" + "p".repeat(StagingStore.MAX_PATH_BYTES), "why", T0)));
        assertThrows(StagingLimitException.class, () -> store.approveRead("caps", DefinitionKind.TEMPLATE, "tpl-a",
                "/" + "p".repeat(StagingStore.MAX_PATH_BYTES)));

        for (int i = 0; i < StagingStore.DEFAULT_MAX_ALLOWED_READS; i++) {
            store.approveRead("caps", DefinitionKind.TEMPLATE, "tpl-" + i, null);
        }
        assertThrows(StagingLimitException.class,
                () -> store.approveRead("caps", DefinitionKind.TEMPLATE, "tpl-one-more", null));
        // Approving one already on the list again replaces it, so it is not refused.
        store.approveRead("caps", DefinitionKind.TEMPLATE, "tpl-0", "/again");
        assertTrue(store.loadRequired("caps").pendingReadRequests().isEmpty());
    }

    @Test
    void concurrentChangesToOneSessionAreAllKept(@TempDir Path root) throws Exception {
        var store = new StagingStore(root);
        store.createSession("busy", ReadTier.FULL, null, null, null);
        int writers = 12;
        var start = new java.util.concurrent.CountDownLatch(1);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(writers)) {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < writers; i++) {
                var name = "tpl-w" + i;
                futures.add(pool.submit(() -> {
                    start.await();
                    store.stageCreate("busy", DefinitionKind.TEMPLATE, name,
                            new ResolvedTarget(root.resolve("images").resolve(name + ".yaml"), root.resolve("images"),
                                    Layer.USER, false, null),
                            "name: " + name + "\nparent: tpl-minimal\n", "w");
                    return null;
                }));
            }
            start.countDown();
            for (var f : futures) f.get();
        }
        assertEquals(writers, store.loadRequired("busy").stagedEntries().size());
    }
}
