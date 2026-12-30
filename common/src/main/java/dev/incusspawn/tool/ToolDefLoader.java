package dev.incusspawn.tool;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.lines;

import dev.incusspawn.Warnings;
import dev.incusspawn.config.HostResourceSetup;
import dev.incusspawn.config.LayeredDefinitions;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.config.YamlErrors;
import dev.incusspawn.util.OutputFormat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Loads YAML tool definitions from built-in resources, user-level, search-path and
 * project-local files.
 * <p>
 * Resolution order: built-in (classpath) → user ({@code ~/.config/incus-spawn/tools/})
 * → each search path's {@code tools/} → project-local ({@code .incus-spawn/tools/}). Later definitions with the
 * same name override earlier ones.
 * <p>
 * Overriding across layers is intentional and supported. Two files that declare
 * the same {@code name:} <em>within a single directory</em>, however, are always a
 * mistake; those are reported via {@link #conflicts()} so callers (e.g. {@code isx
 * build}) can refuse to build and insist the user disambiguate. See
 * {@link LayeredDefinitions} for the shared collision/override bookkeeping.
 * <p>
 * Problems reading a file are collected in {@link #warnings()} and reported through
 * {@link Warnings}, never printed: loaders are built deep inside code the TUI reaches (#872).
 */
public class ToolDefLoader {

    public static final String RESOURCE_DIR = "tools/";
    public static final List<String> BUILTIN_TOOLS = List.of(
            "agent-cli-tools.yaml",
            "atlassian-jira.yaml",
            "atlassian-mcp.yaml",
            "docker.yaml",
            "headroom.yaml",
            "herdr.yaml",
            "graalvm.yaml",
            "perf.yaml",
            "podman.yaml",
            "maven-3.yaml",
            "mvnd.yaml",
            "nested-isx.yaml",
            "orca.yaml",
            "rex.yaml",
            "sshd.yaml",
            "idea-backend.yaml",
            "jasolo.yaml",
            "vscode-remote.yaml",
            "starship.yaml",
            "tmux.yaml",
            "typesafe.yaml",
            "vnc.yaml",
            "zmx.yaml"
    );

    /**
     * Tools declared in Java rather than YAML: proxy entries, build steps, and actions are defined
     * programmatically. Resolved by {@code ToolDefLoader} as a fallback when no YAML tool matches.
     * None of them resolves host paths at construction time ({@link DownloadCache} is created lazily
     * only when a tool installs), so this list is safely initialized at native-image build time.
     */
    public static final List<ToolSetup> CDI_TOOLS = List.of(
            new ClaudeSetup(), new GhSetup(), new GhEnterpriseSetup(), new PiSetup(), new BobSetup(),
            new CodexSetup(), new CopilotSetup(), new GeminiSetup(), new OpencodeSetup(), new AntigravitySetup()
    );

    private record Builtins(Map<String, YamlToolSetup> setups, Map<String, String> filesByName) {}

    /**
     * Built-in YAML tool definitions and filename index, parsed once at class-init (image-build
     * time in native binaries) with their content fingerprints and account shapes precomputed. None
     * of these definitions depends on host paths, environment, or user configuration; user,
     * search-path and project-local layers still override them at runtime in {@link #load()}.
     */
    // Read in the image builder: a module that defers this class must include its resources (NativeImageInitializationTest).
    private static final Builtins BUILTINS = loadBuiltinIndex();
    private static final Map<String, YamlToolSetup> BUILTIN_SETUPS = BUILTINS.setups();
    private static final List<String> BUILTIN_TOOL_NAMES = List.copyOf(BUILTINS.filesByName().keySet());

    /**
     * The resource file the built-in YAML tool {@code name} is read from, under {@link #RESOURCE_DIR},
     * or null when no built-in YAML tool has that name.
     */
    public static String builtinToolFilename(String name) {
        return BUILTINS.filesByName().get(name);
    }

    /** The names of the built-in YAML tools, in the order of {@link #BUILTIN_TOOLS}. */
    public static List<String> builtinToolNames() {
        return BUILTIN_TOOL_NAMES;
    }

    /** The description of the built-in YAML tool {@code name}, or {@code ""} when it has none. */
    public static String builtinDescription(String name) {
        var setup = BUILTIN_SETUPS.get(name);
        if (setup == null) return "";
        var description = setup.description();
        return description == null ? "" : description;
    }

    /** Packages shipped with isx, never those of a file overriding the tool in a checkout. */
    public static List<String> builtinPackages(String name) {
        var setup = BUILTIN_SETUPS.get(name);
        if (setup == null) throw new IllegalArgumentException("Unknown built-in YAML tool: " + name);
        return List.copyOf(setup.packages());
    }

    private static Builtins loadBuiltinIndex() {
        var setups = new LinkedHashMap<String, YamlToolSetup>(BUILTIN_TOOLS.size() * 2);
        var filesByName = new LinkedHashMap<String, String>(BUILTIN_TOOLS.size() * 2);
        for (var filename : BUILTIN_TOOLS) {
            try (var is = ToolDefLoader.class.getClassLoader().getResourceAsStream(RESOURCE_DIR + filename)) {
                if (is == null) {
                    throw new IllegalStateException("Built-in tool resource missing: " + RESOURCE_DIR + filename);
                }
                var def = ToolDef.loadFromStream(is);
                if (def.getName() != null) {
                    // Precompute SHA-256 content fingerprint into the image heap as well.
                    def.contentFingerprint();
                    setups.put(def.getName(), new YamlToolSetup(def));
                    filesByName.putIfAbsent(def.getName(), filename);
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to load built-in tool " + filename, e);
            }
        }
        return new Builtins(Collections.unmodifiableMap(setups), Collections.unmodifiableMap(filesByName));
    }

    private static final Path PROJECT_TOOLS_DIR = Path.of(".incus-spawn/tools");

    /** The user's {@code tools/} directory, where {@code isx tools new} writes a tool. */
    public static Path userToolsDir() { return SpawnConfig.configDir().resolve("tools"); }

    /** A project's {@code .incus-spawn/tools/}, relative to the directory isx runs from. */
    public static Path projectToolsDir() { return PROJECT_TOOLS_DIR; }

    /** Whether a file in a tools directory is a tool definition this loader reads. */
    public static boolean isToolFile(Path path) {
        var name = path.getFileName().toString();
        return name.endsWith(".yaml") || name.endsWith(".yml");
    }
    private Path projectToolsDir = PROJECT_TOOLS_DIR;
    private List<String> searchPaths;

    /** {@link #readSnapshot()} once published: never a half-read set of definitions. */
    private volatile LayeredDefinitions<YamlToolSetup> published;
    private boolean reportWarnings = true;
    /** Files this loader never reads, absolute and normalized ({@link #withoutFiles}). */
    private Set<Path> skipped = Set.of();
    /** Definitions read last, over every directory ({@link #overlaid}). */
    private java.util.Map<String, Staged> staged = java.util.Map.of();
    /**
     * What the last load held before it read the project's {@code .incus-spawn/tools/}: the
     * trusted definition of each name, for {@link #trustedToolSetups}. Null when it read none.
     */
    private volatile Map<String, YamlToolSetup> beforeProject;
    // Stored definitions taken as fallbacks from a template a project's own definitions built.
    private final Set<String> projectFallbacks = java.util.Collections.synchronizedSet(new HashSet<>());
    private volatile List<String> warnings = List.of();
    private volatile List<LoadFailure> loadFailures = List.of();

    /**
     * A tool file the loader skipped: {@code name} is the one it declares, or null when it
     * declares none or does not parse; {@code reason} is the warning the loader gave.
     */
    public record LoadFailure(Path file, String name, String reason) {
        /** The name the file gives, else its file name without the extension, which is the convention. */
        public String likelyName() {
            if (name != null) return name;
            var fileName = file.getFileName().toString();
            return fileName.substring(0, fileName.lastIndexOf('.'));
        }
    }

    /** A loader that reads its search paths from {@code config.yaml} when it first loads. */
    public ToolDefLoader() {}

    /**
     * A loader over the search paths of a config the caller already read, so the tools it
     * serves come from that read and not from a second, later one (#890).
     */
    public ToolDefLoader(List<String> searchPaths) {
        this.searchPaths = searchPaths;
    }

    /** The {@code tools/} directory of each search path, in search order. */
    public static List<Path> searchPathToolDirs(List<String> searchPaths) {
        return searchPaths.stream()
                .map(searchPath -> Path.of(HostResourceSetup.expandHostTilde(searchPath)).resolve("tools"))
                .toList();
    }

    /**
     * The user's {@code tools/} directory, then the {@code tools/} directory of each search path:
     * every directory this loader reads, in load order, except a project's {@code .incus-spawn/tools/}.
     * {@code isx ask --with-templates} lists the same directories (#1173).
     */
    public static List<Path> userAndSearchPathToolDirs(List<String> searchPaths) {
        return Stream.concat(Stream.of(userToolsDir()), searchPathToolDirs(searchPaths).stream()).toList();
    }

    /**
     * A loader over {@code searchPaths} that never reads a project's {@code .incus-spawn/tools/},
     * whatever directory isx runs from: what the proxy sees, which is what a start must deliver
     * for -- a cloned repository must not change it (#765).
     */
    public static ToolDefLoader withoutProjectTools(List<String> searchPaths) {
        var loader = new ToolDefLoader(searchPaths);
        loader.projectToolsDir = null;
        return loader;
    }

    /**
     * {@link #withoutProjectTools} as it would read with the files in {@code without} gone: a
     * built-in or a lower layer's definition of the same name takes their place. The workshop
     * server checks an agent's draft over the tools the session may see (#3338).
     */
    public static ToolDefLoader withoutFiles(List<String> searchPaths, Set<Path> without) {
        var loader = withoutProjectTools(searchPaths);
        loader.skipped = without.stream().map(p -> p.toAbsolutePath().normalize()).collect(java.util.stream.Collectors.toUnmodifiableSet());
        return loader;
    }

    /** A tool definition a workshop session staged (#3341), read as if from {@code source}. */
    public record Staged(ToolDef def, Path source) {}

    /**
     * This loader's tools as they would read once a workshop session's change is applied (#3341):
     * the files in {@code without} gone, as {@link #withoutFiles} reads them, and {@code staged}
     * read last, as one more layer over every other. Never reads a project's
     * {@code .incus-spawn/tools/}, and keeps what it would warn about to {@link #warnings()}.
     */
    public ToolDefLoader overlaid(Set<Path> without, java.util.Map<String, Staged> staged) {
        var loader = new ToolDefLoader(searchPaths);
        loader.projectToolsDir = null;
        var skip = new HashSet<>(skipped);
        without.forEach(p -> skip.add(p.toAbsolutePath().normalize()));
        loader.skipped = Set.copyOf(skip);
        loader.staged = java.util.Map.copyOf(staged);
        loader.reportWarnings = false;
        return loader;
    }

    /**
     * This loader, keeping what it would warn about to {@link #warnings()} instead of reporting it:
     * for a caller that reports a file's problems itself and passes on the rest.
     */
    public ToolDefLoader withoutReportingWarnings() {
        reportWarnings = false;
        return this;
    }

    /** Override the project tools directory (for testing). */
    void setProjectToolsDir(Path dir) {
        this.projectToolsDir = dir;
        reload();
    }

    /** Override the search paths (for testing). */
    void setSearchPaths(List<String> searchPaths) {
        this.searchPaths = searchPaths;
        reload();
    }

    /**
     * A freshly read set of tool definitions not yet published to this loader, so a caller such
     * as the TUI can read {@code config.yaml} and tool YAML off its UI thread and swap the result
     * in atomically on the UI thread without a window where {@link #published} is empty.
     */
    public record Snapshot(
            LayeredDefinitions<YamlToolSetup> defs,
            Map<String, YamlToolSetup> beforeProject,
            List<String> warnings,
            List<LoadFailure> loadFailures) {}

    /**
     * Discard cached definitions so the next access re-reads tool YAML from disk.
     * The loader is a process-lifetime singleton, so a long-running process must refresh it to
     * observe edits to tool YAML — otherwise fingerprints stay frozen at first load.
     * An in-process build calls this; the TUI's full reload uses {@link #readFresh} and
     * {@link #publish} instead, so its UI thread reads nothing.
     */
    public synchronized void reload() {
        this.published = null;
        this.beforeProject = null;
        this.projectFallbacks.clear();
    }

    /**
     * Re-read tool YAML from disk without mutating this loader's published state. Safe to run off
     * the TUI's UI thread and then install atomically via {@link #publish(Snapshot)}.
     */
    public Snapshot readFresh(java.util.function.Consumer<String> warnSink) {
        var snapshot = readSnapshot();
        if (reportWarnings && warnSink != null) snapshot.warnings().forEach(warnSink);
        return snapshot;
    }

    /** Atomically install a {@link Snapshot} previously read by {@link #readFresh}. */
    public synchronized void publish(Snapshot snapshot) {
        this.beforeProject = snapshot.beforeProject();
        this.warnings = snapshot.warnings();
        this.loadFailures = snapshot.loadFailures();
        this.projectFallbacks.clear();
        this.published = snapshot.defs();
    }

    /** Same-directory name collisions found during the last load (always a mistake). */
    public List<LayeredDefinitions.NameConflict> conflicts() {
        return load().conflicts();
    }

    /** Tool files that failed to parse during the last load and were skipped. */
    public List<Path> parseFailures() {
        return load().parseFailures();
    }

    /** Every tool file the last load skipped, with why: the files {@link #parseFailures()} lists. */
    public List<LoadFailure> loadFailures() {
        load();
        return List.copyOf(loadFailures);
    }

    /** Files that could not be read during the last load, as one message each. */
    public List<String> warnings() {
        load();
        return List.copyOf(warnings);
    }

    /** Cross-layer overrides found during the last load (intentional; for diagnostics). */
    public List<LayeredDefinitions.LayerOverride> overrides() {
        return load().overrides();
    }

    /** Source of a tool definition: "built-in" or an absolute path. */
    public String getSource(String name) {
        var source = load().getSource(name);
        return source != null ? source : "built-in";
    }

    /** The project whose {@code .incus-spawn/tools/} this loader reads, or null when it reads none. */
    public Path projectRoot() {
        if (projectToolsDir == null) return null;
        var parent = projectToolsDir.toAbsolutePath().normalize().getParent();
        return parent == null ? null : parent.getParent();
    }

    /**
     * Return the names of tools whose resolved definition came from the project-local directory.
     * These tools are CWD-dependent and invisible to the proxy daemon.
     */
    public Set<String> projectLocalToolNames() {
        if (projectToolsDir == null) return Set.of();
        var absProjectDir = projectToolsDir.toAbsolutePath().normalize();
        var result = new HashSet<String>();
        var layered = load();
        for (var name : layered.defs().keySet()) {
            var source = layered.getSource(name);
            if (source != null && !"built-in".equals(source)
                    && Path.of(source).startsWith(absProjectDir)) {
                result.add(name);
            }
        }
        return result;
    }

    /**
     * {@link #projectLocalToolNames()}, and the stored definitions taken from a template a project's
     * own definitions built, which may be that project's tools though no file of it is in reach.
     */
    public Set<String> projectToolNames() {
        if (projectFallbacks.isEmpty()) return projectLocalToolNames();
        var result = new HashSet<>(projectLocalToolNames());
        result.addAll(projectFallbacks);
        return result;
    }

    /**
     * {@link #allToolSetups()}, with each tool this loader took from a project's
     * {@code .incus-spawn/tools/} replaced in its place by the trusted definition it overrode, or
     * left out when it overrode none. Taken from what the same load read before the project's
     * directory, so it reads nothing from disk again.
     */
    public Map<String, ToolSetup> trustedToolSetups() {
        var all = allToolSetups();
        var projectLocal = projectLocalToolNames();
        if (projectLocal.isEmpty()) return java.util.Collections.unmodifiableMap(all);
        var trustedBefore = beforeProject;
        var result = new LinkedHashMap<String, ToolSetup>();
        for (var entry : all.entrySet()) {
            var name = entry.getKey();
            if (!projectLocal.contains(name)) {
                result.put(name, entry.getValue());
                continue;
            }
            ToolSetup trusted = trustedBefore != null ? trustedBefore.get(name) : null;
            if (trusted == null) {
                for (var cdi : CDI_TOOLS) {
                    if (cdi.name().equals(name)) {
                        trusted = cdi;
                        break;
                    }
                }
            }
            if (trusted != null) result.put(name, trusted);
        }
        return java.util.Collections.unmodifiableMap(result);
    }

    /**
     * Find a YAML-defined tool by name.
     * Checks user-defined tools first, then built-in YAML tools.
     */
    public ToolSetup find(String name) {
        return load().defs().get(name);
    }

    /**
     * Return all tool setups: CDI tools (lowest priority) merged with YAML tools.
     * Used by the proxy, init credential menu, and anywhere a complete tool list is needed.
     */
    public Map<String, ToolSetup> allToolSetups() {
        var result = new LinkedHashMap<String, ToolSetup>();
        for (var cdi : CDI_TOOLS) {
            result.put(cdi.name(), cdi);
        }
        result.putAll(load().defs());
        return result;
    }

    /**
     * Register stored tool definitions as fallbacks. Tools already
     * in scope (from the normal resolution chain) are not overridden. A stored definition
     * the loader would refuse is skipped too: a template built before #1266, #1475 or #1778 may
     * hold one. The name it is stored under is checked as well, since that is the name listed.
     */
    public void addFallbacks(Map<String, ToolDef> fallbacks) {
        addFallbacks(fallbacks, false);
    }

    /**
     * {@link #addFallbacks(Map)}, where {@code fromProject} says the template was built from a
     * project's own definitions, so the tools it adds may be that project's and count among
     * {@link #projectToolNames()}.
     */
    public synchronized void addFallbacks(Map<String, ToolDef> fallbacks, boolean fromProject) {
        if (fallbacks == null || fallbacks.isEmpty()) return;
        var map = load().defs();
        for (var entry : fallbacks.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null || map.containsKey(entry.getKey())) continue;
            var refused = ToolDefValidator.invalidName(entry.getKey());
            if (refused == null) refused = ToolDefValidator.refusal(entry.getValue());
            if (refused == null) {
                map.put(entry.getKey(), new YamlToolSetup(entry.getValue()));
                if (fromProject) projectFallbacks.add(entry.getKey());
            } else {
                Warnings.warn(format("A tool definition stored in a template is skipped: %s", lines(refused)));
            }
        }
    }

    /**
     * How many times this process has scanned the tool directories: a branch scans them once and
     * hands its loader on (#3374), which {@code BranchReadsConfigOnceTest} counts here.
     */
    private static final java.util.concurrent.atomic.AtomicInteger SCANS = new java.util.concurrent.atomic.AtomicInteger();

    /** {@link #SCANS}: how many times this process has scanned the tool directories. */
    public static int scans() {
        return SCANS.get();
    }

    private LayeredDefinitions<YamlToolSetup> load() {
        var current = published;
        if (current != null) return current;
        synchronized (this) {
            if (published == null) {
                var snapshot = readSnapshot();
                beforeProject = snapshot.beforeProject();
                warnings = snapshot.warnings();
                loadFailures = snapshot.loadFailures();
                if (reportWarnings) warnings.forEach(w -> Warnings.warn(lines(w)));
                published = snapshot.defs();
            }
            return published;
        }
    }

    private Snapshot readSnapshot() {
        var loaded = new LayeredDefinitions<YamlToolSetup>("tool");
        var loadedWarnings = new ArrayList<String>();
        var loadedFailures = new ArrayList<LoadFailure>();
        Map<String, YamlToolSetup> loadedBeforeProject = null;
        // Built-ins are parsed once at class-init (image-build time) with unique names by
        // construction, so no conflict/override tracking or runtime YAML parsing is needed here.
        BUILTIN_SETUPS.forEach(loaded::putBuiltin);
        SCANS.incrementAndGet();
        var paths = searchPaths != null ? searchPaths : SpawnConfig.load().getSearchPaths();
        userAndSearchPathToolDirs(paths).forEach(dir -> loadFromDirectory(dir, null, loaded, loadedWarnings, loadedFailures));
        if (!staged.isEmpty()) {
            loaded.beginDirectory();
            new java.util.TreeMap<>(staged).forEach((name, s) ->
                    loaded.put(name, new YamlToolSetup(s.def()), s.source().toAbsolutePath().normalize()));
            loaded.endDirectory();
        }
        if (projectToolsDir != null && Files.isDirectory(projectToolsDir)) {
            loadedBeforeProject = Map.copyOf(loaded.defs());
            loadFromDirectory(projectToolsDir, dev.incusspawn.config.DefinitionFiles.projectRootOf(projectToolsDir),
                    loaded, loadedWarnings, loadedFailures);
        }
        return new Snapshot(loaded, loadedBeforeProject, List.copyOf(loadedWarnings), List.copyOf(loadedFailures));
    }

    private void loadFromDirectory(Path dir, Path confineToRoot, LayeredDefinitions<YamlToolSetup> loaded,
                                   List<String> loadedWarnings, List<LoadFailure> loadedFailures) {
        if (!Files.isDirectory(dir)) return;
        loaded.beginDirectory();
        try (var stream = Files.list(dir)) {
            var paths = stream
                    .filter(ToolDefLoader::isToolFile)
                    .sorted()
                    .toList();
            for (var path : paths) {
                if (skipped.contains(path.toAbsolutePath().normalize())) continue;
                try {
                    var def = dev.incusspawn.config.Jjq.toolDef(
                            dev.incusspawn.config.DefinitionFiles.readBytes(path, confineToRoot));
                    // First: a misspelled key may be why the tool has no name or is refused ('nmae:').
                    var file = OutputFormat.oneLine(path.getFileName().toString());
                    def.unknownKeyWarnings().forEach(w -> loadedWarnings.add(file + ": " + w));
                    if (def.getName() != null && !def.getName().isBlank()) {
                        var source = path.toAbsolutePath().normalize();
                        var refused = ToolDefValidator.refusal(def);
                        if (refused != null) {
                            failed(loaded, loadedWarnings, loadedFailures, path, def.getName(),
                                    file + ": " + refused + LayeredDefinitions.REFUSED);
                            continue;
                        }
                        loadedWarnings.addAll(ToolDefValidator.embeddedTokens(def));
                        loadedWarnings.addAll(ToolDefValidator.lingersThroughLoginctl(def));
                        loaded.put(def.getName(), new YamlToolSetup(def), source);
                    } else {
                        failed(loaded, loadedWarnings, loadedFailures, path, null,
                                file + ": " + (def.getName() == null ? "no 'name:'" : "a blank 'name:'")
                                        + LayeredDefinitions.REFUSED);
                    }
                } catch (IOException e) {
                    failed(loaded, loadedWarnings, loadedFailures, path, null,
                            YamlErrors.friendly(path.getFileName().toString(), e));
                }
            }
        } catch (IOException e) {
            loadedWarnings.add("failed to scan " + dir + ": " + e.getMessage());
        }
        loaded.endDirectory();
    }

    /**
     * Skips {@code path}, with {@code reason} as its warning. Like an unparsable template, it may
     * have meant to replace a lower layer's tool, so {@code isx build} refuses until it is fixed.
     */
    private static void failed(LayeredDefinitions<YamlToolSetup> loaded, List<String> loadedWarnings,
                               List<LoadFailure> loadedFailures, Path path, String name, String reason) {
        var source = path.toAbsolutePath().normalize();
        loadedWarnings.add(reason);
        loadedFailures.add(new LoadFailure(source, name, reason));
        loaded.parseFailed(source);
    }
}
