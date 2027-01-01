package dev.incusspawn.tui;

import dev.incusspawn.Environment;
import dev.incusspawn.Platform;
import dev.incusspawn.Warnings;
import dev.incusspawn.command.CleanCommand;
import dev.incusspawn.command.InstanceListing.InstanceInfo;
import dev.incusspawn.command.InstanceListing.TemplateInfo;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.BtrfsUsage;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceSubvolumes;
import dev.incusspawn.incus.PoolSpace;
import dev.incusspawn.lifecycle.DnfCacheDevice;
import dev.incusspawn.vm.VmDisk;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Off-UI-thread reader for the Storage tab: gathers the pool's btrfs subvolumes/qgroups, orphans,
 * Incus images, DNF cache presence, macOS appliance reserve and host caches, and turns them into a
 * {@link StorageModel.Breakdown}.
 */
final class StorageScanner {

    /** Where Incus keeps its image files, and a pool with no source of its own. */
    private static final Path INCUS_DIR = Path.of("/var/lib/incus");

    private StorageScanner() {}

    /**
     * Whether the directory {@code source} is on the filesystem that holds {@code incusDir}: a pool's
     * may be on another disk. By the mounted device, since two subvolumes of one btrfs filesystem are
     * two file stores. True when {@code source} is empty or either cannot be looked at.
     */
    static boolean sameFilesystem(String source, Path incusDir) {
        if (source.isEmpty()) return true;
        try {
            return Files.getFileStore(Path.of(source)).name().equals(Files.getFileStore(incusDir).name());
        } catch (IOException | RuntimeException e) {
            return true;
        }
    }

    /**
     * Collect all live storage metrics for the Storage tab. Blocks on Incus, btrfs and host
     * filesystem walks — must always run off the UI thread.
     *
     * @param knownHostCaches the last measurement of the host caches to show again, or null to walk them
     */
    static StorageModel.Breakdown scan(IncusClient incus,
                                       List<TemplateInfo> templates,
                                       List<InstanceInfo> instances,
                                       Map<String, ImageDef> imageDefs,
                                       IncusClient.PoolUsage cachedUsage,
                                       List<CleanCommand.HostCacheBucket> knownHostCaches) {
        // One pool listing gives us the CoW pool name, its driver, and whether it shares the host disk.
        String pool = null;
        IncusClient.PoolInfo chosenPool = null;
        boolean poolIsBtrfs = false;
        boolean sharesHostDisk = false;
        boolean imageFilesInPool = false;
        // A listing that fails ends the scan: it must not read as a host with no pool
        var pools = incus.listPoolInfo();
        String fallbackName = null;
        IncusClient.PoolInfo fallback = null;
        for (var entry : pools.entrySet()) {
            var info = entry.getValue();
            var driver = info.driver();
            if (IncusClient.isCowDriver(driver)) {
                pool = entry.getKey();
                chosenPool = info;
                poolIsBtrfs = "btrfs".equals(driver);
                break;
            }
            if (fallback == null) {
                fallbackName = entry.getKey();
                fallback = info;
            }
        }
        // isx cleans images and the DNF cache only on a copy-on-write pool, so only there do they get a row
        boolean cleanable = chosenPool != null;
        if (chosenPool == null) {
            pool = fallbackName;
            chosenPool = fallback;
        }
        if (chosenPool != null) {
            boolean directory = PoolSpace.sharesHostDisk(chosenPool.config());
            sharesHostDisk = directory && !Platform.isMacOS();
            // On a Mac both are on the VM's data disk, whose paths this host cannot look at
            imageFilesInPool = directory && (Platform.isMacOS()
                    || sameFilesystem(chosenPool.config().getOrDefault("source", ""), INCUS_DIR));
        }

        var usage = cachedUsage;
        if (pool != null) {
            try {
                var liveUsage = incus.getPoolUsageBytes(pool);
                if (liveUsage != null) usage = liveUsage;
            } catch (RuntimeException ignored) {}
        }

        BtrfsUsage.PoolSnapshot btrfs = null;
        boolean qgroupsUntrusted = false;
        Set<InstanceSubvolumes.Ref> orphans = Set.of();
        if (pool != null && poolIsBtrfs) {
            var status = BtrfsUsage.status(pool);
            qgroupsUntrusted = status.untrusted();
            btrfs = BtrfsUsage.probeDetailed(pool);
            if (btrfs != null) {
                var onDisk = new HashSet<InstanceSubvolumes.Ref>();
                for (var sv : btrfs.instances()) {
                    var kind = sv.isVm() ? InstanceSubvolumes.Kind.VM : InstanceSubvolumes.Kind.CONTAINER;
                    onDisk.add(new InstanceSubvolumes.Ref(kind, sv.name()));
                }
                var subvolScan = incus.scanSubvolumes(pool, onDisk).orElse(null);
                if (subvolScan != null) orphans = subvolScan.orphans();
            }
        }

        var unusedImages = List.<IncusClient.ImageInfo>of();
        var baseImages = List.<IncusClient.ImageInfo>of();
        if (cleanable) try {
            // The reload reports what is wrong with a definition; a scan may outlast the drawing, and would print it over a shell
            var imageScan = Warnings.withheld(() -> CleanCommand.scanImages(incus));
            unusedImages = imageScan.unused();
            baseImages = imageScan.base();
        } catch (RuntimeException ignored) {}

        boolean dnfCacheExists = false;
        if (cleanable) {
            try {
                dnfCacheExists = incus.storageVolumeExists(pool, DnfCacheDevice.NAME);
            } catch (RuntimeException ignored) {}
        }

        long reserveBytes = 0;
        if (Platform.isMacOS()) {
            reserveBytes = VmDisk.read().map(VmDisk::reserveBytes).orElse(0L);
        }

        var hostCacheRoot = Environment.cacheDir();
        var hostCaches = knownHostCaches != null ? knownHostCaches : CleanCommand.scanHostCaches(hostCacheRoot);

        var defParentOf = new HashMap<String, String>();
        if (imageDefs != null) {
            for (var e : imageDefs.entrySet()) defParentOf.put(e.getKey(), e.getValue().getParent());
        }

        var input = new StorageModel.Input(
                pool, usage, sharesHostDisk, imageFilesInPool,
                templates == null ? List.of() : templates,
                instances == null ? List.of() : instances,
                defParentOf, btrfs, qgroupsUntrusted, orphans,
                unusedImages, baseImages, dnfCacheExists,
                reserveBytes, hostCacheRoot, hostCaches,
                LocalDateTime.now());
        return StorageModel.build(input);
    }
}
