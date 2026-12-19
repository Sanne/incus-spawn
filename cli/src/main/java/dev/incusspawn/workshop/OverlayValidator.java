package dev.incusspawn.workshop;

import dev.incusspawn.RuntimeServices;
import dev.incusspawn.command.BuildTools;
import dev.incusspawn.config.AccountResolver;
import dev.incusspawn.config.AccountSelection;
import dev.incusspawn.config.BaseImagePin;
import dev.incusspawn.config.CredentialCheck;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.LayeredDefinitions;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.config.TemplateFinding;
import dev.incusspawn.config.TemplateReach;
import dev.incusspawn.config.TemplateValidator;
import dev.incusspawn.incus.InstanceNames;
import dev.incusspawn.proxy.ToolProxyResolver;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolDefValidator;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.tool.YamlToolSetup;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import dev.incusspawn.workshop.WorkshopManifest.Operation;
import dev.incusspawn.workshop.WorkshopManifest.StagedEntry;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Validates a workshop session's staged batch as one virtual overlay on top of the host's live
 * trusted definitions (#3335).
 *
 * <p>Validates the combined graph with {@link TemplateValidator}, tool and architecture checks
 * ({@link BuildTools}), missing-account checks ({@link CredentialCheck}), parent-cycle and
 * dangling-parent / orphaned-child checks, inherited repo conflict checks and {@link TemplateReach}
 * deltas so host review can spotlight newly added host reach.
 */
public final class OverlayValidator {

    private OverlayValidator() {}

    /**
     * Difference between a template's host reach before and after a staged change, matching entries
     * by {@code (kind, detail)} multiset so reordering a list does not produce false additions.
     */
    public record ReachDelta(
            List<TemplateReach> before,
            List<TemplateReach> after,
            List<TemplateReach> added,
            List<TemplateReach> removed,
            List<TemplateReach> unchanged
    ) {
        public ReachDelta {
            before = List.copyOf(before);
            after = List.copyOf(after);
            added = List.copyOf(added);
            removed = List.copyOf(removed);
            unchanged = List.copyOf(unchanged);
        }

        /** Compute the reach delta from {@code before} to {@code after}. */
        public static ReachDelta between(List<TemplateReach> before, List<TemplateReach> after) {
            var remainingBefore = new LinkedHashMap<ReachKey, Integer>();
            for (var item : before) {
                remainingBefore.merge(ReachKey.of(item), 1, Integer::sum);
            }

            var added = new ArrayList<TemplateReach>();
            var unchanged = new ArrayList<TemplateReach>();
            for (var item : after) {
                var key = ReachKey.of(item);
                var count = remainingBefore.getOrDefault(key, 0);
                if (count > 0) {
                    unchanged.add(item);
                    remainingBefore.put(key, count - 1);
                } else {
                    added.add(item);
                }
            }

            var matchedAfter = new HashMap<ReachKey, Integer>();
            for (var item : after) {
                matchedAfter.merge(ReachKey.of(item), 1, Integer::sum);
            }
            var removed = new ArrayList<TemplateReach>();
            for (var item : before) {
                var key = ReachKey.of(item);
                var count = matchedAfter.getOrDefault(key, 0);
                if (count > 0) {
                    matchedAfter.put(key, count - 1);
                } else {
                    removed.add(item);
                }
            }

            return new ReachDelta(before, after, added, removed, unchanged);
        }

        public boolean hasNewReach() {
            return !added.isEmpty();
        }

        public boolean isEmpty() {
            return before.isEmpty() && after.isEmpty();
        }

        private record ReachKey(String kind, String detail) {
            static ReachKey of(TemplateReach reach) {
                return new ReachKey(reach.kind(), reach.detail());
            }
        }
    }

    /** Validation result for one staged entry in the overlay. */
    public record EntryValidation(
            StagedEntry entry,
            List<TemplateFinding> findings,
            List<TemplateReach> reach,
            ReachDelta reachDelta,
            List<CredentialCheck.Missing> missingCredentials
    ) {
        public EntryValidation {
            Objects.requireNonNull(entry, "entry");
            findings = List.copyOf(findings);
            reach = List.copyOf(reach);
            Objects.requireNonNull(reachDelta, "reachDelta");
            missingCredentials = List.copyOf(missingCredentials);
        }

        public List<TemplateFinding> errors() {
            return findings.stream().filter(TemplateFinding::isError).toList();
        }

        public List<TemplateFinding> warnings() {
            return findings.stream().filter(f -> !f.isError()).toList();
        }

        public boolean hasErrors() {
            return findings.stream().anyMatch(TemplateFinding::isError);
        }

        public boolean hasWarnings() {
            return findings.stream().anyMatch(f -> !f.isError());
        }
    }

    /** Whole-overlay validation result for a staged batch or subset. */
    public record OverlayValidationResult(
            List<EntryValidation> entries,
            List<TemplateFinding> globalFindings,
            Map<String, ImageDef> overlaidDefs
    ) {
        public OverlayValidationResult {
            entries = List.copyOf(entries);
            globalFindings = List.copyOf(globalFindings);
            overlaidDefs = Map.copyOf(overlaidDefs);
        }

        public boolean hasErrors() {
            return entries.stream().anyMatch(EntryValidation::hasErrors)
                    || globalFindings.stream().anyMatch(TemplateFinding::isError);
        }

        public boolean hasWarnings() {
            return entries.stream().anyMatch(EntryValidation::hasWarnings)
                    || globalFindings.stream().anyMatch(f -> !f.isError());
        }

        public List<TemplateFinding> allErrors() {
            var errors = new ArrayList<TemplateFinding>();
            for (var entry : entries) errors.addAll(entry.errors());
            globalFindings.stream().filter(TemplateFinding::isError).forEach(errors::add);
            return List.copyOf(errors);
        }

        public List<TemplateFinding> allWarnings() {
            var warnings = new ArrayList<TemplateFinding>();
            for (var entry : entries) warnings.addAll(entry.warnings());
            globalFindings.stream().filter(f -> !f.isError()).forEach(warnings::add);
            return List.copyOf(warnings);
        }

        /** All missing credentials across the validated entries, deduplicated in encounter order. */
        public List<CredentialCheck.Missing> allMissingCredentials() {
            var seen = new LinkedHashSet<CredentialCheck.Missing>();
            for (var entry : entries) {
                seen.addAll(entry.missingCredentials());
            }
            return List.copyOf(seen);
        }

        public Optional<EntryValidation> forEntry(String entryId) {
            return entries.stream().filter(e -> e.entry().id().equals(entryId)).findFirst();
        }
    }

    /** Validate a manifest against live trusted definitions and host config. */
    public static OverlayValidationResult validate(WorkshopManifest manifest) {
        var config = SpawnConfig.load();
        var liveDefs = ImageDef.loadTrusted(config.getSearchPaths(), ignored -> {});
        var tools = ToolDefLoader.withoutProjectTools(config.getSearchPaths()).withoutReportingWarnings();
        return validate(manifest.stagedEntries(), liveDefs, config, tools, RuntimeServices.toolSetups());
    }

    /** Validate {@code stagedEntries} as a virtual overlay on top of {@code liveDefs}. */
    public static OverlayValidationResult validate(
            List<StagedEntry> stagedEntries,
            Map<String, ImageDef> liveDefs,
            SpawnConfig config,
            ToolDefLoader toolDefLoader,
            Iterable<ToolSetup> cdiTools
    ) {
        return validate(stagedEntries, liveDefs, config, toolDefLoader, cdiTools, View.whole(liveDefs));
    }

    /**
     * How a check sees the host when {@code liveDefs} is a narrowed view of it, as the workshop
     * server's are (#3338). {@code targets} are the host's real definitions, read only to tell
     * whether a staged change still fits the file it was staged against, never for its content;
     * {@code exposed} gives the view of each definition a delete re-exposes from a lower layer,
     * or null to leave it out; {@code describe} says where a definition comes from in a finding.
     */
    public record View(Map<String, ImageDef> targets, UnaryOperator<ImageDef> exposed,
                       Function<ImageDef, String> describe) {
        public View {
            Objects.requireNonNull(targets, "targets");
            Objects.requireNonNull(exposed, "exposed");
            Objects.requireNonNull(describe, "describe");
        }

        /** The host as it is: every definition whole, named by its file. */
        public static View whole(Map<String, ImageDef> liveDefs) {
            return new View(liveDefs, UnaryOperator.identity(), OverlayValidator::describeSource);
        }
    }

    /** {@link #validate(List, Map, SpawnConfig, ToolDefLoader, Iterable)} over {@code liveDefs} as {@code view} says. */
    public static OverlayValidationResult validate(
            List<StagedEntry> stagedEntries,
            Map<String, ImageDef> liveDefs,
            SpawnConfig config,
            ToolDefLoader toolDefLoader,
            Iterable<ToolSetup> cdiTools,
            View view
    ) {
        Objects.requireNonNull(view, "view");
        var targets = view.targets();
        var exposedView = view.exposed();
        var describe = view.describe();
        Objects.requireNonNull(stagedEntries, "stagedEntries");
        Objects.requireNonNull(liveDefs, "liveDefs");
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(toolDefLoader, "toolDefLoader");
        Objects.requireNonNull(cdiTools, "cdiTools");

        var overlay = new LinkedHashMap<String, ImageDef>(liveDefs);
        var parsedDefs = new HashMap<String, ImageDef>();
        var stagedNames = new HashSet<String>();
        var editedNames = new HashSet<String>();

        // Pass 1: apply deletes to the virtual overlay. A delete exposes whatever the host would
        // read without the deleted files: the next lower layer's definition of the same name, a
        // user or searchPaths file or a built-in, as ImageDef.loadTrusted() will after the apply.
        var deletedFiles = new HashSet<Path>();
        for (var entry : stagedEntries) {
            if (entry.kind() != DefinitionKind.TEMPLATE) continue;
            stagedNames.add(entry.name());
            if (entry.operation() == Operation.DELETE) {
                var existing = targets.get(entry.name());
                if (existing != null && existing.isBuiltIn()) continue;
                deletedFiles.add(entry.targetPath());
            }
        }
        if (!deletedFiles.isEmpty()) {
            var remaining = ImageDef.loadTrustedWithout(config.getSearchPaths(), deletedFiles, ignored -> {});
            for (var entry : stagedEntries) {
                if (entry.kind() != DefinitionKind.TEMPLATE || entry.operation() != Operation.DELETE) continue;
                var existing = targets.get(entry.name());
                if (existing != null && existing.isBuiltIn()) continue;
                overlay.remove(entry.name());
                var found = remaining.get(entry.name());
                var lower = found == null ? null : exposedView.apply(found);
                if (lower != null) {
                    overlay.put(entry.name(), lower);
                    // The children of a name a delete re-exposes now inherit from another
                    // definition, so they are checked like the descendants of an edit.
                    editedNames.add(entry.name());
                }
            }
        }

        // Pass 2: parse and overlay creates and edits so the whole batch validates as one graph.
        for (var entry : stagedEntries) {
            if (entry.kind() != DefinitionKind.TEMPLATE || entry.operation() == Operation.DELETE) continue;
            if (entry.operation() == Operation.EDIT) editedNames.add(entry.name());
            if (entry.candidateYaml() == null) continue;
            try {
                var def = ImageDef.parseYaml(entry.candidateYaml());
                if (def != null) {
                    def.setSource(entry.targetPath().toString());
                    def.setProjectRoot(null);
                    parsedDefs.put(entry.id(), def);
                    overlay.put(entry.name(), def);
                }
            } catch (IOException ignored) {
                // Parse failure is reported in detail by TemplateValidator below; drop any stale
                // live copy so children do not validate against a broken edit.
                overlay.remove(entry.name());
            }
        }

        var cycleErrors = detectParentCycles(overlay);
        var allTools = allToolSetups(toolDefLoader, cdiTools);
        var servedTools = ToolProxyResolver.proxyToolSetups(config, toolDefLoader);

        var entryResults = new ArrayList<EntryValidation>(stagedEntries.size());
        for (var entry : stagedEntries) {
            if (entry.kind() != DefinitionKind.TEMPLATE) {
                entryResults.add(new EntryValidation(
                        entry,
                        List.of(TemplateFinding.error(null,
                                "Staging kind '" + entry.kind().wireName() + "' is not supported yet")),
                        List.of(),
                        ReachDelta.between(List.of(), List.of()),
                        List.of()));
                continue;
            }
            if (entry.operation() == Operation.DELETE) {
                entryResults.add(validateDelete(entry, liveDefs, targets, overlay, cycleErrors, describe));
            } else {
                entryResults.add(validateWrite(entry, parsedDefs.get(entry.id()), liveDefs, overlay,
                        cycleErrors, config, toolDefLoader, cdiTools, allTools, servedTools, targets, describe));
            }
        }

        var globalFindings = validateLiveDescendants(editedNames, stagedNames, overlay, cycleErrors);
        return new OverlayValidationResult(entryResults, globalFindings, overlay);
    }

    private static EntryValidation validateDelete(StagedEntry entry, Map<String, ImageDef> liveDefs,
                                                  Map<String, ImageDef> targets,
                                                  Map<String, ImageDef> overlay,
                                                  Map<String, String> cycleErrors,
                                                  Function<ImageDef, String> describe) {
        var findings = new ArrayList<TemplateFinding>();
        var name = entry.name();
        var existing = targets.get(name);
        if (existing == null) {
            findings.add(TemplateFinding.error("delete", "Template '" + name + "' does not exist"));
        } else if (existing.isBuiltIn()) {
            findings.add(TemplateFinding.error("delete", "Cannot delete built-in template '" + name + "'"));
        } else if (existing.getSource() == null
                || !Path.of(existing.getSource()).toAbsolutePath().normalize()
                        .equals(entry.targetPath().toAbsolutePath().normalize())) {
            findings.add(TemplateFinding.error("delete", "Template '" + name + "' is now defined by "
                    + describe.apply(existing) + ", not by " + OutputFormat.oneLine(entry.targetPath().toString())
                    + ", which the delete removes; restage the delete against the file now in effect"));
        }
        // A delete that re-exposes a lower layer's definition can close a parent cycle.
        var cycleError = overlay.containsKey(name) ? cycleErrors.get(name) : null;
        if (cycleError != null) {
            findings.add(TemplateFinding.error("parent", cycleError));
        }
        // If deleting removes the template from the overlay completely (no lower layer defines it),
        // any remaining template referencing it as parent would be orphaned.
        if (!overlay.containsKey(name)) {
            overlay.values().stream()
                    .filter(def -> !def.isRoot() && name.equals(def.getParent()))
                    .map(ImageDef::getName)
                    .sorted()
                    .forEach(child -> findings.add(TemplateFinding.error("delete",
                            "Cannot delete template '" + name + "': template '"
                                    + OutputFormat.oneLine(child) + "' still uses it as its parent")));
        }
        // Its reach as the check sees it: the file's content only where the view shows it
        var seen = liveDefs.get(name);
        var beforeReach = seen != null ? TemplateReach.of(seen, false) : List.<TemplateReach>of();
        // What the host reads after the delete: a lower layer's definition of the name, whose
        // reach review must see as added where the deleted file did not have it.
        var exposed = overlay.get(name);
        var afterReach = exposed != null ? TemplateReach.of(exposed, false) : List.<TemplateReach>of();
        var delta = ReachDelta.between(beforeReach, afterReach);
        return new EntryValidation(entry, findings, afterReach, delta, List.of());
    }

    private static EntryValidation validateWrite(
            StagedEntry entry,
            ImageDef parsed,
            Map<String, ImageDef> liveDefs,
            Map<String, ImageDef> overlay,
            Map<String, String> cycleErrors,
            SpawnConfig config,
            ToolDefLoader toolDefLoader,
            Iterable<ToolSetup> cdiTools,
            Map<String, ToolSetup> allTools,
            Map<String, ToolSetup> servedTools,
            Map<String, ImageDef> targets,
            Function<ImageDef, String> describe
    ) {
        var findings = new ArrayList<TemplateFinding>();
        var missingCredentials = new ArrayList<CredentialCheck.Missing>();

        var stale = staleTarget(entry, targets.get(entry.name()), describe);
        if (stale != null) findings.add(TemplateFinding.error(null, stale));

        if (entry.candidateYaml() == null) {
            findings.add(TemplateFinding.error(null, "Staged " + entry.operation().wireName()
                    + " for '" + entry.name() + "' has no candidate YAML"));
            return new EntryValidation(entry, findings, List.of(),
                    ReachDelta.between(List.of(), List.of()), List.of());
        }

        // Validate against the virtual overlay. Pass an unreachable project dir so trusted host
        // templates are never mistaken for project-local definitions.
        var baseResult = TemplateValidator.validate(entry.candidateYaml(), entry.targetPath(), overlay);
        var hasDanglingParent = parsed != null && !parsed.isRoot()
                && InstanceNames.isValid(parsed.getParent())
                && !overlay.containsKey(parsed.getParent());

        for (var finding : baseResult.findings()) {
            // Upgrade TemplateValidator's standalone missing-parent warning to a hard overlay error below.
            if (hasDanglingParent && !finding.isError() && "parent".equals(finding.field())
                    && finding.message().contains("not found among known templates")) {
                continue;
            }
            findings.add(finding);
        }

        var nameMismatch = parsed != null && parsed.getName() != null && !parsed.getName().isBlank()
                && !entry.name().equals(parsed.getName());
        if (nameMismatch) {
            findings.add(TemplateFinding.error("name",
                    "Template 'name' (" + OutputFormat.oneLine(parsed.getName())
                            + ") does not match staged name '" + entry.name() + "'"));
        }

        if (hasDanglingParent) {
            findings.add(TemplateFinding.error("parent",
                    "Parent template '" + OutputFormat.oneLine(parsed.getParent())
                            + "' does not exist in the overlay"));
        }

        var cycleError = cycleErrors.get(entry.name());
        if (cycleError != null) {
            findings.add(TemplateFinding.error("parent", cycleError));
        }

        if (parsed != null && !baseResult.hasErrors() && !nameMismatch && cycleError == null) {
            var repoConflict = ImageDef.repoConflict(parsed, overlay);
            if (repoConflict != null) {
                findings.add(TemplateFinding.error("repos", repoConflict));
            }
            findings.addAll(toolFindings(parsed, toolDefLoader, cdiTools, config));
            collectCredentialFindings(parsed, overlay, config, allTools, servedTools, findings, missingCredentials);
        }

        var afterReach = baseResult.reach();
        var existing = liveDefs.get(entry.name());
        var beforeReach = entry.operation() == Operation.EDIT && existing != null
                ? TemplateReach.of(existing, false)
                : List.<TemplateReach>of();
        var delta = ReachDelta.between(beforeReach, afterReach);

        return new EntryValidation(entry, findings, afterReach, delta, missingCredentials);
    }

    /**
     * Why a staged create or edit no longer fits the host's live definitions, or null: a create
     * whose name a definition now holds, or an edit whose name is now defined by a file other
     * than the one it rewrites. Either would write a second definition, one shadowing the other.
     */
    private static String staleTarget(StagedEntry entry, ImageDef live, Function<ImageDef, String> describe) {
        var name = "'" + entry.name() + "'";
        if (entry.operation() == Operation.CREATE) {
            if (live == null) return null;
            return "Template " + name + " was defined on the host after it was staged (" + describe.apply(live)
                    + "); a create would write a second definition of it";
        }
        if (entry.overridesBuiltIn() && entry.baseSha256() == null) {
            if (live != null && live.isBuiltIn()) return null;
            return live == null
                    ? "Built-in template " + name + " no longer exists, so there is nothing to override"
                    : "Template " + name + " is no longer the built-in it overrides (" + describe.apply(live)
                            + "); the override would write a second definition of it";
        }
        if (live == null) {
            return "Template " + name + " no longer exists on the host, so there is no file for its edit to change";
        }
        if (live.getSource() == null || live.isBuiltIn()
                || !Path.of(live.getSource()).toAbsolutePath().normalize()
                        .equals(entry.targetPath().toAbsolutePath().normalize())) {
            return "Template " + name + " is now defined by " + describe.apply(live) + ", not by "
                    + OutputFormat.oneLine(entry.targetPath().toString())
                    + ", which the edit rewrites; restage the edit against the file now in effect";
        }
        return null;
    }

    /** Where {@code def} comes from, as a finding names it: its file, or a built-in. */
    public static String describeSource(ImageDef def) {
        return def.isBuiltIn() || def.getSource() == null ? "a built-in"
                : OutputFormat.oneLine(def.getSource());
    }

    /**
     * Check live untouched templates whose ancestor chain includes a staged edit for newly
     * introduced repo conflicts.
     */
    private static List<TemplateFinding> validateLiveDescendants(
            Set<String> editedNames,
            Set<String> stagedNames,
            Map<String, ImageDef> overlay,
            Map<String, String> cycleErrors
    ) {
        if (editedNames.isEmpty()) return List.of();
        var findings = new ArrayList<TemplateFinding>();
        for (var def : overlay.values()) {
            var name = def.getName();
            if (stagedNames.contains(name) || cycleErrors.containsKey(name)) continue;
            var inheritsEdited = ImageDef.ancestors(def, overlay).stream()
                    .anyMatch(a -> editedNames.contains(a.getName()));
            if (!inheritsEdited) continue;
            var repoConflict = ImageDef.repoConflict(def, overlay);
            if (repoConflict != null) {
                findings.add(TemplateFinding.error("repos",
                        "Live template '" + OutputFormat.oneLine(name) + "': " + repoConflict));
            }
        }
        return findings;
    }

    /**
     * Detect every template in {@code overlay} that lies on a parent cycle or whose ancestor chain
     * enters a parent cycle. Never loops.
     */
    static Map<String, String> detectParentCycles(Map<String, ImageDef> overlay) {
        var cycleMessages = new LinkedHashMap<String, String>();
        for (var start : overlay.keySet()) {
            var path = new ArrayList<String>();
            var index = new HashMap<String, Integer>();
            var cur = start;
            while (cur != null && overlay.containsKey(cur)) {
                var loopStart = index.get(cur);
                if (loopStart != null) {
                    var cycleNodes = new ArrayList<>(path.subList(loopStart, path.size()));
                    cycleNodes.add(cur);
                    var desc = String.join(" -> ", cycleNodes.stream().map(OutputFormat::oneLine).toList());
                    if (loopStart == 0) {
                        cycleMessages.put(start, "Parent cycle detected: " + desc);
                    } else {
                        cycleMessages.put(start, "Parent chain enters a cycle: " + desc);
                    }
                    break;
                }
                index.put(cur, path.size());
                path.add(cur);
                var def = overlay.get(cur);
                cur = def.isRoot() ? null : def.getParent();
            }
        }
        return cycleMessages;
    }

    /**
     * Validate {@code def}'s tools through {@link BuildTools#checkEntries}: unknown tools,
     * feature-gated tools, parameter errors, tool dependency cycles, custom tool validation and
     * architecture support across {@link BaseImagePin#ARCHES}.
     */
    private static List<TemplateFinding> toolFindings(ImageDef def, ToolDefLoader tools,
                                                      Iterable<ToolSetup> cdiTools, SpawnConfig config) {
        var findings = new ArrayList<TemplateFinding>();
        var failures = new ArrayList<>(tools.loadFailures());
        for (var check : BuildTools.checkEntries(def, tools, cdiTools, config)) {
            var field = "tools[" + check.entry() + "]";
            for (var problem : check.problems()) {
                if (problem.kind() == BuildTools.Problem.Kind.UNKNOWN) {
                    if (consumeFailedFile(failures, problem.tool(), field, findings)) continue;
                    var name = "'" + OutputFormat.oneLine(problem.tool()) + "'";
                    var which = problem.requiredBy() == null ? "tool " + name
                            : "tool " + name + ", which '" + OutputFormat.oneLine(problem.requiredBy()) + "' requires,";
                    findings.add(TemplateFinding.warning(field, which + " is not a tool isx knows,"
                            + " so isx build refuses this template until it is defined; 'isx tools list' lists the tools"));
                } else {
                    findings.add(TemplateFinding.warning(field, OutputFormat.oneLine(problem.message())));
                }
            }
            if (check.error() != null) {
                findings.add(TemplateFinding.error(field, check.error()));
            }
            var entry = def.getTools().get(check.entry()).getName();
            for (var tool : check.reached()) {
                consumeFailedFile(failures, tool.name(), field, findings);
                unsupportedArchFinding(entry, tool, field, findings);
                var source = tools.getSource(tool.name());
                if (!(tool instanceof YamlToolSetup yaml) || "built-in".equals(source)) continue;
                var errors = new ArrayList<String>();
                var warnings = new ArrayList<String>();
                ToolDefValidator.validateDef(yaml.toolDef(), errors, warnings);
                var file = OutputFormat.oneLine(Path.of(source).getFileName().toString()) + ": ";
                errors.forEach(err -> findings.add(TemplateFinding.error(field, file + err)));
                warnings.forEach(warn -> findings.add(TemplateFinding.warning(field, file + warn)));
            }
        }
        return findings;
    }

    private static void unsupportedArchFinding(String entry, ToolSetup tool, String field,
                                               List<TemplateFinding> findings) {
        var missing = BaseImagePin.ARCHES.stream()
                .filter(arch -> tool.unsupportedOn(arch) != null)
                .toList();
        if (missing.isEmpty()) return;
        var name = "'" + OutputFormat.oneLine(tool.name()) + "'";
        var which = entry.equals(tool.name()) ? "tool " + name
                : "tool " + name + ", which '" + OutputFormat.oneLine(entry) + "' needs,";
        findings.add(TemplateFinding.warning(field, which + " "
                + OutputFormat.oneLine(tool.unsupportedOn(missing.getFirst()))
                + ", so isx build refuses this template on " + String.join(" and ", missing)));
    }

    private static boolean consumeFailedFile(List<ToolDefLoader.LoadFailure> failures, String tool,
                                             String field, List<TemplateFinding> findings) {
        var found = false;
        for (var it = failures.iterator(); it.hasNext(); ) {
            var failure = it.next();
            if (!failure.likelyName().equals(tool)) continue;
            it.remove();
            var reason = OutputFormat.oneLine(failure.reason());
            var msg = reason.endsWith(LayeredDefinitions.REFUSED) ? reason : reason + LayeredDefinitions.REFUSED;
            findings.add(TemplateFinding.error(field, msg));
            found = true;
        }
        return found;
    }

    private static void collectCredentialFindings(
            ImageDef def,
            Map<String, ImageDef> overlay,
            SpawnConfig config,
            Map<String, ToolSetup> allTools,
            Map<String, ToolSetup> servedTools,
            List<TemplateFinding> findings,
            List<CredentialCheck.Missing> missingOut
    ) {
        var selection = ImageDef.resolveAccounts(def, overlay);
        if (!selection.isEmpty()) {
            try {
                AccountSelection.validate(config, selection);
            } catch (AccountResolver.UnknownAccountException e) {
                findings.add(TemplateFinding.warning("accounts", OutputFormat.oneLine(e.getMessage())));
                return;
            }
        }
        var missing = CredentialCheck.missingByCredential(
                config, List.of(def.getName()), overlay, allTools, servedTools);
        for (var cred : missing.keySet()) {
            missingOut.add(cred);
            var msg = new StringBuilder("Missing credential: ").append(cred.credential())
                    .append(". Run '").append(cred.command()).append("' to configure it.");
            for (var note : cred.notes()) {
                msg.append(' ').append(note);
            }
            findings.add(TemplateFinding.warning("tools", msg.toString()));
        }
    }

    private static Map<String, ToolSetup> allToolSetups(ToolDefLoader loader, Iterable<ToolSetup> cdiTools) {
        var map = new LinkedHashMap<String, ToolSetup>(loader.allToolSetups());
        for (var tool : cdiTools) {
            map.putIfAbsent(tool.name(), tool);
        }
        return map;
    }
}
