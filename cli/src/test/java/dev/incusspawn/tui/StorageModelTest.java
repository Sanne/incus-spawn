package dev.incusspawn.tui;

import dev.incusspawn.command.CleanCommand;
import dev.incusspawn.command.InstanceListing.InstanceInfo;
import dev.incusspawn.command.InstanceListing.TemplateInfo;
import dev.incusspawn.incus.BtrfsUsage;
import dev.incusspawn.incus.BtrfsUsage.PoolSnapshot;
import dev.incusspawn.incus.BtrfsUsage.SubvolumeInfo;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceSubvolumes;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tui.StorageModel.RowKind;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link StorageModel}: CoW lineage tree construction, ghost parent synthesis
 * (both exact btrfs UUID lineage and metadata fallback), orphan placement inside the tree,
 * non-double-counted sizing, pool buckets and host cache separation.
 */
class StorageModelTest {

    private static final long MIB = 1024L * 1024;
    private static final long GIB = 1024L * MIB;
    private static final LocalDateTime NOW = LocalDateTime.of(2027, 1, 1, 12, 0, 0);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private static String minsAgo(long m) {
        return NOW.minusMinutes(m).format(STAMP);
    }

    private static TemplateInfo tpl(String name, String parent, long minsAgo, long rfer) {
        return new TemplateInfo(name, "", minsAgo(minsAgo), "container", "1.0", "sha-" + name, "",
                parent == null ? "" : parent, 0, rfer, "container");
    }

    private static InstanceInfo inst(String name, String parent, long minsAgo, long excl, long inheritedRfer, String type) {
        return new InstanceInfo(name, "Running", "-", parent, minsAgo(minsAgo), "container", parent,
                "", "", "", "", "proxy", "x86_64", "1.0", "sha-old", type, "", "", "",
                excl, inheritedRfer, "container", false, null, false, null);
    }

    @Test
    void groupsOlderInstancesUnderGhostParentAndReconcilesPoolTotal() {
        var templates = List.of(
                tpl("tpl-minimal", null, 12, 129 * MIB),
                tpl("tpl-isx-base", "tpl-minimal", 9, 129 * MIB + 2867 * MIB),
                tpl("tpl-isx-claude", "tpl-isx-base", 8, 129 * MIB + 2867 * MIB + 350 * MIB));
        var instances = List.of(
                inst("isx-claude-fresh", "tpl-isx-claude", 3, 136 * 1024, 3346 * MIB, Metadata.TYPE_CLONE),
                inst("isx-claude-old-1", "tpl-isx-claude", 7 * 24 * 60, 224 * MIB, 3300 * MIB, Metadata.TYPE_CLONE),
                inst("isx-claude-old-2", "tpl-isx-claude", 7 * 24 * 60, 278 * MIB, 3300 * MIB, Metadata.TYPE_CLONE),
                inst("isx-claude-old-3", "tpl-isx-claude", 4 * 24 * 60, 3277 * MIB, 3300 * MIB, Metadata.TYPE_CLONE));

        long oldBase = 3300 * MIB;
        var btrfs = new PoolSnapshot(
                List.of(
                        new SubvolumeInfo(1, "containers", "tpl-minimal", "u-min", "u-img", 129 * MIB, 16384),
                        new SubvolumeInfo(2, "containers", "tpl-isx-base", "u-base", "u-min", 129 * MIB + 2867 * MIB, 16384),
                        new SubvolumeInfo(3, "containers", "tpl-isx-claude", "u-claude", "u-base", 129 * MIB + 2867 * MIB + 350 * MIB, 16384),
                        new SubvolumeInfo(4, "containers", "isx-claude-fresh", "u-fresh", "u-claude", 129 * MIB + 2867 * MIB + 350 * MIB + 136 * 1024, 136 * 1024),
                        new SubvolumeInfo(5, "containers", "isx-claude-old-1", "u-o1", "u-old-claude", oldBase + 224 * MIB, 224 * MIB),
                        new SubvolumeInfo(6, "containers", "isx-claude-old-2", "u-o2", "u-old-claude", oldBase + 278 * MIB, 278 * MIB),
                        new SubvolumeInfo(7, "containers", "isx-claude-old-3", "u-o3", "u-old-claude", oldBase + 3277 * MIB, 3277 * MIB)),
                List.of(new SubvolumeInfo(8, "custom", "default_dnf-cache", "u-dnf", "", 1100 * MIB, 1100 * MIB)),
                List.of(new SubvolumeInfo(0, "images", "deadbeef", "u-img", "", 129 * MIB, 16384)),
                List.of(), BtrfsUsage.PendingCleanup.NONE, true);

        var input = new StorageModel.Input(
                "cow", new IncusClient.PoolUsage(14 * GIB, 60 * GIB), false, true,
                templates, instances,
                Map.of("tpl-isx-base", "tpl-minimal", "tpl-isx-claude", "tpl-isx-base"),
                btrfs, false, Set.of(),
                List.of(),
                List.of(new IncusClient.ImageInfo("deadbeef", 160 * MIB, List.of("fedora-45"))),
                true, GIB,
                Path.of("/home/user/.cache/incus-spawn"),
                List.of(new CleanCommand.HostCacheBucket("registry", Path.of("/home/user/.cache/incus-spawn/registry"), 800 * MIB, 40, false)),
                NOW);

        var b = StorageModel.build(input);

        // Find the ghost node and verify its hint, shared weight, and destroy targets
        var ghost = b.rows().stream().filter(r -> r.kind() == RowKind.GHOST).findFirst().orElseThrow();
        assertEquals("tpl-isx-claude (previous build)", ghost.name());
        long image = 129 * MIB; // the rebuilt tpl-minimal shares it with the old one, and its row counts it
        assertEquals(oldBase - image, ghost.diskBytes());
        assertEquals(3, ghost.destroyNames().size());
        assertTrue(ghost.destroyNames().containsAll(List.of("isx-claude-old-1", "isx-claude-old-2", "isx-claude-old-3")));
        assertEquals(oldBase - image + 224 * MIB + 278 * MIB + 3277 * MIB, ghost.totalReclaimBytes());

        // Verify fresh instance sits under live tpl-isx-claude, not under the ghost
        var fresh = b.rows().stream().filter(r -> r.name().equals("isx-claude-fresh")).findFirst().orElseThrow();
        assertTrue(fresh.treePrefix().endsWith("└─ "));

        // Verify DNF cache carries its btrfs size and appliance reserve is exact 1 GiB
        var dnf = b.rows().stream().filter(r -> r.kind() == RowKind.DNF_CACHE).findFirst().orElseThrow();
        assertEquals(1100 * MIB, dnf.diskBytes());
        var reserve = b.rows().stream().filter(r -> r.kind() == RowKind.RESERVE).findFirst().orElseThrow();
        assertEquals(GIB, reserve.diskBytes());
        assertFalse(reserve.approximate());

        // Verify pool rows sum exactly to 14 GiB (with Metadata & other absorbing the remainder)
        long poolSum = b.rows().stream()
                .takeWhile(r -> r.kind() != RowKind.SECTION)
                .filter(r -> r.diskBytes() > 0)
                .mapToLong(StorageModel.StorageRow::diskBytes)
                .sum();
        assertEquals(14 * GIB, poolSum);

        // Verify host cache appears AFTER the section divider and is outside poolSum
        int sectionIdx = -1;
        for (int i = 0; i < b.rows().size(); i++) if (b.rows().get(i).kind() == RowKind.SECTION) sectionIdx = i;
        assertTrue(sectionIdx > 0);
        assertEquals(RowKind.HOST_CACHE_ROOT, b.rows().get(sectionIdx + 1).kind());
        assertEquals(800 * MIB, b.rows().get(sectionIdx + 1).diskBytes());
    }

    @Test
    void separatesTwoDistinctDeletedGenerationsByUuid() {
        var templates = List.of(tpl("tpl-dev", null, 5, 500 * MIB));
        var instances = List.of(
                inst("gen1-a", "tpl-dev", 1000, 10 * MIB, 400 * MIB, Metadata.TYPE_CLONE),
                inst("gen1-b", "tpl-dev", 900, 20 * MIB, 400 * MIB, Metadata.TYPE_CLONE),
                inst("gen2-a", "tpl-dev", 500, 30 * MIB, 450 * MIB, Metadata.TYPE_CLONE),
                inst("gen2-b", "tpl-dev", 400, 40 * MIB, 450 * MIB, Metadata.TYPE_CLONE));
        var btrfs = new PoolSnapshot(
                List.of(
                        new SubvolumeInfo(1, "containers", "tpl-dev", "u-now", "", 500 * MIB, 500 * MIB),
                        new SubvolumeInfo(2, "containers", "gen1-a", "u-1a", "u-gen1", 410 * MIB, 10 * MIB),
                        new SubvolumeInfo(3, "containers", "gen1-b", "u-1b", "u-gen1", 420 * MIB, 20 * MIB),
                        new SubvolumeInfo(4, "containers", "gen2-a", "u-2a", "u-gen2", 480 * MIB, 30 * MIB),
                        new SubvolumeInfo(5, "containers", "gen2-b", "u-2b", "u-gen2", 490 * MIB, 40 * MIB)),
                List.of(), List.of(), List.of(), BtrfsUsage.PendingCleanup.NONE, true);

        var b = StorageModel.build(new StorageModel.Input(
                "cow", new IncusClient.PoolUsage(2 * GIB, 20 * GIB), false, true,
                templates, instances, Map.of(), btrfs, false, Set.of(),
                List.of(), List.of(), false, 0, Path.of("/tmp/cache"), List.of(), NOW));

        var ghosts = b.rows().stream().filter(r -> r.kind() == RowKind.GHOST).toList();
        assertEquals(2, ghosts.size());
        assertTrue(ghosts.stream().anyMatch(g -> g.diskBytes() == 400 * MIB && g.destroyNames().size() == 2));
        assertTrue(ghosts.stream().anyMatch(g -> g.diskBytes() == 450 * MIB && g.destroyNames().size() == 2));
    }

    @Test
    void placesOrphansInTreeUnderMatchingLiveOrGhostParentAndExcludesFromGhostDestroy() {
        var templates = List.of(tpl("tpl-base", null, 10, 200 * MIB));
        var instances = List.of(
                inst("live-from-old", "tpl-old", 100, 50 * MIB, 300 * MIB, Metadata.TYPE_CLONE),
                inst("bad-build", "tpl-base", 5, 120 * MIB, -1, Metadata.TYPE_FAILED_BUILD));
        var btrfs = new PoolSnapshot(
                List.of(
                        new SubvolumeInfo(1, "containers", "tpl-base", "u-base", "", 200 * MIB, 16384),
                        new SubvolumeInfo(2, "containers", "bad-build", "u-bad", "u-base", 320 * MIB, 120 * MIB),
                        new SubvolumeInfo(3, "containers", "orphan-under-base", "u-ob", "u-base", 280 * MIB, 80 * MIB),
                        new SubvolumeInfo(4, "containers", "live-from-old", "u-lo", "u-deleted", 350 * MIB, 50 * MIB),
                        new SubvolumeInfo(5, "containers", "orphan-under-old", "u-oo", "u-deleted", 340 * MIB, 40 * MIB),
                        new SubvolumeInfo(6, "containers", "orphan-root", "u-or", "", 150 * MIB, 150 * MIB)),
                List.of(), List.of(), List.of(), BtrfsUsage.PendingCleanup.NONE, true);

        var orphans = Set.of(
                new InstanceSubvolumes.Ref(InstanceSubvolumes.Kind.CONTAINER, "orphan-under-base"),
                new InstanceSubvolumes.Ref(InstanceSubvolumes.Kind.CONTAINER, "orphan-under-old"),
                new InstanceSubvolumes.Ref(InstanceSubvolumes.Kind.CONTAINER, "orphan-root"));

        var b = StorageModel.build(new StorageModel.Input(
                "cow", new IncusClient.PoolUsage(2 * GIB, 20 * GIB), false, true,
                templates, instances, Map.of(), btrfs, false, orphans,
                List.of(), List.of(), false, 0, Path.of("/tmp/cache"), List.of(), NOW));

        // orphan-under-base and bad-build are indented under tpl-base
        var orphanUnderBase = b.rows().stream().filter(r -> r.name().equals("orphan-under-base")).findFirst().orElseThrow();
        assertEquals(RowKind.ORPHAN, orphanUnderBase.kind());
        assertFalse(orphanUnderBase.treePrefix().isEmpty(), "orphan should be nested under tpl-base");
        assertEquals(80 * MIB, orphanUnderBase.diskBytes());

        var failedBuild = b.rows().stream().filter(r -> r.name().equals("bad-build")).findFirst().orElseThrow();
        assertEquals(RowKind.FAILED_BUILD, failedBuild.kind());
        assertFalse(failedBuild.treePrefix().isEmpty());

        // orphan-root sits at tree root
        var orphanRoot = b.rows().stream().filter(r -> r.name().equals("orphan-root")).findFirst().orElseThrow();
        assertEquals("", orphanRoot.treePrefix());
        assertEquals(150 * MIB, orphanRoot.diskBytes());

        // ghost tpl-old (deleted) has both live-from-old and orphan-under-old as children,
        // and the orphan keeps it, so F8 offers nothing and says what does
        var ghost = b.rows().stream().filter(r -> r.kind() == RowKind.GHOST).findFirst().orElseThrow();
        assertEquals("tpl-old (deleted)", ghost.name());
        assertEquals(300 * MIB, ghost.diskBytes());
        assertEquals(List.of(), ghost.destroyNames());
        assertEquals("orphan orphan-under-old", ghost.keptBy());
        assertTrue(ghost.note().contains("1 instance, 1 orphan"), ghost.note());
    }

    @Test
    void singleSurvivingChildUnderGhostDoesNotDoubleCount() {
        var instances = List.of(
                inst("sole-survivor", "deleted-box", 60, 500 * MIB, 400 * MIB, Metadata.TYPE_CLONE));
        var btrfs = new PoolSnapshot(
                List.of(new SubvolumeInfo(1, "containers", "sole-survivor", "u-s", "u-gone", 500 * MIB, 500 * MIB)),
                List.of(), List.of(), List.of(), BtrfsUsage.PendingCleanup.NONE, true);

        var b = StorageModel.build(new StorageModel.Input(
                "cow", new IncusClient.PoolUsage(600 * MIB, 10 * GIB), false, true,
                List.of(), instances, Map.of(), btrfs, false, Set.of(),
                List.of(), List.of(), false, 0, Path.of("/tmp/cache"), List.of(), NOW));

        var ghost = b.rows().stream().filter(r -> r.kind() == RowKind.GHOST).findFirst().orElseThrow();
        assertEquals("deleted-box (deleted)", ghost.name());
        assertEquals(-1, ghost.diskBytes(), "sole child already counts the space in its excl");
        assertTrue(ghost.note().contains("sole-survivor"), ghost.note());
    }

    @Test
    void metadataFallbackSynthesizesGhostWithoutBtrfsUuidsAndLabelsSharedHostDisk() {
        var templates = List.of(tpl("tpl-claude", null, 5, 1000 * MIB));
        var instances = List.of(
                inst("old-1", "tpl-claude", 1000, 100 * MIB, 900 * MIB, Metadata.TYPE_CLONE),
                inst("old-2", "tpl-claude", 900, 200 * MIB, 900 * MIB, Metadata.TYPE_CLONE));

        var b = StorageModel.build(new StorageModel.Input(
                "cow", new IncusClient.PoolUsage(100 * GIB, 500 * GIB), true, true,
                templates, instances, Map.of(), null, false, Set.of(),
                List.of(), List.of(), false, 0, Path.of("/tmp/cache"), List.of(), NOW));

        var ghost = b.rows().stream().filter(r -> r.kind() == RowKind.GHOST).findFirst().orElseThrow();
        assertEquals("tpl-claude (previous build)", ghost.name());
        assertEquals(900 * MIB, ghost.diskBytes(), "fallback uses inherited DISK_REFERENCED stamp");
        assertEquals(2, ghost.destroyNames().size());

        var overhead = b.rows().stream().filter(r -> r.kind() == RowKind.OVERHEAD).findFirst().orElseThrow();
        assertEquals("Other files on host filesystem", overhead.name());
    }

    @Test
    void staleTemplateUnderGhostKeepsFullWeightAsSoleChildAndIsNeverBundledInGhostDestroy() {
        // tpl-base was rebuilt (now 4G); tpl-child was built from the previous 3G tpl-base and added 400M.
        // Case 1: tpl-child is the sole child under the ghost -> must keep its full 3.4G (not subtract new 4G tpl-base!).
        var templates = List.of(
                tpl("tpl-base", null, 5, 4000 * MIB),
                tpl("tpl-child", "tpl-base", 1000, 3400 * MIB));
        var soleBtrfs = new PoolSnapshot(
                List.of(
                        new SubvolumeInfo(1, "containers", "tpl-base", "u-base-new", "", 4000 * MIB, 4000 * MIB),
                        new SubvolumeInfo(2, "containers", "tpl-child", "u-child", "u-base-old", 3400 * MIB, 3400 * MIB)),
                List.of(), List.of(), List.of(), BtrfsUsage.PendingCleanup.NONE, true);

        var sole = StorageModel.build(new StorageModel.Input(
                "cow", new IncusClient.PoolUsage(8 * GIB, 60 * GIB), false, true,
                templates, List.of(), Map.of("tpl-child", "tpl-base"), soleBtrfs, false, Set.of(),
                List.of(), List.of(), false, 0, Path.of("/tmp/cache"), List.of(), NOW));

        var soleGhost = sole.rows().stream().filter(r -> r.kind() == RowKind.GHOST).findFirst().orElseThrow();
        assertEquals(-1, soleGhost.diskBytes());
        assertTrue(soleGhost.destroyNames().isEmpty(), "templates must never be bundled into ghost F8 batch destroy");
        var soleChild = sole.rows().stream().filter(r -> r.name().equals("tpl-child")).findFirst().orElseThrow();
        assertEquals(3400 * MIB, soleChild.diskBytes());

        // Case 2: tpl-child (with child inst-c) AND sibling inst-s share the 3G ghost -> ghost holds 3G and
        // tpl-child its 400M layer. tpl-child stays and keeps the ghost, so destroying either instance would not free it.
        var instances = List.of(
                inst("inst-c", "tpl-child", 500, 50 * MIB, 3400 * MIB, Metadata.TYPE_CLONE),
                inst("inst-s", "tpl-base", 500, 200 * MIB, 3000 * MIB, Metadata.TYPE_CLONE));
        var sharedBtrfs = new PoolSnapshot(
                List.of(
                        new SubvolumeInfo(1, "containers", "tpl-base", "u-base-new", "", 4000 * MIB, 4000 * MIB),
                        new SubvolumeInfo(2, "containers", "tpl-child", "u-child", "u-base-old", 3400 * MIB, 16384),
                        new SubvolumeInfo(3, "containers", "inst-c", "u-ic", "u-child", 3450 * MIB, 50 * MIB),
                        new SubvolumeInfo(4, "containers", "inst-s", "u-is", "u-base-old", 3200 * MIB, 200 * MIB)),
                List.of(), List.of(), List.of(), BtrfsUsage.PendingCleanup.NONE, true);

        var shared = StorageModel.build(new StorageModel.Input(
                "cow", new IncusClient.PoolUsage(8 * GIB, 60 * GIB), false, true,
                templates, instances, Map.of("tpl-child", "tpl-base"), sharedBtrfs, false, Set.of(),
                List.of(), List.of(), false, 0, Path.of("/tmp/cache"), List.of(), NOW));

        var sharedGhost = shared.rows().stream().filter(r -> r.kind() == RowKind.GHOST).findFirst().orElseThrow();
        assertEquals(3000 * MIB, sharedGhost.diskBytes());
        assertEquals(List.of(), sharedGhost.destroyNames());
        assertEquals("tpl-child", sharedGhost.keptBy());
        assertTrue(sharedGhost.note().contains("1 template, 1 instance"), sharedGhost.note());
        var sharedChild = shared.rows().stream().filter(r -> r.name().equals("tpl-child")).findFirst().orElseThrow();
        assertEquals(400 * MIB, sharedChild.diskBytes());
    }

    private static SubvolumeInfo sub(String name, String uuid, String parentUuid, long rferMib, long exclMib) {
        return new SubvolumeInfo(1, "containers", name, uuid, parentUuid, rferMib * MIB, exclMib * MIB);
    }

    private static InstanceInfo onPool(InstanceInfo i, String pool) {
        var listed = io.hyperfoil.tools.jjq.value.JqValues.parse(
                "{\"expanded_devices\":{\"root\":{\"type\":\"disk\",\"path\":\"/\",\"pool\":\"" + pool + "\"}}}");
        return new InstanceInfo(i.name(), i.status(), i.project(), i.profile(), i.created(), i.runtime(), i.parent(), i.limitsCpu(),
                i.limitsMemory(), i.rootSize(), i.ipv4(), i.networkMode(), i.architecture(), i.buildVersion(), i.definitionSha(),
                i.type(), i.buildSourceJson(), i.pendingOp(), i.defaultAction(), i.diskUsage(), i.referencedBytes(), i.instanceMode(),
                i.kvmEnabled(), i.mcp(), i.mcpCaller(), listed);
    }

    private static InstanceInfo clone(String name, String parent, long minsAgo) {
        return inst(name, parent, minsAgo, -1, -1, Metadata.TYPE_CLONE);
    }

    /** {@code template} after an update put a copy of it in its place {@code minsAgo}. */
    private static TemplateInfo updated(TemplateInfo t, long minsAgo) {
        return new TemplateInfo(t.name(), t.description(), t.buildStatus(), t.runtime(), t.buildVersion(), t.definitionSha(),
                t.pendingOp(), t.parent(), t.diskUsage(), t.referencedBytes(), t.instanceMode(), minsAgo(minsAgo), "");
    }

    private static StorageModel.Breakdown build(long usedMib, List<TemplateInfo> templates, List<InstanceInfo> instances,
                                                SubvolumeInfo... subvolumes) {
        return build(usedMib, templates, instances, List.of(), subvolumes);
    }

    private static StorageModel.Breakdown build(long usedMib, List<TemplateInfo> templates, List<InstanceInfo> instances,
                                                List<SubvolumeInfo> snapshots, SubvolumeInfo... subvolumes) {
        return StorageModel.build(new StorageModel.Input(
                "cow", new IncusClient.PoolUsage(usedMib * MIB, 20 * GIB), false, false,
                templates, instances, Map.of("tpl-dev", "tpl-base"),
                new PoolSnapshot(List.of(subvolumes), List.of(), List.of(), snapshots, BtrfsUsage.PendingCleanup.NONE,
                        List.of(subvolumes).stream().anyMatch(v -> !v.uuid().isEmpty())),
                false, Set.of(), List.of(), List.of(), false, 0, Path.of("/tmp/cache"), List.of(), NOW));
    }

    private static StorageModel.StorageRow row(StorageModel.Breakdown b, String name) {
        return b.rows().stream().filter(r -> r.name().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError(name + " not in " + names(b)));
    }

    private static List<String> names(StorageModel.Breakdown b) {
        return b.rows().stream().map(StorageModel.StorageRow::itemText).toList();
    }

    /** The row {@code name} hangs under, by the depth of their tree prefixes; null at the root. */
    private static String parentOf(StorageModel.Breakdown b, String name) {
        int at = b.rows().indexOf(row(b, name));
        int depth = row(b, name).treePrefix().length();
        for (int i = at - 1; i >= 0; i--) {
            if (b.rows().get(i).treePrefix().length() < depth) return b.rows().get(i).name();
        }
        return null;
    }

    private static boolean hasGhost(StorageModel.Breakdown b) {
        return b.rows().stream().anyMatch(r -> r.kind() == RowKind.GHOST);
    }

    /** tpl-base lives on and only tpl-dev was rebuilt, so what its old build shares with tpl-base is not pinned by it. */
    @Test
    void aGhostCountsOnlyWhatNoLiveTemplateHolds() {
        var b = build(422,
                List.of(tpl("tpl-base", null, 2000, 300 * MIB), tpl("tpl-dev", "tpl-base", 5, 350 * MIB)),
                List.of(clone("old-1", "tpl-dev", 1000), clone("old-2", "tpl-dev", 900)),
                sub("tpl-base", "u-base", "", 300, 0), sub("tpl-dev", "u-dev", "u-base", 350, 50),
                sub("old-1", "u-1", "u-dev-old", 360, 10), sub("old-2", "u-2", "u-dev-old", 360, 10));

        var ghost = row(b, "tpl-dev (previous build)");
        assertEquals(50 * MIB, ghost.diskBytes());
        assertEquals(70 * MIB, ghost.totalReclaimBytes());
        assertEquals(2 * MIB, row(b, "Metadata & other").diskBytes());
    }

    /** With tpl-base rebuilt too, the live one shares nothing with tpl-dev's old build. */
    @Test
    void anAncestorRebuiltSinceIsNotSubtractedFromAGhost() {
        var b = build(800,
                List.of(tpl("tpl-base", null, 10, 300 * MIB), tpl("tpl-dev", "tpl-base", 5, 350 * MIB)),
                List.of(clone("old-1", "tpl-dev", 1000), clone("old-2", "tpl-dev", 900)),
                sub("tpl-base", "u-base", "", 300, 0), sub("tpl-dev", "u-dev", "u-base", 350, 50),
                sub("old-1", "u-1", "u-dev-old", 360, 10), sub("old-2", "u-2", "u-dev-old", 360, 10));
        assertEquals(350 * MIB, row(b, "tpl-dev (previous build)").diskBytes());
    }

    /** A deleted instance has no definition: its copies name the template they all came from. */
    @Test
    void aDeletedInstanceDoesNotCountTheTemplateItWasBranchedFrom() {
        var copies = List.of("copy-1", "copy-2").stream().map(n -> new InstanceInfo(n, "Stopped", "-", "tpl-base", minsAgo(50),
                "container", "old-box", "", "", "", "", "proxy", "x86_64", "1.0", "sha", Metadata.TYPE_CLONE, "", "", "",
                -1, -1, "container", false, null, false, null)).toList();
        var b = build(360, List.of(tpl("tpl-base", null, 2000, 300 * MIB)), copies,
                sub("tpl-base", "u-base", "", 300, 0),
                sub("copy-1", "u-1", "u-box", 345, 5), sub("copy-2", "u-2", "u-box", 345, 5));
        assertEquals(40 * MIB, row(b, "old-box (deleted)").diskBytes());
        assertEquals(50 * MIB, row(b, "old-box (deleted)").totalReclaimBytes());
    }

    /** tpl-dev is in use and keeps its old tpl-base: destroying its branches would free nothing of it. */
    @Test
    void instancesOfALiveTemplateAreNeverOfferedToFreeItsDeletedParent() {
        var b = build(900,
                List.of(tpl("tpl-base", null, 5, 300 * MIB), tpl("tpl-dev", "tpl-base", 1000, 350 * MIB)),
                List.of(clone("work1", "tpl-dev", 100), clone("work2", "tpl-dev", 90)),
                sub("tpl-base", "u-base", "", 300, 300), sub("tpl-dev", "u-dev", "u-base-old", 350, 0),
                sub("work1", "u-1", "u-dev", 360, 10), sub("work2", "u-2", "u-dev", 360, 10));
        var ghost = row(b, "tpl-base (previous build)");
        assertEquals(List.of(), ghost.destroyNames());
        assertEquals(-1, ghost.totalReclaimBytes());
        assertEquals("tpl-dev", parentOf(b, "work1"));
    }

    /** isx update-all swaps in a copy of the template itself, whose parent is the version it replaced. */
    @Test
    void anUpdatedTemplateStaysUnderItsLiveParent() {
        var base = tpl("tpl-base", null, 2000, 300 * MIB);
        var dev = tpl("tpl-dev", "tpl-base", 1000, 350 * MIB);
        SubvolumeInfo[] subvolumes = {sub("tpl-base", "u-base", "", 300, 0), sub("tpl-dev", "u-dev-2", "u-dev-1", 350, 50)};
        for (var templates : List.of(List.of(base, dev), List.of(base, updated(dev, 10)),
                List.of(updated(base, 12), updated(dev, 10)))) {
            var b = build(360, templates, List.of(), subvolumes);
            assertFalse(hasGhost(b), names(b).toString());
            assertEquals("tpl-base", parentOf(b, "tpl-dev"));
            assertEquals(50 * MIB, row(b, "tpl-dev").diskBytes());
        }
    }

    /** The instances made before the update hold the template's own earlier version, and only what the update replaced is pinned. */
    @Test
    void theVersionAnUpdateReplacedIsNamedAfterTheTemplate() {
        var b = build(382,
                List.of(tpl("tpl-base", null, 2000, 300 * MIB), updated(tpl("tpl-dev", "tpl-base", 1000, 350 * MIB), 10)),
                List.of(clone("old-1", "tpl-dev", 500), clone("old-2", "tpl-dev", 400), clone("new-1", "tpl-dev", 5)),
                sub("tpl-base", "u-base", "", 300, 0), sub("tpl-dev", "u-dev-2", "u-dev-1", 350, 10),
                sub("old-1", "u-1", "u-dev-1", 360, 10), sub("old-2", "u-2", "u-dev-1", 360, 10),
                sub("new-1", "u-3", "u-dev-2", 350, 0));
        assertEquals("tpl-base", parentOf(b, "tpl-dev"));
        assertEquals("tpl-dev", parentOf(b, "new-1"));
        var ghost = row(b, "tpl-dev (previous build)");
        assertEquals(List.of("old-1", "old-2"), ghost.destroyNames());
        assertEquals(10 * MIB, ghost.diskBytes());
        assertEquals(1, b.rows().stream().filter(r -> r.kind() == RowKind.GHOST).count());
    }

    /** Updated, and then its parent was rebuilt: the deleted parent it still holds is named, not the version the update replaced. */
    @Test
    void anUpdatedTemplateWhoseParentWasRebuiltHoldsThePreviousParent() {
        var b = build(700,
                List.of(tpl("tpl-base", null, 5, 300 * MIB), updated(tpl("tpl-dev", "tpl-base", 1000, 350 * MIB), 100)),
                List.of(clone("old-1", "tpl-dev", 500)),
                sub("tpl-base", "u-base", "", 300, 300), sub("tpl-dev", "u-dev-2", "u-dev-1", 350, 10),
                sub("old-1", "u-1", "u-dev-1", 360, 20));
        assertEquals("tpl-base (previous build)", parentOf(b, "tpl-dev"));
        assertEquals("tpl-dev (previous build)", parentOf(b, "old-1"));
    }

    /** Restoring a snapshot makes the instance a copy of it, whether the snapshot is still there or not. */
    @Test
    void anInstanceRestoredFromASnapshotStaysUnderItsTemplate() {
        var snapshot = new SubvolumeInfo(9, "containers-snapshots", "work/snap0", "u-snap", "u-work-1", 360 * MIB, 0);
        for (var snapshots : List.of(List.of(snapshot), List.<SubvolumeInfo>of())) {
            var b = build(400, List.of(tpl("tpl-base", null, 2000, 300 * MIB)),
                    List.of(clone("work", "tpl-base", 100), clone("copy", "work", 50)), snapshots,
                    sub("tpl-base", "u-base", "", 300, 0), sub("work", "u-work-2", "u-snap", 360, 10),
                    sub("copy", "u-copy", "u-work-2", 365, 5));
            assertFalse(hasGhost(b), names(b).toString());
            assertEquals("tpl-base", parentOf(b, "work"));
            assertEquals("work", parentOf(b, "copy"));
        }
    }

    /** Neither a deleted subvolume's shared bytes nor image files kept outside the pool are in the pool's usage twice. */
    @Test
    void deletionsAndImageFilesCountOnlyWhatTheyTakeInThePool() {
        var images = List.of(new IncusClient.ImageInfo("deadbeef", 160 * MIB, List.of("fedora-45")));
        var btrfs = new PoolSnapshot(List.of(sub("tpl-base", "u-base", "u-img", 300, 0)), List.of(),
                List.of(new SubvolumeInfo(2, "images", "deadbeef", "u-img", "", 300 * MIB, MIB)), List.of(),
                new BtrfsUsage.PendingCleanup(2, 640 * MIB, 40 * MIB), true);
        for (boolean filesInPool : List.of(true, false)) {
            var b = StorageModel.build(new StorageModel.Input("cow", new IncusClient.PoolUsage(GIB, 20 * GIB), false, filesInPool,
                    List.of(tpl("tpl-base", null, 10, 300 * MIB)), List.of(), Map.of(), btrfs, false, Set.of(),
                    List.of(), images, false, 0, Path.of("/tmp/cache"), List.of(), NOW));
            assertEquals(40 * MIB, row(b, "Pending deletions").diskBytes());
            var image = row(b, "Cached base images");
            assertEquals((filesInPool ? 161 : 1) * MIB, image.diskBytes());
            assertEquals(161 * MIB, image.totalReclaimBytes(), "cleaning deletes the file wherever it is");
            assertEquals(!filesInPool, image.note().contains("outside the pool"), image.note());
        }
    }

    /**
     * What btrfs printed (its UUIDs shortened) after old-1 and old-2 were branched from tpl-dev, tpl-dev was
     * rebuilt with 30M on tpl-base, new-1 branched from it, and then tpl-dev updated in place and work
     * restored from its snapshot, as isx and Incus do them.
     */
    @Test
    void readsTheLineageARealBtrfsReports() {
        var btrfs = BtrfsUsage.parseDetailed("""
                Qgroupid    Referenced    Exclusive  Max referenced  Max exclusive   Path
                --------    ----------    ---------  --------------  -------------   ----
                0/5              16384        16384            none           none   <toplevel>
                0/256        104873984        16384            none           none   images/img
                0/257        157302784        16384            none           none   containers/tpl-base
                0/259        194002944      5259264            none           none   containers/old-1
                0/260        194002944      5259264            none           none   containers/old-2
                0/262        188760064        16384            none           none   containers/new-1
                0/263        199245824     10502144            none           none   containers/tpl-dev
                0/265        162545664        16384            none           none   containers-snapshots/work/snap0
                0/266        162545664        16384            none           none   containers/work
                """, """
                ID 256 gen 11 top level 5 parent_uuid - uuid u1 path images/img
                ID 257 gen 12 top level 5 parent_uuid u1 uuid u2 path containers/tpl-base
                ID 259 gen 17 top level 5 parent_uuid u3 uuid u4 path containers/old-1
                ID 260 gen 17 top level 5 parent_uuid u3 uuid u5 path containers/old-2
                ID 262 gen 20 top level 5 parent_uuid u6 uuid u7 path containers/new-1
                ID 263 gen 27 top level 5 parent_uuid u6 uuid u8 path containers/tpl-dev
                ID 265 gen 23 top level 5 parent_uuid u9 uuid u10 path containers-snapshots/work/snap0
                ID 266 gen 24 top level 5 parent_uuid u10 uuid u11 path containers/work
                """, "cow");
        var b = StorageModel.build(new StorageModel.Input(
                "cow", new IncusClient.PoolUsage(260 * MIB, 20 * GIB), false, false,
                List.of(tpl("tpl-base", null, 2000, 157302784), updated(tpl("tpl-dev", "tpl-base", 500, 188760064), 10)),
                List.of(clone("old-1", "tpl-dev", 1000), clone("old-2", "tpl-dev", 900), clone("new-1", "tpl-dev", 100),
                        clone("work", "tpl-base", 50)),
                Map.of(), btrfs, false, Set.of(), List.of(), List.of(), false, 0, Path.of("/tmp/cache"), List.of(), NOW));

        assertEquals("tpl-base", parentOf(b, "tpl-dev"));
        assertEquals("tpl-base", parentOf(b, "work"));
        var ghosts = b.rows().stream().filter(r -> r.kind() == RowKind.GHOST).toList();
        assertEquals(List.of("tpl-dev (previous build)", "tpl-dev (previous build)"),
                ghosts.stream().map(StorageModel.StorageRow::name).toList());
        var rebuilt = ghosts.stream().filter(g -> g.destroyNames().equals(List.of("old-1", "old-2"))).findFirst().orElseThrow();
        assertEquals(194002944 - 5259264 - 157302784, rebuilt.diskBytes(), "30M was written in the deleted build, on a tpl-base that is still live");
        assertTrue(ghosts.stream().anyMatch(g -> g.destroyNames().equals(List.of("new-1"))));
    }

    /** The listing has a template's build copy and a project's template among the instances: each keeps the ghost, so F8 offers nothing. */
    @Test
    void buildCopiesAndProjectTemplatesAreNamedAndNeverDestroyedWithAGhost() {
        var b = build(900, List.of(tpl("tpl-base", null, 5, 300 * MIB)),
                List.of(clone("work", "tpl-base", 100),
                        inst("my-project", "tpl-base", 100, -1, -1, Metadata.TYPE_PROJECT),
                        inst("tpl-dev-rebuilding", "tpl-base", 100, -1, -1, Metadata.TYPE_BASE)),
                sub("tpl-base", "u-base", "", 300, 300), sub("work", "u-1", "u-base-old", 310, 10),
                sub("my-project", "u-2", "u-base-old", 310, 10), sub("tpl-dev-rebuilding", "u-3", "u-base-old", 310, 10));
        var ghost = row(b, "tpl-base (previous build)");
        assertEquals(List.of(), ghost.destroyNames());
        assertEquals("my-project and tpl-dev-rebuilding", ghost.keptBy());
        assertEquals(-1, ghost.totalReclaimBytes());
        assertEquals("a build or update of its template", row(b, "tpl-dev-rebuilding").note());
    }

    /** The pool rows, the remainder included, must add up to what the pool uses. */
    private static void assertRowsAddUpTo(long usedMib, StorageModel.Breakdown b) {
        long sum = b.rows().stream().takeWhile(r -> r.kind() != RowKind.SECTION)
                .mapToLong(r -> Math.max(0, r.diskBytes())).sum();
        assertEquals(usedMib * MIB, sum, names(b).toString());
    }

    private static StorageModel.Breakdown layered(long usedMib, List<TemplateInfo> templates, List<InstanceInfo> instances,
                                                  List<SubvolumeInfo> snapshots, SubvolumeInfo... subvolumes) {
        return StorageModel.build(new StorageModel.Input(
                "cow", new IncusClient.PoolUsage(usedMib * MIB, 20 * GIB), false, false,
                templates, instances, Map.of("tpl-leaf", "tpl-mid", "tpl-mid", "tpl-min"),
                new PoolSnapshot(List.of(subvolumes), List.of(), List.of(), snapshots, BtrfsUsage.PendingCleanup.NONE, true),
                false, Set.of(), List.of(), List.of(), false, 0, Path.of("/tmp/cache"), List.of(), NOW));
    }

    private static final TemplateInfo MIN = tpl("tpl-min", null, 2000, 130 * MIB);
    private static final TemplateInfo NEW_MID = tpl("tpl-mid", "tpl-min", 5, 330 * MIB);

    /**
     * tpl-leaf was rebuilt, then tpl-mid: the old tpl-mid is under tpl-leaf's old build too, and is counted
     * once. F8 promises what it frees, and offers nothing where the deleted parent would stay.
     */
    @Test
    void aParentAndItsChildBothRebuiltCountTheOldParentOnce() {
        var b = layered(840, List.of(MIN, NEW_MID, tpl("tpl-leaf", "tpl-mid", 100, 430 * MIB)),
                List.of(clone("leaf-a", "tpl-leaf", 1000), clone("leaf-b", "tpl-leaf", 990), clone("leaf-c", "tpl-leaf", 50),
                        clone("mid-a", "tpl-mid", 1000), clone("mid-b", "tpl-mid", 990)), List.of(),
                sub("tpl-min", "u-min", "", 130, 0), sub("tpl-mid", "u-mid-2", "u-min", 330, 200),
                sub("tpl-leaf", "u-leaf-2", "u-mid-1", 430, 0), sub("leaf-c", "u-c", "u-leaf-2", 430, 0),
                sub("leaf-a", "u-a", "u-leaf-1", 450, 20), sub("leaf-b", "u-b", "u-leaf-1", 450, 20),
                sub("mid-a", "u-ma", "u-mid-1", 350, 20), sub("mid-b", "u-mb", "u-mid-1", 350, 20));

        var leaf = row(b, "tpl-leaf (previous build)");
        assertEquals(100 * MIB, leaf.diskBytes());
        assertEquals(140 * MIB, leaf.totalReclaimBytes());
        assertEquals(List.of("leaf-a", "leaf-b"), leaf.destroyNames());
        var mid = row(b, "tpl-mid (previous build)");
        assertEquals(200 * MIB, mid.diskBytes());
        assertEquals(List.of(), mid.destroyNames());
        assertEquals(-1, mid.totalReclaimBytes());
        assertEquals("tpl-leaf and tpl-leaf (previous build)", mid.keptBy());
        assertEquals("shared by 1 template, 2 instances, 1 deleted build", mid.note());
        assertRowsAddUpTo(840, b);
        // 130 + 200 new mid + 200 old mid + 2 x 100 leaf builds + 4 x 20
        assertEquals(30 * MIB, row(b, "Metadata & other").diskBytes());
    }

    /** One branch is left of the old tpl-mid, which tpl-leaf's old build holds as well, so it is in no row's exclusive bytes. */
    @Test
    void aDeletedBuildHeldByOneInstanceAndAYoungerGhostHasItsOwnRow() {
        var b = layered(690, List.of(MIN, NEW_MID),
                List.of(clone("leaf-a", "tpl-leaf", 1000), clone("leaf-b", "tpl-leaf", 990), clone("mid-a", "tpl-mid", 1000)), List.of(),
                sub("tpl-min", "u-min", "", 130, 0), sub("tpl-mid", "u-mid-2", "u-min", 330, 200),
                sub("leaf-a", "u-a", "u-leaf-1", 450, 20), sub("leaf-b", "u-b", "u-leaf-1", 450, 20),
                sub("mid-a", "u-ma", "u-mid-1", 350, 20));
        var mid = row(b, "tpl-mid (previous build)");
        assertEquals(200 * MIB, mid.diskBytes());
        assertEquals("tpl-leaf (deleted)", mid.keptBy());
        assertEquals(100 * MIB, row(b, "tpl-leaf (deleted)").diskBytes());
        assertEquals(140 * MIB, row(b, "tpl-leaf (deleted)").totalReclaimBytes());
        assertRowsAddUpTo(690, b);
    }

    /** tpl-leaf was updated and shares the old tpl-mid with a branch of its earlier version, so neither has it as exclusive. */
    @Test
    void anUpdatedTemplateCountsTheDeletedParentItSharesWithItsEarlierVersion() {
        var leaf = updated(tpl("tpl-leaf", "tpl-mid", 1000, 440 * MIB), 10);
        var b = layered(660, List.of(MIN, NEW_MID, leaf), List.of(clone("leaf-c", "tpl-leaf", 500)), List.of(),
                sub("tpl-min", "u-min", "", 130, 0), sub("tpl-mid", "u-mid-2", "u-min", 330, 200),
                sub("tpl-leaf", "u-leaf-2", "u-leaf-1", 440, 10), sub("leaf-c", "u-c", "u-leaf-1", 430, 0));
        assertEquals("space counted in tpl-leaf", row(b, "tpl-mid (previous build)").note());
        assertEquals(310 * MIB, row(b, "tpl-leaf").diskBytes());
        assertEquals("space counted in tpl-leaf", row(b, "tpl-leaf (previous build)").note());
        assertEquals(20 * MIB, row(b, "Metadata & other").diskBytes());

        // With branches of the old tpl-mid beside it, its data is on their ghost, which the update keeps too
        b = layered(700, List.of(MIN, NEW_MID, leaf), List.of(clone("leaf-c", "tpl-leaf", 500),
                        clone("mid-a", "tpl-mid", 1000), clone("mid-b", "tpl-mid", 990)), List.of(),
                sub("tpl-min", "u-min", "", 130, 0), sub("tpl-mid", "u-mid-2", "u-min", 330, 200),
                sub("tpl-leaf", "u-leaf-2", "u-leaf-1", 440, 10), sub("leaf-c", "u-c", "u-leaf-1", 430, 0),
                sub("mid-a", "u-ma", "u-mid-1", 350, 20), sub("mid-b", "u-mb", "u-mid-1", 350, 20));
        assertEquals(110 * MIB, row(b, "tpl-leaf").diskBytes());
        var branches = b.rows().stream().filter(r -> r.kind() == RowKind.GHOST && r.diskBytes() > 0).toList();
        assertEquals(1, branches.size(), names(b).toString());
        assertEquals(200 * MIB, branches.getFirst().diskBytes());
        assertEquals("tpl-leaf", branches.getFirst().keptBy());
        assertEquals(20 * MIB, row(b, "Metadata & other").diskBytes());
    }

    /** Nothing names the old tpl-mid two builds of tpl-leaf share, but their rows exceeding the pool's usage proves it. */
    @Test
    void twoDeletedBuildsNeverAddUpToMoreThanThePoolUses() {
        var instances = List.of(clone("a1", "tpl-leaf", 1000), clone("a2", "tpl-leaf", 990),
                clone("b1", "tpl-leaf", 500), clone("b2", "tpl-leaf", 490));
        SubvolumeInfo[] subvolumes = {sub("tpl-min", "u-min", "", 130, 0), sub("tpl-mid", "u-mid-2", "u-min", 330, 200),
                sub("a1", "u-a1", "u-leaf-1", 440, 10), sub("a2", "u-a2", "u-leaf-1", 440, 10),
                sub("b1", "u-b1", "u-leaf-2", 440, 10), sub("b2", "u-b2", "u-leaf-2", 440, 10)};
        var shared = layered(770, List.of(MIN, NEW_MID), instances, List.of(), subvolumes);
        assertRowsAddUpTo(770, shared);
        var apart = layered(980, List.of(MIN, NEW_MID), instances, List.of(), subvolumes);
        assertRowsAddUpTo(980, apart);
        for (var b : List.of(shared, apart)) {
            var ghosts = b.rows().stream().filter(r -> r.kind() == RowKind.GHOST).toList();
            assertEquals(2, ghosts.size());
            for (var g : ghosts) {
                assertEquals(2, g.destroyNames().size());
                assertEquals(b == shared ? -1 : 320 * MIB, g.totalReclaimBytes(), "a total only when the usage leaves room for both");
            }
        }
    }

    /** A snapshot holds the deleted parent as well as its instance, so the parent is in no exclusive bytes. */
    @Test
    void aSoleInstanceWithASnapshotLeavesTheDeletedParentOnItsGhost() {
        var b = layered(560, List.of(MIN, NEW_MID), List.of(clone("mid-a", "tpl-mid", 1000)),
                List.of(new SubvolumeInfo(9, "containers-snapshots", "mid-a/snap0", "u-snap", "u-ma", 330 * MIB, 0)),
                sub("tpl-min", "u-min", "", 130, 0), sub("tpl-mid", "u-mid-2", "u-min", 330, 200),
                sub("mid-a", "u-ma", "u-mid-1", 350, 20));
        var mid = row(b, "tpl-mid (previous build)");
        assertEquals(200 * MIB, mid.diskBytes());
        assertEquals(220 * MIB, mid.totalReclaimBytes());
        assertEquals(List.of("mid-a"), mid.destroyNames());
    }

    /** tpl-base was rebuilt on a newer base image: the old build's branches share nothing with that one, so their ghost keeps it all. */
    @Test
    void onlyAnImageOlderThanTheBranchesIsSubtractedFromTheirGhost() {
        for (boolean newer : List.of(true, false)) {
            var btrfs = new PoolSnapshot(List.of(
                    new SubvolumeInfo(20, "containers", "old-1", "u-1", "u-base-1", 310 * MIB, 10 * MIB),
                    new SubvolumeInfo(21, "containers", "old-2", "u-2", "u-base-1", 310 * MIB, 10 * MIB),
                    new SubvolumeInfo(31, "containers", "tpl-base", "u-base-2", "u-img", 300 * MIB, 170 * MIB)), List.of(),
                    List.of(new SubvolumeInfo(newer ? 30 : 10, "images", "deadbeef", "u-img", "", 130 * MIB, 0)),
                    List.of(), BtrfsUsage.PendingCleanup.NONE, true);
            var b = StorageModel.build(new StorageModel.Input("cow", new IncusClient.PoolUsage(GIB, 20 * GIB), false, false,
                    List.of(tpl("tpl-base", null, 5, 300 * MIB)), List.of(clone("old-1", "tpl-base", 100), clone("old-2", "tpl-base", 90)),
                    Map.of(), btrfs, false, Set.of(), List.of(), List.of(), false, 0, Path.of("/tmp/cache"), List.of(), NOW));
            assertEquals((newer ? 300 : 170) * MIB, row(b, "tpl-base (previous build)").diskBytes());
        }
    }

    /** isx update-all updates a project's template as it does any other: a copy of itself, below the parent it was updated after. */
    @Test
    void anUpdatedProjectTemplateStaysUnderItsUpdatedParent() {
        var project = new InstanceInfo("my-project", "Stopped", "-", "tpl-base", minsAgo(1000), "container", "tpl-base",
                "", "", "", "", "proxy", "x86_64", "1.0", "sha", Metadata.TYPE_PROJECT, "", "", "", -1, -1, "container",
                false, null, false, io.hyperfoil.tools.jjq.value.JqValues.parseStrict("{\"created_at\": \"" + NOW.minusMinutes(10)
                        .atZone(java.time.ZoneId.systemDefault()).toOffsetDateTime() + "\"}"));
        var b = build(400, List.of(updated(tpl("tpl-base", null, 2000, 300 * MIB), 12)), List.of(project),
                sub("tpl-base", "u-base-2", "u-base-1", 300, 10), sub("my-project", "u-p-2", "u-p-1", 350, 50));
        assertFalse(hasGhost(b), names(b).toString());
        assertEquals("tpl-base", parentOf(b, "my-project"));
    }

    /** Without UUIDs an update of both is told from a rebuild of the parent by the same stamps. */
    @Test
    void withoutUuidsAnUpdatedTemplateStaysUnderItsUpdatedParent() {
        var dev = updated(tpl("tpl-dev", "tpl-base", 1000, 350 * MIB), 10);
        for (boolean rebuilt : List.of(false, true)) {
            var base = rebuilt ? tpl("tpl-base", null, 12, 300 * MIB) : updated(tpl("tpl-base", null, 2000, 300 * MIB), 12);
            var b = StorageModel.build(new StorageModel.Input("cow", new IncusClient.PoolUsage(GIB, 20 * GIB), false, false,
                    List.of(base, dev), List.of(), Map.of("tpl-dev", "tpl-base"), null, false, Set.of(), List.of(), List.of(),
                    false, 0, Path.of("/tmp/cache"), List.of(), NOW));
            assertEquals(rebuilt, hasGhost(b), names(b).toString());
        }
    }

    /** A template moved here from another pool shares nothing with its parent, so its parent's size says nothing about it. */
    @Test
    void aTemplateShowsAtLeastWhatOnlyItHolds() {
        var b = build(6000, List.of(tpl("tpl-base", null, 2000, 2560 * MIB), tpl("tpl-dev", "tpl-base", 1000, 3072 * MIB)), List.of(),
                sub("tpl-base", "u1", "", 2560, 2560), sub("tpl-dev", "u2", "", 3072, 3072));
        assertEquals(3072 * MIB, row(b, "tpl-dev").diskBytes());
    }

    /** Only a listing without UUIDs can be made exact by a person, so only then does the tab name the command. */
    @Test
    void anEstimatedTreeSaysWhichCommandMakesItExact() {
        for (boolean uuids : List.of(true, false)) {
            var b = build(1000, List.of(tpl("tpl-base", null, 2000, 300 * MIB)), List.of(),
                    sub("tpl-base", uuids ? "u1" : "", "", 300, 300));
            var said = b.rows().stream().filter(r -> r.id().equals("pool:estimated")).toList();
            assertEquals(uuids ? 0 : 1, said.size());
            if (!uuids) assertTrue(said.getFirst().note().contains(dev.incusspawn.Platform.isMacOS() ? "isx vm restart" : "isx init"));
        }
    }

    /** Destroying an instance of another pool frees nothing in this one, so it has no size here and is under no ghost. */
    @Test
    void instancesOnAnotherPoolAreNamedAndNotCounted() {
        var base = tpl("tpl-base", null, 2000, 300 * MIB);
        var moved = new TemplateInfo("tpl-dev", "", minsAgo(1000), base.runtime(), "", "", "", "tpl-base", -1, 400 * MIB, "", "", "other");
        var away = onPool(inst("away", "tpl-gone", 500, 200 * MIB, 300 * MIB, Metadata.TYPE_CLONE), "other");
        var here = onPool(inst("here", "tpl-dev", 400, 450 * MIB, 400 * MIB, Metadata.TYPE_CLONE), "cow");
        for (boolean uuids : List.of(true, false)) {
            var b = build(1000, List.of(base, moved), List.of(away, here),
                    sub("tpl-base", uuids ? "u1" : "", "", 300, 300), sub("here", uuids ? "u2" : "", "", 450, 450));
            for (var name : List.of("tpl-dev", "away")) {
                assertEquals(-1, row(b, name).diskBytes());
                assertEquals("on storage pool 'other'", row(b, name).note());
            }
            assertEquals(450 * MIB, row(b, "here").diskBytes());
            assertFalse(hasGhost(b), names(b).toString());
            assertRowsAddUpTo(1000, b);
        }
    }

    /**
     * Without UUIDs nothing tells whether a branch and a template, a project's included, came from the same
     * deleted build, so they share its row and F8 names what may keep it.
     */
    @Test
    void withoutUuidsWhatWasBuiltOnADeletedParentKeepsItsBranchesFromBeingOffered() {
        var branches = List.of(inst("a", "tpl-p", 500, 20 * MIB, 300 * MIB, Metadata.TYPE_CLONE),
                inst("b", "tpl-p", 400, 20 * MIB, 300 * MIB, Metadata.TYPE_CLONE));
        for (boolean rebuilt : List.of(false, true)) {
            for (boolean project : List.of(false, true)) {
                for (boolean trusted : List.of(true, false)) {
                    var templates = new java.util.ArrayList<TemplateInfo>();
                    var instances = new java.util.ArrayList<>(branches);
                    var subvolumes = new java.util.ArrayList<>(List.of(sub("a", "", "", 320, 20), sub("b", "", "", 320, 20),
                            sub("stays", "", "", 400, 100)));
                    if (rebuilt) {
                        templates.add(tpl("tpl-p", null, 5, 310 * MIB));
                        subvolumes.add(sub("tpl-p", "", "", 310, 310));
                    }
                    if (project) instances.add(inst("stays", "tpl-p", 600, 100 * MIB, 400 * MIB, Metadata.TYPE_PROJECT));
                    else templates.add(tpl("stays", "tpl-p", 600, 400 * MIB));
                    var b = StorageModel.build(new StorageModel.Input("cow", new IncusClient.PoolUsage(GIB, 20 * GIB), false, false,
                            templates, instances, Map.of("stays", "tpl-p"),
                            new PoolSnapshot(subvolumes, List.of(), List.of(), List.of(), BtrfsUsage.PendingCleanup.NONE, false),
                            !trusted, Set.of(), List.of(), List.of(), false, 0, Path.of("/tmp/cache"), List.of(), NOW));
                    var which = "rebuilt=" + rebuilt + " project=" + project + " trusted=" + trusted;
                    var ghosts = b.rows().stream().filter(r -> r.kind() == RowKind.GHOST).toList();
                    assertEquals(1, ghosts.size(), which);
                    assertEquals(List.of(), ghosts.getFirst().destroyNames(), which);
                    assertEquals("stays", ghosts.getFirst().keptBy(), which);
                    assertEquals(300 * MIB, ghosts.getFirst().diskBytes(), which);
                    assertEquals(-1, ghosts.getFirst().totalReclaimBytes(), which);
                }
            }
        }
    }

    /** Branches alone carry the stamps of the build they came from, so two deleted builds keep a row each. */
    @Test
    void withoutUuidsBranchesOfTwoDeletedBuildsStayApart() {
        var b = build(1000, List.of(), List.of(
                        inst("a", "tpl-p", 500, 20 * MIB, 300 * MIB, Metadata.TYPE_CLONE),
                        inst("b", "tpl-p", 100, 20 * MIB, 350 * MIB, Metadata.TYPE_CLONE)),
                sub("a", "", "", 320, 320), sub("b", "", "", 370, 370));
        assertEquals(List.of(List.of("a"), List.of("b")), b.rows().stream().filter(r -> r.kind() == RowKind.GHOST)
                .map(StorageModel.StorageRow::destroyNames).sorted(java.util.Comparator.comparing(Object::toString)).toList());
    }

    /** A sole branch says nothing of its size without qgroups, but what was built on the same deleted parent still keeps it. */
    @Test
    void aDeletedParentOfUnknownSizeIsStillKeptByTheBuildMadeFromIt() {
        var b = StorageModel.build(new StorageModel.Input("cow", new IncusClient.PoolUsage(GIB, 20 * GIB), false, false,
                List.of(MIN, NEW_MID, tpl("tpl-leaf", "tpl-mid", 3, 430 * MIB)),
                List.of(inst("mid-a", "tpl-mid", 900, 20 * MIB, 330 * MIB, Metadata.TYPE_CLONE),
                        inst("leaf-a", "tpl-leaf", 800, 20 * MIB, 430 * MIB, Metadata.TYPE_CLONE)),
                Map.of("tpl-mid", "tpl-min", "tpl-leaf", "tpl-mid"), null, false, Set.of(), List.of(), List.of(),
                false, 0, Path.of("/tmp/cache"), List.of(), NOW));
        var mid = row(b, "tpl-mid (previous build)");
        assertEquals(List.of(), mid.destroyNames());
        assertEquals("tpl-leaf (previous build)", mid.keptBy());
    }

    /** A failed build is stamped with the template it was to become, which may never have been built: that is no deleted parent. */
    @Test
    void aFailedBuildHangsUnderTheTemplateItWasCopiedFrom() {
        var failed = inst("tpl-dev-failed-build", "tpl-dev", 50, 40 * MIB, -1, Metadata.TYPE_FAILED_BUILD);
        var estimated = build(1000, List.of(tpl("tpl-base", null, 100, 200 * MIB)), List.of(failed),
                sub("tpl-base", "", "", 200, 0), sub("tpl-dev-failed-build", "", "", 240, 40));
        assertFalse(hasGhost(estimated), names(estimated).toString());
        assertEquals("tpl-base", parentOf(estimated, "tpl-dev-failed-build"));

        var rebuilt = build(1000, List.of(tpl("tpl-base", null, 10, 200 * MIB)), List.of(failed),
                sub("tpl-base", "u-base-2", "", 200, 200), sub("tpl-dev-failed-build", "u-f", "u-base-1", 240, 240));
        assertEquals("tpl-base (previous build)", parentOf(rebuilt, "tpl-dev-failed-build"));
    }

    /** The Templates panel gives a sole root template all that no row counts; here that stays with the rest of the pool. */
    @Test
    void theRestOfThePoolIsNotTheRootTemplatesOwnSize() {
        var base = new TemplateInfo("tpl-base", "", minsAgo(1000), "container", "", "", "", "", 40 * MIB, -1, "")
                .withDiskUsage(15 * GIB);
        var b = StorageModel.build(new StorageModel.Input("tank", new IncusClient.PoolUsage(20 * GIB, 60 * GIB), false, false,
                List.of(base), List.of(inst("work", "tpl-base", 100, 5 * GIB, -1, Metadata.TYPE_CLONE)), Map.of(), null, false,
                Set.of(), List.of(), List.of(), false, 0, Path.of("/tmp/cache"), List.of(), NOW));
        assertEquals(40 * MIB, row(b, "tpl-base").diskBytes());
        var rest = row(b, "Metadata & other");
        assertEquals(15 * GIB - 40 * MIB, rest.diskBytes());
        assertTrue(rest.note().contains("deleted parents"), rest.note());
    }

    /** Without UUIDs, a template built on the live parent says nothing about that parent's deleted builds, which stay apart. */
    @Test
    void withoutUuidsATemplateOnTheLiveParentDoesNotMergeItsDeletedBuilds() {
        var b = build(1200, List.of(tpl("tpl-p", null, 50, 310 * MIB), tpl("tpl-q", "tpl-p", 5, 400 * MIB)), List.of(
                        inst("a1", "tpl-p", 500, 20 * MIB, 300 * MIB, Metadata.TYPE_CLONE),
                        inst("a2", "tpl-p", 490, 20 * MIB, 300 * MIB, Metadata.TYPE_CLONE),
                        inst("b1", "tpl-p", 200, 20 * MIB, 350 * MIB, Metadata.TYPE_CLONE),
                        inst("b2", "tpl-p", 190, 20 * MIB, 350 * MIB, Metadata.TYPE_CLONE)),
                sub("tpl-p", "", "", 310, 0), sub("tpl-q", "", "", 400, 90), sub("a1", "", "", 320, 20),
                sub("a2", "", "", 320, 20), sub("b1", "", "", 370, 20), sub("b2", "", "", 370, 20));
        assertEquals("tpl-p", parentOf(b, "tpl-q"));
        var ghosts = b.rows().stream().filter(r -> r.kind() == RowKind.GHOST)
                .sorted(java.util.Comparator.comparingLong(StorageModel.StorageRow::diskBytes)).toList();
        assertEquals(List.of(List.of("a1", "a2"), List.of("b1", "b2")),
                ghosts.stream().map(StorageModel.StorageRow::destroyNames).toList());
        assertEquals(List.of(300 * MIB, 350 * MIB), ghosts.stream().map(StorageModel.StorageRow::diskBytes).toList());
    }

    /** Its branches keep the name it had, and without UUIDs nothing else tells it from one that was deleted. */
    @Test
    void withoutUuidsARenamedInstanceIsNotPromisedAsFreed() {
        var templates = List.of(tpl("tpl-base", null, 100, 1000 * MIB));
        var instances = List.of(
                inst("box-b", "tpl-base", 90, 5 * MIB, 1000 * MIB, Metadata.TYPE_CLONE),
                inst("one", "box-a", 50, 20 * MIB, 1000 * MIB, Metadata.TYPE_CLONE),
                inst("two", "box-a", 40, 30 * MIB, 1000 * MIB, Metadata.TYPE_CLONE));
        var btrfs = new PoolSnapshot(List.of(
                new SubvolumeInfo(1, "containers", "tpl-base", "", "", 1000 * MIB, MIB),
                new SubvolumeInfo(2, "containers", "box-b", "", "", 3005 * MIB, 5 * MIB),
                new SubvolumeInfo(3, "containers", "one", "", "", 3020 * MIB, 20 * MIB),
                new SubvolumeInfo(4, "containers", "two", "", "", 3030 * MIB, 30 * MIB)),
                List.of(), List.of(), List.of(), BtrfsUsage.PendingCleanup.NONE, false);

        var b = StorageModel.build(new StorageModel.Input(
                "cow", new IncusClient.PoolUsage(10 * GIB, 60 * GIB), false, true,
                templates, instances, java.util.Collections.singletonMap("tpl-base", null), btrfs, false, Set.of(),
                List.of(), List.of(), false, 0, Path.of("/tmp/cache"), List.of(), NOW));

        var ghost = b.rows().stream().filter(r -> r.kind() == RowKind.GHOST).findFirst().orElseThrow();
        assertEquals("box-a (deleted or renamed)", ghost.name());
        assertEquals(-1, ghost.totalReclaimBytes(), "box-b would keep what the two share");
    }
}
