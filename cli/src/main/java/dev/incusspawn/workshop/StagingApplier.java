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
 * </ol>
 */
public final class StagingApplier {

    private StagingApplier() {}

    /** One change written or deleted on disk. */
    public record AppliedChange(StagedEntry entry, Path targetPath, Operation operation) {}

    /** A concurrent host-side modification or creation detected before writing. */
    public record FileConflict(StagedEntry entry, Path targetPath, String reason) {}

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

        // 3. Verify every base SHA-256 and target absence BEFORE modifying any file on disk.
        var conflicts = new ArrayList<FileConflict>();
        var seenForDelete = new HashMap<String, HostFile.Seen>();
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
                    if (entry.overridesBuiltIn() && entry.baseSha256() == null) {
                        if (!HostFile.isAbsent(target)) {
                            conflicts.add(new FileConflict(entry, target,
                                    "User override already exists on host at " + target));
                        }
                    } else {
                        checkBaseSha(entry, target, conflicts);
                    }
                }
                case DELETE -> {
                    var seen = HostFile.look(target);
                    if (checkBaseSha(entry, target, conflicts)) {
                        seenForDelete.put(entry.id(), seen);
                    }
                }
            }
        }
        if (!conflicts.isEmpty()) {
            return new ApplyResult.Conflict(conflicts);
        }

        // 4. Apply in topological order: parents before children for writes, children before parents for deletes.
        var ordered = topologicalOrder(selected, validation.overlaidDefs(), liveDefs);
        var applied = new ArrayList<AppliedChange>(ordered.size());
        for (var entry : ordered) {
            var target = entry.targetPath();
            var dest = trustedByEntry.get(entry.id());
            switch (entry.operation()) {
                case CREATE -> {
                    ensureParentDirectory(target.getParent(), dest);
                    var created = HostFile.at(target).durable().notFollowingLinks().readable()
                            .createOnce(entry.candidateYaml());
                    if (!created) {
                        throw new IOException("Concurrent host file creation detected at " + target);
                    }
                    applied.add(new AppliedChange(entry, target, Operation.CREATE));
                }
                case EDIT -> {
                    if (entry.overridesBuiltIn() && entry.baseSha256() == null) {
                        ensureParentDirectory(target.getParent(), dest);
                        var created = HostFile.at(target).durable().notFollowingLinks().readable()
                                .createOnce(entry.candidateYaml());
                        if (!created) {
                            throw new IOException("Concurrent host file creation detected at " + target);
                        }
                    } else {
                        HostFile.at(target).durable().notFollowingLinks().readable()
                                .replace(entry.candidateYaml());
                    }
                    applied.add(new AppliedChange(entry, target, Operation.EDIT));
                }
                case DELETE -> {
                    var reason = "approved workshop deletion of template '" + entry.name() + "'";
                    HostFile.delete(target).because(reason, seenForDelete.get(entry.id())).ifPresent();
                    applied.add(new AppliedChange(entry, target, Operation.DELETE));
                }
            }
        }
        return new ApplyResult.Applied(applied);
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
        var manifest = store.loadRequired(sessionId);
        var result = applySubset(manifest, selectedIds, policy, liveDefs, config, toolDefLoader, cdiTools);
        if (result instanceof ApplyResult.Applied applied && !applied.changes().isEmpty()) {
            var appliedIds = applied.changes().stream().map(c -> c.entry().id()).toList();
            store.removeAppliedEntries(sessionId, appliedIds);
        }
        return result;
    }

    private static boolean checkBaseSha(StagedEntry entry, Path target, List<FileConflict> conflicts) throws IOException {
        if (entry.baseSha256() == null || entry.baseSha256().isBlank()) {
            conflicts.add(new FileConflict(entry, target, "Missing recorded base SHA-256 for " + entry.operation().wireName()));
            return false;
        }
        var current = HostFile.readIfPresent(target);
        if (current.isEmpty()) {
            conflicts.add(new FileConflict(entry, target, "File was deleted on host since staging"));
            return false;
        }
        var currentSha = DestinationPolicy.sha256Hex(current.get());
        if (!currentSha.equals(entry.baseSha256())) {
            conflicts.add(new FileConflict(entry, target,
                    "File was modified on host since staging (expected SHA-256 "
                            + entry.baseSha256() + ", found " + currentSha + ")"));
            return false;
        }
        return true;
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
