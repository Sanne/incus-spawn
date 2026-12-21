package dev.incusspawn.workshop;

import dev.incusspawn.Environment;
import dev.incusspawn.OwnDirectory;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.config.TemplateFinding;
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
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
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
 *   <li>Re-validates the chosen subset as an overlay via {@link OverlayValidator}, and refuses it
 *       when one of its files needs a file of the session left out of it ({@link #leftOut}).</li>
 *   <li>Refuses a staged tool that changes what the host's proxy is told
 *       ({@link OverlayValidator.ProxyChange}) unless a person confirmed that very change on its own:
 *       an approval of the rest never covers it (#3341).</li>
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
        /** Create {@code target} unless something is there; {@code ownerOnly} keeps it 0600, else 0644. */
        boolean createOnce(Path target, byte[] content, boolean ownerOnly) throws IOException;

        void replace(Path target, byte[] content, boolean ownerOnly) throws IOException;

        void delete(Path target, String why, HostFile.Seen seen) throws IOException;

        /** Delete a file this apply created a moment ago, undoing it. */
        void deleteCreated(Path target) throws IOException;
    }

    static final Disk HOST_DISK = new Disk() {
        @Override
        public boolean createOnce(Path target, byte[] content, boolean ownerOnly) throws IOException {
            var file = HostFile.at(target).durable().notFollowingLinks();
            return (ownerOnly ? file.ownerOnly() : file.readable()).createOnce(content);
        }

        @Override
        public void replace(Path target, byte[] content, boolean ownerOnly) throws IOException {
            var file = HostFile.at(target).durable().notFollowingLinks();
            (ownerOnly ? file.ownerOnly() : file.readable()).replace(content);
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
    public sealed interface ApplyResult permits ApplyResult.Applied, ApplyResult.ValidationFailed, ApplyResult.Conflict,
            ApplyResult.ProxyUnconfirmed {

        /**
         * All selected entries were applied in topological order. {@code warning}, when not null,
         * says what went wrong after they were applied and recorded, such as a session save that
         * reported a failure after it landed.
         */
        record Applied(List<AppliedChange> changes, String warning) implements ApplyResult {
            public Applied {
                changes = List.copyOf(changes);
            }

            public Applied(List<AppliedChange> changes) {
                this(changes, null);
            }
        }

        /** The selected batch or subset failed overlay validation; nothing was written to disk. */
        record ValidationFailed(OverlayValidationResult validation) implements ApplyResult {}

        /**
         * A staged tool changes what the host's proxy is told and no confirmation names that change
         * as it reads now ({@link OverlayValidator.ProxyChange#key()}); nothing was written to disk.
         */
        record ProxyUnconfirmed(List<OverlayValidator.ProxyChange> changes) implements ApplyResult {
            public ProxyUnconfirmed {
                changes = List.copyOf(changes);
            }
        }

        /** One or more target files changed concurrently on the host; nothing was written to disk. */
        record Conflict(List<FileConflict> conflicts) implements ApplyResult {
            public Conflict {
                conflicts = List.copyOf(conflicts);
            }
        }
    }

    /**
     * Order staged entries for display and apply: tool creates and edits first, since a template
     * may install them, then template creates and edits in topological order (parents before
     * children), template deletes in reverse topological order (children before parents), and tool
     * deletes last. Preserves original staged order for independent entries and terminates safely
     * even if the input contains a cycle.
     */
    public static List<StagedEntry> topologicalOrder(List<StagedEntry> entries,
                                                     Map<String, ImageDef> overlay,
                                                     Map<String, ImageDef> liveDefs) {
        var toolWrites = new ArrayList<StagedEntry>();
        var toolDeletes = new ArrayList<StagedEntry>();
        var writes = new ArrayList<StagedEntry>();
        var deletes = new ArrayList<StagedEntry>();
        for (var entry : entries) {
            var tool = entry.kind() == DefinitionKind.TOOL;
            if (entry.operation() == Operation.DELETE) (tool ? toolDeletes : deletes).add(entry);
            else (tool ? toolWrites : writes).add(entry);
        }

        var ordered = new ArrayList<StagedEntry>(entries.size());
        ordered.addAll(toolWrites);
        ordered.addAll(sortParentBeforeChild(writes, overlay));
        ordered.addAll(sortChildBeforeParent(deletes, liveDefs));
        ordered.addAll(toolDeletes);
        return List.copyOf(ordered);
    }

    /**
     * A file a person picked, {@code picked}, that needs a file of the same session they left out,
     * {@code needed}: a tool it lists or requires, or a parent it names, that the host does not
     * define, or for a delete, the edit that moves a child off the template or stops using the tool,
     * or the delete of a template built on it or of a file that uses the tool.
     */
    public record Needed(StagedEntry picked, StagedEntry needed) {
        /** Why {@code picked} needs {@code needed}, as the person reads it. */
        public String reason() {
            var what = picked.name();
            var other = needed.name();
            if (picked.operation() == Operation.DELETE && needed.operation() == Operation.DELETE) {
                return "deleting " + what + " needs the delete of " + other
                        + (picked.kind() == DefinitionKind.TEMPLATE ? ", which is built on it" : ", which uses it");
            }
            if (picked.operation() == Operation.DELETE) {
                return picked.kind() == DefinitionKind.TOOL
                        ? "deleting " + what + " needs the edit of " + other + ", which stops using it"
                        : "deleting " + what + " needs the edit of " + other + ", which moves it to another parent";
            }
            if (needed.kind() == DefinitionKind.TOOL) return what + " uses the tool " + other;
            return what + " is built on " + other;
        }

        /** What a pick says: the file is staged, and the person left it out. */
        public String message() {
            return reason() + ", which is staged but not picked";
        }

        /**
         * What a refused apply says: the file may have been staged after the session was shown,
         * so the person may have picked nothing and still left it out.
         */
        public String refusal() {
            return reason() + ", which the session now stages and this apply leaves out"
                    + " (the agent may have staged it since the session was shown)";
        }
    }

    /**
     * Each file of {@code chosen} that needs a file of {@code session} outside {@code chosen}, so the
     * subset written alone would leave a template {@code isx build} refuses (#3479): a tool a picked
     * template lists or a picked tool requires, and a picked template's parent, when the session
     * creates or edits it and the host does not define it, and the edit that moves a live child off
     * a template whose delete is picked, or stops a live template or tool using a tool whose delete
     * is picked, unless the name still resolves once the file is gone (a built-in or a lower
     * layer's), since the child or user then still builds. Empty when {@code chosen}
     * stands on its own.
     */
    public static List<Needed> leftOut(List<StagedEntry> session, Collection<StagedEntry> chosen,
                                       Map<String, ImageDef> liveDefs, SpawnConfig config, ToolDefLoader tools,
                                       Iterable<ToolSetup> cdiTools) {
        var chosenIds = new HashSet<String>();
        chosen.forEach(e -> chosenIds.add(e.id()));
        var stagedTools = new LinkedHashMap<String, StagedEntry>();
        var stagedTemplates = new LinkedHashMap<String, StagedEntry>();
        var stagedDeletes = new ArrayList<StagedEntry>();
        for (var entry : session) {
            if (chosenIds.contains(entry.id())) continue;
            if (entry.operation() == Operation.DELETE) {
                stagedDeletes.add(entry);
                continue;
            }
            (entry.kind() == DefinitionKind.TOOL ? stagedTools : stagedTemplates).put(entry.name(), entry);
        }
        var needed = new ArrayList<Needed>();
        for (var entry : chosen) {
            if (entry.kind() == DefinitionKind.TOOL) {
                if (entry.operation() == Operation.DELETE) {
                    if (!toolStillResolves(entry, tools, cdiTools)) {
                        needed.addAll(editsThatStopUsing(entry, stagedTemplates.values(), stagedTools.values(), liveDefs, tools));
                        needed.addAll(deletesOfUsers(entry, stagedDeletes, liveDefs, tools));
                    }
                    continue;
                }
                var def = parseTool(entry.candidateYaml());
                if (def == null || def.getRequires() == null) continue;
                for (var ref : def.getRequires()) {
                    var tool = ref == null ? null : stagedTools.get(ref.getName());
                    if (tool != null && !knownTool(tool.name(), tools, cdiTools)) needed.add(new Needed(entry, tool));
                }
            } else if (entry.operation() == Operation.DELETE) {
                if (stillResolves(entry, config)) continue;
                for (var child : stagedDeletes) {
                    var live = child.kind() == DefinitionKind.TEMPLATE ? liveDefs.get(child.name()) : null;
                    if (live != null && !live.isRoot() && entry.name().equals(live.getParent())) {
                        needed.add(new Needed(entry, child));
                    }
                }
                for (var edit : stagedTemplates.values()) {
                    var live = liveDefs.get(edit.name());
                    if (edit.operation() != Operation.EDIT || live == null || live.isRoot()
                            || !entry.name().equals(live.getParent())) continue;
                    var after = parseTemplate(edit.candidateYaml());
                    if (after != null && (after.isRoot() || !entry.name().equals(after.getParent()))) {
                        needed.add(new Needed(entry, edit));
                    }
                }
            } else {
                var def = parseTemplate(entry.candidateYaml());
                if (def == null) continue;
                if (!def.isRoot() && def.getParent() != null && !liveDefs.containsKey(def.getParent())) {
                    var parent = stagedTemplates.get(def.getParent());
                    if (parent != null) needed.add(new Needed(entry, parent));
                }
                if (def.getTools() == null) continue;
                for (var ref : def.getTools()) {
                    var tool = ref == null ? null : stagedTools.get(ref.getName());
                    if (tool != null && !knownTool(tool.name(), tools, cdiTools)) needed.add(new Needed(entry, tool));
                }
            }
        }
        return List.copyOf(needed);
    }

    /** Whether a template's name is still defined once its deleted file is gone: a built-in or a lower layer's file. */
    private static boolean stillResolves(StagedEntry delete, SpawnConfig config) {
        var without = ImageDef.loadTrustedWithout(config.getSearchPaths(), Set.of(delete.targetPath()), ignored -> {});
        return without.containsKey(delete.name());
    }

    /**
     * For a picked tool delete, each staged edit left out that stops using the tool: a template
     * that lists it now and not after the edit, or a tool that requires it now and not after.
     */
    private static List<Needed> editsThatStopUsing(StagedEntry delete, Collection<StagedEntry> templates,
                                                   Collection<StagedEntry> stagedTools, Map<String, ImageDef> liveDefs,
                                                   ToolDefLoader tools) {
        var name = delete.name();
        var needed = new ArrayList<Needed>();
        for (var edit : templates) {
            if (edit.operation() != Operation.EDIT || !listsTool(liveDefs.get(edit.name()), name)) continue;
            var after = parseTemplate(edit.candidateYaml());
            if (after != null && !listsTool(after, name)) needed.add(new Needed(delete, edit));
        }
        for (var edit : stagedTools) {
            if (edit.operation() != Operation.EDIT) continue;
            var live = tools.find(edit.name());
            if (live == null || !live.requires().contains(name)) continue;
            var after = parseTool(edit.candidateYaml());
            if (after == null) continue;
            var stillRequires = after.getRequires() != null && after.getRequires().stream()
                    .anyMatch(ref -> ref != null && name.equals(ref.getName()));
            if (!stillRequires) needed.add(new Needed(delete, edit));
        }
        return needed;
    }

    /**
     * For a picked tool delete, each staged delete left out of a live template that lists the tool
     * or a live tool that requires it: without it, that file would name a tool that is gone.
     */
    private static List<Needed> deletesOfUsers(StagedEntry delete, List<StagedEntry> deletes,
                                               Map<String, ImageDef> liveDefs, ToolDefLoader tools) {
        var name = delete.name();
        var needed = new ArrayList<Needed>();
        for (var other : deletes) {
            var uses = other.kind() == DefinitionKind.TOOL
                    ? tools.find(other.name()) != null && tools.find(other.name()).requires().contains(name)
                    : listsTool(liveDefs.get(other.name()), name);
            if (uses) needed.add(new Needed(delete, other));
        }
        return needed;
    }

    private static boolean listsTool(ImageDef def, String tool) {
        return def != null && def.getTools() != null
                && def.getTools().stream().anyMatch(ref -> ref != null && tool.equals(ref.getName()));
    }

    /** Whether the tool a delete removes is still defined once its file is gone: a built-in or a lower layer's file. */
    private static boolean toolStillResolves(StagedEntry delete, ToolDefLoader tools, Iterable<ToolSetup> cdiTools) {
        if (tools.overlaid(Set.of(delete.targetPath()), Map.of()).find(delete.name()) != null) return true;
        for (var tool : cdiTools) if (tool.name().equals(delete.name())) return true;
        return false;
    }

    /** Whether the host defines the tool {@code name}, in a file or in isx itself. */
    private static boolean knownTool(String name, ToolDefLoader tools, Iterable<ToolSetup> cdiTools) {
        if (tools.find(name) != null) return true;
        for (var tool : cdiTools) if (tool.name().equals(name)) return true;
        return false;
    }

    private static ImageDef parseTemplate(String yaml) {
        if (yaml == null) return null;
        try {
            return ImageDef.parseYaml(yaml);
        } catch (IOException | RuntimeException unparsed) {
            // The check reports why it does not parse
            return null;
        }
    }

    private static dev.incusspawn.tool.ToolDef parseTool(String yaml) {
        if (yaml == null) return null;
        try {
            return dev.incusspawn.tool.ToolDef.loadFromStream(
                    new java.io.ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
        } catch (IOException | RuntimeException unparsed) {
            // The check reports why it does not parse
            return null;
        }
    }

    /** Apply every staged entry in {@code manifest}, with no lock and no record in the session: tests only. */
    static ApplyResult applyAll(
            WorkshopManifest manifest,
            DestinationPolicy policy,
            Map<String, ImageDef> liveDefs,
            SpawnConfig config,
            ToolDefLoader toolDefLoader,
            Iterable<ToolSetup> cdiTools
    ) throws IOException {
        var allIds = manifest.stagedEntries().stream().map(StagedEntry::id).toList();
        return applySubset(manifest, allIds, policy, liveDefs, config, toolDefLoader, cdiTools, Set.of());
    }

    /**
     * Apply a chosen subset of entries (identified by {@link StagedEntry#id()}) from
     * {@code manifest}. Re-validates the subset as an overlay and checks every base SHA-256 before
     * touching disk. Like {@link #applyAll}, it neither locks nor records: tests only.
     */
    static ApplyResult applySubset(
            WorkshopManifest manifest,
            Collection<String> selectedIds,
            DestinationPolicy policy,
            Map<String, ImageDef> liveDefs,
            SpawnConfig config,
            ToolDefLoader toolDefLoader,
            Iterable<ToolSetup> cdiTools
    ) throws IOException {
        return applySubset(manifest, selectedIds, policy, liveDefs, config, toolDefLoader, cdiTools, Set.of());
    }

    static ApplyResult applySubset(
            WorkshopManifest manifest,
            Collection<String> selectedIds,
            DestinationPolicy policy,
            Map<String, ImageDef> liveDefs,
            SpawnConfig config,
            ToolDefLoader toolDefLoader,
            Iterable<ToolSetup> cdiTools,
            Set<String> confirmedProxy
    ) throws IOException {
        return applySubset(manifest, selectedIds, policy, liveDefs, config, toolDefLoader, cdiTools, HOST_DISK,
                changes -> null, confirmedProxy);
    }

    /**
     * @param confirmedProxy the {@link OverlayValidator.ProxyChange#key()} of each proxy change a
     *                       person confirmed on its own; any other one refuses the whole apply
     */
    static ApplyResult applySubset(
            WorkshopManifest manifest,
            Collection<String> selectedIds,
            DestinationPolicy policy,
            Map<String, ImageDef> liveDefs,
            SpawnConfig config,
            ToolDefLoader toolDefLoader,
            Iterable<ToolSetup> cdiTools,
            Disk disk,
            Commit commit,
            Set<String> confirmedProxy
    ) throws IOException {
        Objects.requireNonNull(confirmedProxy, "confirmedProxy");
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
        // 1a. A file of the subset that needs another file of the session left out of it would be
        // written broken: an unknown tool is only a warning, so the check above lets it through (#3479).
        var leftOut = leftOut(manifest.stagedEntries(), selected, liveDefs, config, toolDefLoader, cdiTools);
        if (!leftOut.isEmpty()) {
            var findings = new ArrayList<>(validation.globalFindings());
            leftOut.forEach(needed -> findings.add(TemplateFinding.error(null, needed.refusal())));
            return new ApplyResult.ValidationFailed(new OverlayValidationResult(validation.entries(), findings,
                    validation.overlaidDefs(), validation.exposedTools()));
        }

        // 1b. A change to what the host's proxy is told needs its own confirmation, of the block as it reads now.
        var unconfirmed = validation.proxyChanges().stream()
                .filter(change -> !confirmedProxy.contains(change.key()))
                .toList();
        if (!unconfirmed.isEmpty()) {
            return new ApplyResult.ProxyUnconfirmed(unconfirmed);
        }

        // 2. Re-verify path confinement and destination policy for every selected entry.
        var trustedByEntry = new HashMap<String, DestinationPolicy.TrustedDestination>();
        for (var entry : selected) {
            DestinationPolicy.validateName(entry.kind(), entry.name());
            if (entry.operation() == Operation.DELETE) {
                var builtIn = entry.kind() == DefinitionKind.TOOL
                        ? "built-in".equals(toolDefLoader.getSource(entry.name()))
                        : liveDefs.get(entry.name()) != null && liveDefs.get(entry.name()).isBuiltIn();
                if (builtIn) {
                    throw new DestinationPolicy.DestinationPolicyException(
                            "Cannot delete built-in " + entry.kind().wireName() + " '" + entry.name() + "'");
                }
            }
            trustedByEntry.put(entry.id(), policy.verifyTargetConfined(entry.kind(), entry.targetPath()));
        }
        DestinationPolicy.requireDistinctTargets(selected);

        // 3. Verify every base SHA-256 and target absence BEFORE modifying any file on disk.
        var conflicts = new ArrayList<FileConflict>();
        var seenForDelete = new HashMap<String, HostFile.Seen>();
        var original = new HashMap<String, byte[]>();
        var ownerOnly = new HashMap<String, Boolean>();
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
                        if (bytes != null) {
                            original.put(entry.id(), bytes);
                            ownerOnly.put(entry.id(), isOwnerOnly(target));
                        }
                    }
                }
                case DELETE -> {
                    var seen = HostFile.look(target);
                    var bytes = checkBaseSha(entry, target, conflicts);
                    if (bytes != null) {
                        seenForDelete.put(entry.id(), seen);
                        original.put(entry.id(), bytes);
                        ownerOnly.put(entry.id(), isOwnerOnly(target));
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
            var candidate = entry.candidateYaml() == null ? null : utf8(entry.candidateYaml());
            var before = original.get(entry.id());
            var keepPrivate = ownerOnly.getOrDefault(entry.id(), false);
            try {
                switch (entry.operation()) {
                    case CREATE -> {
                        ensureParentDirectory(target.getParent(), trustedByEntry.get(entry.id()));
                        createOrRefuse(disk, target, candidate, false);
                        undos.add(() -> deleteIfStillOurs(disk, target, candidate));
                    }
                    case EDIT -> {
                        if (createsOverride(entry)) {
                            ensureParentDirectory(target.getParent(), trustedByEntry.get(entry.id()));
                            createOrRefuse(disk, target, candidate, false);
                            undos.add(() -> deleteIfStillOurs(disk, target, candidate));
                        } else {
                            // Checked again just before the write: the earlier entries' durable
                            // writes leave time for an editor to save this file since step 3.
                            requireStill(target, before);
                            disk.replace(target, candidate, keepPrivate);
                            undos.add(() -> {
                                requireStill(target, candidate);
                                disk.replace(target, before, keepPrivate);
                            });
                        }
                    }
                    case DELETE -> {
                        var reason = "approved workshop deletion of " + entry.kind().wireName() + " '" + entry.name() + "'";
                        disk.delete(target, reason, seenForDelete.get(entry.id()));
                        undos.add(() -> createOrRefuse(disk, target, before, keepPrivate));
                    }
                }
            } catch (CreateRefused e) {
                // Another process made the file: nothing at the target is this apply's to undo.
                throw new PartialApplyException(entry, e, undo(applied, undos));
            } catch (IOException | RuntimeException e) {
                var left = undo(applied, undos);
                // The failed operation itself may have changed the file before failing (a write
                // syncs its directory after the rename), so it is undone too when it did.
                if (!undoFailedOperation(disk, entry, candidate, before, keepPrivate)) {
                    left.add(new AppliedChange(entry, target, entry.operation()));
                }
                throw new PartialApplyException(entry, e, left);
            }
            applied.add(new AppliedChange(entry, target, entry.operation()));
        }
        String warning;
        try {
            warning = commit.record(applied);
        } catch (IOException | RuntimeException e) {
            // Unrecorded, the session would still list changes already on disk and every retry
            // would conflict with them, so they are undone as for a failed write.
            throw new PartialApplyException(null, e, undo(applied, undos));
        }
        return new ApplyResult.Applied(applied, warning);
    }

    /**
     * Records the changes an apply made, before it returns; a failure undoes them. Answers a
     * warning for {@link ApplyResult.Applied#warning()}, or null.
     */
    @FunctionalInterface
    interface Commit {
        String record(List<AppliedChange> applied) throws IOException;
    }

    /** Removes applied entries from a session's manifest: a seam, so a test can fail the save. */
    @FunctionalInterface
    interface Removal {
        void remove(String sessionId, List<String> entryIds) throws IOException;
    }

    /** A create found something at its target: the file is another process's, never undone. */
    private static final class CreateRefused extends IOException {
        CreateRefused(Path target) {
            super("Concurrent host file creation detected at " + target);
        }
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
     * changed the file and that could not be undone. Only content this apply wrote is undone:
     * {@code candidate} is what it writes, {@code before} the file's verified content for an
     * edit or a delete.
     */
    private static boolean undoFailedOperation(Disk disk, StagedEntry entry, byte[] candidate, byte[] before,
                                               boolean ownerOnly) {
        var target = entry.targetPath();
        try {
            var current = HostFile.readIfPresent(target);
            var wroteCandidate = candidate != null && current.isPresent() && Arrays.equals(current.get(), candidate);
            switch (entry.operation()) {
                case CREATE -> {
                    if (wroteCandidate) disk.deleteCreated(target);
                }
                case EDIT -> {
                    if (wroteCandidate && createsOverride(entry)) disk.deleteCreated(target);
                    else if (wroteCandidate && before != null) disk.replace(target, before, ownerOnly);
                }
                case DELETE -> {
                    if (before != null && current.isEmpty()) createOrRefuse(disk, target, before, ownerOnly);
                }
            }
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** Delete a file this apply created, only while it still holds what the apply wrote. */
    private static void deleteIfStillOurs(Disk disk, Path target, byte[] written) throws IOException {
        if (HostFile.readIfPresent(target).isEmpty()) return;
        requireStill(target, written);
        disk.deleteCreated(target);
    }

    /** Fail unless {@code target} holds exactly {@code expected}: someone else changed it otherwise. */
    private static void requireStill(Path target, byte[] expected) throws IOException {
        var current = HostFile.readIfPresent(target);
        if (current.isEmpty() || !Arrays.equals(current.get(), expected)) {
            throw new IOException(target + " was changed on the host during the apply");
        }
    }

    /**
     * Whether {@code file} is kept from other users, so a rewrite (owner-only or world-readable,
     * the two modes it writes) keeps it from them: a 0640 file becomes 0600, never 0644.
     */
    private static boolean isOwnerOnly(Path file) throws IOException {
        try {
            var perms = Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS);
            return !perms.contains(PosixFilePermission.OTHERS_READ);
        } catch (UnsupportedOperationException notPosix) {
            return false;
        }
    }

    private static boolean createsOverride(StagedEntry entry) {
        return entry.operation() == Operation.EDIT && entry.overridesBuiltIn() && entry.baseSha256() == null;
    }

    private static void createOrRefuse(Disk disk, Path target, byte[] content, boolean ownerOnly) throws IOException {
        if (!disk.createOnce(target, content, ownerOnly)) throw new CreateRefused(target);
    }

    private static byte[] utf8(String content) {
        return content.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Apply the chosen subset and, on success, remove the applied entries from the persisted
     * session manifest in {@code store}. It checks neither what a person was shown nor holds the
     * apply lock, so only this package's tests call it; everything else applies through
     * {@link #applyReviewed}.
     */
    static ApplyResult applyAndCommit(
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
                HOST_DISK, store::removeAppliedEntriesLocked);
    }

    /** {@link #applyAndCommit(StagingStore, String, Collection, DestinationPolicy, Map, SpawnConfig, ToolDefLoader, Iterable)} with proxy changes confirmed: tests only. */
    static ApplyResult applyAndCommit(
            StagingStore store,
            String sessionId,
            Collection<String> selectedIds,
            DestinationPolicy policy,
            Map<String, ImageDef> liveDefs,
            SpawnConfig config,
            ToolDefLoader toolDefLoader,
            Iterable<ToolSetup> cdiTools,
            Set<String> confirmedProxy
    ) throws IOException {
        return applyAndCommit(store, sessionId, selectedIds, policy, liveDefs, config, toolDefLoader, cdiTools,
                HOST_DISK, store::removeAppliedEntriesLocked, null, confirmedProxy);
    }

    /** What an apply is checked against: the host's configuration and trusted definitions as they are now. */
    public record HostView(
            DestinationPolicy policy,
            Map<String, ImageDef> liveDefs,
            SpawnConfig config,
            ToolDefLoader toolDefLoader,
            Iterable<ToolSetup> cdiTools
    ) {
        public HostView {
            Objects.requireNonNull(policy, "policy");
            Objects.requireNonNull(liveDefs, "liveDefs");
            Objects.requireNonNull(config, "config");
            Objects.requireNonNull(toolDefLoader, "toolDefLoader");
            Objects.requireNonNull(cdiTools, "cdiTools");
        }
    }

    /** Reads the {@link HostView} an apply checks against; called once, under the apply lock. */
    @FunctionalInterface
    public interface HostReader {
        HostView read() throws IOException;
    }

    /**
     * The one public apply: exactly the entries a person was shown, {@code reviewed}, as they were
     * read for the review. It holds {@link StagingStore#applyLock} throughout and reads the host
     * through {@code host} under it, so the freshness checks see what every earlier apply wrote.
     * An entry the session no longer holds as it was shown, because the agent staged it again or
     * withdrew it meanwhile, is a {@link ApplyResult.Conflict} and nothing is written, so a person
     * never approves one version and applies another. A staged tool that changes what the host's
     * proxy is told is applied only when {@code confirmedProxy} holds its change's key, which a
     * caller adds only once the person confirmed that change on its own; else the result is a
     * {@link ApplyResult.ProxyUnconfirmed} and nothing is written.
     */
    public static ApplyResult applyReviewed(
            StagingStore store,
            String sessionId,
            List<StagedEntry> reviewed,
            HostReader host,
            Set<String> confirmedProxy
    ) throws IOException {
        Objects.requireNonNull(reviewed, "reviewed");
        Objects.requireNonNull(host, "host");
        var ids = reviewed.stream().map(StagedEntry::id).toList();
        try (var applying = store.applyLock()) {
            var view = host.read();
            return applyAndCommit(store, sessionId, ids, view.policy(), view.liveDefs(), view.config(),
                    view.toolDefLoader(), view.cdiTools(), HOST_DISK, store::removeAppliedEntriesLocked, reviewed,
                    confirmedProxy);
        }
    }

    /** {@link #applyAndCommit} through {@code disk}, with no check of what a person was shown. */
    static ApplyResult applyAndCommit(
            StagingStore store,
            String sessionId,
            Collection<String> selectedIds,
            DestinationPolicy policy,
            Map<String, ImageDef> liveDefs,
            SpawnConfig config,
            ToolDefLoader toolDefLoader,
            Iterable<ToolSetup> cdiTools,
            Disk disk,
            Removal removal
    ) throws IOException {
        return applyAndCommit(store, sessionId, selectedIds, policy, liveDefs, config, toolDefLoader, cdiTools,
                disk, removal, null, Set.of());
    }

    /**
     * {@link #applyAndCommit} through {@code disk}. The session's lock is held from loading the
     * manifest until it is rewritten, so nothing staged meanwhile is lost or applied unseen. A
     * change that a failed apply could not undo is removed from the session too, since it is on
     * disk, and a retry would otherwise report a conflict with it forever. A save of the session
     * that fails after it landed (its directory sync, say) keeps the applied files: the reloaded
     * session no longer lists them, so undoing them would lose the approved change entirely.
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
            Disk disk,
            Removal removal,
            List<StagedEntry> reviewed,
            Set<String> confirmedProxy
    ) throws IOException {
        try (var ignored = store.lock(sessionId)) {
            var manifest = store.loadRequired(sessionId);
            if (reviewed != null) {
                var changed = changedSinceReview(manifest, reviewed);
                if (!changed.isEmpty()) return new ApplyResult.Conflict(changed);
            }
            ApplyResult result;
            try {
                result = applySubset(manifest, selectedIds, policy, liveDefs, config, toolDefLoader, cdiTools, disk,
                        applied -> recordApplied(store, sessionId, applied, removal), confirmedProxy);
            } catch (PartialApplyException e) {
                if (!e.leftOnDisk().isEmpty()) {
                    try {
                        removal.remove(sessionId, e.leftOnDisk().stream().map(c -> c.entry().id()).toList());
                    } catch (IOException | RuntimeException notRecorded) {
                        e.addSuppressed(notRecorded);
                    }
                }
                throw e;
            }
            return result;
        }
    }

    /** Each of {@code reviewed} that {@code manifest} no longer holds exactly as it was shown. */
    private static List<FileConflict> changedSinceReview(WorkshopManifest manifest, List<StagedEntry> reviewed) {
        var changed = new ArrayList<FileConflict>();
        for (var shown : reviewed) {
            var now = manifest.findEntry(shown.id());
            if (now.isEmpty()) {
                changed.add(new FileConflict(shown, shown.targetPath(),
                        "The agent withdrew this proposal after it was shown"));
            } else if (!now.get().equals(shown)) {
                changed.add(new FileConflict(shown, shown.targetPath(),
                        "The agent changed this proposal after it was shown"));
            }
        }
        return changed;
    }

    private static String recordApplied(StagingStore store, String sessionId, List<AppliedChange> applied,
                                        Removal removal) throws IOException {
        if (applied.isEmpty()) return null;
        var ids = applied.stream().map(c -> c.entry().id()).toList();
        try {
            removal.remove(sessionId, ids);
            return null;
        } catch (IOException | RuntimeException e) {
            WorkshopManifest now;
            try {
                now = store.loadRequired(sessionId);
            } catch (IOException | RuntimeException unread) {
                e.addSuppressed(unread);
                throw e;
            }
            if (ids.stream().anyMatch(id -> now.findEntry(id).isPresent())) throw e;
            return "The applied changes are kept and the session no longer lists them,"
                    + " but saving the session reported a failure: " + e.getMessage();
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
            conflicts.add(new FileConflict(entry, target, "File was modified on host since staging"));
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
