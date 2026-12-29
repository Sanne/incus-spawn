package dev.incusspawn.workshop;

import dev.incusspawn.RuntimeServices;
import dev.incusspawn.command.BuildTools;
import dev.incusspawn.command.ToolsCommand;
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
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.proxy.ToolProxyResolver;
import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolDefValidator;
import dev.incusspawn.tool.ToolReach;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.tool.YamlToolSetup;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import dev.incusspawn.workshop.WorkshopManifest.Operation;
import dev.incusspawn.workshop.WorkshopManifest.StagedEntry;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * Validates a workshop session's staged batch as one virtual overlay on top of the host's live
 * trusted definitions (#3335).
 *
 * <p>Validates the combined graph with {@link TemplateValidator}, tool and architecture checks
 * ({@link BuildTools}), missing-account checks ({@link CredentialCheck}), parent-cycle and
 * dangling-parent / orphaned-child checks, inherited repo conflict checks and {@link TemplateReach}
 * deltas so host review can spotlight newly added host reach.
 *
 * <p>Staged tools (#3341) are checked first, each as {@code isx tools validate} checks a file, over
 * the tools as they would read after the change; templates are then checked over those same tools,
 * so a session can stage a new tool and a template that installs it together. A tool's reach is
 * {@link ToolReach}'s, and a change to what its {@code proxy:} block tells the host's proxy is a
 * {@link ProxyChange}, which an apply refuses until a person confirmed it on its own.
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

    /**
     * A staged tool that changes what the host's proxy is told (#3341): a create or edit whose
     * {@code proxy:} block is new or differs from the one the host reads now, or a delete that
     * brings forward another file's different block. Removing or changing a block is one too when
     * another tool's block shares a namespace or a domain with the old one, since the proxy may serve
     * that block once this one is out of its way ({@code broughtForward}). Removing a block alone is
     * none: the proxy then adds fewer credentials. A person confirms each one apart from the rest of
     * the review.
     *
     * @param before         the block the host reads now for the tool's name ({@link ToolReach.Proxy#NONE} for none)
     * @param after          the block it reads after the change, empty when the change removes it
     * @param broughtForward by tool name, the other tools' blocks that may come into effect
     */
    public record ProxyChange(StagedEntry entry, ToolReach.Proxy before, ToolReach.Proxy after,
                              Map<String, ToolReach.Proxy> broughtForward) {
        public ProxyChange {
            Objects.requireNonNull(entry, "entry");
            Objects.requireNonNull(before, "before");
            Objects.requireNonNull(after, "after");
            broughtForward = java.util.Collections.unmodifiableMap(new java.util.TreeMap<>(broughtForward));
        }

        public ProxyChange(StagedEntry entry, ToolReach.Proxy before, ToolReach.Proxy after) {
            this(entry, before, after, Map.of());
        }

        /**
         * What a confirmation names: the entry and a digest of every block confirmed, so a block
         * that changed since it was shown is never applied on an earlier yes.
         */
        public String key() {
            var confirmed = new StringBuilder(after.fingerprint());
            broughtForward.forEach((name, proxy) -> confirmed.append("\nforward ").append(name.length()).append(':')
                    .append(name).append('\n').append(proxy.fingerprint()));
            return entry.id() + "@" + DestinationPolicy.sha256Hex(confirmed.toString().getBytes(StandardCharsets.UTF_8));
        }

        /** The tools whose rules a yes lets the proxy apply: this entry's when it keeps a block, then those brought forward. */
        public List<String> tools() {
            var all = new ArrayList<String>();
            if (!after.isEmpty()) all.add(entry.name());
            all.addAll(broughtForward.keySet());
            return List.copyOf(all);
        }

        /** Every domain a yes lets the proxy add a credential to, as a person reads it. */
        public List<String> shownDomains() {
            var all = new java.util.LinkedHashSet<>(after.shownDomains());
            broughtForward.values().forEach(p -> all.addAll(p.shownDomains()));
            return List.copyOf(all);
        }

        /** Every namespace whose accounts a yes lets those credentials come from. */
        public List<String> namespaces() {
            var all = new java.util.LinkedHashSet<>(after.namespaces());
            broughtForward.values().forEach(p -> all.addAll(p.namespaces()));
            return List.copyOf(all);
        }

        /** The change, or null when it leaves the proxy as it was or only tells it less. */
        static ProxyChange of(StagedEntry entry, ToolReach.Proxy before, ToolReach.Proxy after,
                              Map<String, ToolReach.Proxy> broughtForward) {
            if (broughtForward.isEmpty() && (after.isEmpty() || after.fingerprint().equals(before.fingerprint()))) return null;
            return new ProxyChange(entry, before, after, broughtForward);
        }

        static ProxyChange of(StagedEntry entry, ToolReach.Proxy before, ToolReach.Proxy after) {
            return of(entry, before, after, Map.of());
        }
    }

    /**
     * The other tools of {@code tools} whose proxy block may come into effect when the block
     * {@code before} of {@code name} ({@code live}'s) is removed or changed: the proxy may have
     * skipped it for {@code before}'s sake, since a {@code config-namespace} is served by its first
     * tool and a domain by its first entry. A tool that only borrows from a namespace is never
     * skipped for it, so it is not named for that. Domains are compared as written and as
     * {@code config.yaml} resolves them ({@code served}), since a {@code ${key}} domain is dropped
     * when its value is a domain another tool writes. Conservative: one serving other paths of a
     * shared domain is named too, and so is a staged tool, as {@code tools} holds it after the
     * change. None when {@code before} is unchanged.
     */
    private static Map<String, ToolReach.Proxy> broughtForward(String name, ToolSetup live, ToolReach.Proxy before,
                                                               ToolReach.Proxy after, ToolDefLoader tools, ServedDomains served) {
        if (before.isEmpty() || before.fingerprint().equals(after.fingerprint())) return Map.of();
        var beforeNamespace = configNamespace(live);
        var beforeDomains = new HashSet<>(before.domains());
        beforeDomains.addAll(served.before(name));
        var forward = new java.util.TreeMap<String, ToolReach.Proxy>();
        tools.allToolSetups().forEach((other, setup) -> {
            if (other.equals(name)) return;
            var proxy = ToolReach.proxy(setup);
            if (proxy.isEmpty()) return;
            boolean shares = !beforeNamespace.isBlank() && beforeNamespace.equals(configNamespace(setup))
                    || proxy.domains().stream().anyMatch(beforeDomains::contains)
                    || served.after(other).stream().anyMatch(beforeDomains::contains)
                    || served.unknown() && proxy.domains().stream().anyMatch(ToolProxyResolver::isConfiguredDomain);
            if (shares) forward.put(other, proxy);
        });
        return forward;
    }

    /**
     * The domains each tool's entries take across {@code config.yaml}'s accounts, as the proxy
     * resolves them, for the host's tools before the change and for the tools after it; each read
     * once, on the first tool change that asks. When the config cannot be resolved, {@link #unknown()}
     * says so, and every tool with a domain from {@code config.yaml} is taken to share one.
     */
    private static final class ServedDomains {
        private final SpawnConfig config;
        private final ToolDefLoader beforeTools;
        private final ToolDefLoader afterTools;
        private Map<String, Set<String>> before;
        private Map<String, Set<String>> after;
        private boolean unknown;

        ServedDomains(SpawnConfig config, ToolDefLoader beforeTools, ToolDefLoader afterTools) {
            this.config = config;
            this.beforeTools = beforeTools;
            this.afterTools = afterTools;
        }

        Set<String> before(String tool) {
            if (before == null) before = read(beforeTools);
            return before.getOrDefault(tool, Set.of());
        }

        Set<String> after(String tool) {
            if (after == null) after = read(afterTools);
            return after.getOrDefault(tool, Set.of());
        }

        boolean unknown() {
            before("");
            after("");
            return unknown;
        }

        private Map<String, Set<String>> read(ToolDefLoader tools) {
            var byTool = new HashMap<String, Set<String>>();
            try {
                // The proxy reports what it skips; this check only compares what it serves
                var served = dev.incusspawn.Warnings.withheld(() -> ToolProxyResolver.resolveAcrossAccounts(config,
                        ToolProxyResolver.proxyToolSetups(config, tools)));
                for (var resolved : served) {
                    byTool.computeIfAbsent(resolved.toolName(), k -> new HashSet<>()).add(resolved.domain());
                }
            } catch (RuntimeException e) {
                // A config the proxy cannot resolve either: ask about every tool that reads a domain from it
                unknown = true;
            }
            return byTool;
        }
    }

    /** The {@code config-namespace} of {@code setup}'s proxy block; blank when it has none. */
    private static String configNamespace(ToolSetup setup) {
        var proxy = setup == null ? null : setup.proxy();
        return proxy == null ? "" : proxy.getConfigNamespace();
    }

    /** Validation result for one staged entry in the overlay. */
    public record EntryValidation(
            StagedEntry entry,
            List<TemplateFinding> findings,
            List<TemplateReach> reach,
            ReachDelta reachDelta,
            List<CredentialCheck.Missing> missingCredentials,
            ProxyChange proxyChange
    ) {
        public EntryValidation {
            Objects.requireNonNull(entry, "entry");
            findings = List.copyOf(findings);
            reach = List.copyOf(reach);
            Objects.requireNonNull(reachDelta, "reachDelta");
            missingCredentials = List.copyOf(missingCredentials);
        }

        /** A template's, or a tool's that leaves the proxy as it was. */
        public EntryValidation(StagedEntry entry, List<TemplateFinding> findings, List<TemplateReach> reach,
                               ReachDelta reachDelta, List<CredentialCheck.Missing> missingCredentials) {
            this(entry, findings, reach, reachDelta, missingCredentials, null);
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
            Map<String, ImageDef> overlaidDefs,
            Map<String, String> exposedTools
    ) {
        public OverlayValidationResult {
            entries = List.copyOf(entries);
            globalFindings = List.copyOf(globalFindings);
            overlaidDefs = Map.copyOf(overlaidDefs);
            exposedTools = Map.copyOf(exposedTools);
        }

        public OverlayValidationResult(List<EntryValidation> entries, List<TemplateFinding> globalFindings,
                                       Map<String, ImageDef> overlaidDefs) {
            this(entries, globalFindings, overlaidDefs, Map.of());
        }

        /** Every staged tool that changes what the host's proxy is told, in the entries' order. */
        public List<ProxyChange> proxyChanges() {
            return entries.stream().map(EntryValidation::proxyChange).filter(Objects::nonNull).toList();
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
     * or null to leave it out; {@code describe} says where a definition comes from in a finding;
     * {@code hidden} is true of a definition the check may hold but no finding may name, which a
     * finding then counts (#3474).
     */
    public record View(Map<String, ImageDef> targets, UnaryOperator<ImageDef> exposed,
                       Function<ImageDef, String> describe, ToolDefLoader toolTargets, Predicate<ImageDef> hidden) {
        public View {
            Objects.requireNonNull(targets, "targets");
            Objects.requireNonNull(exposed, "exposed");
            Objects.requireNonNull(describe, "describe");
            Objects.requireNonNull(hidden, "hidden");
        }

        /** With every definition one a finding may name. */
        public View(Map<String, ImageDef> targets, UnaryOperator<ImageDef> exposed,
                    Function<ImageDef, String> describe, ToolDefLoader toolTargets) {
            this(targets, exposed, describe, toolTargets, def -> false);
        }

        /**
         * With the check's own tools as the real ones. {@code toolTargets}, when set, are the host's
         * real tools, read only to tell whether a staged tool still fits its file and what the host
         * reads now in its place, never quoted in a finding.
         */
        public View(Map<String, ImageDef> targets, UnaryOperator<ImageDef> exposed, Function<ImageDef, String> describe) {
            this(targets, exposed, describe, null);
        }

        /** The host as it is: every definition whole, named by its file. */
        public static View whole(Map<String, ImageDef> liveDefs) {
            return new View(liveDefs, UnaryOperator.identity(), OverlayValidator::describeSource, null);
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

        // Tools first: the templates are checked over the tools as they read after the change
        var toolTargets = view.toolTargets() != null ? view.toolTargets() : toolDefLoader;
        var parsedTools = new HashMap<String, ToolDef>();
        var tools = overlaidTools(stagedEntries, toolDefLoader, toolTargets, parsedTools);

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
        var allTools = allToolSetups(tools, cdiTools);
        var servedTools = ToolProxyResolver.proxyToolSetups(config, tools);

        var served = new ServedDomains(config, toolTargets, tools);
        // A staged name is the agent's own, so only the host's definitions are ever hidden
        Predicate<ImageDef> hidden = def -> !stagedNames.contains(def.getName()) && view.hidden().test(def);
        var entryResults = new ArrayList<EntryValidation>(stagedEntries.size());
        var exposedTools = new LinkedHashMap<String, String>();
        for (var entry : stagedEntries) {
            if (entry.kind() == DefinitionKind.TOOL) {
                entryResults.add(entry.operation() == Operation.DELETE
                        ? validateToolDelete(entry, toolTargets, tools, overlay, exposedTools, served)
                        : validateToolWrite(entry, parsedTools.get(entry.id()), toolTargets, tools, config, served));
            } else if (entry.operation() == Operation.DELETE) {
                entryResults.add(validateDelete(entry, liveDefs, targets, overlay, cycleErrors, describe, hidden));
            } else {
                entryResults.add(validateWrite(entry, parsedDefs.get(entry.id()), liveDefs, overlay,
                        cycleErrors, config, tools, cdiTools, allTools, servedTools, targets, describe));
            }
        }

        var globalFindings = validateLiveDescendants(editedNames, stagedNames, overlay, cycleErrors, hidden);
        return new OverlayValidationResult(entryResults, globalFindings, overlay, exposedTools);
    }

    /**
     * {@code loader}'s tools as they read once the staged tools are applied: the files the tool
     * deletes and edits replace left unread, and each staged create and edit that parses, gives its
     * staged name and is not refused read last, from its target. {@code parsed} gets each staged
     * tool's definition by entry id. {@code loader} itself when nothing is staged for a tool.
     */
    private static ToolDefLoader overlaidTools(List<StagedEntry> stagedEntries, ToolDefLoader loader,
                                               ToolDefLoader targets, Map<String, ToolDef> parsed) {
        var without = new HashSet<Path>();
        var staged = new LinkedHashMap<String, ToolDefLoader.Staged>();
        for (var entry : stagedEntries) {
            if (entry.kind() != DefinitionKind.TOOL) continue;
            if (entry.operation() == Operation.DELETE) {
                if (!"built-in".equals(targets.getSource(entry.name()))) without.add(entry.targetPath());
                continue;
            }
            if (entry.operation() == Operation.EDIT) without.add(entry.targetPath());
            var def = parseTool(entry.candidateYaml());
            if (def == null) continue;
            parsed.put(entry.id(), def);
            if (entry.name().equals(def.getName()) && ToolDefValidator.refusal(def) == null) {
                staged.put(entry.name(), new ToolDefLoader.Staged(def, entry.targetPath()));
            }
        }
        if (without.isEmpty() && staged.isEmpty()) return loader;
        return loader.overlaid(without, staged);
    }

    /** {@code yaml} as a tool definition, or null when it does not parse; the check says why. */
    private static ToolDef parseTool(String yaml) {
        if (yaml == null) return null;
        try {
            return ToolDef.loadFromStream(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * A staged tool create or edit: the findings {@code isx tools validate} gives its file, over the
     * tools as they read after the change, then whether it still fits the file it was staged
     * against, what it downloads unchecked, which accounts its proxy needs, and its reach.
     */
    private static EntryValidation validateToolWrite(StagedEntry entry, ToolDef parsed, ToolDefLoader targets,
                                                     ToolDefLoader tools, SpawnConfig config, ServedDomains served) {
        var findings = new ArrayList<TemplateFinding>();
        var live = targets.allToolSetups().get(entry.name());
        var stale = staleToolTarget(entry, live, live == null ? null : targets.getSource(entry.name()));
        if (stale != null) findings.add(TemplateFinding.error(null, stale));
        if (entry.candidateYaml() == null) {
            findings.add(TemplateFinding.error(null, "Staged " + entry.operation().wireName()
                    + " for tool '" + entry.name() + "' has no candidate YAML"));
            return new EntryValidation(entry, findings, List.of(), ReachDelta.between(List.of(), List.of()), List.of());
        }
        var checked = new ArrayList<ToolsCommand.Validate.Finding>();
        ToolsCommand.Validate.checkText(entry.candidateYaml(), entry.targetPath().getFileName().toString(), tools, checked);
        for (var f : checked) {
            var message = OutputFormat.oneLine(f.message());
            findings.add(f.error() ? TemplateFinding.error(null, message) : TemplateFinding.warning(null, message));
        }
        var missing = new ArrayList<CredentialCheck.Missing>();
        var after = ToolReach.Proxy.NONE;
        if (parsed != null) {
            if (parsed.getName() != null && !parsed.getName().isBlank() && !entry.name().equals(parsed.getName())) {
                findings.add(TemplateFinding.error("name", "Tool 'name' (" + OutputFormat.oneLine(parsed.getName())
                        + ") does not match staged name '" + entry.name() + "'"));
            }
            ToolDefValidator.lingersThroughLoginctl(parsed).forEach(w -> findings.add(TemplateFinding.warning(null, w)));
            var downloads = parsed.getDownloads();
            for (int i = 0; i < downloads.size(); i++) {
                var sha = downloads.get(i).getSha256();
                if (sha != null && !sha.isBlank()) continue;
                findings.add(TemplateFinding.warning("downloads[" + i + "]", "downloads[" + i + "] has no sha256, so a build"
                        + " installs whatever " + OutputFormat.oneLine(String.valueOf(downloads.get(i).getUrl()))
                        + " serves; add the checksum its publisher gives"));
            }
            after = ToolReach.proxy(parsed.getProxy());
            for (var ns : after.namespaces()) {
                if (!AccountResolver.accountNames(config, ns).isEmpty()) continue;
                missing.add(CredentialCheck.missingAccount(ns, entry.name(), tools.allToolSetups()));
            }
        }
        var before = entry.operation() == Operation.EDIT && live != null ? ToolReach.of(live) : List.<TemplateReach>of();
        var afterReach = ToolReach.of(parsed);
        var proxyBefore = entry.operation() == Operation.EDIT ? ToolReach.proxy(live) : ToolReach.Proxy.NONE;
        return new EntryValidation(entry, findings, afterReach, ReachDelta.between(before, afterReach), missing,
                ProxyChange.of(entry, proxyBefore, after, broughtForward(entry.name(), live, proxyBefore, after, tools, served)));
    }

    /**
     * Why a staged tool create or edit no longer fits the host's tools, or null, as
     * {@link #staleTarget} says it of a template. Names no file: the session may not see it.
     */
    private static String staleToolTarget(StagedEntry entry, ToolSetup live, String liveSource) {
        var name = "'" + entry.name() + "'";
        if (entry.operation() == Operation.CREATE) {
            return live == null ? null : "Tool " + name + " was defined on the host after it was staged;"
                    + " a create would write a second definition of it";
        }
        if (entry.overridesBuiltIn() && entry.baseSha256() == null) {
            if (live == null) return "Built-in tool " + name + " no longer exists, so there is nothing to override";
            return "built-in".equals(liveSource) ? null : "Tool " + name + " is no longer the built-in it overrides;"
                    + " the override would write a second definition of it";
        }
        if (live == null) return "Tool " + name + " no longer exists on the host, so there is no file for its edit to change";
        if ("built-in".equals(liveSource) || !Path.of(liveSource).toAbsolutePath().normalize()
                .equals(entry.targetPath().toAbsolutePath().normalize())) {
            return "Tool " + name + " is now defined by another file than the one its edit rewrites;"
                    + " restage the edit against the file now in effect";
        }
        return null;
    }

    /**
     * A staged tool delete: it must still delete the file the host reads for the name, and what
     * that brings forward is its reach after. A template that installs it, with nothing left of
     * that name, is named: isx build refuses that template.
     */
    private static EntryValidation validateToolDelete(StagedEntry entry, ToolDefLoader targets, ToolDefLoader tools,
                                                      Map<String, ImageDef> overlay, Map<String, String> exposedOut,
                                                      ServedDomains served) {
        var findings = new ArrayList<TemplateFinding>();
        var name = entry.name();
        var live = targets.allToolSetups().get(name);
        var liveSource = live == null ? null : targets.getSource(name);
        if (live == null) {
            findings.add(TemplateFinding.error("delete", "Tool '" + name + "' does not exist"));
        } else if ("built-in".equals(liveSource)) {
            findings.add(TemplateFinding.error("delete", "Cannot delete built-in tool '" + name + "'"));
        } else if (!Path.of(liveSource).toAbsolutePath().normalize().equals(entry.targetPath().toAbsolutePath().normalize())) {
            findings.add(TemplateFinding.error("delete", "Tool '" + name + "' is now defined by another file than the one"
                    + " the delete removes; restage the delete against the file now in effect"));
        }
        var exposed = tools.allToolSetups().get(name);
        if (exposed != null) {
            exposedOut.put(name, tools.getSource(name));
        } else {
            overlay.values().stream()
                    .filter(def -> def.getTools() != null && def.getTools().stream()
                            .anyMatch(ref -> ref != null && name.equals(ref.getName())))
                    .map(ImageDef::getName)
                    .sorted()
                    .forEach(t -> findings.add(TemplateFinding.warning("delete", "Template '" + OutputFormat.oneLine(t)
                            + "' installs tool '" + name + "', so isx build refuses it until a tool of that name is defined")));
        }
        var before = ToolReach.of(live);
        var after = ToolReach.of(exposed);
        var proxyBefore = ToolReach.proxy(live);
        var proxyAfter = ToolReach.proxy(exposed);
        return new EntryValidation(entry, findings, after, ReachDelta.between(before, after), List.of(),
                ProxyChange.of(entry, proxyBefore, proxyAfter, broughtForward(name, live, proxyBefore, proxyAfter, tools, served)));
    }

    private static EntryValidation validateDelete(StagedEntry entry, Map<String, ImageDef> liveDefs,
                                                  Map<String, ImageDef> targets,
                                                  Map<String, ImageDef> overlay,
                                                  Map<String, String> cycleErrors,
                                                  Function<ImageDef, String> describe,
                                                  Predicate<ImageDef> hidden) {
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
            var children = overlay.values().stream()
                    .filter(def -> !def.isRoot() && name.equals(def.getParent()))
                    .toList();
            children.stream()
                    .filter(hidden.negate())
                    .map(ImageDef::getName)
                    .sorted()
                    .forEach(child -> findings.add(TemplateFinding.error("delete",
                            "Cannot delete template '" + name + "': template '"
                                    + OutputFormat.oneLine(child) + "' still uses it as its parent")));
            var unnamed = children.stream().filter(hidden).count();
            if (unnamed > 0) {
                findings.add(TemplateFinding.error("delete", "Cannot delete template '" + name + "': "
                        + (unnamed == 1 ? "a template this session may not read still uses it as its parent"
                                : unnamed + " templates this session may not read still use it as their parent")));
            }
        }
        // Its reach as the check sees it: the file's content only where the view shows it
        var seen = liveDefs.get(name);
        var beforeReach = seen != null ? TemplateReach.over(seen, liveDefs) : List.<TemplateReach>of();
        // What the host reads after the delete: a lower layer's definition of the name, whose
        // reach review must see as added where the deleted file did not have it.
        var exposed = overlay.get(name);
        var afterReach = exposed != null ? TemplateReach.over(exposed, overlay) : List.<TemplateReach>of();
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

        // Validate against the virtual overlay. A target in the working directory's own
        // .incus-spawn/images/, by its path or through a link, is checked as project-local, though
        // the workshop loads only trusted layers: the stricter answer, as isx templates validate gives.
        var baseResult = TemplateValidator.validate(entry.candidateYaml(), entry.targetPath(), overlay);
        var hasDanglingParent = parsed != null && !parsed.isRoot()
                && InstanceName.isValid(parsed.getParent())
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

        // As the workshop loads the file, trusted: told as project-local, a wider coordinator grant
        // would read as the same ignored block. baseResult keeps its stricter findings.
        var afterReach = parsed != null ? TemplateReach.over(parsed, overlay) : baseResult.reach();
        var existing = liveDefs.get(entry.name());
        var beforeReach = entry.operation() == Operation.EDIT && existing != null
                ? TemplateReach.over(existing, liveDefs)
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
            Map<String, String> cycleErrors,
            Predicate<ImageDef> hidden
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
                var which = hidden.test(def) ? "A template this session may not read"
                        : "Live template '" + OutputFormat.oneLine(name) + "'";
                findings.add(TemplateFinding.error("repos", which + ": " + repoConflict));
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
