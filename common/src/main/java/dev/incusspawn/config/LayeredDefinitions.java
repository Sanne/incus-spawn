package dev.incusspawn.config;

import dev.incusspawn.util.OutputFormat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Accumulator for YAML definitions resolved across layers (built-in → user →
 * search paths → project-local), shared by {@link ImageDef} and
 * {@code ToolDefLoader}.
 * <p>
 * Overriding a definition from a <em>later</em> layer is intentional and recorded
 * as a {@link LayerOverride}. Two files declaring the same {@code name:} within a
 * <em>single directory</em> is always a mistake (usually a copy that forgot to
 * update {@code name:}) and is recorded as a {@link NameConflict}. Callers bracket
 * each directory scan with {@link #beginDirectory()} / {@link #endDirectory()} and
 * feed definitions via {@link #put}; built-ins (the first, unique layer) go through
 * {@link #putBuiltin}.
 *
 * @param <T> the resolved definition type (e.g. {@code ImageDef}, {@code YamlToolSetup})
 */
public final class LayeredDefinitions<T> {

    /**
     * Two or more files in a single directory declaring the same {@code name:}.
     * {@code files} lists every colliding file in scan order. {@code kind} is a
     * lowercase noun ("image"/"tool") used only for messages.
     */
    public record NameConflict(String kind, String name, List<Path> files) {
        public String message() {
            // The name and the file names are a cloned repository's choosing: one line each (#1228).
            var sb = new StringBuilder("Multiple ").append(kind)
                    .append(" files declare name '").append(OutputFormat.oneLine(name))
                    .append("' in the same directory:\n");
            for (var f : files) {
                sb.append("  • ").append(OutputFormat.oneLine(f.toString())).append('\n');
            }
            sb.append("Rename all but one, or update their 'name:' fields so they don't collide.");
            return sb.toString();
        }

        /** Single-line form for status bars / logs. */
        public String shortMessage() {
            return "Name conflict: '" + OutputFormat.oneLine(name) + "' is declared by " + files.size()
                    + " files in " + OutputFormat.oneLine(String.valueOf(files.get(0).getParent()))
                    + " — rename all but one or fix their 'name:'.";
        }

        /** What is wrong and that isx build refuses for it, on one line: a check's finding on any of the files. */
        public String refusal() {
            return "Multiple " + kind + " files declare name '" + OutputFormat.oneLine(name) + "' in the same directory: "
                    + String.join(", ", files.stream().map(f -> OutputFormat.oneLine(f.toString())).toList())
                    + "; isx build refuses until only one of them has that name";
        }
    }

    /**
     * A file the load skipped: {@code name} is the one it declares, or null when that is not
     * known; {@code reason} is the warning the loader gave. {@code amongFiles} says that the file's
     * own text is not at fault, only how it goes with the others: a parent cycle.
     */
    public record LoadFailure(Path file, String name, String reason, boolean amongFiles) {
        /** The name the file gives, else its file name without the extension, which is the convention. */
        public String likelyName() {
            if (name != null) return name;
            var fileName = file.getFileName().toString();
            return fileName.substring(0, fileName.lastIndexOf('.'));
        }

        /** Why the file did not load, and that the build refuses until it is fixed, on one line. */
        public String refusal() {
            return LayeredDefinitions.refusal(reason);
        }
    }

    /** A later resolution layer replaced an earlier definition of the same name. */
    public record LayerOverride(String kind, String name, String overridingSource,
                                String overriddenSource) {}

    private final String kind;
    private final Map<String, T> defs = new LinkedHashMap<>();
    // Origin ("built-in" or an absolute path) of each currently-kept name.
    private final Map<String, String> sources = new LinkedHashMap<>();
    private final List<NameConflict> conflicts = new ArrayList<>();
    private final List<LayerOverride> overrides = new ArrayList<>();
    private final List<LoadFailure> loadFailures = new ArrayList<>();
    // Files seen in the directory currently being scanned, keyed by declared name.
    private Map<String, List<Path>> currentDir;

    public LayeredDefinitions(String kind) {
        this.kind = kind;
    }

    /** Record a built-in definition (first layer, unique names by construction). */
    public void putBuiltin(String name, T def) {
        defs.put(name, def);
        sources.put(name, "built-in");
    }

    /** Start scanning a directory; resets same-directory collision tracking. */
    public void beginDirectory() {
        currentDir = new LinkedHashMap<>();
    }

    /**
     * Record a definition parsed from {@code source} (an absolute, normalized path)
     * in the current directory. A repeat within this directory becomes a conflict
     * (emitted by {@link #endDirectory()}); a name already known from an earlier
     * layer becomes an override.
     */
    public void put(String name, T def, Path source) {
        var seenInDir = currentDir.computeIfAbsent(name, k -> new ArrayList<>());
        if (seenInDir.isEmpty() && defs.containsKey(name)) {
            var known = sources.get(name);
            if (sameFile(source, known)) {
                // The same file again (a directory listed twice, or reached through a symlink)
                // overrides nothing. The later layer's path and definition are recorded as for any
                // layer -- project-local confinement is read from them -- so the override the
                // earlier spelling recorded (its latest) is carried over to the later one
                for (int i = overrides.size() - 1; i >= 0; i--) {
                    var o = overrides.get(i);
                    if (o.name().equals(name) && o.overridingSource().equals(known)) {
                        overrides.set(i, new LayerOverride(kind, name, source.toString(), o.overriddenSource()));
                        break;
                    }
                }
            } else {
                overrides.add(new LayerOverride(kind, name, source.toString(), known));
            }
        }
        seenInDir.add(source);
        defs.put(name, def);
        sources.put(name, source.toString());
    }

    /** Finish the current directory, emitting a conflict per name seen more than once. */
    public void endDirectory() {
        for (var entry : currentDir.entrySet()) {
            var files = entry.getValue();
            if (files.size() > 1) {
                var name = entry.getKey();
                // A name that collides within this directory is a mistake, not a
                // legitimate cross-layer override. If the first colliding file also
                // shadowed an earlier layer we recorded an override for it in put();
                // drop it so doctor doesn't report the same name as both.
                var firstSource = files.get(0).toString();
                overrides.removeIf(o -> o.name().equals(name)
                        && o.overridingSource().equals(firstSource));
                conflicts.add(new NameConflict(kind, name, List.copyOf(files)));
            }
        }
        currentDir = null;
    }

    /** What a warning about a definition refused at load ends with, for images and tools alike. */
    public static final String REFUSED = "; it is skipped, and isx build refuses until it is fixed";

    /** {@code reason}, a loader's warning that it skipped a file, on one line that ends with {@link #REFUSED}. */
    public static String refusal(String reason) {
        var said = OutputFormat.oneLine(reason);
        return said.endsWith(REFUSED) ? said : said + REFUSED;
    }

    /**
     * Record a file that could not be parsed, or was refused once parsed. Its {@code name:} is
     * unknown or unusable, so it may have defined anything: a build target, one of its parents,
     * or an override of a lower layer. {@code name} is the one it declares, if known, and
     * {@code reason} the warning its loader gives.
     */
    public void parseFailed(Path source, String name, String reason) {
        loadFailures.add(new LoadFailure(source, name, reason, false));
    }

    /**
     * Drop the kept {@code name}, refused once every layer is loaded. The file it came from is
     * recorded as refused, so isx build refuses too; a built-in has no file to fix. Nor is it
     * reported as overriding anything any more.
     */
    public void refuse(String name, String reason) {
        defs.remove(name);
        overrides.removeIf(o -> o.name().equals(name));
        var source = sources.remove(name);
        if (source != null && !"built-in".equals(source)) {
            loadFailures.add(new LoadFailure(Path.of(source), name, reason, true));
        }
    }

    /** Mutable resolved map (callers such as tool fallbacks add to it deliberately). */
    public Map<String, T> defs() { return defs; }

    /** Get the source string for a named definition ("built-in" or an absolute path), or null if unknown. */
    public String getSource(String name) {
        return sources.get(name);
    }

    /** Immutable snapshot of same-directory conflicts (read-only diagnostics). */
    public List<NameConflict> conflicts() { return List.copyOf(conflicts); }

    /** Immutable snapshot of files that failed to parse and were skipped. */
    public List<Path> parseFailures() { return loadFailures.stream().map(LoadFailure::file).toList(); }

    /** The files {@link #parseFailures()} lists, each with why it was skipped. */
    public List<LoadFailure> loadFailures() { return List.copyOf(loadFailures); }

    /**
     * Why {@code isx build} refuses because of {@code file}, one line each; empty when the load took
     * it, or never read it. So a check of one file gives this load's answer, not one of its own
     * (#3832). {@code hasOwnErrors} says that the check already found the file's text at fault: a
     * fault the load found in that text is then left out, as the same one in other words.
     */
    public List<String> refusals(Path file, boolean hasOwnErrors) {
        var refusals = new ArrayList<String>();
        for (var conflict : conflicts) {
            if (conflict.files().stream().anyMatch(f -> sameFile(f, file))) refusals.add(conflict.refusal());
        }
        for (var failure : loadFailures) {
            if ((failure.amongFiles() || !hasOwnErrors) && sameFile(failure.file(), file)) refusals.add(failure.refusal());
        }
        // A directory that two layers name is read, and refused, twice
        return refusals.stream().distinct().toList();
    }

    /**
     * {@code warnings}, which this load gave, without those on why it refused one of {@code files}:
     * for a check of these files, which reports that as an error ({@link #refusals}).
     */
    public List<String> warningsBesides(List<Path> files, List<String> warnings) {
        var rest = new ArrayList<>(warnings);
        // One each: a file of the same name in another directory may have the same warning
        for (var file : files) {
            for (var conflict : conflicts) {
                if (conflict.files().stream().anyMatch(f -> sameFile(f, file))) rest.remove(conflict.shortMessage());
            }
            for (var failure : loadFailures) {
                if (sameFile(failure.file(), file)) rest.remove(failure.reason());
            }
        }
        return rest;
    }

    /** Whether the two paths lead to one file, through links too; false when either cannot be looked at. */
    private static boolean sameFile(Path a, Path b) {
        try {
            return Files.isSameFile(a, b);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /**
     * Where the definition the kept {@code name} replaced from an earlier layer lives, or null if
     * it replaced none. A name overridden on several layers answers the one just below it.
     */
    public String overriddenSource(String name) {
        var kept = sources.get(name);
        // Newest first: a file that also overrode on an earlier layer replaced the latest one
        for (var override : overrides.reversed()) {
            if (override.name().equals(name) && override.overridingSource().equals(kept)) {
                return override.overriddenSource();
            }
        }
        return null;
    }

    /** Whether {@code source} is the file {@code known} names, however the directory was reached. */
    private static boolean sameFile(Path source, String known) {
        if (known == null || "built-in".equals(known)) return false;
        if (source.toString().equals(known)) return true;
        // Ordinary overrides have another file name; only a repeat needs the file system asked
        return source.getFileName().equals(Path.of(known).getFileName()) && sameFile(source, Path.of(known));
    }

    /** Immutable snapshot of cross-layer overrides (read-only diagnostics). */
    public List<LayerOverride> overrides() { return List.copyOf(overrides); }
}
