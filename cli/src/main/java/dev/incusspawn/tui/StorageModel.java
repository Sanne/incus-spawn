package dev.incusspawn.tui;

import dev.incusspawn.Platform;
import dev.incusspawn.command.BuildCommand;
import dev.incusspawn.command.CleanCommand;
import dev.incusspawn.command.InstanceListing;
import dev.incusspawn.command.InstanceListing.InstanceInfo;
import dev.incusspawn.command.InstanceListing.TemplateInfo;
import dev.incusspawn.incus.BtrfsUsage;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceSubvolumes;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.DnfCacheDevice;
import dev.incusspawn.util.OutputFormat;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static dev.incusspawn.command.InstanceListing.isRootParent;
import static dev.incusspawn.tui.DiskUsageModel.nearestStampedAncestorRfer;
import static dev.incusspawn.tui.DiskUsageModel.referencedDelta;
import static dev.incusspawn.tui.UsageFormat.diskCell;

/**
 * Pure data model for the TUI's Storage tab: builds a copy-on-write lineage tree of built
 * templates, live instances, failed builds, orphaned subvolumes and deleted ("ghost") parents,
 * reconciles pool-level caches/images/reserve/overhead against {@link IncusClient.PoolUsage}, and
 * lists host caches ({@code ~/.cache/incus-spawn/}) in a separate section so host disk is never
 * mixed into the storage pool budget.
 */
final class StorageModel {

    private StorageModel() {}

    /**
     * All inputs needed to compute a storage breakdown; pure snapshot gathered off the UI thread.
     *
     * @param imageFilesInPool whether the directory Incus keeps its image files in is on the pool's
     *                         filesystem, so that the pool's usage counts them
     */
    record Input(
            String poolName,
            IncusClient.PoolUsage poolUsage,
            boolean sharesHostDisk,
            boolean imageFilesInPool,
            List<TemplateInfo> builtTemplates,
            List<InstanceInfo> instances,
            Map<String, String> defParentOf,
            BtrfsUsage.PoolSnapshot btrfs,
            boolean qgroupsUntrusted,
            Set<InstanceSubvolumes.Ref> orphans,
            List<IncusClient.ImageInfo> unusedImages,
            List<IncusClient.ImageInfo> baseImages,
            boolean dnfCacheExists,
            long applianceReserveBytes,
            Path hostCacheRoot,
            List<CleanCommand.HostCacheBucket> hostCaches,
            LocalDateTime now
    ) {}

    enum RowKind {
        SECTION,
        TEMPLATE,
        INSTANCE,
        FAILED_BUILD,
        ORPHAN,
        OTHER_INSTANCE,
        GHOST,
        UNUSED_IMAGES,
        BASE_IMAGES,
        DNF_CACHE,
        SNAPSHOTS,
        PENDING_CLEANUP,
        RESERVE,
        OVERHEAD,
        HOST_CACHE_ROOT,
        HOST_CACHE_DIR,
        EMPTY_NOTE
    }

    /** One rendered row of the Storage tab. */
    record StorageRow(
            RowKind kind,
            String id,
            String treePrefix,
            String glyph,
            String name,
            long diskBytes,
            boolean approximate,
            String note,
            String targetName,
            List<String> destroyNames,
            long totalReclaimBytes,
            Path cachePath,
            boolean selectable,
            boolean running,
            boolean warn,
            String keptBy
    ) {
        /** A row nothing else keeps; {@code keptBy} names what a ghost would still be held by after F8. */
        StorageRow(RowKind kind, String id, String treePrefix, String glyph, String name, long diskBytes,
                   boolean approximate, String note, String targetName, List<String> destroyNames,
                   long totalReclaimBytes, Path cachePath, boolean selectable, boolean running, boolean warn) {
            this(kind, id, treePrefix, glyph, name, diskBytes, approximate, note, targetName, destroyNames,
                    totalReclaimBytes, cachePath, selectable, running, warn, "");
        }

        String itemText() {
            var g = glyph.isEmpty() ? "" : glyph + " ";
            return treePrefix + g + name;
        }

        String formattedSize() {
            return formatted(diskBytes);
        }

        /** What cleaning or destroying this row gives back, or "-" when that is not known. */
        String formattedReclaim() {
            return formatted(totalReclaimBytes);
        }

        private String formatted(long bytes) {
            if (bytes < 0) return "-";
            var cell = diskCell(bytes);
            return approximate ? cell : cell.startsWith("~") ? cell.substring(1) : cell;
        }
    }

    /** Computed breakdown ready for {@link StorageView} to draw and act on. */
    record Breakdown(
            String poolName,
            IncusClient.PoolUsage poolUsage,
            boolean sharesHostDisk,
            boolean qgroupsUntrusted,
            List<StorageRow> rows,
            List<CleanCommand.HostCacheBucket> hostCaches
    ) {
        static final Breakdown EMPTY = new Breakdown(null, null, false, false, List.of(), List.of());
    }

    /** Internal mutable node while assembling the CoW tree. */
    private static final class TreeNode {
        final RowKind kind;
        final String id;
        final String name;
        String displayName;
        final TemplateInfo template;
        final InstanceInfo instance;
        final BtrfsUsage.SubvolumeInfo subvol;
        final String metadataParent;
        final LocalDateTime createdTime;
        final List<TreeNode> children = new ArrayList<>();
        TreeNode parent;
        long displayBytes = -1;
        long totalReclaimBytes = -1;
        /** The pool its root disk is on when that is not the one shown, or empty. */
        String otherPool = "";
        /** Whether a snapshot of this instance exists, which shares what the instance wrote itself. */
        boolean hasSnapshots;
        /** On a ghost: the name its children were made from; empty when none says. */
        String hint = "";
        /** On a ghost: what its children share with anything else, the ghost included; -1 when unknown. */
        long grossSharedBytes = -1;
        /** On a ghost: what its children share with live templates or an older ghost, which is not the ghost's; -1 when unknown. */
        long sharedElsewhereBytes = -1;
        /** On a ghost: the definitions it was built from that were rebuilt since, which another ghost may share. */
        final Set<String> rebuiltAncestors = new HashSet<>();
        /** On a ghost: younger ghosts that were built from it, and so keep it too. */
        final Set<TreeNode> heldBy = new LinkedHashSet<>();
        /** On a ghost: another one may hold part of the same deleted build, so no total can be promised. */
        boolean overlaps;
        String keptBy = "";
        /** On a ghost: the live template that is an updated copy of it, whose row counts what both hold; or empty. */
        String liveCopy = "";
        String note = "";
        final List<String> destroyNames = new ArrayList<>();

        TreeNode(RowKind kind, String id, String name, String displayName,
                 TemplateInfo template, InstanceInfo instance, BtrfsUsage.SubvolumeInfo subvol,
                 String metadataParent, LocalDateTime createdTime) {
            this.kind = kind;
            this.id = id;
            this.name = name;
            this.displayName = displayName;
            this.template = template;
            this.instance = instance;
            this.subvol = subvol;
            this.metadataParent = metadataParent == null ? "" : metadataParent;
            this.createdTime = createdTime;
        }

        long liveRfer(boolean trusted) {
            if (trusted && subvol != null && subvol.referencedBytes() >= 0) return subvol.referencedBytes();
            if (template != null && template.referencedBytes() >= 0) return template.referencedBytes();
            return -1;
        }

        long liveExcl(boolean trusted) {
            if (trusted && subvol != null && subvol.exclusiveBytes() >= 0) return subvol.exclusiveBytes();
            if (instance != null && instance.diskUsage() >= 0) return instance.diskUsage();
            // Never its diskUsage, which the panels may have raised by all that no row counts
            if (template != null && template.exclusiveBytes() >= 0) return template.exclusiveBytes();
            return -1;
        }

        /** When an update put a copy of this template, a project's included, in its place, after the build that made it; null when none did. */
        LocalDateTime updatedTime() {
            if (createdTime == null) return null;
            var incusCreated = template != null ? template.incusCreated()
                    : instance != null && Metadata.TYPE_PROJECT.equals(instance.type()) ? instance.incusCreated() : "";
            var made = InstanceListing.parseTimestamp(incusCreated);
            return made != null && made.isAfter(createdTime) ? made : null;
        }

        /** Whether what this shares is only what it was made from: no branch, snapshot or earlier version of its own. */
        boolean sharesOnlyItsParent() {
            return children.isEmpty() && !hasSnapshots && updatedTime() == null;
        }

        /** Since when the subvolume of this name is the one it is now, or null. */
        LocalDateTime inPlaceSince() {
            var updated = updatedTime();
            return updated != null ? updated : createdTime;
        }

        boolean isLiveIncusEntity() {
            return kind == RowKind.TEMPLATE || kind == RowKind.INSTANCE || kind == RowKind.FAILED_BUILD;
        }
    }

    static Breakdown build(Input in) {
        var rows = new ArrayList<StorageRow>();
        boolean trusted = !in.qgroupsUntrusted();
        var btrfs = in.btrfs();
        boolean hasUuids = btrfs != null && btrfs.hasUuids();

        // Index btrfs instance subvolumes by (kind, name) so a container and VM orphan never collide.
        Map<InstanceSubvolumes.Ref, BtrfsUsage.SubvolumeInfo> subvolByRef = new LinkedHashMap<>();
        Map<String, BtrfsUsage.SubvolumeInfo> imageByUuid = new HashMap<>();
        if (btrfs != null) {
            for (var sv : btrfs.instances()) {
                var kind = sv.isVm() ? InstanceSubvolumes.Kind.VM : InstanceSubvolumes.Kind.CONTAINER;
                subvolByRef.put(new InstanceSubvolumes.Ref(kind, sv.name()), sv);
            }
            for (var img : btrfs.images()) {
                if (!img.uuid().isEmpty()) imageByUuid.put(img.uuid(), img);
            }
        }

        // Index live templates and instances by name and by (kind, name) ref.
        Map<String, TreeNode> liveByName = new LinkedHashMap<>();
        Set<InstanceSubvolumes.Ref> liveRefs = new HashSet<>();
        Map<String, TreeNode> liveByUuid = new HashMap<>();
        List<TreeNode> liveNodes = new ArrayList<>();
        // Those whose root disk is on another pool: shown, but no part of this pool's tree or sizes
        Map<String, TreeNode> elsewhere = new LinkedHashMap<>();

        // 1. Built templates
        for (var t : in.builtTemplates()) {
            if (!t.isBuilt()) continue;
            var ref = new InstanceSubvolumes.Ref(kindOfRuntime(t.runtime()), t.name());
            var otherPool = otherPool(t.rootPool(), in.poolName());
            // A subvolume of its name here is then not its own
            var sv = otherPool.isEmpty() ? subvolByRef.get(ref) : null;
            var created = InstanceListing.parseTimestamp(t.buildStatus());
            var node = new TreeNode(RowKind.TEMPLATE, "tpl:" + t.name(), t.name(), t.name(),
                    t, null, sv, t.parent(), created);
            if (!otherPool.isEmpty()) {
                node.otherPool = otherPool;
                elsewhere.put(t.name(), node);
                continue;
            }
            liveByName.put(t.name(), node);
            liveRefs.add(ref);
            if (sv != null && !sv.uuid().isEmpty()) liveByUuid.put(sv.uuid(), node);
            liveNodes.add(node);
        }

        // 2. Live instances (clones and failed builds). A template's copy while it is built or updated, and
        // a template no definition is known for, are listed among them: shown, but nothing acts on them here.
        for (var inst : in.instances()) {
            if (liveByName.containsKey(inst.name()) || elsewhere.containsKey(inst.name())) continue;
            boolean failed = Metadata.TYPE_FAILED_BUILD.equals(inst.type());
            var kind = failed ? RowKind.FAILED_BUILD
                    : Metadata.TYPE_BASE.equals(inst.type()) ? RowKind.OTHER_INSTANCE : RowKind.INSTANCE;
            var ref = new InstanceSubvolumes.Ref(kindOfRuntime(inst.runtime()), inst.name());
            var otherPool = otherPool(inst.rootPool(), in.poolName());
            var sv = otherPool.isEmpty() ? subvolByRef.get(ref) : null;
            var created = InstanceListing.parseTimestamp(inst.created());
            // A failed build's stamp names the template it was to become, not the one it was copied from
            var parent = failed ? in.defParentOf().get(inst.parent()) : inst.parent();
            var node = new TreeNode(kind, (failed ? "failed:" : "inst:") + inst.name(),
                    inst.name(), inst.name(), null, inst, sv, parent, created);
            if (!otherPool.isEmpty()) {
                node.otherPool = otherPool;
                elsewhere.put(inst.name(), node);
                continue;
            }
            liveByName.put(inst.name(), node);
            liveRefs.add(ref);
            if (sv != null && !sv.uuid().isEmpty()) liveByUuid.put(sv.uuid(), node);
            liveNodes.add(node);
        }

        // 3. Orphaned subvolumes and non-isx instances on the same pool (from btrfs subvolume list)
        Set<InstanceSubvolumes.Ref> orphanRefs = in.orphans() != null ? in.orphans() : Set.of();
        if (btrfs != null) {
            for (var sv : btrfs.instances()) {
                var ref = new InstanceSubvolumes.Ref(sv.isVm() ? InstanceSubvolumes.Kind.VM : InstanceSubvolumes.Kind.CONTAINER, sv.name());
                if (liveRefs.contains(ref)) continue;
                boolean isOrphan = orphanRefs.contains(ref);
                var kind = isOrphan ? RowKind.ORPHAN : RowKind.OTHER_INSTANCE;
                var id = (isOrphan ? "orphan:" : "other:") + sv.category() + "/" + sv.name();
                var node = new TreeNode(kind, id, sv.name(), sv.name(), null, null, sv, "", null);
                liveByName.putIfAbsent(sv.name(), node);
                liveRefs.add(ref);
                if (!sv.uuid().isEmpty()) liveByUuid.put(sv.uuid(), node);
                liveNodes.add(node);
            }
        } else {
            for (var ref : orphanRefs) {
                if (liveRefs.contains(ref)) continue;
                var node = new TreeNode(RowKind.ORPHAN, "orphan:" + ref.path(), ref.name(), ref.name(),
                        null, null, null, "", null);
                liveByName.putIfAbsent(ref.name(), node);
                liveRefs.add(ref);
                liveNodes.add(node);
            }
        }

        // The instance each snapshot was taken of: one restored from a snapshot is a copy of it.
        Map<String, TreeNode> snapshotOwnerByUuid = new HashMap<>();
        if (btrfs != null) {
            for (var snap : btrfs.snapshots()) {
                int slash = snap.name().indexOf('/');
                if (snap.uuid().isEmpty() || slash <= 0) continue;
                var kind = snap.category().startsWith("virtual-machines") ? "virtual-machines" : "containers";
                for (var node : liveNodes) {
                    if (node.subvol != null && node.subvol.category().equals(kind)
                            && node.subvol.name().equals(snap.name().substring(0, slash))) {
                        snapshotOwnerByUuid.put(snap.uuid(), node);
                        node.hasSnapshots = true;
                    }
                }
            }
        }

        // 4. Resolve parent relationships (UUID-first, metadata fallback) and synthesize ghost parents.
        Map<String, TreeNode> ghostsByKey = new LinkedHashMap<>();
        List<TreeNode> roots = new ArrayList<>(elsewhere.values());
        // Found by stamps alone to come from a deleted build, with why: which one is told once all are known
        Map<TreeNode, String> deletedBuildOf = new LinkedHashMap<>();

        for (var node : liveNodes) {
            // A parent on another pool shares nothing with a copy on this one
            var parentName = isRootParent(node.metadataParent) || elsewhere.containsKey(node.metadataParent)
                    ? "" : node.metadataParent;
            TreeNode resolvedParent = null;
            String ghostKey = null;

            if (hasUuids && node.subvol != null) {
                var pUuid = node.subvol.parentUuid();
                if (!pUuid.isEmpty()) {
                    var byUuid = liveByUuid.get(pUuid);
                    if (byUuid != null && byUuid != node && !wouldCycle(node, byUuid)) {
                        resolvedParent = byUuid;
                    } else if (!imageByUuid.containsKey(pUuid)) {
                        // A root template whose base image was deleted from Incus stays a tree root,
                        // not a child of an unnamed ghost.
                        boolean isRootTemplate = node.kind == RowKind.TEMPLATE && node.template.isRoot();
                        var owner = snapshotOwnerByUuid.get(pUuid);
                        if (owner != null && owner != node && !wouldCycle(node, owner)) {
                            resolvedParent = owner;
                        } else if (!isRootTemplate) {
                            // An update or a restored snapshot made this a copy of its own earlier
                            // version, so the unknown UUID says nothing about its parent.
                            boolean copyOfItself = owner == node || node.updatedTime() != null;
                            var live = liveByName.get(parentName);
                            if (live != null && live != node && !wouldCycle(node, live)
                                    && !madeFromEarlier(node, live, pUuid, copyOfItself)) {
                                resolvedParent = live;
                            } else if (!copyOfItself) {
                                ghostKey = "uuid:" + pUuid;
                            } else if (!parentName.isEmpty()) {
                                ghostKey = BEFORE_KEY + parentName;
                            }
                        }
                    }
                }
            } else {
                // Fallback when btrfs UUIDs are unavailable (older sudoers/appliance or non-btrfs).
                if (!parentName.isEmpty()) {
                    var byName = liveByName.get(parentName);
                    if (byName != null && byName != node && !wouldCycle(node, byName)) {
                        // As in madeFromEarlier: one that was updated too stays below a parent that was only updated
                        var since = node.updatedTime() != null ? byName.createdTime : byName.inPlaceSince();
                        if (byName.kind == RowKind.TEMPLATE && isBefore(node.createdTime, since)) {
                            deletedBuildOf.put(node, "rebuilt");
                            continue;
                        } else {
                            resolvedParent = byName;
                        }
                    } else if (byName == null) {
                        deletedBuildOf.put(node, "deleted");
                        continue;
                    }
                }
            }

            if (resolvedParent != null) {
                node.parent = resolvedParent;
                resolvedParent.children.add(node);
            } else if (ghostKey != null) {
                addToGhost(ghostKey, node, ghostsByKey);
            } else {
                roots.add(node);
            }
        }
        // Only copies of a deleted build count: one made from the live parent says nothing about those
        Set<String> buildUnknown = new HashSet<>();
        for (var node : deletedBuildOf.keySet()) if (inheritedRfer(node) < 0) buildUnknown.add(node.metadataParent);
        deletedBuildOf.forEach((node, why) -> addToGhost(
                fallbackGhostKey(why, node.metadataParent, node, buildUnknown), node, ghostsByKey));

        // Name every ghost from its children's parent metadata hints.
        for (var ghost : ghostsByKey.values()) {
            var hint = dominantParentHint(ghost.children);
            ghost.hint = hint;
            ghost.grossSharedBytes = grossSharedBytes(ghost, trusted);
            if (!hint.isEmpty()) {
                var live = liveByName.get(hint);
                if (live != null) {
                    ghost.displayName = OutputFormat.oneLine(hint)
                            + (live.kind == RowKind.TEMPLATE ? " (previous build)" : " (previous)");
                } else if (ghost.id.startsWith("ghost:deleted:") && !in.defParentOf().containsKey(hint)) {
                    // Known by name alone, and its branches keep the old name of an instance that was renamed:
                    // it may still be there and hold what they share, so no total is promised
                    ghost.displayName = OutputFormat.oneLine(hint) + " (deleted or renamed)";
                    ghost.overlaps = true;
                } else {
                    ghost.displayName = OutputFormat.oneLine(hint) + " (deleted)";
                }
            } else {
                ghost.displayName = "(deleted parent)";
            }
            roots.add(ghost);
        }
        var ghosts = ghostsByKey.values();
        for (var ghost : ghosts) relateGhost(ghost, ghosts, liveByName, in.defParentOf(), imageByUuid, trusted);
        // A ghost that shares nothing beyond its live ancestors was not what the younger one was built from
        for (var ghost : ghosts) {
            boolean known = ghost.grossSharedBytes >= 0 && ghost.sharedElsewhereBytes >= 0;
            if (known && ghostExcess(ghost) <= SHARED_NOISE_BYTES) ghost.heldBy.clear();
        }
        // A deleted build with a ghost of its own is already subtracted from those built from it
        for (var ghost : ghosts) {
            if (ghostExcess(ghost) > SHARED_NOISE_BYTES) {
                for (var other : ghosts) other.rebuiltAncestors.remove(ghost.hint);
            }
        }

        // Sort tree deterministically: live roots (templates before instances/orphans) then ghosts,
        // and within each parent: templates first, then instances, failed builds, orphans, others.
        sortTree(roots);

        // 5. Compute non-double-counted disk sizes for every node in the tree.
        Map<String, Long> stampedRfer = new HashMap<>();
        for (var t : in.builtTemplates()) {
            if (t.isBuilt() && t.referencedBytes() >= 0 && !elsewhere.containsKey(t.name())) stampedRfer.put(t.name(), t.referencedBytes());
        }
        computeSizes(roots, trusted, stampedRfer, in.defParentOf(), in.now());

        // 6. Pool-level buckets (images, DNF cache, snapshots, pending cleanup, reserve, overhead).
        var bucketRows = new ArrayList<StorageRow>();
        long accountedPoolBytes = 0;
        for (var row : List.of(
                imageRow(RowKind.UNUSED_IMAGES, "bucket:unused-images", "Unused images", in.unusedImages(),
                        " not matched by any template", in, trusted),
                imageRow(RowKind.BASE_IMAGES, "bucket:base-images", "Cached base images", in.baseImages(),
                        " (re-downloadable)", in, trusted))) {
            if (row.isEmpty()) continue;
            bucketRows.add(row.get());
            accountedPoolBytes += Math.max(0, row.get().diskBytes());
        }
        if (in.dnfCacheExists()) {
            long dnfBytes = dnfCacheBytes(btrfs, trusted);
            bucketRows.add(new StorageRow(RowKind.DNF_CACHE, "bucket:dnf-cache", "", "",
                    "DNF build cache", dnfBytes, true, "shared across template builds",
                    null, List.of(), dnfBytes, null, true, false, false));
            if (dnfBytes > 0) accountedPoolBytes += dnfBytes;
        }
        if (btrfs != null && !btrfs.snapshots().isEmpty()) {
            long snapBytes = 0;
            boolean anyKnown = false;
            for (var s : btrfs.snapshots()) {
                if (trusted && s.exclusiveBytes() >= 0) {
                    snapBytes += s.exclusiveBytes();
                    anyKnown = true;
                }
            }
            int n = btrfs.snapshots().size();
            bucketRows.add(new StorageRow(RowKind.SNAPSHOTS, "bucket:snapshots", "", "",
                    "Instance snapshots", anyKnown ? snapBytes : -1, true,
                    n + (n == 1 ? " snapshot" : " snapshots"),
                    null, List.of(), -1, null, true, false, false));
            if (anyKnown) accountedPoolBytes += snapBytes;
        }
        if (btrfs != null && btrfs.pendingCleanup() != null && btrfs.pendingCleanup().subvolumes() > 0) {
            var pending = btrfs.pendingCleanup();
            int n = pending.subvolumes();
            // Exclusive: the referenced bytes include what each shared with its template
            long bytes = trusted ? pending.exclusiveBytes() : -1;
            bucketRows.add(new StorageRow(RowKind.PENDING_CLEANUP, "bucket:pending-cleanup", "", Glyphs.BETWEEN,
                    "Pending deletions", bytes, true,
                    n + (n == 1 ? " subvolume freeing in background" : " subvolumes freeing in background"),
                    null, List.of(), -1, null, true, false, true));
            if (bytes > 0) accountedPoolBytes += bytes;
        }
        if (in.applianceReserveBytes() > 0) {
            bucketRows.add(new StorageRow(RowKind.RESERVE, "bucket:reserve", "", "",
                    "Appliance reserve", in.applianceReserveBytes(), false,
                    "freed by a VM restart if the disk is full",
                    null, List.of(), -1, null, true, false, false));
            accountedPoolBytes += in.applianceReserveBytes();
        }
        // 7. Settle the ghosts, now that the rest of the pool is known, and flatten the tree into rows.
        long treeBytes = 0;
        for (var root : roots) treeBytes += Math.max(0, root.displayBytes) + sumSubtreeBytes(root);
        long usedBytes = in.poolUsage() == null ? -1 : in.poolUsage().usedBytes();
        settleOverlaps(ghosts, usedBytes > 0 && !in.sharesHostDisk() && trusted,
                accountedPoolBytes + treeBytes - usedBytes);
        for (var ghost : ghosts) finishGhost(ghost);
        if (in.poolName() == null && roots.isEmpty()) {
            rows.add(emptyRow("pool:none", "No copy-on-write storage pool found."));
        } else {
            // btrfs lists the subvolumes but not their UUIDs: a sudoers rule or an appliance older than that read
            if (btrfs != null && !btrfs.instances().isEmpty() && !hasUuids) {
                rows.add(new StorageRow(RowKind.EMPTY_NOTE, "pool:estimated", "", "", "Tree is estimated", -1, false,
                        "run '" + (Platform.isMacOS() ? "isx vm restart" : "isx init") + "' for the exact one",
                        null, List.of(), -1, null, false, false, true));
            }
            for (var root : roots) {
                accountedPoolBytes += emitTree(root, "", true, true, rows);
            }
            if (roots.isEmpty()) {
                rows.add(emptyRow("pool:empty", "No templates or instances in pool."));
            }
        }
        rows.addAll(bucketRows);
        if (in.poolUsage() != null && in.poolUsage().usedBytes() > 0) {
            long remainder = in.poolUsage().usedBytes() - accountedPoolBytes;
            if (remainder > 0) {
                var label = in.sharesHostDisk() ? "Other files on host filesystem" : "Metadata & other";
                var note = in.sharesHostDisk()
                        ? "pool shares the host btrfs filesystem"
                        : in.qgroupsUntrusted()
                                ? "btrfs accounting repairing — sizes updating"
                                : btrfs != null ? "btrfs metadata, Incus database, shared blocks"
                                : "shared blocks, deleted parents, pool metadata";
                rows.add(new StorageRow(RowKind.OVERHEAD, "bucket:overhead", "", "",
                        label, remainder, true, note,
                        null, List.of(), -1, null, true, false, false));
            }
        }

        // 8. Host caches section (outside the storage pool).
        rows.add(new StorageRow(RowKind.SECTION, "section:host-caches", "", "",
                "Host caches (outside pool)", -1, false, "",
                null, List.of(), -1, null, false, false, false));
        long totalCacheBytes = 0;
        int totalCacheFiles = 0;
        for (var b : in.hostCaches()) {
            totalCacheBytes += b.bytes();
            totalCacheFiles += b.files();
        }
        var cacheLabel = "~/.cache/incus-spawn";
        if (in.hostCaches().isEmpty()) {
            rows.add(new StorageRow(RowKind.EMPTY_NOTE, "cache:empty", "", "",
                    cacheLabel, 0, false, "empty",
                    null, List.of(), 0, null, false, false, false));
        } else {
            int count = in.hostCaches().size();
            rows.add(new StorageRow(RowKind.HOST_CACHE_ROOT, "cache:root", "", "",
                    cacheLabel, totalCacheBytes, false,
                    count + (count == 1 ? " cache, " : " caches, ") + totalCacheFiles + " files",
                    null, List.of(), totalCacheBytes, in.hostCacheRoot(), true, false, false));
            for (int i = 0; i < count; i++) {
                var bucket = in.hostCaches().get(i);
                boolean last = i == count - 1;
                var cleanName = OutputFormat.oneLine(bucket.name());
                var rowId = bucket.loose() ? "cache:__loose__" : "cache:" + bucket.name();
                // Individual cleanup is offered for subdirectories; loose files go with the root clean.
                Path cleanable = bucket.loose() ? null : bucket.path();
                rows.add(new StorageRow(RowKind.HOST_CACHE_DIR, rowId,
                        last ? "└─ " : "├─ ", "", cleanName, bucket.bytes(), false,
                        cacheDescription(bucket.name(), bucket.files(), bucket.loose()),
                        null, List.of(), bucket.bytes(), cleanable, true, false, false));
            }
        }

        return new Breakdown(in.poolName(), in.poolUsage(), in.sharesHostDisk(),
                in.qgroupsUntrusted(), List.copyOf(rows), in.hostCaches());
    }

    /**
     * The row for {@code images}, empty when there are none. Its size is what they take in the pool:
     * the compressed files only where Incus keeps them on the pool's filesystem, and of the unpacked
     * images what no template shares. What cleaning frees counts the files wherever they are.
     */
    private static Optional<StorageRow> imageRow(RowKind kind, String id, String name, List<IncusClient.ImageInfo> images,
                                                 String what, Input in, boolean trusted) {
        if (images.isEmpty()) return Optional.empty();
        long files = CleanCommand.totalSize(images);
        long unpacked = -1;
        if (trusted && in.btrfs() != null) {
            for (var sv : in.btrfs().images()) {
                if (sv.exclusiveBytes() < 0 || images.stream().noneMatch(i -> sv.name().startsWith(i.fingerprint()))) continue;
                unpacked = Math.max(0, unpacked) + sv.exclusiveBytes();
            }
        }
        long reclaim = files + Math.max(0, unpacked);
        int n = images.size();
        var note = n + (n == 1 ? " image" : " images") + what
                + (in.imageFilesInPool() ? "" : ", " + diskCell(files) + " of files outside the pool");
        return Optional.of(new StorageRow(kind, id, "", "", name, in.imageFilesInPool() ? reclaim : unpacked, true, note,
                null, List.of(), reclaim, null, true, false, false));
    }

    private static StorageRow emptyRow(String id, String text) {
        return new StorageRow(RowKind.EMPTY_NOTE, id, "", "", text, -1, false, "",
                null, List.of(), -1, null, false, false, false);
    }

    /** Starts the key of a ghost known only by name: its children are updated, so their parent UUID is their own earlier version's. */
    private static final String BEFORE_KEY = "before:";

    /** Less than this, shared with nothing known, is btrfs metadata rather than a deleted build's data. */
    private static final long SHARED_NOISE_BYTES = 1024 * 1024;

    private static void addToGhost(String key, TreeNode node, Map<String, TreeNode> ghostsByKey) {
        var ghost = ghostsByKey.computeIfAbsent(key, k -> new TreeNode(
                RowKind.GHOST, "ghost:" + k, "", "", null, null, null, "", null));
        node.parent = ghost;
        ghost.children.add(node);
    }

    /**
     * The key of a ghost known without UUIDs. The stamps its branches inherited tell two deleted builds
     * of one parent apart, but only when all that came from a deleted build have them: otherwise they share one ghost, so
     * that F8 never offers some of them while another may keep the same build.
     */
    private static String fallbackGhostKey(String prefix, String parentName, TreeNode node, Set<String> buildUnknown) {
        var key = prefix + ":" + parentName;
        return buildUnknown.contains(parentName) ? key
                : key + ":" + node.instance.definitionSha() + ":" + inheritedRfer(node);
    }

    /**
     * The referenced bytes of the parent {@code node} was branched from, which a branch inherits as its
     * own stamp; -1 when it has none. A template's stamp, a project's included, is its own size.
     */
    private static long inheritedRfer(TreeNode node) {
        return node.instance != null && Metadata.TYPE_CLONE.equals(node.instance.type()) && node.instance.referencedBytes() > 0
                ? node.instance.referencedBytes() : -1;
    }

    /** {@code rootPool} when it is known and not the pool shown, else empty. */
    private static String otherPool(String rootPool, String shownPool) {
        return shownPool == null || rootPool.equals(shownPool) ? "" : rootPool;
    }

    private static boolean isBefore(LocalDateTime time, LocalDateTime other) {
        return time != null && other != null && time.isBefore(other);
    }

    /**
     * Whether {@code node}, whose parent UUID {@code pUuid} matches nothing live, was made from an
     * earlier subvolume of {@code live}, the live instance its metadata names as its parent. When
     * nothing tells, it was, unless {@code node} is a copy of itself: that explains the UUID.
     */
    private static boolean madeFromEarlier(TreeNode node, TreeNode live, String pUuid, boolean copyOfItself) {
        // An update of the parent is not a rebuild: a template that was updated too stays below it
        if (copyOfItself) return isBefore(node.createdTime, live.createdTime);
        // Both were made from the same subvolume: the one an update replaced with the live one
        if (live.subvol != null && pUuid.equals(live.subvol.parentUuid())) return true;
        if (node.createdTime == null || live.inPlaceSince() == null) return true;
        return node.createdTime.isBefore(live.inPlaceSince());
    }

    /**
     * Work out what the children of {@code ghost} share with something else that stays, and so is not
     * the ghost's: the most that any of these holds of it.
     * <ul>
     * <li>The nearest live ancestor not rebuilt since the oldest child was made, by its referenced bytes.
     *     An updated one is a copy of the one they share with, so it counts only for what something else
     *     holds too.</li>
     * <li>The ghost of an ancestor that was rebuilt: this one was built from that deleted build.</li>
     * <li>The base image a rebuilt root template was made from, which its new build shares as well,
     *     unless that image was unpacked after the children were made: the rebuild then took a newer one.</li>
     * </ul>
     * Nothing tells which of several deleted builds of an ancestor it was, nor that an ancestor was rebuilt
     * between the ghost's build and its first child; then the ghost shows too little.
     * An updated root template does not name its image any more, so that is not subtracted.
     */
    private static void relateGhost(TreeNode ghost, Collection<TreeNode> ghosts, Map<String, TreeNode> liveByName,
                                    Map<String, String> defParentOf, Map<String, BtrfsUsage.SubvolumeInfo> imageByUuid,
                                    boolean trusted) {
        if (ghost.hint.isEmpty()) return;
        LocalDateTime oldest = null;
        String profile = "";
        // btrfs never gives out an ID again, so a subvolume with a higher one was made later
        long firstId = Long.MAX_VALUE;
        for (var c : ghost.children) {
            if (c.subvol != null) firstId = Math.min(firstId, c.subvol.id());
            if (c.createdTime != null && (oldest == null || c.createdTime.isBefore(oldest))) oldest = c.createdTime;
            if (c.instance != null && profile.isEmpty()) profile = c.instance.profile();
        }
        // An updated template's ghost is keyed by name alone, so its siblings may be under another of that name
        boolean byNameAlone = ghost.id.startsWith("ghost:" + BEFORE_KEY);
        long elsewhere = 0;
        // A deleted instance has no definition to climb: its copies still name their template
        var name = liveByName.containsKey(ghost.hint) || defParentOf.containsKey(ghost.hint) ? ghost.hint : profile;
        var seen = new HashSet<String>();
        while (!isRootParent(name) && seen.add(name)) {
            var live = liveByName.get(name);
            long rfer = live == null ? -1 : live.liveRfer(trusted);
            if (rfer >= 0 && !isBefore(oldest, live.createdTime)) {
                // The live one of the ghost's own name is never the ghost's ancestor, only its copy
                boolean copy = live.updatedTime() != null || name.equals(ghost.hint);
                elsewhere = Math.max(elsewhere, copy ? Math.max(0, rfer - Math.max(0, live.liveExcl(trusted))) : rfer);
                if (name.equals(ghost.hint)) ghost.liveCopy = live.displayName;
                break;
            }
            if (!name.equals(ghost.hint) || byNameAlone) {
                ghost.rebuiltAncestors.add(name);
                for (var older : ghosts) {
                    if (older == ghost || !older.hint.equals(name)
                            || name.equals(ghost.hint) && older.id.startsWith("ghost:" + BEFORE_KEY)) continue;
                    elsewhere = Math.max(elsewhere, older.grossSharedBytes);
                    older.heldBy.add(ghost);
                }
            }
            var image = live == null || live.subvol == null ? null : imageByUuid.get(live.subvol.parentUuid());
            if (trusted && image != null && image.id() < firstId) elsewhere = Math.max(elsewhere, image.referencedBytes());
            name = live == null ? defParentOf.get(name) : live.metadataParent;
        }
        ghost.sharedElsewhereBytes = elsewhere;
    }

    /** What the children of {@code ghost} share beyond what its ancestors hold; 0 when that is not known. */
    private static long ghostExcess(TreeNode ghost) {
        if (ghost.grossSharedBytes < 0 || ghost.sharedElsewhereBytes < 0) return 0;
        return Math.max(0, ghost.grossSharedBytes - ghost.sharedElsewhereBytes);
    }

    /**
     * Two ghosts built from the same rebuilt ancestor may hold the same deleted build of it, which no
     * row shows when nothing else was made from that build. Their rows adding up to more than the pool
     * uses proves it: the excess is taken off them. No total is promised for a ghost where
     * that is so, or where the pool's usage cannot tell.
     */
    private static void settleOverlaps(Collection<TreeNode> ghosts, boolean usageTells, long excessBytes) {
        var overlapping = new ArrayList<TreeNode>();
        for (var ghost : ghosts) {
            for (var other : ghosts) {
                if (other == ghost || Collections.disjoint(ghost.rebuiltAncestors, other.rebuiltAncestors)) continue;
                boolean sole = other.children.size() == 1;
                // A single child shares nothing with anyone when all it has is exclusive, and something when not
                if (sole ? ghostExcess(other) > SHARED_NOISE_BYTES : !usageTells || excessBytes > 0) ghost.overlaps = true;
                if (!sole && ghost.children.size() > 1 && !overlapping.contains(ghost)) overlapping.add(ghost);
            }
        }
        overlapping.sort(Comparator.comparingLong((TreeNode n) -> n.displayBytes).reversed());
        long left = usageTells ? excessBytes : 0;
        for (var ghost : overlapping) {
            if (left <= 0) break;
            long cut = Math.min(left, Math.max(0, ghost.displayBytes));
            ghost.displayBytes -= cut;
            left -= cut;
        }
    }

    private static boolean wouldCycle(TreeNode node, TreeNode candidateParent) {
        var cur = candidateParent;
        var seen = new HashSet<TreeNode>();
        while (cur != null && seen.add(cur)) {
            if (cur == node) return true;
            cur = cur.parent;
        }
        return false;
    }

    private static String dominantParentHint(List<TreeNode> children) {
        var counts = new LinkedHashMap<String, Integer>();
        for (var child : children) {
            if (!isRootParent(child.metadataParent)) {
                counts.merge(child.metadataParent, 1, Integer::sum);
            }
        }
        String best = "";
        int bestCount = 0;
        for (var e : counts.entrySet()) {
            if (e.getValue() > bestCount) {
                best = e.getKey();
                bestCount = e.getValue();
            }
        }
        return best;
    }

    private static void sortTree(List<TreeNode> nodes) {
        nodes.sort(Comparator
                .comparingInt((TreeNode n) -> kindOrder(n.kind))
                .thenComparing(n -> n.displayName, String.CASE_INSENSITIVE_ORDER));
        for (var n : nodes) {
            if (!n.children.isEmpty()) sortTree(n.children);
        }
    }

    private static int kindOrder(RowKind kind) {
        return switch (kind) {
            case TEMPLATE -> 0;
            case INSTANCE -> 1;
            case FAILED_BUILD -> 2;
            case ORPHAN -> 3;
            case OTHER_INSTANCE -> 4;
            case GHOST -> 5;
            default -> 6;
        };
    }

    private static void computeSizes(List<TreeNode> roots, boolean trusted,
                                     Map<String, Long> stampedRfer, Map<String, String> defParentOf,
                                     LocalDateTime now) {
        for (var root : roots) {
            computeSubtreeSizes(root, null, trusted, stampedRfer, defParentOf, now);
        }
    }

    private static void computeSubtreeSizes(TreeNode node, TreeNode ancestor, boolean trusted,
                                            Map<String, Long> stampedRfer, Map<String, String> defParentOf,
                                            LocalDateTime now) {
        // Pre-estimate a ghost's shared bytes before sizing its children, so a stale template sitting
        // directly under a ghost subtracts the ghost's shared base (or nothing when it is the sole
        // child) rather than an unrelated newly-rebuilt live template.
        if (node.kind == RowKind.GHOST) {
            node.displayBytes = ghostOwnBytes(node);
        }

        if (!node.otherPool.isEmpty()) {
            node.note = "on storage pool '" + OutputFormat.oneLine(node.otherPool) + "'";
            return;
        }

        // Compute children so ghosts and branched instances know their descendants' sizes.
        for (var child : node.children) {
            computeSubtreeSizes(child, node, trusted, stampedRfer, defParentOf, now);
        }

        switch (node.kind) {
            case TEMPLATE -> {
                long rfer = node.liveRfer(trusted);
                if (ancestor != null && ancestor.kind == RowKind.GHOST) {
                    long excl = node.liveExcl(trusted);
                    node.displayBytes = node.sharesOnlyItsParent() && excl >= 0 ? excl
                            : rfer >= 0 && ancestor.sharedElsewhereBytes >= 0 ? Math.max(0, rfer - belowBytes(ancestor, trusted))
                            : excl;
                } else if (rfer >= 0) {
                    Long parentRfer = node.template.isRoot() ? null
                            : ancestor != null && ancestor.liveRfer(trusted) >= 0 ? ancestor.liveRfer(trusted)
                            : nearestStampedAncestorRfer(node.template.parent(), stampedRfer, defParentOf);
                    node.displayBytes = referencedDelta(rfer, parentRfer, node.template.isRoot());
                } else {
                    node.displayBytes = node.liveExcl(trusted);
                }
                // What only this template holds is its own, whatever its parent's size says: a copy moved
                // from another pool shares nothing
                if (trusted && node.subvol != null) {
                    node.displayBytes = Math.max(node.displayBytes, node.subvol.exclusiveBytes());
                }
                node.note = "built".equals(node.template.buildStatus()) || node.template.buildStatus().isEmpty()
                        ? "built" : Metadata.ageDescription(node.template.buildStatus(), now);
            }
            case INSTANCE -> {
                long excl = node.liveExcl(trusted);
                if (!node.children.isEmpty() && trusted) {
                    long rfer = node.liveRfer(true);
                    long ancRfer = ancestor != null ? belowBytes(ancestor, true) : -1;
                    if (rfer >= 0 && ancRfer >= 0) {
                        node.displayBytes = Math.max(Math.max(0, excl), Math.max(0, rfer - ancRfer));
                    } else {
                        node.displayBytes = excl;
                    }
                } else {
                    node.displayBytes = excl;
                }
                var age = node.instance.created().isEmpty() ? "" : Metadata.ageDescription(node.instance.created(), now);
                if (!node.children.isEmpty()) {
                    int n = node.children.size();
                    node.note = (age.isEmpty() ? "" : age + ", ") + "shared with " + n + (n == 1 ? " child" : " children");
                } else {
                    node.note = age;
                }
            }
            case FAILED_BUILD -> {
                node.displayBytes = node.liveExcl(trusted);
                var age = node.instance.created().isEmpty() ? "" : Metadata.ageDescription(node.instance.created(), now);
                node.note = age.isEmpty() ? "failed build" : "failed build, " + age;
                node.destroyNames.add(node.name);
            }
            case ORPHAN -> {
                long excl = node.liveExcl(trusted);
                if (excl < 0 && trusted && node.subvol != null) excl = node.subvol.referencedBytes();
                node.displayBytes = excl;
                node.note = "orphan — run 'isx doctor' to remove";
            }
            case OTHER_INSTANCE -> {
                node.displayBytes = node.liveExcl(trusted);
                node.note = node.instance == null ? "not managed by isx"
                        : isBuildCopy(node) ? "a build or update of its template" : "template with no definition";
            }
            default -> {}
        }
    }

    /** The referenced bytes of {@code ancestor}, which a child's own layer comes on top of; -1 when unknown. */
    private static long belowBytes(TreeNode ancestor, boolean trusted) {
        if (ancestor.kind != RowKind.GHOST) return ancestor.liveRfer(trusted);
        return ancestor.sharedElsewhereBytes < 0 ? -1 : ancestor.sharedElsewhereBytes + Math.max(0, ancestor.displayBytes);
    }

    /**
     * The bytes a ghost's own row shows. With two or more children, none of their {@code excl} counts the
     * deleted parent, so the row holds what they share less what is held elsewhere. btrfs counts the
     * parent in a single child's {@code excl}, or the child's row does when it has branches or an earlier
     * version, so the row shows nothing ({@code -1}); unless a younger ghost or the child's snapshots hold
     * the parent as well, which leaves it on no other row.
     */
    private static long ghostOwnBytes(TreeNode ghost) {
        if (ghost.grossSharedBytes < 0 || ghost.sharedElsewhereBytes < 0) return -1;
        if (ghost.children.size() > 1) return ghostExcess(ghost);
        var only = ghost.children.get(0);
        boolean onNoOtherRow = only.children.isEmpty() && only.updatedTime() == null
                && (only.hasSnapshots || !ghost.heldBy.isEmpty());
        return onNoOtherRow && ghostExcess(ghost) > SHARED_NOISE_BYTES ? ghostExcess(ghost) : -1;
    }

    /**
     * What each child of a ghost shares with something else, {@code rfer - excl}: the most among those
     * that share only what they were made from, since one that deleted some of it shares less. Otherwise
     * the least, since the others share what they wrote themselves with their branches, snapshots or
     * earlier version. Without qgroups, two or more children fall back to the {@code disk-referenced}
     * stamp that branches inherited, or to the smallest of the others' own, which holds the parent and
     * more. -1 when unknown.
     */
    private static long grossSharedBytes(TreeNode ghost, boolean trusted) {
        long plainMax = -1;
        long anyMin = Long.MAX_VALUE;
        for (var c : ghost.children) {
            long rfer = trusted ? c.liveRfer(true) : -1;
            long excl = trusted ? c.liveExcl(true) : -1;
            if (rfer < 0 || excl < 0) continue;
            long shared = Math.max(0, rfer - excl);
            if (c.sharesOnlyItsParent()) plainMax = Math.max(plainMax, shared);
            anyMin = Math.min(anyMin, shared);
        }
        if (plainMax >= 0) return plainMax;
        if (anyMin != Long.MAX_VALUE) return anyMin;
        if (ghost.children.size() <= 1) return -1;
        long inherited = -1;
        long ownMin = Long.MAX_VALUE;
        for (var c : ghost.children) {
            inherited = Math.max(inherited, inheritedRfer(c));
            long own = c.template != null ? c.template.referencedBytes() : c.instance != null ? c.instance.referencedBytes() : -1;
            if (own > 0) ownMin = Math.min(ownMin, own);
        }
        return inherited >= 0 ? inherited : ownMin != Long.MAX_VALUE ? ownMin : -1;
    }

    /** Finalize a ghost's note, total reclaim estimate and destroyable instance list (never templates or orphans). */
    private static void finishGhost(TreeNode ghost) {
        int liveTemplates = 0;
        int liveInstances = 0;
        int orphans = 0;
        int others = 0;
        var keepers = new ArrayList<String>();
        collectKeepers(ghost, keepers);
        for (var younger : ghost.heldBy) {
            keepers.add(younger.hint.equals(ghost.hint) ? younger.children.get(0).displayName : younger.displayName);
        }
        // F8 is there to free the deleted parent, so it offers nothing when something would still hold it
        if (keepers.isEmpty()) collectDestroyableInstances(ghost, ghost.destroyNames);
        ghost.keptBy = keepers.size() <= 2 ? String.join(" and ", keepers)
                : keepers.get(0) + " and " + (keepers.size() - 1) + " others";
        for (var c : ghost.children) {
            if (c.kind == RowKind.TEMPLATE) liveTemplates++;
            else if (c.kind == RowKind.ORPHAN) orphans++;
            else if (c.kind == RowKind.OTHER_INSTANCE) others++;
            else liveInstances++;
        }
        long childrenSum = sumSubtreeBytes(ghost);
        boolean freed = keepers.isEmpty() && !ghost.overlaps;
        boolean sole = ghost.children.size() == 1;
        // A single child's own bytes are all it frees, whatever it shares with another ghost
        long total = sole ? childrenSum + Math.max(0, ghost.displayBytes)
                : ghost.displayBytes < 0 ? -1 : ghost.displayBytes + childrenSum;
        ghost.totalReclaimBytes = total > 0 && (freed || sole && keepers.isEmpty()) ? total : -1;
        if (sole && ghost.displayBytes < 0) {
            ghost.note = "space counted in " + (ghost.liveCopy.isEmpty() ? ghost.children.get(0).displayName : ghost.liveCopy);
            return;
        }

        var parts = new ArrayList<String>();
        if (liveTemplates > 0) parts.add(liveTemplates + (liveTemplates == 1 ? " template" : " templates"));
        if (liveInstances > 0) parts.add(liveInstances + (liveInstances == 1 ? " instance" : " instances"));
        if (orphans > 0) parts.add(orphans + (orphans == 1 ? " orphan" : " orphans"));
        if (others > 0) parts.add(others + (others == 1 ? " other" : " others"));
        if (!ghost.heldBy.isEmpty()) {
            int n = ghost.heldBy.size();
            parts.add(n + (n == 1 ? " deleted build" : " deleted builds"));
        }
        var holders = String.join(", ", parts);
        if (ghost.totalReclaimBytes > 0) {
            ghost.note = "shared by " + holders + " (" + diskCell(ghost.totalReclaimBytes) + " total)";
        } else {
            ghost.note = "shared by " + holders;
        }
    }

    /**
     * What F8 on a ghost destroys: the instances and failed builds under it. Never a template or an
     * orphan, nor what was made from one: that stays and keeps the deleted parent's blocks, so
     * destroying its branches would not free them.
     */
    private static void collectDestroyableInstances(TreeNode node, List<String> out) {
        for (var c : node.children) {
            if (!isDestroyable(c)) continue;
            collectDestroyableInstances(c, out);
            out.add(c.name);
        }
    }

    private static boolean isDestroyable(TreeNode node) {
        if (node.kind == RowKind.FAILED_BUILD) return true;
        // A project's template is listed as an instance
        return node.kind == RowKind.INSTANCE && !Metadata.TYPE_PROJECT.equals(node.instance.type()) && !isBuildCopy(node);
    }

    /** Whether this is the copy a build or an update of a template works in, until it takes the template's place. */
    private static boolean isBuildCopy(TreeNode node) {
        return node.name.endsWith(BuildCommand.REBUILDING_SUFFIX);
    }

    /** Names what F8 leaves in place under {@code node}: each keeps the deleted parent at its root. */
    private static void collectKeepers(TreeNode node, List<String> out) {
        for (var c : node.children) {
            if (isDestroyable(c)) collectKeepers(c, out);
            else out.add(c.kind == RowKind.ORPHAN ? "orphan " + c.displayName : c.displayName);
        }
    }

    private static InstanceSubvolumes.Kind kindOfRuntime(String runtime) {
        return "virtual-machine".equals(runtime) ? InstanceSubvolumes.Kind.VM : InstanceSubvolumes.Kind.CONTAINER;
    }

    private static long sumSubtreeBytes(TreeNode node) {
        long sum = 0;
        for (var c : node.children) {
            if (c.displayBytes > 0) sum += c.displayBytes;
            sum += sumSubtreeBytes(c);
        }
        return sum;
    }

    private static long emitTree(TreeNode node, String prefix, boolean isRoot, boolean isLast,
                                 List<StorageRow> out) {
        String branchPrefix = isRoot ? "" : prefix + (isLast ? "└─ " : "├─ ");
        String childPrefix = isRoot ? "" : prefix + (isLast ? "   " : "│  ");

        var glyph = switch (node.kind) {
            case INSTANCE -> Tui.isRunning(node.instance) ? Glyphs.RUNNING : Glyphs.STOPPED;
            case GHOST -> Glyphs.GHOST;
            case FAILED_BUILD -> Glyphs.FAILED;
            case ORPHAN -> Glyphs.WARNING;
            case OTHER_INSTANCE -> Glyphs.STOPPED;
            default -> "";
        };
        boolean running = node.kind == RowKind.INSTANCE && Tui.isRunning(node.instance);
        boolean warn = node.kind == RowKind.ORPHAN || node.kind == RowKind.FAILED_BUILD;
        String target = node.isLiveIncusEntity() ? node.name : null;

        out.add(new StorageRow(
                node.kind, node.id, branchPrefix, glyph, node.displayName,
                node.displayBytes, true, node.note, target,
                List.copyOf(node.destroyNames), node.totalReclaimBytes,
                null, true, running, warn, node.keptBy));

        long sum = node.displayBytes > 0 ? node.displayBytes : 0;
        for (int i = 0; i < node.children.size(); i++) {
            sum += emitTree(node.children.get(i), childPrefix, false, i == node.children.size() - 1, out);
        }
        return sum;
    }

    private static long dnfCacheBytes(BtrfsUsage.PoolSnapshot btrfs, boolean trusted) {
        if (!trusted || btrfs == null) return -1;
        var volumeName = DnfCacheDevice.NAME;
        for (var vol : btrfs.customVolumes()) {
            var n = vol.name();
            if (n.equals(volumeName) || n.equals("default_" + volumeName)) {
                return vol.referencedBytes() >= 0 ? vol.referencedBytes() : vol.exclusiveBytes();
            }
        }
        return -1;
    }

    private static String cacheDescription(String name, int files, boolean loose) {
        var desc = loose ? "loose cache files" : switch (name) {
            case "downloads" -> "tool installers & base images";
            case "registry" -> "OCI container image blobs";
            case "maven-verified" -> "Maven artifacts";
            case "gradle-verified" -> "Gradle artifacts";
            case "npm" -> "npm packages";
            case "confirmed" -> "cached downloads";
            case "git" -> "prepared git repositories";
            case "skills" -> "cached skills";
            case "overview-reads", "overview-summaries" -> "Work tab cache";
            default -> "cache";
        };
        return desc + " (" + files + (files == 1 ? " file)" : " files)");
    }
}
