package dev.incusspawn.workshop;

import dev.incusspawn.Environment;
import dev.incusspawn.OwnDirectory;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.workshop.OverlayValidator.OverlayValidationResult;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import dev.incusspawn.workshop.WorkshopManifest.Operation;
import dev.incusspawn.workshop.WorkshopManifest.StagedEntry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Host-side apply engine for approved {@code isx workshop} proposals (#3335).
 *
 * <p>Deliberately separate from {@link StagingStore}, {@link DestinationPolicy} and
 * {@link OverlayValidator} so the workshop MCP server (stage 4) never holds a write path to active
 * host configuration directories.
 *
 * <p>Before touching disk, every apply (full batch or partial subset):
 * <ol>
 *   <li>Re-validates the chosen subset as an overlay via {@link OverlayValidator}.</li>
 *   <li>Re-verifies path confinement against {@link DestinationPolicy}.</li>
 *   <li>Verifies every edit and delete against its recorded base SHA-256 (and absence for creates
 *       and new built-in overrides), refusing cleanly on concurrent host modification.</li>
 *   <li>Applies creates and edits in topological order (parents before children) via
 *       {@link HostFile}, then applies deletes in reverse topological order (children before
 *       parents) via {@link HostFile#delete} with an explicit ownership reason.</li>
 *   <li>When a write or delete fails partway, undoes every change this apply already made, in
 *       reverse order, so the host is left as it was and the session still holds every entry.
 *       A change that cannot be undone is removed from the session by {@link #applyAndCommit},
 *       since it is on disk, and named in the {@link PartialApplyException}.</li>
 * </ol>
 */
public final class StagingApplier {

    private StagingApplier() {}

    /** One change written or deleted on disk. */
    public record AppliedChange(StagedEntry entry, Path targetPath, Operation operation) {}

    /** A concurrent host-side modification or creation detected before writing. */
    public record FileConflict(StagedEntry entry, Path targetPath, String reason) {}

    /**
     * A write or delete failed partway through an apply, or recording the applied changes in the
     * session did. Every change made was undone, except {@link #leftOnDisk()}, whose undo failed too.
     */
    public static final class PartialApplyException extends IOException {
        private final transient StagedEntry failed;
        private final transient List<AppliedChange> leftOnDisk;

        PartialApplyException(StagedEntry failed, Exception cause, List<AppliedChange> leftOnDisk) {
            super(message(failed, cause, leftOnDisk), cause);
            this.failed = failed;
            this.leftOnDisk = List.copyOf(leftOnDisk);
        }

        /** The entry whose write or delete failed, or null when recording the applied changes did. */
        public StagedEntry failed() {
            return failed;
        }

        /** Changes this apply made and could not undo, in the order they were made. */
        public List<AppliedChange> leftOnDisk() {
            return leftOnDisk;
        }

        private static String message(StagedEntry failed, Exception cause, List<AppliedChange> left) {
            var head = failed == null
                    ? "Recording the applied changes in the workshop session failed (" + cause.getMessage() + ")"
                    : "Applying the " + failed.operation().wireName() + " of '" + failed.name() + "' to "
                            + failed.targetPath() + " failed (" + cause.getMessage() + ")";
            if (left.isEmpty()) return head + "; every change this apply made was undone";
            var names = left.stream().map(c -> c.operation().wireName() + " of '" + c.entry().name()
                    + "' at " + c.targetPath()).toList();
            return head + ", and these changes could not be undone, so they stay applied: "
                    + String.join(", ", names);
        }
    }

    /** The file operations an apply makes: a seam, so a test can fail one partway. */
    interface Disk {
        boolean createOnce(Path target, byte[] content) throws IOException;

        void replace(Path target, byte[] content) throws IOException;

        void delete(Path target, String why, HostFile.Seen seen) throws IOException;

        /** Delete a file this apply created a moment ago, undoing it. */
        void deleteCreated(Path target) throws IOException;
    }

    static final Disk HOST_DISK = new Disk() {
        @Override
        public boolean createOnce(Path target, byte[] content) throws IOException {
            return HostFile.at(target).durable().notFollowingLinks().readable().createOnce(content);
        }

        @Override
        public void replace(Path target, byte[] content) throws IOException {
            HostFile.at(target).durable().notFollowingLinks().readable().replace(content);
        }

        @Override
        public void delete(Path target, String why, HostFile.Seen seen) throws IOException {
            HostFile.delete(target).because(why, seen).ifPresent();
        }

        @Override
        public void deleteCreated(Path target) throws IOException {
            HostFile.delete(target).madeHere().ifPresent();
        }
    };

    /** Outcome of an apply attempt. */
    public sealed interface ApplyResult permits ApplyResult.Applied, ApplyResult.ValidationFailed, ApplyResult.Conflict {

        /** All selected entries were applied cleanly in topological order. */
        record Applied(List<AppliedChange> changes) implements ApplyResult {
            public Applied {
                changes = List.copyOf(changes);
            }
        }

        /** The selected batch or subset failed overlay validation; nothing was written to disk. */
        record ValidationFailed(OverlayValidationResult validation) implements ApplyResult {}

        /** One or more target files changed concurrently on the host; nothing was written to disk. */
        record Conflict(List<FileConflict> conflicts) implements ApplyResult {
            public Conflict {
                conflicts = List.copyOf(conflicts);
            }
        }
    }

    /**
     * Order staged entries for display and apply: creates and edits in topological order (parents
     * before children), followed by deletes in reverse topological order (children before parents).
     * Preserves original staged order for independent entries and terminates safely even if the
     * input contains a cycle.
     */
    public static List<StagedEntry> topologicalOrder(List<StagedEntry> entries,
                                                     Map<String, ImageDef> overlay,
                                                     Map<String, ImageDef> liveDefs) {
        var writes = new ArrayList<StagedEntry>();
        var deletes = new ArrayList<StagedEntry>();
        for (var entry : entries) {
            if (entry.operation() == Operation.DELETE) deletes.add(entry);
            else writes.add(entry);
        }

        var ordered = new ArrayList<StagedEntry>(entries.size());
        ordered.addAll(sortParentBeforeChild(writes, overlay));
        ordered.addAll(sortChildBeforeParent(deletes, liveDefs));
        return List.copyOf(ordered);
    }

    /** Apply every staged entry in {@code manifest}. */
    public static ApplyResult applyAll(
            WorkshopManifest manifest,
            DestinationPolicy policy,
            Map<String, ImageDef> liveDefs,
            SpawnConfig config,
            ToolDefLoader toolDefLoader,
            Iterable<ToolSetup> cdiTools
    ) throws IOException {
        var allIds = manifest.stagedEntries().stream().map(StagedEntry::id).toList();
        return applySubset(manifest, allIds, policy, liveDefs, config, toolDefLoader, cdiTools);
    }

    /**
     * Apply a chosen subset of entries (identified by {@link StagedEntry#id()}) from
     * {@code manifest}. Re-validates the subset as an overlay and checks every base SHA-256 before
     * touching disk.
     */
    public static ApplyResult applySubset(
            WorkshopManifest manifest,
            Collection<String> selectedIds,
            DestinationPolicy policy,
            Map<String, ImageDef> liveDefs,
            SpawnConfig config,
            ToolDefLoader toolDefLoader,
            Iterable<ToolSetup> cdiTools
    ) throws IOException {
        return applySubset(manifest, selectedIds, policy, liveDefs, config, toolDefLoader, cdiTools, HOST_DISK,
                changes -> {});
    }

    static ApplyResult applySubset(
            WorkshopManifest manifest,
            Collection<String> selectedIds,
            DestinationPolicy policy,
            Map<String, ImageDef> liveDefs,
            SpawnConfig config,
            ToolDefLoader toolDefLoader,
            Iterable<ToolSetup> cdiTools,
            Disk disk,
            Commit commit
    ) throws IOException {
        Objects.requireNonNull(manifest, "manifest");
        Objects.requireNonNull(selectedIds, "selectedIds");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(liveDefs, "liveDefs");

        var byId = new LinkedHashMap<String, StagedEntry>();
        for (var entry : manifest.stagedEntries()) {
            byId.put(entry.id(), entry);
        }
        var selected = new ArrayList<StagedEntry>(selectedIds.size());
        var seenIds = new HashSet<String>();
        for (var id : selectedIds) {
            if (!seenIds.add(id)) continue;
            var entry = byId.get(id);
            if (entry == null) {
                throw new IllegalArgumentException("Unknown staged entry ID: " + id);
            }
            selected.add(entry);
        }
        if (selected.isEmpty()) {
            return new ApplyResult.Applied(List.of());
        }

        // 1. Re-validate the chosen subset as a whole overlay before touching disk.
        var validation = OverlayValidator.validate(selected, liveDefs, config, toolDefLoader, cdiTools);
        if (validation.hasErrors()) {
            return new ApplyResult.ValidationFailed(validation);
        }

        // 2. Re-verify path confinement and destination policy for every selected entry.
        var trustedByEntry = new HashMap<String, DestinationPolicy.TrustedDestination>();
        for (var entry : selected) {
            DestinationPolicy.validateName(entry.kind(), entry.name());
            if (entry.kind() != DefinitionKind.TEMPLATE) {
                throw new DestinationPolicy.DestinationPolicyException(
                        "Staging kind '" + entry.kind().wireName() + "' is not supported yet");
            }
            if (entry.operation() == Operation.DELETE) {
                var existing = liveDefs.get(entry.name());
                if (existing != null && existing.isBuiltIn()) {
                    throw new DestinationPolicy.DestinationPolicyException(
                            "Cannot delete built-in template '" + entry.name() + "'");
                }
            }
            trustedByEntry.put(entry.id(), policy.verifyTargetConfined(entry.kind(), entry.targetPath()));
        }
        DestinationPolicy.requireDistinctTargets(selected);

        // 3. Verify every base SHA-256 and target absence BEFORE modifying any file on disk.
        var conflicts = new ArrayList<FileConflict>();
        var seenForDelete = new HashMap<String, HostFile.Seen>();
        var original = new HashMap<String, byte[]>();
        for (var entry : selected) {
            var target = entry.targetPath();
            switch (entry.operation()) {
                case CREATE -> {
                    if (!HostFile.isAbsent(target)) {
                        conflicts.add(new FileConflict(entry, target,
                                "File already exists on host at " + target));
                    }
                }
                case EDIT -> {
                    if (createsOverride(entry)) {
                        if (!HostFile.isAbsent(target)) {
                            conflicts.add(new FileConflict(entry, target,
                                    "User override already exists on host at " + target));
                        }
                    } else {
                        var bytes = checkBaseSha(entry, target, conflicts);
                        if (bytes != null) original.put(entry.id(), bytes);
                    }
                }
                case DELETE -> {
                    var seen = HostFile.look(target);
                    var bytes = checkBaseSha(entry, target, conflicts);
                    if (bytes != null) {
                        seenForDelete.put(entry.id(), seen);
                        original.put(entry.id(), bytes);
                    }
                }
            }
        }
        if (!conflicts.isEmpty()) {
            return new ApplyResult.Conflict(conflicts);
        }

        // 4. Apply in topological order: parents before children for writes, children before parents for deletes.
        // Each change made is recorded with its undo, run in reverse should a later one fail.
        var ordered = topologicalOrder(selected, validation.overlaidDefs(), liveDefs);
        var applied = new ArrayList<AppliedChange>(ordered.size());
        var undos = new ArrayList<Undo>(ordered.size());
        for (var entry : ordered) {
            var target = entry.targetPath();
            try {
                switch (entry.operation()) {
                    case CREATE -> {
                        ensureParentDirectory(target.getParent(), trustedByEntry.get(entry.id()));
                        createOrRefuse(disk, target, entry.candidateYaml());
                        undos.add(() -> disk.deleteCreated(target));
                    }
                    case EDIT -> {
                        if (createsOverride(entry)) {
                            ensureParentDirectory(target.getParent(), trustedByEntry.get(entry.id()));
                            createOrRefuse(disk, target, entry.candidateYaml());
                            undos.add(() -> disk.deleteCreated(target));
                        } else {
                            disk.replace(target, utf8(entry.candidateYaml()));
                            var before = original.get(entry.id());
                            undos.add(() -> disk.replace(target, before));
                        }
                    }
                    case DELETE -> {
                        var reason = "approved workshop deletion of template '" + entry.name() + "'";
                        disk.delete(target, reason, seenForDelete.get(entry.id()));
                        var before = original.get(entry.id());
                        undos.add(() -> createOrRefuse(disk, target, before));
                    }
                }
            } catch (IOException | RuntimeException e) {
                var left = undo(applied, undos);
                // The failed operation itself may have changed the file before failing (a write
                // syncs its directory after the rename), so it is undone too when it did.
                if (!undoFailedOperation(disk, entry, original.get(entry.id()))) {
                    left.add(new AppliedChange(entry, target, entry.operation()));
                }
                throw new PartialApplyException(entry, e, left);
            }
            applied.add(new AppliedChange(entry, target, entry.operation()));
        }
        try {
            commit.record(applied);
        } catch (IOException | RuntimeException e) {
            // Unrecorded, the session would still list changes already on disk and every retry
            // would conflict with them, so they are undone as for a failed write.
            throw new PartialApplyException(null, e, undo(applied, undos));
        }
        return new ApplyResult.Applied(applied);
    }

    /** Records the changes an apply made, before it returns; a failure undoes them. */
    @FunctionalInterface
    interface Commit {
        void record(List<AppliedChange> applied) throws IOException;
    }

    /** Undo one change an apply made. */
    @FunctionalInterface
    private interface Undo {
        void run() throws IOException;
    }

    /** Run {@code undos} newest first; answers the changes whose undo failed, oldest first. */
    private static List<AppliedChange> undo(List<AppliedChange> applied, List<Undo> undos) {
        var left = new ArrayList<AppliedChange>();
        for (int i = undos.size() - 1; i >= 0; i--) {
            try {
                undos.get(i).run();
            } catch (IOException | RuntimeException e) {
                left.addFirst(applied.get(i));
            }
        }
        return left;
    }

    /**
     * Undo whatever the failed operation on {@code entry} left on disk; answers false when it
     * changed the file and that could not be undone. {@code before} is the file's verified
     * content for an edit or a delete.
     */
    private static boolean undoFailedOperation(Disk disk, StagedEntry entry, byte[] before) {
        var target = entry.targetPath();
        try {
            var current = HostFile.readIfPresent(target);
            switch (entry.operation()) {
                case CREATE -> {
                    if (current.isPresent() && java.util.Arrays.equals(current.get(), utf8(entry.candidateYaml()))) {
                        disk.deleteCreated(target);
                    }
                }
                case EDIT -> {
                    if (createsOverride(entry)) {
                        if (current.isPresent() && java.util.Arrays.equals(current.get(), utf8(entry.candidateYaml()))) {
                            disk.deleteCreated(target);
                        }
                    } else if (before != null && current.isPresent() && !java.util.Arrays.equals(current.get(), before)) {
                        disk.replace(target, before);
                    }
                }
                case DELETE -> {
                    if (before != null && current.isEmpty()) createOrRefuse(disk, target, before);
                }
            }
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static boolean createsOverride(StagedEntry entry) {
        return entry.operation() == Operation.EDIT && entry.overridesBuiltIn() && entry.baseSha256() == null;
    }

    private static void createOrRefuse(Disk disk, Path target, String content) throws IOException {
        createOrRefuse(disk, target, utf8(content));
    }

    private static void createOrRefuse(Disk disk, Path target, byte[] content) throws IOException {
        if (!disk.createOnce(target, content)) {
            throw new IOException("Concurrent host file creation detected at " + target);
        }
    }

    private static byte[] utf8(String content) {
        return content.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Apply the chosen subset and, on success, remove the applied entries from the persisted
     * session manifest in {@code store}.
     */
    public static ApplyResult applyAndCommit(
            StagingStore store,
            String sessionId,
            Collection<String> selectedIds,
            DestinationPolicy policy,
            Map<String, ImageDef> liveDefs,
            SpawnConfig config,
            ToolDefLoader toolDefLoader,
            Iterable<ToolSetup> cdiTools
    ) throws IOException {
        return applyAndCommit(store, sessionId, selectedIds, policy, liveDefs, config, toolDefLoader, cdiTools,
                HOST_DISK);
    }

    /**
     * {@link #applyAndCommit} through {@code disk}. The session's lock is held from loading the
     * manifest until it is rewritten, so nothing staged meanwhile is lost or applied unseen. A
     * change that a failed apply could not undo is removed from the session too, since it is on
     * disk, and a retry would otherwise report a conflict with it forever.
     */
    static ApplyResult applyAndCommit(
            StagingStore store,
            String sessionId,
            Collection<String> selectedIds,
            DestinationPolicy policy,
            Map<String, ImageDef> liveDefs,
            SpawnConfig config,
            ToolDefLoader toolDefLoader,
            Iterable<ToolSetup> cdiTools,
            Disk disk
    ) throws IOException {
        try (var ignored = store.lock(sessionId)) {
            var manifest = store.loadRequired(sessionId);
            ApplyResult result;
            try {
                result = applySubset(manifest, selectedIds, policy, liveDefs, config, toolDefLoader, cdiTools, disk,
                        applied -> {
                            if (!applied.isEmpty()) {
                                store.removeAppliedEntriesLocked(sessionId,
                                        applied.stream().map(c -> c.entry().id()).toList());
                            }
                        });
            } catch (PartialApplyException e) {
                if (!e.leftOnDisk().isEmpty()) {
                    try {
                        store.removeAppliedEntriesLocked(sessionId,
                                e.leftOnDisk().stream().map(c -> c.entry().id()).toList());
                    } catch (IOException | RuntimeException notRecorded) {
                        e.addSuppressed(notRecorded);
                    }
                }
                throw e;
            }
            return result;
        }
    }

    /** The file's current bytes when it is still what was staged against, else null with a conflict added. */
    private static byte[] checkBaseSha(StagedEntry entry, Path target, List<FileConflict> conflicts) throws IOException {
        if (entry.baseSha256() == null || entry.baseSha256().isBlank()) {
            conflicts.add(new FileConflict(entry, target, "Missing recorded base SHA-256 for " + entry.operation().wireName()));
            return null;
        }
        if (Files.isSymbolicLink(target)) {
            conflicts.add(new FileConflict(entry, target,
                    "File is now a symbolic link, which the workshop never writes through"));
            return null;
        }
        var current = HostFile.readIfPresent(target);
        if (current.isEmpty()) {
            conflicts.add(new FileConflict(entry, target, "File was deleted on host since staging"));
            return null;
        }
        var currentSha = DestinationPolicy.sha256Hex(current.get());
        if (!currentSha.equals(entry.baseSha256())) {
            conflicts.add(new FileConflict(entry, target,
                    "File was modified on host since staging (expected SHA-256 "
                            + entry.baseSha256() + ", found " + currentSha + ")"));
            return null;
        }
        return current.get();
    }

    private static void ensureParentDirectory(Path parent, DestinationPolicy.TrustedDestination dest) throws IOException {
        if (parent == null) return;
        if (dest.layer() == DestinationPolicy.Layer.USER
                || parent.toAbsolutePath().normalize().startsWith(Environment.configDir().toAbsolutePath().normalize())) {
            OwnDirectory.create(parent);
        }
    }

    private static List<StagedEntry> sortParentBeforeChild(List<StagedEntry> writes,
                                                           Map<String, ImageDef> overlay) {
        var byName = new LinkedHashMap<String, StagedEntry>();
        for (var entry : writes) byName.put(entry.name(), entry);

        var result = new ArrayList<StagedEntry>(writes.size());
        var visited = new HashSet<String>();
        var visiting = new HashSet<String>();
        for (var entry : writes) {
            visitParentFirst(entry.name(), byName, overlay, visiting, visited, result);
        }
        return result;
    }

    private static void visitParentFirst(String name, Map<String, StagedEntry> byName,
                                         Map<String, ImageDef> overlay, Set<String> visiting,
                                         Set<String> visited, List<StagedEntry> out) {
        if (visited.contains(name) || !byName.containsKey(name)) return;
        if (!visiting.add(name)) return;
        var def = overlay.get(name);
        if (def != null && !def.isRoot()) {
            var parent = def.getParent();
            if (parent != null && byName.containsKey(parent)) {
                visitParentFirst(parent, byName, overlay, visiting, visited, out);
            }
        }
        visiting.remove(name);
        if (visited.add(name)) {
            out.add(byName.get(name));
        }
    }

    private static List<StagedEntry> sortChildBeforeParent(List<StagedEntry> deletes,
                                                           Map<String, ImageDef> liveDefs) {
        var byName = new LinkedHashMap<String, StagedEntry>();
        for (var entry : deletes) byName.put(entry.name(), entry);

        var childrenOf = new HashMap<String, List<String>>();
        for (var entry : deletes) {
            var def = liveDefs.get(entry.name());
            if (def != null && !def.isRoot() && def.getParent() != null && byName.containsKey(def.getParent())) {
                childrenOf.computeIfAbsent(def.getParent(), k -> new ArrayList<>()).add(entry.name());
            }
        }

        var result = new ArrayList<StagedEntry>(deletes.size());
        var visited = new HashSet<String>();
        var visiting = new HashSet<String>();
        for (var entry : deletes) {
            visitChildrenFirst(entry.name(), byName, childrenOf, visiting, visited, result);
        }
        return result;
    }

    private static void visitChildrenFirst(String name, Map<String, StagedEntry> byName,
                                           Map<String, List<String>> childrenOf, Set<String> visiting,
                                           Set<String> visited, List<StagedEntry> out) {
        if (visited.contains(name) || !byName.containsKey(name)) return;
        if (!visiting.add(name)) return;
        for (var child : childrenOf.getOrDefault(name, List.of())) {
            visitChildrenFirst(child, byName, childrenOf, visiting, visited, out);
        }
        visiting.remove(name);
        if (visited.add(name)) {
            out.add(byName.get(name));
        }
    }
}
