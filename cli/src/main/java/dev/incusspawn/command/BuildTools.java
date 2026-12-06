package dev.incusspawn.command;

import dev.incusspawn.Warnings;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.util.OutputFormat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which tools a template installs: each one found by name, its parameters checked, its
 * {@code requires} resolved, and what its ancestors already installed taken away.
 */
public final class BuildTools {

    private BuildTools() {}

    /**
     * A tool the image definition installs, directly or as a transitive dependency declared via
     * {@code requires}. {@code implied} marks one reached only through {@code requires} entries
     * that set no parameters: it only says the tool must be installed (#670), so an ancestor's
     * installation of it, with whatever parameters, satisfies it (#1906). {@code explicit} marks
     * one the template lists in its own {@code tools:}: an ancestor's explicit entry is not
     * reconfigured by a descendant's {@code requires} parameters (#1909).
     */
    record ResolvedTool(
        String name,
        ToolSetup setup,
        Map<String, String> parameters,
        boolean reconfigureOnly,
        boolean implied,
        boolean explicit
    ) {
        ResolvedTool(String name, ToolSetup setup, Map<String, String> parameters) {
            this(name, setup, parameters, false);
        }

        ResolvedTool(String name, ToolSetup setup, Map<String, String> parameters, boolean reconfigureOnly) {
            this(name, setup, parameters, reconfigureOnly, false, false);
        }
    }

    /**
     * {@code autoAdded}: each dependency this build sets up only because other tools require it,
     * for the Tools group to report (#1935). Resolution itself prints nothing.
     */
    record ToolResolution(
        List<ResolvedTool> effective,
        List<ResolvedTool> ancestors,
        List<AutoAdded> autoAdded
    ) {
        /** Nothing auto-added: for tests. */
        ToolResolution(List<ResolvedTool> effective, List<ResolvedTool> ancestors) {
            this(effective, ancestors, List.of());
        }
    }

    /** A tool added implicitly, with the tools that require it, in resolution order. */
    record AutoAdded(String tool, List<String> requiredBy) {
        /** "Adding the sshd tool automatically: the herdr and orca tools require it". */
        String note() {
            var n = requiredBy.size();
            var dependents = n == 1 ? requiredBy.getFirst()
                    : String.join(", ", requiredBy.subList(0, n - 1)) + " and " + requiredBy.getLast();
            return "Adding the " + tool + " tool automatically: the " + dependents
                    + (n == 1 ? " tool requires it" : " tools require it");
        }
    }

    static List<ResolvedTool> resolveTools(ImageDef imageDef, ToolDefLoader toolDefLoader, boolean quiet) {
        return resolveTools(imageDef, toolDefLoader, List.of(), quiet);
    }

    /**
     * {@code quiet} silences the warnings. Auto-added dependencies are never reported here:
     * only {@link #collectEffectiveTools} returns them, once per build.
     */
    static List<ResolvedTool> resolveTools(ImageDef imageDef, ToolDefLoader toolDefLoader,
                                                      Iterable<ToolSetup> cdiTools, boolean quiet) {
        return resolveTools(imageDef, toolDefLoader, cdiTools, quiet, new LinkedHashMap<>());
    }

    /** Resolve, collecting into {@code autoAdded} each auto-added dependency with the tools that required it. */
    private static List<ResolvedTool> resolveTools(ImageDef imageDef, ToolDefLoader toolDefLoader,
                                                   Iterable<ToolSetup> cdiTools, boolean quiet,
                                                   Map<String, LinkedHashSet<String>> autoAdded) {
        var explicit = new LinkedHashSet<String>();
        for (var toolRef : imageDef.getTools()) {
            explicit.add(toolRef.getName());
        }
        var resolved = new LinkedHashMap<String, ResolvedTool>();
        var explicitlyResolved = new HashSet<String>();
        var configLoader = lazyConfig();

        for (var toolRef : imageDef.getTools()) {
            resolveWithDeps(toolRef.getName(), toolRef.getParams(), resolved,
                new LinkedHashSet<>(), explicit, explicitlyResolved, true,
                toolDefLoader, cdiTools, in(imageDef), quiet ? null : problem -> Warnings.warn(problem.message()),
                autoAdded, configLoader);
        }
        return new ArrayList<>(resolved.values());
    }

    /**
     * What resolving one {@code tools:} entry met, at index {@code entry}: the problems a build
     * warns about, {@code error} when a build would stop on it (parameters that do not validate),
     * and the tools it reached that no earlier entry had, itself and what it requires.
     */
    record EntryCheck(int entry, List<Problem> problems, String error, List<ToolSetup> reached) {}

    /**
     * Each of {@code imageDef}'s own {@code tools:} entries resolved as a build resolves them, for
     * {@code isx templates validate}: what a build would only warn about, or stop on, is reported
     * per entry instead, and an entry that stops resolution does not stop the next.
     */
    static List<EntryCheck> checkEntries(ImageDef imageDef, ToolDefLoader toolDefLoader,
                                         Iterable<ToolSetup> cdiTools) {
        var explicit = new LinkedHashSet<String>();
        for (var toolRef : imageDef.getTools()) {
            explicit.add(toolRef.getName());
        }
        var resolved = new LinkedHashMap<String, ResolvedTool>();
        var explicitlyResolved = new HashSet<String>();
        var checks = new ArrayList<EntryCheck>();
        var tools = imageDef.getTools();
        var configLoader = lazyConfig();
        for (int i = 0; i < tools.size(); i++) {
            var problems = new ArrayList<Problem>();
            var before = new HashSet<>(resolved.keySet());
            String error = null;
            try {
                resolveWithDeps(tools.get(i).getName(), tools.get(i).getParams(), resolved,
                        new LinkedHashSet<>(), explicit, explicitlyResolved, true,
                        toolDefLoader, cdiTools, in(imageDef), problems::add, new LinkedHashMap<>(), configLoader);
            } catch (IllegalArgumentException e) {
                error = e.getMessage();
            }
            var reached = resolved.values().stream()
                    .filter(tool -> !before.contains(tool.name())).map(ResolvedTool::setup).toList();
            checks.add(new EntryCheck(i, List.copyOf(problems), error, reached));
        }
        return checks;
    }

    /**
     * One entry per dependency added implicitly, naming every tool that required it, so a
     * dependency shared by several tools is reported once. Only a dependency this build sets up
     * ({@code effective}, a reconfigure of an ancestor's included) is reported: not one that did
     * not resolve (unknown or feature-gated: already warned about) or that an ancestor template
     * installed as is. Packages the build installs anyway do not matter: the tool is still added
     * and its setup still runs. The entry names only the dependents this build sets up, unless
     * none is (then all of them, so it still says why).
     */
    private static List<AutoAdded> autoAdded(Map<String, LinkedHashSet<String>> autoAdded,
                                             List<ResolvedTool> effective) {
        var names = new HashSet<String>();
        for (var tool : effective) names.add(tool.name());
        var result = new ArrayList<AutoAdded>();
        autoAdded.forEach((dep, dependents) -> {
            if (!names.contains(dep)) return;
            var setUp = dependents.stream().filter(names::contains).toList();
            result.add(new AutoAdded(dep, setUp.isEmpty() ? List.copyOf(dependents) : setUp));
        });
        return List.copyOf(result);
    }

    /**
     * What resolving a template's tools skipped or overrode, as the build warns about it in
     * {@code message}: {@code tool} is the tool it is about, and {@code requiredBy} the tool whose
     * {@code requires} reached it, or null for one the template lists.
     */
    record Problem(Kind kind, String tool, String requiredBy, String message) {
        enum Kind { UNKNOWN, FEATURE_GATED, CYCLE, OVERRIDDEN }
    }

    /**
     * {@code problem}, an unknown tool, as one line naming the template and, for a tool reached
     * through {@code requires}, the tool that requires it.
     */
    static String unknownTool(String template, Problem problem) {
        var tool = "'" + OutputFormat.oneLine(problem.tool()) + "'";
        var how = problem.requiredBy() == null ? "lists " + tool
                : "uses '" + OutputFormat.oneLine(problem.requiredBy()) + "', whose requires names " + tool;
        return "template '" + OutputFormat.oneLine(String.valueOf(template)) + "' " + how + ", a tool isx does not know.";
    }

    /**
     * A tool that cannot be installed on the build's architecture, as one line naming the
     * template, the {@code tools:} entry that reached it when that is another tool, and
     * {@code reason}, the tool's own {@link ToolSetup#unsupportedOn} phrase.
     */
    static String unsupportedTool(String template, String entry, String tool, String reason) {
        var how = entry.equals(tool) ? "lists '" + OutputFormat.oneLine(tool) + "'"
                : "uses '" + OutputFormat.oneLine(entry) + "', which requires '" + OutputFormat.oneLine(tool) + "'";
        return "template '" + OutputFormat.oneLine(String.valueOf(template)) + "' " + how + ", which "
                + OutputFormat.oneLine(reason) + ".";
    }

    /** {@code " in template '<name>'"}, or nothing for an unnamed template. */
    private static String in(ImageDef imageDef) {
        var template = java.util.Objects.toString(imageDef.getName(), "");
        return template.isEmpty() ? "" : " in template '" + OutputFormat.oneLine(template) + "'";
    }

    /**
     * {@code in} names the template being resolved in each message: {@link Warnings#warn} says a
     * message once, so without the name a second template's unknown tool would go unreported in a
     * build of several. {@code report} receives each problem, or is null for a quiet resolution.
     * {@code autoAdded} collects each implicitly added dependency with the tools that required it.
     */
    private static java.util.function.Supplier<SpawnConfig> lazyConfig() {
        var holder = new SpawnConfig[1];
        return () -> {
            if (holder[0] == null) holder[0] = SpawnConfig.load();
            return holder[0];
        };
    }

    private static void resolveWithDeps(String name, Map<String, String> params,
                                  LinkedHashMap<String, ResolvedTool> resolved,
                                  LinkedHashSet<String> visiting, Set<String> explicit,
                                  Set<String> explicitlyResolved, boolean isExplicit,
                                  ToolDefLoader toolDefLoader, Iterable<ToolSetup> cdiTools, String in,
                                  java.util.function.Consumer<Problem> report,
                                  Map<String, LinkedHashSet<String>> autoAdded,
                                  java.util.function.Supplier<SpawnConfig> configLoader) {
        var quiet = report == null;
        var requiredBy = visiting.isEmpty() ? null : visiting.getLast();
        if (!visiting.add(name)) {
            if (!quiet) {
                report.accept(new Problem(Problem.Kind.CYCLE, name, requiredBy, "Dependency cycle detected: " +
                        String.join(" -> ", visiting) + " -> " + name + in + ", skipping."));
            }
            return;
        }
        var tool = findTool(name, toolDefLoader, cdiTools, configLoader);
        if (tool == null) {
            if (!quiet) {
                var ungated = findToolUngated(name, toolDefLoader, cdiTools);
                if (ungated != null) {
                    report.accept(new Problem(Problem.Kind.FEATURE_GATED, name, requiredBy, "Tool '" + name + "'" + in
                            + " requires feature '" + ungated.feature()
                            + "' — add it to the features list in config.yaml to enable."));
                } else {
                    report.accept(new Problem(Problem.Kind.UNKNOWN, name, requiredBy,
                            "Unknown tool '" + name + "'" + in + ", skipping."));
                }
            }
            visiting.remove(name);
            return;
        }

        // Resolve parameters and validate
        Map<String, String> resolvedParams = params != null ? params : Map.of();
        var parameterDefs = tool.parameters();
        if (!parameterDefs.isEmpty()) {
            var validation = dev.incusspawn.tool.ParameterResolver.resolve(
                parameterDefs, resolvedParams, tool::parameterErrorHint);
            if (validation.hasErrors()) {
                throw new IllegalArgumentException(
                    "Error in tool '" + name + "' parameters:\n" +
                    String.join("\n", validation.errors().stream().map(e -> "  " + e).toList())
                );
            }
            resolvedParams = validation.resolvedValues();
        } else if (!resolvedParams.isEmpty()) {
            throw new IllegalArgumentException(
                "Tool '" + name + "' does not accept parameters, but received: " + resolvedParams.keySet()
            );
        }

        var implied = !isExplicit && (params == null || params.isEmpty());

        // Check if tool already resolved - if parameters differ, explicit config wins over transitive deps
        if (resolved.containsKey(name)) {
            var existing = resolved.get(name);
            if (existing.parameters().equals(resolvedParams)) {
                if ((existing.implied() && !implied) || (isExplicit && !existing.explicit())) {
                    // Now also asked for with parameters, or listed: no longer only implied, or now explicit
                    resolved.put(name, new ResolvedTool(name, tool, resolvedParams, false, false,
                            isExplicit || existing.explicit()));
                }
                if (isExplicit) {
                    explicitlyResolved.add(name);
                }
            } else {
                if (!isExplicit && explicit.contains(name)) {
                    // Transitive dep for a tool the user explicitly configured — skip
                    if (!quiet && params != null && !params.isEmpty()) {
                        report.accept(new Problem(Problem.Kind.OVERRIDDEN, name, requiredBy, "Tool '" + name + "'" + in +
                            " is explicitly configured, overriding parameters from a transitive dependency."));
                    }
                } else if (isExplicit && !explicitlyResolved.contains(name)) {
                    // Explicit config replaces a prior transitive-dep resolution
                    if (!quiet) {
                        var defaultOnly = dev.incusspawn.tool.ParameterResolver.resolve(
                            parameterDefs, Map.of());
                        if (defaultOnly.hasErrors() ||
                                !defaultOnly.resolvedValues().equals(existing.parameters())) {
                            report.accept(new Problem(Problem.Kind.OVERRIDDEN, name, requiredBy, "Tool '" + name + "'" + in +
                                " is explicitly configured, overriding parameters from a transitive dependency."));
                        }
                    }
                    resolved.put(name, new ResolvedTool(name, tool, resolvedParams, false, false, true));
                    explicitlyResolved.add(name);
                } else if (implied) {
                    // Only asks for the tool to be installed, which the earlier entry does
                } else if (existing.implied()) {
                    // A requires entry with parameters satisfies an earlier one without
                    resolved.put(name, new ResolvedTool(name, tool, resolvedParams));
                } else {
                    throw new IllegalArgumentException(
                        "Tool '" + name + "' specified multiple times with different parameters:\n" +
                        "  First:  " + existing.parameters() + "\n" +
                        "  Second: " + resolvedParams
                    );
                }
            }
            visiting.remove(name);
            return;
        }

        // Recursively resolve dependencies with their parameters
        if (tool instanceof dev.incusspawn.tool.YamlToolSetup yts) {
            for (var depRef : yts.toolDef().getRequires()) {
                if (!explicit.contains(depRef.getName()) && !visiting.contains(depRef.getName())) {
                    autoAdded.computeIfAbsent(depRef.getName(), k -> new LinkedHashSet<>()).add(name);
                }
                resolveWithDeps(depRef.getName(), depRef.getParams(), resolved, visiting, explicit, explicitlyResolved, false, toolDefLoader, cdiTools, in, report, autoAdded, configLoader);
            }
        } else {
            for (var dep : tool.requires()) {
                if (!explicit.contains(dep) && !visiting.contains(dep)) {
                    autoAdded.computeIfAbsent(dep, k -> new LinkedHashSet<>()).add(name);
                }
                resolveWithDeps(dep, Map.of(), resolved, visiting, explicit, explicitlyResolved, false, toolDefLoader, cdiTools, in, report, autoAdded, configLoader);
            }
        }

        resolved.put(name, new ResolvedTool(name, tool, resolvedParams, false, implied, isExplicit));
        if (isExplicit) {
            explicitlyResolved.add(name);
        }
        visiting.remove(name);
    }

    private static ToolSetup findTool(String name, ToolDefLoader toolDefLoader, Iterable<ToolSetup> cdiTools,
                                      java.util.function.Supplier<SpawnConfig> configLoader) {
        var tool = toolDefLoader.find(name);
        if (tool != null) return isFeatureGated(tool, configLoader) ? null : tool;
        for (var t : cdiTools) {
            if (t.name().equals(name)) return isFeatureGated(t, configLoader) ? null : t;
        }
        return null;
    }

    private static boolean isFeatureGated(ToolSetup tool, java.util.function.Supplier<SpawnConfig> configLoader) {
        var feature = tool.feature();
        return feature != null && !configLoader.get().isFeatureEnabled(feature);
    }

    static boolean isFeatureGated(ToolSetup tool) {
        var feature = tool.feature();
        return feature != null && !SpawnConfig.load().isFeatureEnabled(feature);
    }

    public static boolean isFeatureGated(ToolSetup tool, SpawnConfig config) {
        var feature = tool.feature();
        return feature != null && !config.isFeatureEnabled(feature);
    }

    private static ToolSetup findToolUngated(String name, ToolDefLoader toolDefLoader, Iterable<ToolSetup> cdiTools) {
        var tool = toolDefLoader.find(name);
        if (tool != null && tool.feature() != null) return tool;
        for (var t : cdiTools) {
            if (t.name().equals(name) && t.feature() != null) return t;
        }
        return null;
    }

    /**
     * The tool fingerprints {@code imageDef}'s stamp folds in: only its own tools, not its
     * ancestors', computed as the TUI and {@code isx templates} compute them (#1142). Tool
     * parameters that no longer validate are thrown, as the build would.
     */
    static Map<String, String> computeToolFingerprints(ImageDef imageDef, ToolDefLoader toolDefLoader) {
        resolveTools(imageDef, toolDefLoader, true);
        return TemplateStaleness.toolFingerprints(List.of(imageDef), toolDefLoader);
    }

    /**
     * Walking a chain nearest first, whether {@code farther}'s entry for a tool replaces the
     * {@code nearer} one kept so far: the nearest explicit entry wins, else the nearest requires
     * entry with parameters, else the farthest implied one (#1909).
     */
    private static boolean fartherWins(ResolvedTool nearer, ResolvedTool farther) {
        return nearer == null || nearer.implied() || (!nearer.explicit() && farther.explicit());
    }

    /**
     * The memory the tools of {@code imageDef}'s whole chain are expected to need, or null when
     * none declares any (#2355). Each tool counts once, with the parameters of the nearest layer
     * that sets it up, by the rule {@link #collectEffectiveTools} applies to ancestors; resolved
     * quietly, since the build's own resolution reports what is wrong.
     */
    static dev.incusspawn.tool.MemoryNeed memoryNeed(ImageDef imageDef, Map<String, ImageDef> defs,
                                                    ToolDefLoader toolDefLoader, Iterable<ToolSetup> cdiTools) {
        var chain = new ArrayList<ImageDef>();
        chain.add(imageDef);
        chain.addAll(ImageDef.ancestors(imageDef, defs));
        var installed = new Installed();
        for (var layer : chain) {
            installed.add(layer, resolveTools(layer, toolDefLoader, cdiTools, true));
        }
        return dev.incusspawn.tool.MemoryNeed.of(installed.tools().values().stream()
                .map(t -> new dev.incusspawn.tool.MemoryNeed.Declared(t.name(), t.setup().resources(), t.parameters()))
                .toList(), Warnings::warn);
    }

    /**
     * What a chain of templates leaves installed of each tool, fed one layer at a time, nearest
     * first: the entry {@link #fartherWins} picks and, when that is an explicit entry, each
     * parameter a child cannot change that neither it nor an explicit entry between wrote, folded
     * in from the farther entries, so it holds the farthest installation's value (#2829). A child setting
     * the heap of a grandparent's {@code idea-backend} with {@code index-mcp: true} so keeps the
     * plugin, however many layers list the tool between them. A reconfigurable parameter an entry
     * leaves out stays at its default: a layer's entry decides those alone. The build's
     * resolution and the build source it records both fold through this, so they cannot disagree.
     */
    static final class Installed {
        private final Map<String, ResolvedTool> tools = new LinkedHashMap<>();
        private final Map<String, String> templates = new LinkedHashMap<>();
        /** The parameters the explicit entries folded so far wrote, per tool. */
        private final Map<String, Set<String>> written = new HashMap<>();

        /** {@code layer}'s resolved tools, the layer farther than every one added before. */
        void add(ImageDef layer, List<ResolvedTool> resolved) {
            for (var tool : resolved) add(layer, tool);
        }

        private void add(ImageDef layer, ResolvedTool farther) {
            var name = farther.name();
            var nearer = tools.get(name);
            if (fartherWins(nearer, farther)) {
                tools.put(name, farther);
                templates.put(name, layer.getName());
                if (farther.explicit()) written.put(name, new HashSet<>(entryParameters(layer, name)));
            } else if (nearer.explicit()) {
                // What a child cannot change and no nearer explicit entry wrote is the farther installation's
                var keys = written.get(name);
                tools.put(name, keepingFixed(nearer, keys, farther.parameters()));
                keys.addAll(entryParameters(layer, name));
            }
        }

        /** Each tool as the chain leaves it, nearest layer's first. */
        Map<String, ResolvedTool> tools() {
            return tools;
        }

        /** The template whose entry for {@code tool} decides it. */
        String template(String tool) {
            return templates.get(tool);
        }
    }

    /** The parameters {@code layer}'s own {@code tools:} entry for {@code tool} writes. */
    static Set<String> entryParameters(ImageDef layer, String tool) {
        return layer.getTools().stream().filter(ref -> ref.getName().equals(tool)).findFirst()
                .map(ToolDef.ToolRef::getParams).map(Map::keySet).orElse(Set.of());
    }

    /**
     * {@code tool} with each parameter not in {@code written} that a child cannot change taken
     * from {@code farther}, the installation it lies over.
     */
    private static ResolvedTool keepingFixed(ResolvedTool tool, Set<String> written, Map<String, String> farther) {
        var defs = tool.setup().parameters();
        var parameters = new LinkedHashMap<>(tool.parameters());
        farther.forEach((key, value) -> {
            var def = defs.get(key);
            if (!written.contains(key) && def != null && !def.isReconfigurable()) parameters.put(key, value);
        });
        if (parameters.equals(tool.parameters())) return tool;
        return new ResolvedTool(tool.name(), tool.setup(), java.util.Collections.unmodifiableMap(parameters),
                tool.reconfigureOnly(), tool.implied(), tool.explicit());
    }

    /**
     * Resolve tools for this image, removing any already installed by ancestor images.
     * If an ancestor declares the same tool with different parameters, only reconfigurable ones
     * may differ: the tool is then set up again to reconfigure it, and any other difference is an
     * error (the parent's setup already ran and can't be undone). Only an explicit entry of this
     * image reconfigures: a {@code requires} entry with parameters loses to an ancestor's explicit
     * entry, with a warning (#1909). A tool this image only implies,
     * through {@code requires} without parameters, keeps the ancestor's parameters.
     * Returns both the effective tools to install and the resolved ancestor tools.
     */
    static ToolResolution collectEffectiveTools(ImageDef imageDef, Map<String, ImageDef> defs,
                                                 ToolDefLoader toolDefLoader,
                                                 Iterable<ToolSetup> cdiTools) {
        var autoAdded = new LinkedHashMap<String, LinkedHashSet<String>>();
        var tools = resolveTools(imageDef, toolDefLoader, cdiTools, false, autoAdded);

        // Nearest first. A layer that only implies a tool kept whatever a farther one installed, so
        // the installed parameters are the nearest explicit entry's, else the nearest requires
        // entry with parameters, else the farthest implied one (#1909).
        var installed = new Installed();
        for (var ancestor : ImageDef.ancestors(imageDef, defs)) {
            installed.add(ancestor, resolveTools(ancestor, toolDefLoader, cdiTools, true));
        }
        var ancestorToolsMap = installed.tools();

        var ancestorTools = new ArrayList<>(ancestorToolsMap.values());
        if (tools.isEmpty()) {
            return new ToolResolution(tools, ancestorTools, List.of());
        }

        var effective = new ArrayList<ResolvedTool>();
        for (var listed : tools) {
            var ancestorTool = ancestorToolsMap.get(listed.name());
            var tool = ancestorTool == null || !listed.explicit() ? listed
                    : keepingFixed(listed, entryParameters(imageDef, listed.name()), ancestorTool.parameters());
            if (ancestorTool == null) {
                effective.add(tool);
            } else if (!tool.implied() && !tool.explicit() && ancestorTool.explicit()
                    && !ancestorTool.parameters().equals(tool.parameters())) {
                Warnings.warn("The tool " + tool.name() + " keeps the parameters "
                        + OutputFormat.oneLine(String.valueOf(ancestorTool.parameters())) + " that template "
                        + OutputFormat.oneLine(installed.template(tool.name()))
                        + " set up, not the " + OutputFormat.oneLine(String.valueOf(tool.parameters()))
                        + " a requires entry asks for. To change them, list " + tool.name()
                        + " in this template's tools.");
            } else if (!tool.implied() && !ancestorTool.parameters().equals(tool.parameters())) {
                // An implied tool is only required to be installed, and an ancestor installed it: keep its parameters
                var paramDefs = tool.setup().parameters();
                var allReconfigurable = true;
                for (var key : tool.parameters().keySet()) {
                    var ancestorValue = ancestorTool.parameters().get(key);
                    var childValue = tool.parameters().get(key);
                    if (!java.util.Objects.equals(ancestorValue, childValue)) {
                        var def = paramDefs.get(key);
                        if (def == null || !def.isReconfigurable()) {
                            allReconfigurable = false;
                            break;
                        }
                    }
                }
                if (allReconfigurable) {
                    for (var key : ancestorTool.parameters().keySet()) {
                        if (!tool.parameters().containsKey(key)) {
                            var def = paramDefs.get(key);
                            if (def == null || !def.isReconfigurable()) {
                                allReconfigurable = false;
                                break;
                            }
                        }
                    }
                }
                if (allReconfigurable) {
                    effective.add(new ResolvedTool(tool.name(), tool.setup(), tool.parameters(), true));
                } else {
                    var ancestorTemplateName = installed.template(tool.name());
                    throw new IllegalArgumentException(
                        "Tool '" + tool.name() + "' is already installed by ancestor template '" +
                        ancestorTemplateName + "' with different parameters:\n" +
                        "  Ancestor: " + ancestorTool.parameters() + "\n" +
                        "  Current:  " + tool.parameters()
                    );
                }
            }
        }
        return new ToolResolution(effective, ancestorTools, autoAdded(autoAdded, effective));
    }
}
