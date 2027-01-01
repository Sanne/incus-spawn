package dev.incusspawn.incus;

import dev.incusspawn.incus.InstanceSubvolumes.Kind;
import dev.incusspawn.incus.InstanceSubvolumes.Ref;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class InstanceSubvolumesTest {

    private static Ref ct(String name) {
        return new Ref(Kind.CONTAINER, name);
    }

    private static Ref vm(String name) {
        return new Ref(Kind.VM, name);
    }

    /** A loop-backed pool on Linux: the pool is the filesystem root. */
    private static final String LOOP_POOL = """
            ID 256 gen 10 top level 5 path containers
            ID 257 gen 11 top level 5 path containers-snapshots
            ID 258 gen 12 top level 5 path images/0f3c1e2d
            ID 259 gen 13 top level 5 path custom/default_dnf-cache
            ID 300 gen 40 top level 256 path containers/tpl-minimal
            ID 301 gen 41 top level 256 path containers/dev-1
            ID 302 gen 42 top level 5 path virtual-machines/tpl-vm
            ID 303 gen 43 top level 257 path containers-snapshots/dev-1/snap0
            ID 304 gen 44 top level 301 path containers/dev-1/rootfs/var/lib/containers/storage/btrfs/subvolumes/abc
            """;

    @Test
    void parsesTopLevelInstanceSubvolumesOnly() {
        assertEquals(Set.of(ct("tpl-minimal"), ct("dev-1"), vm("tpl-vm")),
                InstanceSubvolumes.parse(LOOP_POOL, "cow"));
    }

    @Test
    void parsesTheApplianceLayoutWherePoolsSitUnderStoragePools() {
        var listing = """
                ID 259 gen 13 top level 5 path storage-pools/cow/custom/default_dnf-cache
                ID 328 gen 90 top level 5 path storage-pools/cow/containers/tpl-isx
                ID 392 gen 99 top level 5 path storage-pools/cow/images/9a8b
                """;
        assertEquals(Set.of(ct("tpl-isx")), InstanceSubvolumes.parse(listing, "cow"));
    }

    @Test
    void anotherPoolOnTheSameFilesystemIsNotThisPools() {
        var listing = "ID 400 gen 1 top level 5 path storage-pools/other/containers/x\n";
        assertEquals(Set.of(), InstanceSubvolumes.parse(listing, "cow"));
    }

    @Test
    void aGuestRunningItsOwnIncusDoesNotReportItsInstances() {
        // tpl-isx runs Incus inside: its pool is nested in the guest's rootfs, and its instances
        // must not read as this pool's -- that would call them orphans.
        var listing = """
                ID 328 gen 90 top level 5 path storage-pools/cow/containers/tpl-isx
                ID 500 gen 91 top level 328 path storage-pools/cow/containers/tpl-isx/rootfs/var/lib/incus/storage-pools/cow/containers/inner
                ID 501 gen 92 top level 328 path containers/tpl-isx/rootfs/var/lib/incus/storage-pools/default/containers/inner2
                """;
        assertEquals(Set.of(ct("tpl-isx")), InstanceSubvolumes.parse(listing, "cow"));
    }

    @Test
    void aSnapshotOfAGuestRunningItsOwnIncusDoesNotReportItsInstances() {
        // A loop-backed pool: no storage-pools directory above the snapshot tells it from the guest's own pool
        var nested = "containers-snapshots/tpl-isx/snap0/rootfs/var/lib/incus/storage-pools/cow/";
        var listing = """
                ID 328 gen 90 top level 5 path containers/tpl-isx
                ID 329 gen 91 top level 5 path containers-snapshots/tpl-isx/snap0
                ID 500 gen 91 top level 329 path %1$scontainers/inner
                ID 501 gen 91 top level 329 path %1$scustom/default_dnf-cache
                """.formatted(nested);
        assertEquals(Set.of(ct("tpl-isx")), InstanceSubvolumes.parse(listing, "cow"));
        assertEquals(List.of("tpl-isx", "tpl-isx/snap0"),
                InstanceSubvolumes.parsePoolEntries(listing, "cow").stream().map(InstanceSubvolumes.RawEntry::name).toList());
    }

    @Test
    void comparesDiskWithRecords() {
        var onDisk = Set.of(ct("tpl-minimal"), ct("dev-1"), ct("proj_web"), ct("tpl-isx"));
        var volumes = Set.of(ct("dev-1"), ct("proj_web"), ct("tpl-isx-rebuilding"));
        var instances = Set.of(ct("dev-1"), ct("tpl-isx-rebuilding"));

        var scan = InstanceSubvolumes.compare("cow", onDisk, volumes, instances);

        assertEquals(List.of(ct("tpl-isx"), ct("tpl-minimal")), List.copyOf(scan.orphans()));
        assertEquals(List.of(ct("tpl-isx-rebuilding")), List.copyOf(scan.dangling()));
        assertTrue(scan.isOrphan("tpl-minimal"));
        assertTrue(scan.isDangling("tpl-isx-rebuilding"));
        assertFalse(scan.isOrphan("dev-1"));
        assertFalse(scan.isClean());
    }

    @Test
    void theKindIsPartOfTheName() {
        // A VM's volume does not account for a container subvolume of the same name.
        var scan = InstanceSubvolumes.compare("cow", Set.of(ct("x")), Set.of(vm("x")), Set.of(vm("x")));
        assertEquals(Set.of(ct("x")), scan.orphans());
        assertEquals(Set.of(vm("x")), scan.dangling());
    }

    @Test
    void anEmptyListingWhileIncusHasInstancesIsNotTrusted() {
        assertNull(InstanceSubvolumes.compare("cow", Set.of(), Set.of(ct("a")), Set.of(ct("a"))),
                "a listing that failed quietly must not make every instance dangling");
        assertTrue(InstanceSubvolumes.compare("cow", Set.of(), Set.of(), Set.of()).isClean());
    }

    // ---- IncusClient, against FakeIncusDaemon ----

    private static String listing(String... names) {
        return FakeIncusDaemon.listing(names);
    }

    @Test
    void deleteRefusesARecordWhoseSubvolumeIsMissing() {
        var daemon = new FakeIncusDaemon()
                .instance("tpl-isx-rebuilding", "container", "Running", Map.of())
                .container("dev-1", Map.of());
        var client = daemon.client();
        client.subvolumeLister = pool -> listing("dev-1", "tpl-isx");

        var e = assertThrows(IncusClient.DanglingRecordException.class,
                () -> client.delete("tpl-isx-rebuilding", true));
        assertTrue(e.getMessage().contains("containers/tpl-isx-rebuilding"), e.getMessage());
        assertTrue(daemon.requests().stream().noneMatch(r -> r.startsWith("DELETE ") || r.startsWith("PUT ")),
                "the record must be neither deleted nor stopped: " + daemon.requests());
        assertEquals("Running", daemon.instance("tpl-isx-rebuilding").path("status").asText());
        assertEquals(Optional.of(false), client.storageOnDisk("tpl-isx-rebuilding"));
    }

    @Test
    void deleteProceedsWhenTheSubvolumeIsThere() {
        var daemon = new FakeIncusDaemon().container("dev-1", Map.of());
        var client = daemon.client();
        client.subvolumeLister = pool -> listing("dev-1");

        client.delete("dev-1", false);

        assertTrue(daemon.requests().contains("DELETE /1.0/instances/dev-1"));
    }

    @Test
    void deleteFailsOpenWhenThePoolCannotBeListed() {
        for (var unavailable : new String[]{null, ""}) {
            var daemon = new FakeIncusDaemon().container("dev-1", Map.of());
            var client = daemon.client();
            client.subvolumeLister = pool -> unavailable;

            client.delete("dev-1", false);

            assertTrue(daemon.requests().contains("DELETE /1.0/instances/dev-1"));
            assertTrue(client.storageOnDisk("dev-1").isEmpty());
        }
    }

    @Test
    void scanFindsOrphansAndDanglingRecordsButNotOtherProjects() {
        var daemon = new FakeIncusDaemon()
                .container("dev-1", Map.of())
                .container("tpl-isx-rebuilding", Map.of())
                .volume("web", "app", "container");
        var client = daemon.client();
        client.subvolumeLister = pool -> listing("dev-1", "tpl-isx", "web_app");

        var scan = client.scanSubvolumes().orElseThrow();

        assertEquals("default", scan.pool());
        assertEquals(Set.of(ct("tpl-isx")), scan.orphans());
        assertEquals(Set.of(ct("tpl-isx-rebuilding")), scan.dangling());
    }

    @Test
    void renameChecksTheSubvolumeMovedWithTheRecord() {
        var daemon = new FakeIncusDaemon().container("tpl-x-rebuilding", Map.of());
        var client = daemon.client();
        // The record moves; the listing still has the subvolume under the old name.
        client.subvolumeLister = pool -> listing("tpl-x-rebuilding");

        var e = assertThrows(IncusException.class, () -> client.rename("tpl-x-rebuilding", "tpl-x"));
        assertTrue(e.getMessage().contains("left its storage behind"), e.getMessage());
    }

    @Test
    void renameSucceedsWhenBothMoved() {
        var daemon = new FakeIncusDaemon().container("tpl-x-rebuilding", Map.of());
        var client = daemon.client();
        client.subvolumeLister = pool -> listing("tpl-x");

        client.rename("tpl-x-rebuilding", "tpl-x");

        assertTrue(client.exists("tpl-x"));
    }

    @Test
    void aDeleteBatchListsThePoolOnceForDeletesItPlaces() {
        var daemon = new FakeIncusDaemon().container("dev-1", Map.of()).container("dev-2", Map.of());
        var client = daemon.client();
        var listings = new AtomicInteger();
        client.subvolumeLister = pool -> {
            listings.incrementAndGet();
            return listing("dev-1", "dev-2");
        };

        try (var batch = client.deleteBatch()) {
            client.delete("dev-1", false);
            client.delete("dev-2", false);
        }

        assertEquals(1, listings.get());
        assertFalse(client.exists("dev-2"));
    }

    @Test
    void aDeleteBatchListsAgainForAnInstanceItsListingPredates() {
        // dev-2 was made after the batch's first listing: a miss there is unknown, not dangling.
        var daemon = new FakeIncusDaemon().container("dev-1", Map.of()).container("dev-2", Map.of());
        var client = daemon.client();
        var current = new AtomicReference<>(listing("dev-1"));
        client.subvolumeLister = pool -> current.get();

        try (var batch = client.deleteBatch()) {
            client.delete("dev-1", false);
            current.set(listing("dev-2"));
            client.delete("dev-2", false);
        }

        assertTrue(daemon.requests().contains("DELETE /1.0/instances/dev-2"), daemon.requests().toString());
    }

    @Test
    void aDeleteBatchDoesNotKeepAFailedListing() {
        // One listing failing must not switch the dangling-record check off for the rest (#717).
        var daemon = new FakeIncusDaemon()
                .container("dev-1", Map.of())
                .instance("tpl-isx-rebuilding", "container", "Running", Map.of());
        var client = daemon.client();
        var current = new AtomicReference<String>(null);
        client.subvolumeLister = pool -> current.get();

        try (var batch = client.deleteBatch()) {
            client.delete("dev-1", false);
            current.set(listing("tpl-isx"));
            assertThrows(IncusClient.DanglingRecordException.class, () -> client.delete("tpl-isx-rebuilding", true));
        }
        assertEquals("Running", daemon.instance("tpl-isx-rebuilding").path("status").asText());
    }

    @Test
    void aDeleteOnAnotherThreadDuringAnOpenBatchListsThePoolAfresh() throws Exception {
        // The batch's listing still shows tpl-x, whose subvolume a half-done rename has since moved.
        var daemon = new FakeIncusDaemon().container("dev-1", Map.of()).container("tpl-x", Map.of());
        var client = daemon.client();
        var current = new AtomicReference<>(listing("dev-1", "tpl-x"));
        client.subvolumeLister = pool -> current.get();

        try (var batch = client.deleteBatch()) {
            client.delete("dev-1", false);
            current.set(listing("tpl-x-rebuilding"));
            var other = new AtomicReference<Throwable>();
            var thread = Thread.ofPlatform().start(() -> {
                try {
                    client.delete("tpl-x", false);
                } catch (Throwable t) {
                    other.set(t);
                }
            });
            thread.join();
            assertInstanceOf(IncusClient.DanglingRecordException.class, other.get());
        }
        assertTrue(client.exists("tpl-x"));
    }

    @Test
    void aBatchDeleteAfterARenameOnAnotherThreadListsThePoolAfresh() throws Exception {
        // The batch's own thread listed tpl-x; a rename on another thread then moved its
        // subvolume to tpl-x-rebuilding, leaving the tpl-x record without one.
        var daemon = new FakeIncusDaemon().container("dev-1", Map.of()).container("tpl-x", Map.of())
                .container("old", Map.of());
        var client = daemon.client();
        var current = new AtomicReference<>(listing("dev-1", "tpl-x", "old"));
        client.subvolumeLister = pool -> current.get();

        try (var batch = client.deleteBatch()) {
            client.delete("dev-1", false);
            var renamer = Thread.ofPlatform().start(() -> {
                current.set(listing("tpl-x-rebuilding", "old-2"));
                client.rename("old", "old-2");
            });
            renamer.join();
            assertThrows(IncusClient.DanglingRecordException.class, () -> client.delete("tpl-x", false));
        }
        assertTrue(client.exists("tpl-x"));
    }

    @Test
    void aBatchDeleteAfterAnotherProcessRenamedListsThePoolAfresh() {
        // isx clean lists tpl-x; an isx build in another process swaps its rebuild in, and the
        // rename moves the record but leaves the subvolume at tpl-x-rebuilding (#3298).
        var daemon = new FakeIncusDaemon().container("dev-1", Map.of()).container("tpl-x", Map.of());
        var client = daemon.client();
        var current = new AtomicReference<>(listing("dev-1", "tpl-x"));
        var listings = new AtomicInteger();
        client.subvolumeLister = pool -> {
            listings.incrementAndGet();
            return current.get();
        };

        try (var batch = client.deleteBatch()) {
            client.delete("dev-1", false);
            current.set(listing("tpl-x-rebuilding"));
            daemon.renamedByAnotherProcess();
            assertThrows(IncusClient.DanglingRecordException.class, () -> client.delete("tpl-x", false));
        }

        assertEquals(2, listings.get());
        assertTrue(client.exists("tpl-x"));
    }

    @Test
    void theHostRenameTokenIsSharedThroughItsFile(@TempDir Path dir) throws Exception {
        var file = dir.resolve("locks/instance-renames");
        var batch = new RenameGeneration.OnDisk(file);
        var renamer = new RenameGeneration.OnDisk(file);
        assertEquals("", batch.read(), "no rename yet");

        renamer.bump();
        var seen = batch.read();
        assertNotEquals("", seen);
        assertEquals(seen, batch.read(), "unchanged until the next rename");
        renamer.bump();
        assertNotEquals(seen, batch.read());

        // A token that cannot be read never matches, so the batch lists afresh
        Files.delete(file);
        Files.createDirectory(file);
        assertNotEquals(batch.read(), batch.read());
    }

    @Test
    void aRenameDuringAnOpenDeleteBatchListsThePoolAfresh() {
        // The TUI deletes in the background while a rename runs on the same client: the batch's
        // listing predates the rename, so it must not say the renamed record lost its storage.
        var daemon = new FakeIncusDaemon().container("dev-1", Map.of()).container("tpl-x-rebuilding", Map.of());
        var client = daemon.client();
        var current = new AtomicReference<>(listing("dev-1", "tpl-x-rebuilding"));
        client.subvolumeLister = pool -> current.get();

        try (var batch = client.deleteBatch()) {
            client.delete("dev-1", false);
            current.set(listing("tpl-x"));
            client.rename("tpl-x-rebuilding", "tpl-x");
            assertEquals(Optional.of(true), client.storageOnDisk("tpl-x"));
        }

        assertTrue(client.exists("tpl-x"));
    }

    private static FakeIncusDaemon offCowPool() {
        return new FakeIncusDaemon().pool("default", "dir").pool("cow", "btrfs").container("dev-1", Map.of());
    }

    @Test
    void moveToPoolPutsTheRootDiskOnTheNewPool() {
        var daemon = offCowPool().containerSubvolumes("dev-1");
        var client = daemon.client();

        client.moveToPool("dev-1", "cow");

        assertTrue(daemon.requests().contains("POST /1.0/instances/dev-1"), daemon.requests().toString());
        assertEquals("cow", client.listInstanceRoots().getFirst().pool());
    }

    @Test
    void moveToPoolChecksTheSubvolumeArrived() {
        // The record moved; the new pool has no subvolume under its name.
        var client = offCowPool().containerSubvolumes("dev-1-moving").client();

        var e = assertThrows(IncusException.class, () -> client.moveToPool("dev-1", "cow"));
        assertTrue(e.getMessage().contains("left its storage behind"), e.getMessage());
    }

    @Test
    void moveToPoolWaitsOutACopyLongerThanOnePoll() {
        // Incus answers a /wait that times out with the copy still running (#1089)
        var daemon = offCowPool().operationsAnswer("Running", "Running").containerSubvolumes("dev-1");
        var client = daemon.client();

        client.moveToPool("dev-1", "cow");

        assertEquals(3, daemon.requests().stream().filter(r -> r.contains("/wait")).count(),
                daemon.requests().toString());
    }

    @Test
    void scanIsEmptyWhenThePoolCannotBeListed() {
        var client = new FakeIncusDaemon().container("dev-1", Map.of()).client();
        client.subvolumeLister = pool -> null;
        assertTrue(client.scanSubvolumes().isEmpty());
    }
}
