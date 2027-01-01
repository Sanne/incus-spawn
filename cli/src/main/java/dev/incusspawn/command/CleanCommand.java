package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.FileTrees;
import dev.incusspawn.Platform;
import dev.incusspawn.RuntimeServices;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.InstanceDestroyer;
import dev.incusspawn.lifecycle.TemplateLock;
import dev.incusspawn.lifecycle.ZmxSocketForward;
import dev.incusspawn.util.Report;
import dev.incusspawn.vm.VmManager;
import dev.incusspawn.workshop.StagingStore;
import io.hyperfoil.tools.jjq.value.JqValue;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Option;

import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.HostLock;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;
import static dev.incusspawn.util.TerminalText.literal;
import static dev.incusspawn.util.TerminalText.number;

@CommandDefinition(
        name = "clean",
        description = "Remove cached data, state, or configuration",
        generateHelp = true,
        groupCommands = {
                CleanCommand.Cache.class,
                CleanCommand.State.class,
                CleanCommand.Config.class,
                CleanCommand.Pool.class,
                CleanCommand.Dnf.class,
                CleanCommand.All.class
        }
)
public class CleanCommand extends BaseCommand {

    @Override
    protected CommandResult doExecute() throws Exception {
        return printHelp();
    }

    // -- shared helpers --

    public static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return String.format("%.1f GB", bytes / (1024.0 * 1024 * 1024));
    }

    /** One top-level bucket inside {@code ~/.cache/incus-spawn/} (or loose files directly under it). */
    public record HostCacheBucket(String name, Path path, long bytes, int files, boolean loose) {}

    /**
     * Measure {@code ~/.cache/incus-spawn/} split by top-level subdirectory, skipping lock files
     * and anything {@link KeptPaths} preserves. Returns an empty list when the cache holds nothing
     * reclaimable.
     */
    public static List<HostCacheBucket> scanHostCaches() {
        return scanHostCaches(Environment.cacheDir());
    }

    /** {@link #scanHostCaches()} for a given cache root, for tests. */
    public static List<HostCacheBucket> scanHostCaches(Path cacheRoot) {
        if (!Files.isDirectory(cacheRoot)) return List.of();
        var keep = new java.util.LinkedHashSet<>(KeptPaths.paths(KeptPaths.in(List.of(cacheRoot))));
        keep.addAll(LockFiles.in(List.of(cacheRoot)));
        var buckets = new ArrayList<HostCacheBucket>();
        long looseBytes = 0;
        int looseFiles = 0;
        try (var stream = Files.list(cacheRoot)) {
            for (var child : stream.toList()) {
                if (keep.contains(child)) continue;
                if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                    var info = measure(child, keep);
                    if (info != null && info.files() > 0) {
                        buckets.add(new HostCacheBucket(child.getFileName().toString(), child,
                                info.size(), info.files(), false));
                    }
                } else if (Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        looseBytes += Files.size(child);
                        looseFiles++;
                    } catch (IOException ignored) {}
                }
            }
        } catch (IOException ignored) {
            return List.of();
        }
        buckets.sort((a, b) -> Long.compare(b.bytes(), a.bytes()));
        if (looseFiles > 0) {
            buckets.add(new HostCacheBucket("other files", cacheRoot, looseBytes, looseFiles, true));
        }
        return List.copyOf(buckets);
    }

    /**
     * Delete either the whole host cache ({@code ~/.cache/incus-spawn/}) or one direct subdirectory
     * inside it, preserving lock files and refusing while a build holds the cache.
     */
    public static void cleanHostCache(Path target) throws IOException {
        // The guards below know the cache by this very path, so only the comparison is normalized
        var cacheRoot = Environment.cacheDir();
        var normalized = target.normalize();
        boolean whole = normalized.equals(cacheRoot.normalize());
        if (!whole && (!cacheRoot.normalize().equals(normalized.getParent()) || Files.isSymbolicLink(normalized))) {
            throw new IllegalArgumentException("Not a host cache path: " + target);
        }
        if (whole && Files.isSymbolicLink(cacheRoot)) {
            // Deleting the link frees nothing, and the directory it leads to may hold files that are not isx's
            throw new IllegalStateException("it is a link to another directory. Clean the caches listed under it one at a time.");
        }
        CacheUse.refuseWhileInUse(List.of(cacheRoot));
        var keep = new java.util.LinkedHashSet<>(KeptPaths.paths(KeptPaths.in(List.of(cacheRoot))));
        keep.addAll(LockFiles.in(List.of(cacheRoot)));
        if (whole) {
            LockFiles.deleteAround(cacheRoot, keep);
        } else {
            dev.incusspawn.util.HostFile.delete(cacheRoot.resolve(normalized.getFileName())).insideOwnDirectory().treeGivingOwnerWrite(keep);
        }
    }

    record DirInfo(Path path, long size, int files) {}

    /** What deleting {@code dirs} frees, leaving {@code keep} and what lies under each out of the count. */
    static List<DirInfo> collectInfo(List<Path> dirs, Collection<Path> keep) {
        var result = new ArrayList<DirInfo>();
        for (var dir : dirs) {
            if (!Files.isDirectory(dir)) continue;
            var info = measure(dir, keep);
            // Nothing but what is kept left, not even an empty directory: there is nothing here to delete
            if (info == null) continue;
            result.add(info);
        }
        return result;
    }

    /** What deleting {@code dir} frees, or null when it holds only what is kept and what leads to it. */
    private static DirInfo measure(Path dir, Collection<Path> keep) {
        long[] size = {0};
        int[] files = {0};
        int[] removedDirs = {0};
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path sub, BasicFileAttributes attrs) {
                    if (keep.contains(sub)) return FileVisitResult.SKIP_SUBTREE;
                    if (!sub.equals(dir) && !FileTrees.leadsToAny(sub, keep)) removedDirs[0]++;
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!keep.contains(file)) {
                        size[0] += attrs.size();
                        files[0]++;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {}
        if (files[0] == 0 && removedDirs[0] == 0 && FileTrees.leadsToAny(dir, keep)) return null;
        return new DirInfo(dir, size[0], files[0]);
    }

    /** The directories and their total, then the DNF cache volume if there is one, as a group. */
    static void printSummary(String title, List<DirInfo> infos, DnfCacheVolume dnfCache) {
        try (var group = BuildOutput.group(line(title), null)) {
            long total = 0;
            int totalFiles = 0;
            var fields = Report.fields().rightValue();
            for (var info : infos) {
                fields.entry(info.path.toString(), formatSize(info.size), "(" + info.files + " files)");
                total += info.size;
                totalFiles += info.files;
            }
            // The volume's size is not known here, so it stays out of the total, below it
            if (!infos.isEmpty()) fields.entry("Total:", formatSize(total), "(" + totalFiles + " files)");
            for (var row : fields.lines()) BuildOutput.step(line(row));
            if (dnfCache != null) BuildOutput.step(format("and the %s", line(dnfCache.label())));
        }
    }

    /** One line for each path a person keeps (#2666). */
    static void sayKept(List<KeptPaths.Kept> kept) {
        for (var each : kept) BuildOutput.step(format("Kept %s: %s.", line(each.path()), line(each.what())));
    }

    /**
     * The zmx directories of the instances that have them mounted, when {@code dirs} would delete
     * them: deleted, a guest's {@code ~/.zmx} is left on a deleted directory, and every shell into
     * it hangs until it restarts (#2926). A stopped instance's directory goes, since its next start
     * through isx makes it again. {@code incus} is null where isx shares no zmx sessions (macOS).
     *
     * <p>Asks Incus only when there is such a directory; when Incus cannot say which instances run,
     * every one is kept.
     */
    static List<KeptPaths.Kept> zmxInUse(Collection<Path> dirs, IncusClient incus) {
        var root = ZmxSocketForward.instancesDir();
        if (incus == null || !dirs.contains(Environment.vmStateDir())
                || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try {
            var kept = new ArrayList<KeptPaths.Kept>();
            ZmxSocketForward.mountedDirs(incus.listJsonConfig()).forEach((name, dir) -> {
                // A source outside zmx/ is not this clean's to keep
                // Nor one already gone, which would only be named as kept
                if (dir.getParent() != null && dir.getParent().equals(root)
                        && Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                    kept.add(new KeptPaths.Kept(dir, "the zmx sessions of " + name + ", which is running"));
                    // And isx's links to them, which host zmx reaches them through (#1832)
                    var links = ZmxSocketForward.linksDir(name);
                    if (Files.isDirectory(links, LinkOption.NOFOLLOW_LINKS)) {
                        kept.add(new KeptPaths.Kept(links, "the zmx links of " + name + ", which is running"));
                    }
                }
            });
            return kept;
        } catch (RuntimeException e) {
            BuildOutput.warn(format("Could not ask Incus which instances are running: %s", lines(e.getMessage())),
                    "Their zmx sessions are kept, since deleting them hangs every shell into a running instance.");
            return List.of(new KeptPaths.Kept(root, "the zmx sessions of every instance"));
        }
    }

    /**
     * Show what deleting {@code dirs} frees, then its {@code caveats}, and delete them once confirmed.
     *
     * <p>When one of them holds the macOS VM's data disk, it is kept unless {@code deleteInstances}:
     * it is mounted at {@code /var/lib/incus}, so it is the Incus database and the {@code cow} pool,
     * every instance, template and image (#1155). Either way the summary says which.
     *
     * @return whether anything was deleted
     */
    static boolean cleanDirs(List<Path> dirs, boolean deleteInstances, boolean dryRun, boolean skipConfirmation,
                             String category, String header, Runnable caveats, String question, boolean backup)
            throws IOException {
        return cleanDirs(dirs, deleteInstances, dryRun, confirmation(skipConfirmation),
                category, header, caveats, question, null, backup, null);
    }

    static Predicate<String> confirmation(boolean skipConfirmation) {
        return question -> confirmDestructive(question, skipConfirmation, "--skip-confirmation");
    }

    /**
     * As above, with {@code dnfCache} (if not null) listed and confirmed with the directories and
     * deleted before them: it is never deleted on an answer that kept them (#1627).
     *
     * <p>The cache is not deleted while a build uses it ({@link CacheUse}), and isx's lock files always stay ({@link LockFiles}).
     *
     * <p>What a person wrote in the directories stays ({@link KeptPaths}), and with {@code backup}
     * what is deleted from the config directory is first archived ({@link ConfigBackup}, #2666).
     */
    static boolean cleanDirs(List<Path> dirs, boolean deleteInstances, boolean dryRun, Predicate<String> confirm,
                             String category, String header, Runnable caveats, String question,
                             DnfCacheVolume dnfCache, boolean backup, IncusClient incus)
            throws IOException {
        var disk = Environment.vmDataImage();
        // Only a directory holding the disk itself: delete() spares it there and nowhere deeper
        boolean holdsDisk = Files.exists(disk) && dirs.contains(disk.getParent());
        if (deleteInstances && !holdsDisk) {
            BuildOutput.warn("--delete-instances only deletes the macOS VM's data disk, and there is none.",
                    "To remove instances, use 'isx destroy', or 'isx reset' for everything.");
        }
        var kept = new ArrayList<>(KeptPaths.in(dirs));
        kept.addAll(zmxInUse(dirs, incus));
        var keep = new java.util.LinkedHashSet<>(KeptPaths.paths(kept));
        if (holdsDisk && !deleteInstances) keep.add(disk);
        // Not named as kept: a person has no use for them, and a directory holding only them is a clean one
        keep.addAll(LockFiles.in(dirs));
        var infos = collectInfo(dirs, keep);
        if (infos.isEmpty() && dnfCache == null) {
            BuildOutput.step(format("Nothing to clean — no %s data found.", line(category)));
            return false;
        }

        if (!dryRun) CacheUse.refuseWhileInUse(dirs);
        printSummary(dryRun ? "Would delete" : header, infos, dnfCache);
        if (holdsDisk) {
            if (deleteInstances) {
                BuildOutput.warn(format("This includes the VM's data disk (%s): every instance, template and image.", line(disk)),
                        "They cannot be recovered.");
            } else {
                BuildOutput.step(format("Kept %s: the VM's data disk, with every instance, template and image.", line(disk)));
                BuildOutput.stepNote("Pass --delete-instances to delete it too.");
            }
        }
        sayKept(kept);
        KeptPaths.warnIfSearchPathsUnknown(dirs);
        // Planned before the question, so a directory that cannot take it stops the clean unasked
        var archive = backup && !infos.isEmpty() ? ConfigBackup.plan(dirs, keep) : null;
        if (archive != null) archive.announce();
        if (dryRun) return false;
        caveats.run();

        if (!confirm.test(question)) return false;
        // A build may have started while the question stood
        CacheUse.refuseWhileInUse(dirs);

        try (var block = BuildOutput.header(format("Cleaning %s", line(category)))) {
            // Before any delete: a backup that could not be written whole deletes nothing
            if (archive != null) archive.write();
            // First: Incus may need what the directories hold, such as the config
            if (dnfCache != null) dnfCache.delete();
            for (var info : infos) {
                // A killed build's extraction beside the download cache may hold read-only directories
                LockFiles.deleteAround(info.path, keep);
            }
            if (!infos.isEmpty()) {
                long total = infos.stream().mapToLong(i -> i.size).sum();
                int totalFiles = infos.stream().mapToInt(i -> i.files).sum();
                block.success(format("Freed %s from %s files", line(formatSize(total)), number(totalFiles)));
            }
        }
        return true;
    }

    /** The shared DNF cache volume on the CoW pool, which builds recreate on demand. */
    record DnfCacheVolume(IncusClient incus, String pool) {

        /**
         * The volume, or null when there is none.
         *
         * @throws IllegalStateException when Incus could not say, which is not "none"
         */
        static DnfCacheVolume find(IncusClient incus) {
            IncusClient.CowPoolProbe probe;
            try {
                probe = incus.probeCowPool();
            } catch (Exception e) {
                throw couldNotLook(e);
            }
            if (!probe.listed()) throw couldNotLook("Incus did not list its storage pools.");
            return probe.poolName() == null ? null : find(incus, probe.poolName());
        }

        /** The volume if {@code pool} holds it, or null; throws as {@link #find(IncusClient)} does. */
        static DnfCacheVolume find(IncusClient incus, String pool) {
            try {
                return incus.storageVolumeExists(pool, GuestProvisioning.DNF_CACHE_VOLUME)
                        ? new DnfCacheVolume(incus, pool) : null;
            } catch (Exception e) {
                throw couldNotLook(e);
            }
        }

        /** {@link #find(IncusClient)} for a clean the volume is only part of: a warning, and none. */
        static DnfCacheVolume findOrWarn(IncusClient incus) {
            try {
                return find(incus);
            } catch (IllegalStateException e) {
                BuildOutput.warn(lines(failure(e)));
                return null;
            }
        }

        private static IllegalStateException couldNotLook(String why) {
            return new IllegalStateException("could not look for the DNF cache volume: " + why);
        }

        private static IllegalStateException couldNotLook(Exception cause) {
            var e = couldNotLook(reason(cause));
            e.initCause(cause);
            return e;
        }

        private static String reason(Exception e) {
            return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        }

        String label() {
            return "DNF cache volume (" + GuestProvisioning.DNF_CACHE_VOLUME + ") in pool " + pool;
        }

        /** Delete it, or warn: for a clean the volume is only part of. */
        boolean delete() {
            try {
                deleteOrThrow();
                return true;
            } catch (IllegalStateException e) {
                BuildOutput.warn(lines(failure(e)));
                return false;
            }
        }

        /** Delete it, or throw saying why: for {@code isx clean dnf}, whose whole job it is. */
        void deleteOrThrow() {
            try {
                BuildOutput.step(incus.deleteStorageVolume(pool, GuestProvisioning.DNF_CACHE_VOLUME)
                        ? format("Deleted %s", line(label()))
                        : format("The %s was already gone.", line(label())));
            } catch (Exception e) {
                var msg = reason(e);
                var why = msg.toLowerCase().contains("in use")
                        ? "it is in use by a running build. Try again after the build finishes."
                        : msg;
                var failure = new IllegalStateException("could not clean DNF cache volume: " + why);
                failure.initCause(e);
                throw failure;
            }
        }
    }

    // -- subcommands --

    @CommandDefinition(
            name = "cache",
            description = "Remove cached downloads, registry blobs, and build caches (~/.cache/incus-spawn/), and the DNF cache volume builds share",
            generateHelp = true
    )
    public static class Cache extends BaseCommand {

        @Option(name = "dry-run", hasValue = false, description = "Show what would be deleted without deleting")
        boolean dryRun;

        @Option(name = "skip-confirmation", hasValue = false, description = "Skip the confirmation prompt")
        boolean skipConfirmation;

        @Override
        protected CommandResult doExecute() throws Exception {
            // On macOS Incus runs in the VM: while it is stopped there is no Incus to ask
            boolean noIncus = Platform.isMacOS() && !VmManager.isRunning();
            clean(noIncus ? null : RuntimeServices.incus(), dryRun, confirmation(skipConfirmation));
            return CommandResult.SUCCESS;
        }

        /** {@code incus} is null when there is no Incus to ask about the DNF cache volume. */
        static void clean(IncusClient incus, boolean dryRun, Predicate<String> confirm) throws IOException {
            cleanDirs(List.of(Environment.cacheDir()), false, dryRun, confirm, "cache", "Will delete",
                    () -> {}, "Proceed?", incus == null ? null : DnfCacheVolume.findOrWarn(incus), false, null);
        }
    }

    @CommandDefinition(
            name = "dnf",
            description = "Remove only the DNF cache volume that builds share; the next build downloads its packages again",
            generateHelp = true
    )
    public static class Dnf extends BaseCommand {

        @Option(name = "dry-run", hasValue = false, description = "Show what would be deleted without deleting")
        boolean dryRun;

        @Option(name = "skip-confirmation", hasValue = false, description = "Skip the confirmation prompt")
        boolean skipConfirmation;

        @Override
        protected CommandResult doExecute() throws Exception {
            if (Platform.isMacOS() && !VmManager.isRunning()) {
                BuildOutput.error("the DNF cache volume is in the VM, which is stopped.", "Start it with 'isx vm start'.");
                return CommandResult.valueOf(1);
            }
            clean(RuntimeServices.incus(), dryRun, confirmation(skipConfirmation));
            return CommandResult.SUCCESS;
        }

        /**
         * Its whole job is this volume, so not being able to look for it or to delete it is an
         * error (exit 1), never "nothing to clean".
         */
        static void clean(IncusClient incus, boolean dryRun, Predicate<String> confirm) {
            var volume = DnfCacheVolume.find(incus);
            if (volume == null) {
                BuildOutput.step("Nothing to clean — no DNF cache volume found.");
                return;
            }
            groupOfSteps(dryRun ? "Would delete" : "Will delete", List.of(volume.label()));
            if (dryRun) return;
            if (confirm.test("Proceed?")) volume.deleteOrThrow();
        }
    }

    @CommandDefinition(
            name = "state",
            description = "Remove VM state, logs, and appliance artifacts (~/.local/state/ and ~/.local/share/incus-spawn/); keeps the macOS VM's data disk",
            generateHelp = true
    )
    public static class State extends BaseCommand {

        @Option(name = "delete-instances", hasValue = false,
                description = "Also delete the macOS VM's data disk: every instance, template and image")
        boolean deleteInstances;

        @Option(name = "dry-run", hasValue = false, description = "Show what would be deleted without deleting")
        boolean dryRun;

        @Option(name = "skip-confirmation", hasValue = false, description = "Skip the confirmation prompt")
        boolean skipConfirmation;

        @Override
        protected CommandResult doExecute() throws Exception {
            if (Platform.isMacOS() && VmManager.runningOrAdopted()) {
                BuildOutput.error("the VM is running.", "Stop it first with 'isx vm stop'.");
                return CommandResult.valueOf(1);
            }
            // On macOS Incus runs in the VM, stopped here, and isx shares no zmx sessions there
            clean(Platform.isMacOS() ? null : RuntimeServices.incus(), deleteInstances, dryRun,
                    confirmation(skipConfirmation));
            return CommandResult.SUCCESS;
        }

        /** {@code incus} is null when there is no Incus to ask which instances run. */
        static void clean(IncusClient incus, boolean deleteInstances, boolean dryRun, Predicate<String> confirm)
                throws IOException {
            cleanDirs(List.of(Environment.vmStateDir(), Environment.dataDir()), deleteInstances, dryRun, confirm,
                    "state", "Will delete", () -> {}, "Proceed?", null, true, incus);
        }
    }

    @CommandDefinition(
            name = "config",
            description = "Remove configuration, SSH keys, and CA certificate (~/.config/incus-spawn/)",
            generateHelp = true
    )
    public static class Config extends BaseCommand {

        @Option(name = "dry-run", hasValue = false, description = "Show what would be deleted without deleting")
        boolean dryRun;

        @Option(name = "skip-confirmation", hasValue = false, description = "Skip the confirmation prompt")
        boolean skipConfirmation;

        @Option(name = "no-backup", hasValue = false,
                description = "Do not write a backup of the deleted configuration to the current directory")
        boolean noBackup;

        @Override
        protected CommandResult doExecute() throws Exception {
            cleanDirs(List.of(Environment.configDir()), false, dryRun, skipConfirmation, "configuration",
                    "Will delete", () -> BuildOutput.warn(
                            "This will permanently delete your SSH keys, CA certificate, and configuration.",
                            "You will need to run 'isx init' again and rebuild all templates."),
                    "Delete configuration?", !noBackup);
            return CommandResult.SUCCESS;
        }
    }

    @CommandDefinition(
            name = "all",
            description = "Remove cache, state and configuration, and on Linux the DNF cache volume builds share; instances and templates stay, unless --delete-instances deletes the macOS VM's data disk",
            generateHelp = true
    )
    public static class All extends BaseCommand {

        @Option(name = "delete-instances", hasValue = false,
                description = "Also delete the macOS VM's data disk: every instance, template and image")
        boolean deleteInstances;

        @Option(name = "dry-run", hasValue = false, description = "Show what would be deleted without deleting")
        boolean dryRun;

        @Option(name = "skip-confirmation", hasValue = false, description = "Skip the confirmation prompt")
        boolean skipConfirmation;

        @Option(name = "no-backup", hasValue = false,
                description = "Do not write a backup of the deleted configuration to the current directory")
        boolean noBackup;

        @Override
        protected CommandResult doExecute() throws Exception {
            if (Platform.isMacOS() && VmManager.runningOrAdopted()) {
                BuildOutput.error("the VM is running.", "Stop it first with 'isx vm stop'.");
                return CommandResult.valueOf(1);
            }

            // On macOS Incus runs in the VM, stopped here, so there is no Incus to ask about the DNF cache
            clean(Platform.isMacOS() ? null : RuntimeServices.incus(), deleteInstances, dryRun,
                    confirmation(skipConfirmation), !noBackup);
            return CommandResult.SUCCESS;
        }

        /** {@code incus} is null when there is no Incus to ask about the DNF cache volume. */
        static void clean(IncusClient incus, boolean deleteInstances, boolean dryRun, Predicate<String> confirm)
                throws IOException {
            clean(incus, deleteInstances, dryRun, confirm, true);
        }

        /** As above; without {@code backup} the deleted configuration is not archived first. */
        static void clean(IncusClient incus, boolean deleteInstances, boolean dryRun, Predicate<String> confirm,
                          boolean backup) throws IOException {
            var dirs = List.of(
                    Environment.cacheDir(),
                    Environment.vmStateDir(),
                    Environment.dataDir(),
                    Environment.configDir());
            boolean poolDeleted = deleteInstances && Files.exists(Environment.vmDataImage());
            // With only the DNF cache volume left, there is no configuration to warn about
            // Nor when the config directory holds only what a person keeps (#2666)
            var config = List.of(Environment.configDir());
            var configKept = new ArrayList<>(KeptPaths.paths(KeptPaths.in(config)));
            configKept.addAll(LockFiles.in(config));
            boolean configGoes = !collectInfo(config, configKept).isEmpty();
            Runnable caveats = () -> {
                if (configGoes) {
                    BuildOutput.warn("This includes your SSH keys, CA certificate, and configuration.",
                            "You will need to run 'isx init' again and rebuild all templates.");
                }
                if (!poolDeleted) {
                    BuildOutput.note("Built templates and instances in the Incus storage pool are not affected."
                            + " Use 'isx clean pool' to reclaim pool space.");
                }
            };
            // With the data disk gone there is no pool left to hold the DNF cache volume
            var dnfCache = poolDeleted || incus == null ? null : DnfCacheVolume.findOrWarn(incus);
            cleanDirs(dirs, deleteInstances, dryRun, confirm, "incus-spawn",
                    "Will delete incus-spawn cache, state, and configuration", caveats,
                    "Delete everything listed?", dnfCache, backup, incus);
        }
    }

    // -- shared pool-clean logic (used by both CLI and TUI) --

    public record CleanScan(
            String poolName,
            IncusClient.PoolUsage usage,
            List<String> failedBuilds,
            List<IncusClient.ImageInfo> unusedImages,
            List<IncusClient.ImageInfo> baseImages,
            boolean dnfCacheExists
    ) {
        public long unusedImagesBytes() {
            return totalSize(unusedImages);
        }

        public long baseImagesBytes() {
            return totalSize(baseImages);
        }
    }

    public record CleanResult(
            String poolName,
            IncusClient.PoolUsage beforeUsage,
            IncusClient.PoolUsage afterUsage,
            int failedBuildsDeleted,
            int unusedImagesDeleted,
            int baseImagesDeleted,
            boolean dnfCacheDeleted,
            List<String> warnings
    ) {
        public boolean found() {
            return failedBuildsDeleted > 0 || unusedImagesDeleted > 0 || baseImagesDeleted > 0 || dnfCacheDeleted;
        }
    }

    public static long totalSize(List<IncusClient.ImageInfo> images) {
        return images.stream().mapToLong(IncusClient.ImageInfo::size).sum();
    }

    /**
     * Delete every failed build, then tell the proxy once. A failed build keeps the static IP
     * and account pins its build was given (#903), so until the proxy re-reads, the next
     * holder of that address would be served the deleted build's accounts.
     */
    static int deleteFailedBuilds(IncusClient incus, List<String> warnings) {
        return deleteFailedBuilds(incus, findFailedBuilds(incus), name -> {},
                (name, e) -> warnings.add("Could not delete " + name + ": " + e.getMessage()));
    }

    /** Delete these failed builds, reporting each, then tell the proxy once if any went. */
    static int deleteFailedBuilds(IncusClient incus, List<String> names, Consumer<String> deleted,
                                  BiConsumer<String, Exception> failed) {
        int count = 0;
        // One settle of the pool's accounting at the end, not one per build (#2061)
        try (var batch = incus.deleteBatch()) {
            for (var name : names) {
                try {
                    if (!deleteIfStillFailedBuild(incus, name)) continue;
                    count++;
                    deleted.accept(name);
                } catch (Exception e) {
                    failed.accept(name, e);
                }
            }
        }
        if (count > 0) InstanceDestroyer.refreshProxy();
        return count;
    }

    /** Delete one failed build and tell the proxy, as {@link #deleteFailedBuilds} does. */
    static void deleteFailedBuild(IncusClient incus, String name) {
        if (deleteIfStillFailedBuild(incus, name)) InstanceDestroyer.refreshProxy();
    }

    /**
     * Delete {@code name} while it is still a failed build, false when it is gone. A failed build
     * may be kept under its template's {@code -rebuilding} name, which the template's next build,
     * update or project create takes over (#3224): what the scan found may be that work's instance
     * by the time a person confirms, and it is not deleted then.
     */
    private static boolean deleteIfStillFailedBuild(IncusClient incus, String name) {
        if (!name.endsWith(BuildCommand.REBUILDING_SUFFIX)) return deleteWhileFailedBuild(incus, name);
        // Held across the check and the delete, so no build takes the name over between them
        var template = name.substring(0, name.length() - BuildCommand.REBUILDING_SUFFIX.length());
        var building = TemplateLock.building(template);
        if (building.isEmpty()) throw new IllegalStateException("a build or update of " + template + " is under way");
        try (var held = building.get()) {
            return deleteWhileFailedBuild(incus, name);
        }
    }

    /** {@link #deleteIfStillFailedBuild} once nothing else may take {@code name} over meanwhile. */
    private static boolean deleteWhileFailedBuild(IncusClient incus, String name) {
        var meta = incus.instanceMetadata(name);
        if (dev.incusspawn.config.Jjq.isMissing(meta)) return false;
        if (!Metadata.TYPE_FAILED_BUILD.equals(meta.path("config").pathText(Metadata.TYPE, ""))) {
            throw new IllegalStateException("it is no longer a failed build");
        }
        incus.delete(name, true, meta);
        return true;
    }

    /**
     * The workshop instances whose session the staging store no longer holds (#3339): the session
     * was discarded or applied while its instance was kept, so nothing can return to it. An
     * instance whose session cannot be read is kept, and so is every one when the staging
     * directory is missing: run under another home, such as through sudo, every session would
     * look gone.
     */
    static List<String> abandonedWorkshops(JqValue listing, StagingStore store) {
        var abandoned = new ArrayList<String>();
        if (!listing.isArray() || !java.nio.file.Files.isDirectory(store.stagingRoot())) return abandoned;
        for (var node : listing.asList()) {
            var session = WorkshopLaunch.sessionOf(node);
            if (session == null) continue;
            try {
                var name = node.pathText("name", "");
                if (!name.isEmpty() && store.load(session).isEmpty()) abandoned.add(name);
            } catch (IOException | RuntimeException e) {
                // Kept: a session that cannot be read may still be one to return to
            }
        }
        return abandoned;
    }

    static List<String> findFailedBuilds(IncusClient incus) {
        return findFailedBuilds(incus.list());
    }

    static List<String> findFailedBuilds(List<java.util.Map<String, String>> instances) {
        var result = new ArrayList<String>();
        for (var inst : instances) {
            // By the type the build stamped when it kept it, never by a name a person may give (#3224)
            if (Metadata.TYPE_FAILED_BUILD.equals(inst.get("isx-type"))) result.add(inst.get("name"));
        }
        return result;
    }

    /**
     * Local images split by what deleting them costs. {@code unused} match no template at all.
     * {@code base} are the base images a template downloads from its {@code image_url} or
     * {@code vm_image_url}: deleting one is safe, but the next build of that template has to
     * download it again, so, like the DNF cache, they are only removed on request. An image
     * behind a template's alias that has no URL to fetch it again is in neither list.
     */
    public record ImageScan(List<IncusClient.ImageInfo> unused, List<IncusClient.ImageInfo> base) {}

    static ImageScan classifyImages(List<IncusClient.ImageInfo> images, Collection<ImageDef> defs) {
        var knownAliases = new HashSet<String>();
        var downloadedAliases = new HashSet<String>();
        for (var def : defs) {
            var img = def.getImage();
            if (img == null || img.contains(":")) continue;
            knownAliases.add(img);
            if (def.getImageUrl() != null) downloadedAliases.add(img);
            if (def.getVmImageUrl() != null) {
                // Both, whichever file this definition names now: an older isx on the same host
                // keeps the stock image under <image>-vm
                for (var alias : BuildCommand.vmImageAliases(img)) {
                    knownAliases.add(alias);
                    downloadedAliases.add(alias);
                }
            }
        }
        var unused = new ArrayList<IncusClient.ImageInfo>();
        var base = new ArrayList<IncusClient.ImageInfo>();
        for (var image : images) {
            if (image.aliases().stream().anyMatch(downloadedAliases::contains)) base.add(image);
            else if (image.aliases().stream().noneMatch(knownAliases::contains)) unused.add(image);
        }
        return new ImageScan(unused, base);
    }

    public static ImageScan scanImages(IncusClient incus) {
        return classifyImages(incus.listImages(), ImageDef.loadAll().values());
    }

    static List<IncusClient.ImageInfo> findUnusedImages(IncusClient incus) {
        return scanImages(incus).unused();
    }

    public static CleanScan scanPool(IncusClient incus) {
        var pool = incus.findCowPool();
        if (pool == null) return null;

        var usage = incus.getPoolUsageBytes(pool);
        var failedBuilds = findFailedBuilds(incus);
        var images = scanImages(incus);
        boolean dnfExists = false;
        try {
            dnfExists = incus.storageVolumeExists(pool, GuestProvisioning.DNF_CACHE_VOLUME);
        } catch (Exception ignored) {}
        return new CleanScan(pool, usage, failedBuilds, images.unused(), images.base(), dnfExists);
    }

    /** Remove everything reclaimable, cached base images included. */
    static CleanResult cleanPool(IncusClient incus) {
        return cleanPool(incus, true, true, true, true);
    }

    public static CleanResult cleanPool(IncusClient incus,
                                 boolean deleteFailedBuilds,
                                 boolean deleteUnusedImages,
                                 boolean deleteBaseImages,
                                 boolean deleteDnfCache) {
        var pool = incus.findCowPool();
        if (pool == null) return null;

        var beforeUsage = incus.getPoolUsageBytes(pool);
        var warnings = new ArrayList<String>();

        int failedDeleted = deleteFailedBuilds ? deleteFailedBuilds(incus, warnings) : 0;

        int imagesDeleted = 0;
        int baseImagesDeleted = 0;
        if (deleteUnusedImages || deleteBaseImages) {
            var images = scanImages(incus);
            if (deleteUnusedImages) imagesDeleted = deleteImages(incus, images.unused(), warnings);
            if (deleteBaseImages) baseImagesDeleted = deleteImages(incus, images.base(), warnings);
        }

        boolean dnfDeleted = false;
        if (deleteDnfCache) {
            try {
                if (incus.storageVolumeExists(pool, GuestProvisioning.DNF_CACHE_VOLUME)) {
                    if (incus.deleteStorageVolume(pool, GuestProvisioning.DNF_CACHE_VOLUME)) {
                        dnfDeleted = true;
                    }
                }
            } catch (Exception e) {
                var msg = e.getMessage();
                if (msg != null && msg.toLowerCase().contains("in use")) {
                    warnings.add("DNF cache volume in use by a running build");
                } else {
                    warnings.add("Could not clean DNF cache volume: " + msg);
                }
            }
        }

        boolean anyDeleted = failedDeleted > 0 || imagesDeleted > 0 || baseImagesDeleted > 0 || dnfDeleted;
        var afterUsage = anyDeleted ? incus.getPoolUsageBytes(pool) : beforeUsage;
        return new CleanResult(pool, beforeUsage, afterUsage,
                failedDeleted, imagesDeleted, baseImagesDeleted, dnfDeleted, warnings);
    }

    private static int deleteImages(IncusClient incus, List<IncusClient.ImageInfo> images, List<String> warnings) {
        int deleted = 0;
        for (var image : images) {
            try {
                deleteImage(incus, image);
                deleted++;
            } catch (Exception e) {
                warnings.add("Could not delete image: " + e.getMessage());
            }
        }
        return deleted;
    }

    static void deleteImage(IncusClient incus, IncusClient.ImageInfo image) {
        for (var alias : image.aliases()) {
            incus.deleteImageAlias(alias);
        }
        incus.deleteImage(image.fingerprint());
    }

    @CommandDefinition(
            name = "pool",
            description = "Reclaim space from the storage pool (failed builds, workshop instances that you kept, unused images, build caches)",
            generateHelp = true
    )
    public static class Pool extends BaseCommand {

        @Option(name = "base-images", hasValue = false,
                description = "Also remove downloaded base images; the next build of their templates downloads them again")
        boolean baseImages;

        @Option(name = "dry-run", hasValue = false, description = "Show what would be deleted without deleting")
        boolean dryRun;

        @Option(name = "skip-confirmation", hasValue = false, description = "Skip the confirmation prompt")
        boolean skipConfirmation;

        /** What became of one category of things to reclaim, in the order that {@link #and} keeps. */
        enum Found {
            /** There was none. */
            NOTHING,
            /** There was some, and all of it is still there: a dry run, a no, or a failure. */
            LEFT,
            /** At least one is gone. */
            DELETED;

            Found and(Found other) {
                return compareTo(other) >= 0 ? this : other;
            }

            static Found deleted(boolean any) {
                return any ? DELETED : LEFT;
            }
        }

        @Override
        protected CommandResult doExecute() throws Exception {
            var incus = RuntimeServices.incus();
            var pool = incus.findCowPool();
            if (pool == null) {
                BuildOutput.step("No copy-on-write storage pool found.");
                return CommandResult.SUCCESS;
            }

            try (var block = BuildOutput.header("Reclaim pool space")) {
                var usage = incus.getStoragePoolUsage(pool);
                BuildOutput.step(line(usage));

                var found = Found.NOTHING;

                found = found.and(cleanFailedBuilds(incus, dryRun, skipConfirmation));
                var workshops = new StagingStore();
                var instances = incus.listJsonConfig();
                found = found.and(nameAbandonedWorkshops(instances, workshops));
                found = found.and(cleanKeptWorkshops(incus, instances, workshops, dryRun, skipConfirmation ? null : Prompts.terminal(),
                        name -> {
                            var result = DestroyCommand.destroyNames(incus, List.of(name));
                            return result.failed() == 0 && result.skipped() == 0;
                        }));
                var images = scanImages(incus);
                found = found.and(cleanImages(incus, images.unused(), "Unused images", "unused image(s)", dryRun, skipConfirmation));
                if (baseImages) {
                    found = found.and(cleanImages(incus, images.base(), "Cached base images", "cached base image(s)",
                            dryRun, skipConfirmation));
                }
                found = found.and(cleanDnfCacheFromPool(incus, pool, dryRun, confirmation(skipConfirmation)));

                if (found == Found.NOTHING) {
                    BuildOutput.step("Nothing to clean — no reclaimable artifacts found.");
                }
                if (!baseImages && !images.base().isEmpty()) {
                    BuildOutput.note(format("Kept %s cached base image(s) (~%s); pass --base-images to remove them"
                            + " (the next build downloads them again).",
                            number(images.base().size()), line(formatSize(totalSize(images.base())))));
                }

                if (found == Found.DELETED) {
                    var newUsage = incus.getStoragePoolUsage(pool);
                    block.success(format("Reclaimed — %s", line(newUsage)));
                }

                return CommandResult.SUCCESS;
            }
        }

        /**
         * Names the instances whose workshop has ended, and destroys none: each may be a person's
         * {@code incus copy}, under whatever name, and with the session gone nothing tells.
         */
        static Found nameAbandonedWorkshops(JqValue listing, StagingStore store) {
            var abandoned = abandonedWorkshops(listing, store);
            if (abandoned.isEmpty()) return Found.NOTHING;
            groupOfSteps("Instances whose workshop has ended (" + abandoned.size() + ")", abandoned);
            BuildOutput.note("Each may be your copy of a workshop, so isx leaves it.");
            BuildOutput.note("'isx destroy <instance>' destroys one.");
            return Found.LEFT;
        }

        /**
         * The workshop instances whose session is still there and which no terminal has open (#3478):
         * keeping one was the person's choice, or its terminal closed, so each is asked about by
         * itself, and none goes without its own yes. {@code prompts} is null where nothing may be
         * asked, {@code --skip-confirmation} included: they are then only listed. {@code destroy}
         * destroys an instance by name and says whether it is gone.
         */
        static Found cleanKeptWorkshops(IncusClient incus, JqValue listing, StagingStore store,
                                        boolean dryRun, Prompts prompts, Predicate<String> destroy) {
            List<WorkshopSessions.Session> kept;
            try {
                kept = WorkshopSessions.list(store, listing).stream()
                        .filter(s -> s.state() == WorkshopSessions.State.KEPT).toList();
            } catch (IOException | RuntimeException e) {
                // The rest of the clean needs no workshop session
                BuildOutput.warn(literal("isx could not read the workshop sessions:"), lines(WorkshopReview.messageOf(e)));
                return Found.LEFT;
            }
            if (kept.isEmpty()) return Found.NOTHING;

            groupOfSteps("Kept workshop instances (" + kept.size() + ")", kept.stream()
                    .map(s -> s.instance() + " (" + s.status() + ", " + s.holds() + ")").toList());
            BuildOutput.note("'isx workshop --resume <instance>' goes back to its agent.");
            if (dryRun || prompts == null) {
                BuildOutput.note("isx destroys one only after a yes of its own, asked at a terminal.");
                return Found.LEFT;
            }
            var found = Found.LEFT;
            for (var session : kept) {
                var name = line(session.instance());
                if (!askYesNo(prompts, "Destroy " + name.text() + " and its agent's conversation?", false)) continue;
                found = found.and(Found.deleted(destroyKept(incus, store, session, destroy)));
            }
            return found;
        }

        /** Destroys {@code session}'s instance while no terminal can open it, and the session with it when it holds nothing to review; whether it is gone. */
        private static boolean destroyKept(IncusClient incus, StagingStore store, WorkshopSessions.Session session,
                                           Predicate<String> destroy) {
            var name = line(session.instance());
            var destroyed = false;
            try {
                HostLock open;
                try {
                    open = store.open(session.id());
                } catch (HostLock.HostLockException e) {
                    // A lock file that cannot be used is no terminal: said below as the failure it is
                    if (e.getCause() instanceof IOException) throw e;
                    BuildOutput.warn(format("%s is open in a terminal again, so it stays.", name));
                    return false;
                }
                try (open) {
                    // Read again: the question may have waited long
                    if (!WorkshopDiscard.holdsSession(incus, session.instance(), session.id(), session.manifest().metadata().instanceId())) {
                        BuildOutput.step(format("%s is no longer that workshop's instance, so it stays.", name));
                        return false;
                    }
                    destroyed = destroy.test(session.instance());
                    if (!destroyed) return false;
                    var left = store.load(session.id()).orElse(null);
                    if (left == null) return true;
                    if (left.stagedEntries().isEmpty()) {
                        // Read requests alone go too: no agent is left to read the answers
                        store.discardSession(session.id());
                    } else {
                        BuildOutput.step(format("Its proposals stay staged: 'isx workshop review %s' shows them.",
                                line(StagingStore.shortId(session.id()))));
                    }
                }
            } catch (IOException | RuntimeException e) {
                // One workshop's failure leaves the others, and the rest of the clean, to go on
                BuildOutput.warn(destroyed ? format("%s is destroyed, but its session could not be ended: %s", name, lines(failure(e)))
                        : format("Could not destroy %s: %s", name, lines(failure(e))));
            }
            return destroyed;
        }

        private Found cleanFailedBuilds(IncusClient incus, boolean dryRun, boolean skip) {
            var failed = findFailedBuilds(incus);
            if (failed.isEmpty()) return Found.NOTHING;

            groupOfSteps("Failed builds (" + failed.size() + ")", failed);

            if (dryRun) {
                BuildOutput.step(format("Would delete %s failed build instance(s).", number(failed.size())));
                return Found.LEFT;
            }

            if (!confirmDestructive("Delete " + failed.size() + " failed build instance(s)?", skip, "--skip-confirmation")) {
                return Found.LEFT;
            }

            var deleted = deleteFailedBuilds(incus, failed, name -> BuildOutput.step(format("Deleted %s", line(name))),
                    (name, e) -> BuildOutput.warn(format("Could not delete %s: %s", line(name), lines(failure(e)))));
            return Found.deleted(deleted > 0);
        }

        private Found cleanImages(IncusClient incus, List<IncusClient.ImageInfo> images, String title,
                                    String noun, boolean dryRun, boolean skip) {
            if (images.isEmpty()) return Found.NOTHING;

            groupOfSteps(title + " (" + images.size() + ", ~" + formatSize(totalSize(images)) + ")", images.stream()
                    .map(image -> image.label() + " (" + formatSize(image.size()) + ")").toList());

            if (dryRun) {
                BuildOutput.step(format("Would delete %s %s.", number(images.size()), line(noun)));
                return Found.LEFT;
            }

            if (!confirmDestructive("Delete " + images.size() + " " + noun + "?", skip, "--skip-confirmation")) {
                return Found.LEFT;
            }

            var found = Found.LEFT;
            for (var image : images) {
                try {
                    deleteImage(incus, image);
                    found = Found.DELETED;
                    BuildOutput.step(format("Deleted %s", line(image.label())));
                } catch (Exception e) {
                    BuildOutput.warn(format("Could not delete image %s: %s", line(image.label()), lines(failure(e))));
                }
            }
            return found;
        }

        /** List the DNF cache volume and delete it once confirmed, like every other category here. */
        static Found cleanDnfCacheFromPool(IncusClient incus, String pool, boolean dryRun,
                                           Predicate<String> confirm) {
            DnfCacheVolume volume;
            try {
                volume = DnfCacheVolume.find(incus, pool);
            } catch (IllegalStateException e) {
                // The pool listing just answered, so this is rare; the other categories still stand
                BuildOutput.warn(lines(failure(e)));
                return Found.NOTHING;
            }
            if (volume == null) return Found.NOTHING;

            groupOfSteps("DNF cache volume", List.of(volume.label()));
            if (dryRun) {
                BuildOutput.step("Would delete the DNF cache volume; the next build downloads its packages again.");
                return Found.LEFT;
            }
            if (confirm.test("Delete the DNF cache volume? The next build downloads its packages again.")) {
                return Found.deleted(volume.delete());
            }
            return Found.LEFT;
        }
    }
}
