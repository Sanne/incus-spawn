package dev.incusspawn.command;

import dev.incusspawn.util.TerminalText;
import dev.incusspawn.Warnings;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.tool.ChainParameters;
import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.tool.YamlToolSetup;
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
     * and {@code installedBy}: the ancestor template that installed each tool this build only
     * reconfigures. The Tools group reads both into each tool's line ({@link #line}, #1935).
     * Resolution itself prints nothing.
     */
    record ToolResolution(
        List<ResolvedTool> effective,
        List<ResolvedTool> ancestors,
        List<AutoAdded> autoAdded,
        Map<String, String> installedBy
    ) {
        /** Nothing auto-added: for tests. */
        ToolResolution(List<ResolvedTool> effective, List<ResolvedTool> ancestors) {
            this(effective, ancestors, List.of());
        }

        /** No ancestor named: for tests. */
        ToolResolution(List<ResolvedTool> effective, List<ResolvedTool> ancestors, List<AutoAdded> autoAdded) {
            this(effective, ancestors, autoAdded, Map.of());
        }

        /**
         * The line the Tools group shows for {@code tool}, which names it as a tool and says why it
         * is there when the template does not list it: "Installing the sshd tool, which the herdr
         * and orca tools require", or "Configuring the claude tool (installed by tpl-base)".
         */
        TerminalText line(ResolvedTool tool) {
            var name = TerminalText.line(tool.name());
            var template = tool.reconfigureOnly() ? installedBy.get(tool.name()) : null;
            var done = !tool.reconfigureOnly() ? TerminalText.format("Installing the %s tool", name)
                    : template == null ? TerminalText.format("Configuring the %s tool", name)
                    : TerminalText.format("Configuring the %s tool (installed by %s)", name, TerminalText.line(template));
            for (var added : autoAdded) {
                if (added.tool().equals(tool.name())) {
                    return TerminalText.format("%s, %s", done, TerminalText.line(added.reason()));
                }
            }
            return done;
        }
    }

    /** A tool added implicitly, with the tools that require it, in resolution order. */
    record AutoAdded(String tool, List<String> requiredBy) {
        /** "which the herdr and orca tools require": why the build sets up a tool its template does not list. */
        String reason() {
            var n = requiredBy.size();
            var dependents = n == 1 ? requiredBy.getFirst()
                    : String.join(", ", requiredBy.subList(0, n - 1)) + " and " + requiredBy.getLast();
            return "which the " + dependents + (n == 1 ? " tool requires" : " tools require");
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
        var configLoader = lazyConfig();
        var explicit = LayerWrites.of(imageDef, toolDefLoader, cdiTools, configLoader);
        var resolved = new LinkedHashMap<String, ResolvedTool>();
        var explicitlyResolved = new HashSet<String>();

        for (var toolRef : imageDef.getTools()) {
            resolveWithDeps(toolRef.getName(), toolRef.getParams(), resolved,
                new LinkedHashSet<>(), explicit, explicitlyResolved, true,
                toolDefLoader, cdiTools, in(imageDef), quiet ? null : problem -> Warnings.warn(TerminalText.lines(problem.message())),
                autoAdded, configLoader);
        }
        return new ArrayList<>(resolved.values());
    }

    /**
     * What resolving one {@code tools:} entry met, at index {@code entry}: the problems a build
     * warns about, {@code error} when a build would stop on it (parameters that do not validate),
     * and the tools it reached that no earlier entry had, itself and what it requires.
     */
    public record EntryCheck(int entry, List<Problem> problems, String error, List<ToolSetup> reached) {}

    /**
     * Each of {@code imageDef}'s own {@code tools:} entries resolved as a build resolves them, for
     * {@code isx templates validate} and {@code isx workshop}: what a build would only warn about,
     * or stop on, is reported per entry instead, and an entry that stops resolution does not stop
     * the next.
     */
    public static List<EntryCheck> checkEntries(ImageDef imageDef, ToolDefLoader toolDefLoader,
                                                Iterable<ToolSetup> cdiTools) {
        return checkEntries(imageDef, toolDefLoader, cdiTools, lazyConfig());
    }

    /** {@link #checkEntries(ImageDef, ToolDefLoader, Iterable)} using an already-loaded {@code config}. */
    public static List<EntryCheck> checkEntries(ImageDef imageDef, ToolDefLoader toolDefLoader,
                                                Iterable<ToolSetup> cdiTools, SpawnConfig config) {
        return checkEntries(imageDef, toolDefLoader, cdiTools, () -> config);
    }

    private static List<EntryCheck> checkEntries(ImageDef imageDef, ToolDefLoader toolDefLoader,
                                                 Iterable<ToolSetup> cdiTools,
                                                 java.util.function.Supplier<SpawnConfig> configLoader) {
        var explicit = LayerWrites.of(imageDef, toolDefLoader, cdiTools, configLoader);
        var resolved = new LinkedHashMap<String, ResolvedTool>();
        var explicitlyResolved = new HashSet<String>();
        var checks = new ArrayList<EntryCheck>();
        var tools = imageDef.getTools();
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
    public record Problem(Kind kind, String tool, String requiredBy, String message) {
        public enum Kind { UNKNOWN, FEATURE_GATED, CYCLE, OVERRIDDEN }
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

    /**
     * Each pair of tools that {@code template}'s chain installs together although one of them lists
     * the other under {@code conflicts}, as one line naming the template, both tools and the
     * ancestor that lists one when it is not {@code template} itself. A layer whose tools do not
     * resolve is left out: the build refuses it for that reason, and says so.
     */
    static List<String> conflictingTools(ImageDef template, Map<String, ImageDef> defs,
                                         ToolDefLoader toolDefLoader, Iterable<ToolSetup> cdiTools) {
        var from = new LinkedHashMap<String, String>();
        var setups = new LinkedHashMap<String, ToolSetup>();
        for (var layer : ImageDef.chain(template, defs)) {
            List<ResolvedTool> tools;
            try {
                tools = resolveTools(layer, toolDefLoader, cdiTools, true);
            } catch (IllegalArgumentException e) {
                continue;
            }
            for (var tool : tools) {
                from.putIfAbsent(tool.name(), layer.getName());
                setups.putIfAbsent(tool.name(), tool.setup());
            }
        }
        var lines = new ArrayList<String>();
        var reported = new HashSet<Set<String>>();
        for (var entry : setups.entrySet()) {
            var name = entry.getKey();
            for (var other : entry.getValue().conflicts()) {
                if (!setups.containsKey(other) || other.equals(name) || !reported.add(Set.of(name, other))) continue;
                lines.add("template '" + OutputFormat.oneLine(String.valueOf(template.getName())) + "' installs both "
                        + toolFrom(name, from.get(name), template) + " and " + toolFrom(other, from.get(other), template)
                        + ", which cannot share an image: '" + OutputFormat.oneLine(name) + "' lists '"
                        + OutputFormat.oneLine(other) + "' under 'conflicts'.");
            }
        }
        return lines;
    }

    /** {@code 'podman'}, or {@code 'podman' (from 'tpl-dev')} for a tool an ancestor installs. */
    private static String toolFrom(String tool, String layer, ImageDef template) {
        var named = "'" + OutputFormat.oneLine(tool) + "'";
        return java.util.Objects.equals(layer, template.getName()) ? named
                : named + " (from '" + OutputFormat.oneLine(String.valueOf(layer)) + "')";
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

    /**
     * What one layer's entries write, per tool: its own {@code tools:} entries' parameters
     * ({@code listed}, a key for every tool it lists) and what the {@code requires} entries they
     * reach write ({@code required}), so an entry is reported as overriding another only for a
     * parameter both write with different values (#2934).
     */
    record LayerWrites(Map<String, Map<String, String>> listed, Map<String, Map<String, String>> required) {
        static LayerWrites of(ImageDef layer, ToolDefLoader toolDefLoader, Iterable<ToolSetup> cdiTools,
                              java.util.function.Supplier<SpawnConfig> configLoader) {
            var listed = new LinkedHashMap<String, Map<String, String>>();
            for (var ref : layer.getTools()) listed.putIfAbsent(ref.getName(), ref.getParams());
            return new LayerWrites(listed, ChainParameters.requiredWrites(layer.getTools(),
                    name -> findTool(name, toolDefLoader, cdiTools, configLoader)));
        }
    }

    /** Whether {@code decider} writes a parameter {@code other} also writes, with another value. */
    private static boolean overrides(Map<String, String> decider, Map<String, String> other) {
        if (decider == null) return false;
        return other.entrySet().stream().anyMatch(e -> decider.containsKey(e.getKey())
                && !java.util.Objects.equals(decider.get(e.getKey()), e.getValue()));
    }

    private static void resolveWithDeps(String name, Map<String, String> params,
                                  LinkedHashMap<String, ResolvedTool> resolved,
                                  LinkedHashSet<String> visiting, LayerWrites explicit,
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
                if (!isExplicit && explicit.listed().containsKey(name)) {
                    // Transitive dep for a tool the user explicitly configured: the entry decides what it writes
                    if (!quiet && params != null && overrides(explicit.listed().get(name), params)) {
                        report.accept(new Problem(Problem.Kind.OVERRIDDEN, name, requiredBy, "Tool '" + name + "'" + in +
                            " is explicitly configured, overriding parameters from a transitive dependency."));
                    }
                } else if (isExplicit && !explicitlyResolved.contains(name)) {
                    // Explicit config replaces a prior transitive-dep resolution
                    if (!quiet) {
                        if (overrides(params != null ? params : Map.of(), explicit.required().getOrDefault(name, Map.of()))) {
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
                } else if (!isExplicit && !overrides(params, explicit.required().getOrDefault(name, Map.of()))) {
                    // Requires entries that write different parameters: each decides its own (#2934)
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
        if (tool instanceof YamlToolSetup yts) {
            for (var depRef : yts.toolDef().getRequires()) {
                if (!explicit.listed().containsKey(depRef.getName()) && !visiting.contains(depRef.getName())) {
                    autoAdded.computeIfAbsent(depRef.getName(), k -> new LinkedHashSet<>()).add(name);
                }
                resolveWithDeps(depRef.getName(), depRef.getParams(), resolved, visiting, explicit, explicitlyResolved, false, toolDefLoader, cdiTools, in, report, autoAdded, configLoader);
            }
        } else {
            for (var dep : tool.requires()) {
                if (!explicit.listed().containsKey(dep) && !visiting.contains(dep)) {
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
     * The memory the tools of {@code imageDef}'s whole chain are expected to need, or null when
     * none declares any (#2355). Each tool counts once, with the parameters the chain gives it,
     * folded as {@link #collectEffectiveTools} folds them; resolved quietly, since the build's own
     * resolution reports what is wrong.
     */
    static dev.incusspawn.tool.MemoryNeed memoryNeed(ImageDef imageDef, Map<String, ImageDef> defs,
                                                    ToolDefLoader toolDefLoader, Iterable<ToolSetup> cdiTools) {
        var chain = new ArrayList<ImageDef>();
        chain.add(imageDef);
        chain.addAll(ImageDef.ancestors(imageDef, defs));
        var installed = new Installed(finder(toolDefLoader, cdiTools));
        for (var layer : chain) {
            installed.add(layer, resolveTools(layer, toolDefLoader, cdiTools, true));
        }
        return dev.incusspawn.tool.MemoryNeed.of(installed.tools().values().stream()
                .map(t -> new dev.incusspawn.tool.MemoryNeed.Declared(t.name(), t.setup().resources(), t.parameters()))
                .toList(), skipped -> Warnings.warn(TerminalText.lines(skipped)));
    }

    /**
     * What a chain of templates leaves installed of each tool, fed one layer at a time, nearest
     * first, each tool with the parameters {@link ChainParameters} chooses from every layer's
     * entries: each parameter the nearest explicit entry that writes it, else the nearest
     * {@code requires} entry that writes it, else its default (#2934). A child setting the heap of
     * a grandparent's {@code idea-backend} with {@code index-mcp: true} so keeps the plugin, and
     * one setting Claude's effort keeps the model a parent chose. The build's resolution, the build
     * source it records and the memory need all fold through this, so they cannot disagree.
     */
    static final class Installed {
        private final java.util.function.Function<String, ToolSetup> find;
        private final Map<String, ResolvedTool> tools = new LinkedHashMap<>();
        private final Map<String, String> templates = new LinkedHashMap<>();
        /** The farthest template that sets each tool up: the one that installed it. */
        private final Map<String, String> installers = new HashMap<>();
        private final Map<String, List<ChainParameters.Writes>> writes = new HashMap<>();

        /** {@code find} finds a tool as the build does, for the {@code requires} entries each layer's tools reach. */
        Installed(java.util.function.Function<String, ToolSetup> find) {
            this.find = find;
        }

        /** {@code layer}'s resolved tools, the layer farther than every one added before. */
        void add(ImageDef layer, List<ResolvedTool> resolved) {
            var required = ChainParameters.requiredWrites(layer.getTools(), find);
            for (var tool : resolved) {
                var name = tool.name();
                writes.computeIfAbsent(name, k -> new ArrayList<>()).add(new ChainParameters.Writes(
                        ChainParameters.listed(layer, name), required.getOrDefault(name, Map.of())));
                var nearer = tools.get(name);
                templates.putIfAbsent(name, layer.getName());
                installers.put(name, layer.getName());
                tools.put(name, new ResolvedTool(name, nearer == null ? tool.setup() : nearer.setup(), null, false,
                        (nearer == null || nearer.implied()) && tool.implied(),
                        (nearer != null && nearer.explicit()) || tool.explicit()));
            }
        }

        /** Each tool as the chain leaves it, nearest layer's first. */
        Map<String, ResolvedTool> tools() {
            var out = new LinkedHashMap<String, ResolvedTool>();
            tools.forEach((name, tool) -> out.put(name, new ResolvedTool(name, tool.setup(),
                    parameters(name), false, tool.implied(), tool.explicit())));
            return out;
        }

        /** The parameters the chain gives {@code tool}, defaults applied. */
        Map<String, String> parameters(String tool) {
            var setup = tools.get(tool).setup();
            return resolved(tool, setup, ChainParameters.chosen(writes.get(tool), setup));
        }

        /** What each layer added so far writes for {@code tool}, nearest first. */
        List<ChainParameters.Writes> writes(String tool) {
            return writes.getOrDefault(tool, List.of());
        }

        /** The nearest template that sets {@code tool} up. */
        String template(String tool) {
            return templates.get(tool);
        }

        /** The template that installed {@code tool}: the farthest that sets it up, before any reconfigured it. */
        String installer(String tool) {
            return installers.get(tool);
        }
    }

    /**
     * Warns when a {@code requires} entry of this template writes a value for {@code name} that an
     * ancestor's explicit entry decides otherwise (#1909); a requires entry losing to this
     * template's own entry is reported by its resolution.
     */
    private static void warnOverriddenRequires(String name, ToolSetup setup, ChainParameters.Writes own,
                                               Map<String, String> parameters, String template) {
        var asked = new LinkedHashMap<String, String>();
        var kept = new LinkedHashMap<String, String>();
        // What this template's own entry writes, the parameters it resets through followers included
        var listed = own.listed() == null ? Map.<String, String>of() : ChainParameters.withFollowers(own.listed(), setup);
        own.required().forEach((key, value) -> {
            if (listed.containsKey(key)) return;
            // A reset asks for the default, which a kept installed value can differ from too
            var def = setup.parameters().get(key);
            var asDefault = def == null || def.getDefault() == null ? null : resolvedValue(setup, key, def.getDefault());
            var wanted = value != null ? resolvedValue(setup, key, value) : asDefault;
            if (java.util.Objects.equals(wanted, parameters.get(key))) return;
            asked.put(key, value);
            kept.put(key, parameters.get(key));
        });
        if (asked.isEmpty()) return;
        // A child cannot change a fixed parameter at all, so only the template that set it up can
        var defs = setup.parameters();
        var fixed = asked.keySet().stream()
                .filter(key -> defs.get(key) != null && !defs.get(key).isReconfigurable()).toList();
        var changeable = asked.keySet().stream().filter(key -> !fixed.contains(key)).toList();
        var advice = changeable.isEmpty() ? ""
                : own.listed() == null ? "To change them, list " + name + " in this template's tools."
                : "To change them, set " + OutputFormat.oneLine(String.join(", ", changeable))
                        + " on its entry in this template's tools.";
        if (!fixed.isEmpty()) {
            advice += (advice.isEmpty() ? "" : " ") + "A child template cannot change "
                    + OutputFormat.oneLine(String.join(", ", fixed)) + ", so set it in the tools of template "
                    + OutputFormat.oneLine(template) + ".";
        }
        Warnings.warn(TerminalText.format("The tool %s keeps the parameters %s that template %s set up, not the %s a requires entry asks for. %s",
                TerminalText.line(name), TerminalText.line(kept), TerminalText.line(template), TerminalText.line(asked),
                TerminalText.lines(advice)));
    }

    /** {@code value} of {@code key} as {@link dev.incusspawn.tool.ParameterResolver} resolves it: a boolean lower-cased. */
    private static String resolvedValue(ToolSetup setup, String key, String value) {
        var def = setup.parameters().get(key);
        return def != null && "boolean".equals(def.getType()) ? value.toLowerCase(java.util.Locale.ROOT) : value;
    }

    /** {@code chosen} with {@code setup}'s defaults applied, failing as the build does on a value it does not take. */
    private static Map<String, String> resolved(String name, ToolSetup setup, Map<String, String> chosen) {
        var defs = setup.parameters();
        if (defs.isEmpty()) return Map.of();
        var validation = dev.incusspawn.tool.ParameterResolver.resolve(defs, chosen, setup::parameterErrorHint);
        if (validation.hasErrors()) {
            throw new IllegalArgumentException("Error in tool '" + name + "' parameters:\n"
                    + String.join("\n", validation.errors().stream().map(e -> "  " + e).toList()));
        }
        return java.util.Collections.unmodifiableMap(validation.resolvedValues());
    }

    /** Finds a tool as {@link #resolveTools} does: the loader's, else a Java tool, feature gates applied. */
    static java.util.function.Function<String, ToolSetup> finder(ToolDefLoader toolDefLoader, Iterable<ToolSetup> cdiTools) {
        var configLoader = lazyConfig();
        return name -> findTool(name, toolDefLoader, cdiTools, configLoader);
    }

    /**
     * Resolve tools for this image, removing any already installed by ancestor images. Each
     * tool's parameters are the whole chain's, folded by {@link Installed}: an entry changes only
     * what it writes (#2934). When they differ from what the ancestors installed, only
     * reconfigurable ones may: the tool is then set up again to reconfigure it, and any other
     * difference is an error (the parent's setup already ran and can't be undone). A
     * {@code requires} entry's value loses to an explicit entry's, an ancestor's included, with a
     * warning (#1909). Returns both the effective tools to install and the resolved ancestor tools.
     */
    static ToolResolution collectEffectiveTools(ImageDef imageDef, Map<String, ImageDef> defs,
                                                 ToolDefLoader toolDefLoader,
                                                 Iterable<ToolSetup> cdiTools) {
        var autoAdded = new LinkedHashMap<String, LinkedHashSet<String>>();
        var tools = resolveTools(imageDef, toolDefLoader, cdiTools, false, autoAdded);
        var find = finder(toolDefLoader, cdiTools);

        var installed = new Installed(find);
        for (var ancestor : ImageDef.ancestors(imageDef, defs)) {
            installed.add(ancestor, resolveTools(ancestor, toolDefLoader, cdiTools, true));
        }
        var ancestorToolsMap = installed.tools();

        var ancestorTools = new ArrayList<>(ancestorToolsMap.values());
        if (tools.isEmpty()) {
            return new ToolResolution(tools, ancestorTools, List.of());
        }

        var required = ChainParameters.requiredWrites(imageDef.getTools(), find);
        var effective = new ArrayList<ResolvedTool>();
        var installedBy = new LinkedHashMap<String, String>();
        for (var listed : tools) {
            var name = listed.name();
            var own = new ChainParameters.Writes(ChainParameters.listed(imageDef, name), required.getOrDefault(name, Map.of()));
            var chain = new ArrayList<ChainParameters.Writes>();
            chain.add(own);
            chain.addAll(installed.writes(name));
            var parameters = resolved(name, listed.setup(), ChainParameters.chosen(chain, listed.setup()));
            var ancestorTool = ancestorToolsMap.get(name);
            if (ancestorTool == null) {
                effective.add(new ResolvedTool(name, listed.setup(), parameters, false, listed.implied(), listed.explicit()));
                continue;
            }
            warnOverriddenRequires(name, listed.setup(), own, parameters, installed.template(name));
            if (ancestorTool.parameters().equals(parameters)) continue;
            var paramDefs = listed.setup().parameters();
            var keys = new LinkedHashSet<>(parameters.keySet());
            keys.addAll(ancestorTool.parameters().keySet());
            var allReconfigurable = keys.stream()
                    .filter(key -> !java.util.Objects.equals(ancestorTool.parameters().get(key), parameters.get(key)))
                    .allMatch(key -> paramDefs.get(key) != null && paramDefs.get(key).isReconfigurable());
            if (!allReconfigurable) {
                throw new IllegalArgumentException(
                    "Tool '" + name + "' is already installed by ancestor template '" +
                    installed.template(name) + "' with different parameters:\n" +
                    "  Ancestor: " + ancestorTool.parameters() + "\n" +
                    "  Current:  " + parameters
                );
            }
            effective.add(new ResolvedTool(name, listed.setup(), parameters, true, listed.implied(), listed.explicit()));
            installedBy.put(name, installed.installer(name));
        }
        return new ToolResolution(effective, ancestorTools, autoAdded(autoAdded, effective), installedBy);
    }
}
