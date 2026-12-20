package dev.incusspawn.workshop;

import dev.incusspawn.Environment;
import dev.incusspawn.config.HostResourceSetup;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.InstanceNames;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolDefValidator;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import dev.incusspawn.workshop.WorkshopManifest.StagedEntry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Host destination policy for {@code isx workshop} (#3335): determines where new, edited and
 * deleted definitions may land and refuses any path outside configured trusted directories.
 *
 * <p>Trusted destinations for templates are {@code ~/.config/incus-spawn/images/} and the
 * {@code images/} subdirectory of each configured {@code searchPaths} entry; for tools (#3341),
 * {@code ~/.config/incus-spawn/tools/} and each entry's {@code tools/}. Project-local
 * {@code .incus-spawn/} directories and arbitrary agent-supplied paths are never trusted
 * destinations.
 */
public final class DestinationPolicy {

    /** Which trusted layer a destination directory belongs to. */
    public enum Layer {
        USER,
        SEARCH_PATH
    }

    /** One configured trusted destination directory. */
    public record TrustedDestination(
            Path directory,
            Path realDirectory,
            Layer layer,
            String label,
            boolean writable
    ) {}

    /**
     * Resolved host target for a staged operation.
     *
     * @param targetPath       the exact host file to create, replace or delete
     * @param destinationRoot  the trusted destination directory containing {@code targetPath}
     * @param layer            whether the target lives in the user config dir or a {@code searchPaths} entry
     * @param overridesBuiltIn true when editing a built-in creates a user override in {@code ~/.config/incus-spawn/images/}
     * @param baseSha256       lowercase hex SHA-256 of the base file on disk at resolution time, or null for new files
     */
    public record ResolvedTarget(
            Path targetPath,
            Path destinationRoot,
            Layer layer,
            boolean overridesBuiltIn,
            String baseSha256
    ) {}

    /** Thrown when a requested name, operation or destination violates the workshop destination policy. */
    public static final class DestinationPolicyException extends IllegalArgumentException {
        public DestinationPolicyException(String message) {
            super(message);
        }

        public DestinationPolicyException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final Path userImagesDir;
    private final Path userToolsDir;
    private final List<Path> searchPathRoots;
    private final String configuredDefaultTemplatesDir;
    private final String configuredDefaultToolsDir;

    private DestinationPolicy(Path userImagesDir, Path userToolsDir, List<Path> searchPathRoots,
                              String configuredDefaultTemplatesDir, String configuredDefaultToolsDir) {
        this.userImagesDir = Objects.requireNonNull(userImagesDir, "userImagesDir").toAbsolutePath().normalize();
        this.userToolsDir = Objects.requireNonNull(userToolsDir, "userToolsDir").toAbsolutePath().normalize();
        this.searchPathRoots = searchPathRoots.stream()
                .map(p -> p.toAbsolutePath().normalize())
                .toList();
        this.configuredDefaultTemplatesDir = blankToNull(configuredDefaultTemplatesDir);
        this.configuredDefaultToolsDir = blankToNull(configuredDefaultToolsDir);
    }

    private static String blankToNull(String dir) {
        return dir == null || dir.isBlank() ? null : dir.strip();
    }

    /** Policy derived from the host's {@code config.yaml} and isx's {@code images/} and {@code tools/} directories. */
    public static DestinationPolicy of(SpawnConfig config) {
        Objects.requireNonNull(config, "config");
        var roots = config.getSearchPaths().stream()
                .map(p -> Path.of(HostResourceSetup.expandHostTilde(p)))
                .toList();
        return new DestinationPolicy(ImageDef.userImagesDir(), ToolDefLoader.userToolsDir(), roots,
                config.workshop().templatesDir(), config.workshop().toolsDir());
    }

    /** Policy with explicit directories, for tests: the user's tools beside its images. */
    public static DestinationPolicy forPaths(Path userImagesDir, List<Path> searchPathRoots,
                                             String configuredDefaultTemplatesDir) {
        var tools = userImagesDir.toAbsolutePath().normalize().resolveSibling("tools");
        return new DestinationPolicy(userImagesDir, tools, searchPathRoots, configuredDefaultTemplatesDir, null);
    }

    /** Policy with explicit directories for both kinds, for tests. */
    public static DestinationPolicy forPaths(Path userImagesDir, Path userToolsDir, List<Path> searchPathRoots,
                                             String configuredDefaultTemplatesDir, String configuredDefaultToolsDir) {
        return new DestinationPolicy(userImagesDir, userToolsDir, searchPathRoots,
                configuredDefaultTemplatesDir, configuredDefaultToolsDir);
    }

    /** The user's directory of {@code kind}'s files. */
    private Path userDir(DefinitionKind kind) {
        return kind == DefinitionKind.TOOL ? userToolsDir : userImagesDir;
    }

    /** The subdirectory of a search path that holds {@code kind}'s files. */
    private static String subdirectory(DefinitionKind kind) {
        return kind == DefinitionKind.TOOL ? "tools" : "images";
    }

    private String configuredDefault(DefinitionKind kind) {
        return kind == DefinitionKind.TOOL ? configuredDefaultToolsDir : configuredDefaultTemplatesDir;
    }

    private static String configKey(DefinitionKind kind) {
        return kind == DefinitionKind.TOOL ? "workshop.tools-dir" : "workshop.templates-dir";
    }

    /**
     * Validate a definition name, refusing any agent-supplied filesystem path or invalid identifier.
     * Templates are validated through {@link InstanceNames#isValid}.
     */
    public static void validateName(DefinitionKind kind, String name) {
        Objects.requireNonNull(kind, "kind");
        if (name == null || name.isBlank()) {
            throw new DestinationPolicyException("Definition name must not be blank");
        }
        if (containsPathSyntax(name)) {
            throw new DestinationPolicyException("Refusing path-like definition name '"
                    + OutputFormat.oneLine(name) + "': provide a definition name, not a filesystem path");
        }
        switch (kind) {
            case TEMPLATE -> {
                if (!InstanceNames.isValid(name)) {
                    throw new DestinationPolicyException(ImageDef.notAnInstanceName("template name", name));
                }
            }
            case TOOL -> {
                var problem = ToolDefValidator.invalidName(name);
                if (problem != null) {
                    throw new DestinationPolicyException(problem);
                }
            }
        }
    }

    /** True when {@code name} looks like a filesystem path rather than a plain definition name. */
    private static boolean containsPathSyntax(String name) {
        return name.contains("/") || name.contains("\\") || name.contains("..")
                || name.startsWith("~") || name.startsWith(".");
    }

    /**
     * All configured trusted destinations for {@code kind}, in layer order: the user directory
     * first, then each configured {@code searchPaths} directory that has the kind's subdirectory.
     */
    public List<TrustedDestination> trustedDestinations(DefinitionKind kind) {
        Objects.requireNonNull(kind, "kind");
        var result = new ArrayList<TrustedDestination>();
        var seenReal = new LinkedHashSet<Path>();

        var userDir = userDir(kind);
        var userReal = canonicalize(userDir);
        var configReal = canonicalize(Environment.configDir());
        var userWritable = isDirectoryWritableOrCreatable(userDir);
        seenReal.add(userReal);
        result.add(new TrustedDestination(userDir, userReal, Layer.USER,
                "user (" + userDir + ")", userWritable));

        for (var root : searchPathRoots) {
            var kindDir = root.resolve(subdirectory(kind)).toAbsolutePath().normalize();
            if (!Files.isDirectory(kindDir)) continue;
            var real = canonicalize(kindDir);
            // A linked images/ or tools/ is trusted only where its root is, and never into isx's
            // own configuration, where a create of 'config' would otherwise write config.yaml.
            if (!real.startsWith(canonicalize(root)) || (real.startsWith(configReal) && !real.equals(userReal))) continue;
            if (!seenReal.add(real)) continue;
            var writable = Files.isWritable(kindDir);
            result.add(new TrustedDestination(kindDir, real, Layer.SEARCH_PATH,
                    "search path (" + kindDir + ")", writable));
        }
        return List.copyOf(result);
    }

    /**
     * Default destination directory for creating a new definition of {@code kind}.
     * Defaults to {@code ~/.config/incus-spawn/images/}; when {@code workshop.templates-dir} is set
     * in {@code config.yaml}, it must resolve to {@code ~/.config/incus-spawn/images/} or a
     * configured writable {@code searchPaths} {@code images/} directory.
     */
    public TrustedDestination defaultDestination(DefinitionKind kind) {
        Objects.requireNonNull(kind, "kind");
        var configured = configuredDefault(kind);
        if (configured == null) {
            var user = trustedDestinations(kind).getFirst();
            if (!user.writable()) {
                throw new DestinationPolicyException(
                        "Default " + kind.wireName() + " destination " + user.directory() + " is not writable");
            }
            return user;
        }
        return matchTrustedWritable(kind, configured,
                "Configured " + configKey(kind) + " '" + OutputFormat.oneLine(configured) + "'");
    }

    /**
     * Resolve an optional explicit destination directory for creating a new definition.
     * When {@code requestedDestination} is null or blank, uses {@link #defaultDestination}.
     */
    public TrustedDestination resolveDestination(DefinitionKind kind, String requestedDestination) {
        Objects.requireNonNull(kind, "kind");
        if (requestedDestination == null || requestedDestination.isBlank()) {
            return defaultDestination(kind);
        }
        return matchTrustedWritable(kind, requestedDestination.strip(),
                "Requested destination '" + OutputFormat.oneLine(requestedDestination) + "'");
    }

    /** Resolve target path for staging a new template. */
    public ResolvedTarget resolveCreate(DefinitionKind kind, String name, String requestedDestination,
                                        Map<String, ImageDef> liveDefs) throws IOException {
        requireTemplate(kind);
        validateName(kind, name);
        if (liveDefs.containsKey(name)) {
            throw new DestinationPolicyException("Template '" + name
                    + "' already exists; stage an edit instead of creating a duplicate");
        }
        var dest = resolveDestination(kind, requestedDestination);
        var target = dest.directory().resolve(ImageDef.filenameForName(name)).normalize();
        requireDirectChild(target, dest);
        if (!HostFile.isAbsent(target)) {
            throw new DestinationPolicyException("Target file already exists: " + target);
        }
        return new ResolvedTarget(target, dest.directory(), dest.layer(), false, null);
    }

    /**
     * Resolve target path and base SHA-256 for editing an existing template.
     *
     * <p>Edits of user or {@code searchPaths} templates resolve to the template's real source file,
     * never creating a shadowing copy in {@code ~/.config/incus-spawn/images/}. Editing a built-in
     * template resolves to a user override in {@code ~/.config/incus-spawn/images/} with
     * {@code overridesBuiltIn == true}.
     */
    public ResolvedTarget resolveEdit(DefinitionKind kind, String name,
                                      Map<String, ImageDef> liveDefs) throws IOException {
        requireTemplate(kind);
        validateName(kind, name);
        var existing = liveDefs.get(name);
        if (existing == null) {
            throw new DestinationPolicyException("Template '" + name
                    + "' does not exist; stage a create instead of an edit");
        }
        if (existing.isBuiltIn()) {
            var user = trustedDestinations(kind).getFirst();
            if (!user.writable()) {
                throw new DestinationPolicyException(
                        "Cannot override built-in template '" + name + "': " + user.directory() + " is not writable");
            }
            var builtinFile = ImageDef.builtinFilenameFor(name);
            var filename = builtinFile != null ? builtinFile : ImageDef.filenameForName(name);
            var target = user.directory().resolve(filename).normalize();
            requireDirectChild(target, user);
            if (!HostFile.isAbsent(target)) {
                throw new DestinationPolicyException(
                        "Cannot create built-in override for '" + name + "': file already exists at " + target);
            }
            return new ResolvedTarget(target, user.directory(), Layer.USER, true, null);
        }
        return resolveExistingFile(kind, name, existing.getSource(), existing.getProjectRoot() != null, "edit");
    }

    /**
     * Resolve target path and base SHA-256 for deleting an existing template.
     * Built-in templates can never be deleted.
     */
    public ResolvedTarget resolveDelete(DefinitionKind kind, String name,
                                        Map<String, ImageDef> liveDefs) throws IOException {
        requireTemplate(kind);
        validateName(kind, name);
        var existing = liveDefs.get(name);
        if (existing == null) {
            throw new DestinationPolicyException("Template '" + name + "' does not exist");
        }
        if (existing.isBuiltIn()) {
            throw new DestinationPolicyException("Cannot delete built-in template '" + name + "'");
        }
        return resolveExistingFile(kind, name, existing.getSource(), existing.getProjectRoot() != null, "delete");
    }

    /**
     * Resolve the target path for staging a new tool (#3341): a {@code <name>.yaml} in the default
     * or requested tools directory, refused while any tool of that name is defined, a built-in
     * included, since a create would then shadow it unseen.
     */
    public ResolvedTarget resolveToolCreate(String name, String requestedDestination, ToolDefLoader tools)
            throws IOException {
        validateName(DefinitionKind.TOOL, name);
        if (tools.allToolSetups().containsKey(name)) {
            throw new DestinationPolicyException("Tool '" + name
                    + "' already exists; stage an edit instead of creating a duplicate");
        }
        var dest = resolveDestination(DefinitionKind.TOOL, requestedDestination);
        var target = dest.directory().resolve(name + ".yaml").normalize();
        requireDirectChild(target, dest);
        if (!HostFile.isAbsent(target)) {
            throw new DestinationPolicyException("Target file already exists: " + target);
        }
        return new ResolvedTarget(target, dest.directory(), dest.layer(), false, null);
    }

    /**
     * Resolve target path and base SHA-256 for editing an existing tool: its real source file, or
     * for a built-in (YAML or one isx defines in code) a user override in the user's tools directory.
     */
    public ResolvedTarget resolveToolEdit(String name, ToolDefLoader tools) throws IOException {
        validateName(DefinitionKind.TOOL, name);
        if (!tools.allToolSetups().containsKey(name)) {
            throw new DestinationPolicyException("Tool '" + name + "' does not exist; stage a create instead of an edit");
        }
        var source = tools.getSource(name);
        if ("built-in".equals(source)) {
            var user = trustedDestinations(DefinitionKind.TOOL).getFirst();
            if (!user.writable()) {
                throw new DestinationPolicyException(
                        "Cannot override built-in tool '" + name + "': " + user.directory() + " is not writable");
            }
            var builtinFile = ToolDefLoader.builtinToolFilename(name);
            var target = user.directory().resolve(builtinFile != null ? builtinFile : name + ".yaml").normalize();
            requireDirectChild(target, user);
            if (!HostFile.isAbsent(target)) {
                throw new DestinationPolicyException(
                        "Cannot create built-in override for '" + name + "': file already exists at " + target);
            }
            return new ResolvedTarget(target, user.directory(), Layer.USER, true, null);
        }
        return resolveExistingFile(DefinitionKind.TOOL, name, source, false, "edit");
    }

    /** Resolve target path and base SHA-256 for deleting a tool file. A built-in tool is never deleted. */
    public ResolvedTarget resolveToolDelete(String name, ToolDefLoader tools) throws IOException {
        validateName(DefinitionKind.TOOL, name);
        if (!tools.allToolSetups().containsKey(name)) {
            throw new DestinationPolicyException("Tool '" + name + "' does not exist");
        }
        var source = tools.getSource(name);
        if ("built-in".equals(source)) {
            throw new DestinationPolicyException("Cannot delete built-in tool '" + name + "'");
        }
        return resolveExistingFile(DefinitionKind.TOOL, name, source, false, "delete");
    }

    /**
     * Re-verify that {@code targetPath} (for example, loaded from a persisted staging manifest) is
     * confined to one of the currently configured writable trusted destination directories.
     */
    public TrustedDestination verifyTargetConfined(DefinitionKind kind, Path targetPath) {
        Objects.requireNonNull(kind, "kind");
        if (targetPath == null) {
            throw new DestinationPolicyException("Target path must not be null");
        }
        if (containsDotDot(targetPath)) {
            throw new DestinationPolicyException("Target path contains '..': " + targetPath);
        }
        var normalized = targetPath.toAbsolutePath().normalize();
        var parent = normalized.getParent();
        var fileName = normalized.getFileName();
        if (parent == null || fileName == null) {
            throw new DestinationPolicyException("Invalid target path: " + targetPath);
        }
        var file = fileName.toString();
        if (!file.endsWith(".yaml") && !file.endsWith(".yml")) {
            throw new DestinationPolicyException("Target path must be a .yaml or .yml file: " + targetPath);
        }
        var parentReal = canonicalize(parent);
        for (var dest : trustedDestinations(kind)) {
            if (!dest.realDirectory().equals(parentReal)) continue;
            if (!dest.writable()) {
                throw new DestinationPolicyException("Destination directory is not writable: " + dest.directory());
            }
            return dest;
        }
        throw new DestinationPolicyException("Target path " + targetPath
                + " is outside configured trusted destinations");
    }

    /**
     * Refuse {@code entries} when two of them write or delete the same host file: an override of
     * {@code tpl-java} and a create of {@code java} both land in {@code java.yaml}, and the second
     * write would fail after the first was made. Paths are compared with their directories'
     * links resolved.
     */
    public static void requireDistinctTargets(Collection<StagedEntry> entries) {
        var byTarget = new HashMap<Path, StagedEntry>();
        for (var entry : entries) {
            var other = byTarget.putIfAbsent(canonicalize(entry.targetPath()), entry);
            if (other != null && !other.id().equals(entry.id())) {
                throw new DestinationPolicyException("Staged " + other.operation().wireName() + " of '" + other.name()
                        + "' and " + entry.operation().wireName() + " of '" + entry.name()
                        + "' both target " + entry.targetPath() + "; unstage one of them");
            }
        }
    }

    /** Compute lowercase hex SHA-256 of {@code bytes}. */
    public static String sha256Hex(byte[] bytes) {
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private ResolvedTarget resolveExistingFile(DefinitionKind kind, String name, String source, boolean projectLocal,
                                               String action) throws IOException {
        var noun = kind == DefinitionKind.TOOL ? "Tool" : "Template";
        var word = kind.wireName();
        if (source == null || source.isBlank()) {
            throw new DestinationPolicyException(noun + " '" + name + "' has no source file on disk");
        }
        if (projectLocal) {
            throw new DestinationPolicyException("Cannot " + action + " project-local " + word + " '" + name
                    + "': workshop operates only on trusted host definitions");
        }
        var sourcePath = Path.of(source).toAbsolutePath().normalize();
        var dest = verifyTargetConfined(kind, sourcePath);
        if (Files.isSymbolicLink(sourcePath)) {
            throw new DestinationPolicyException("Cannot " + action + " " + word + " '" + name
                    + "': its source " + sourcePath + " is a symbolic link, which the workshop never writes through");
        }
        if (Files.isDirectory(sourcePath, LinkOption.NOFOLLOW_LINKS)) {
            throw new DestinationPolicyException(noun + " source is a directory: " + sourcePath);
        }
        var bytes = HostFile.readIfPresent(sourcePath)
                .orElseThrow(() -> new DestinationPolicyException(
                        noun + " '" + name + "' source file is missing: " + sourcePath));
        return new ResolvedTarget(sourcePath, dest.directory(), dest.layer(), false, sha256Hex(bytes));
    }

    private TrustedDestination matchTrustedWritable(DefinitionKind kind, String rawDir, String description) {
        if (rawDir.chars().anyMatch(Character::isISOControl)) {
            throw new DestinationPolicyException(description + " contains control characters");
        }
        var expanded = Path.of(HostResourceSetup.expandHostTilde(rawDir));
        if (containsDotDot(expanded)) {
            throw new DestinationPolicyException(description + " must not contain '..'");
        }
        var requestedReal = canonicalize(expanded.toAbsolutePath().normalize());
        for (var dest : trustedDestinations(kind)) {
            if (!dest.realDirectory().equals(requestedReal)) continue;
            if (!dest.writable()) {
                throw new DestinationPolicyException(description + " (" + dest.directory() + ") is not writable");
            }
            return dest;
        }
        throw new DestinationPolicyException(description
                + " is not " + userDir(kind) + " or a configured writable searchPaths " + subdirectory(kind) + "/ directory");
    }

    private static void requireDirectChild(Path target, TrustedDestination dest) {
        if (containsDotDot(target)) {
            throw new DestinationPolicyException("Target path contains '..': " + target);
        }
        var parent = target.toAbsolutePath().normalize().getParent();
        if (parent == null || !canonicalize(parent).equals(dest.realDirectory())) {
            throw new DestinationPolicyException("Target path " + target
                    + " escapes destination directory " + dest.directory());
        }
    }

    private static void requireTemplate(DefinitionKind kind) {
        Objects.requireNonNull(kind, "kind");
        if (kind != DefinitionKind.TEMPLATE) {
            throw new DestinationPolicyException("This resolves a template; a tool resolves through resolveTool*");
        }
    }

    private static boolean containsDotDot(Path path) {
        for (var part : path) {
            if ("..".equals(part.toString())) return true;
        }
        return false;
    }

    private static boolean isDirectoryWritableOrCreatable(Path dir) {
        if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return Files.isDirectory(dir) && Files.isWritable(dir);
        }
        var ancestor = dir.toAbsolutePath().normalize().getParent();
        while (ancestor != null && !Files.exists(ancestor)) {
            ancestor = ancestor.getParent();
        }
        return ancestor != null && Files.isDirectory(ancestor) && Files.isWritable(ancestor);
    }

    /**
     * Resolve symlinks as far up the path as exists on disk so comparisons remain accurate even
     * when {@code ~/.config/incus-spawn/images} has not been created yet (for example on macOS
     * where {@code /var} links to {@code /private/var}).
     */
    static Path canonicalize(Path path) {
        var abs = path.toAbsolutePath().normalize();
        try {
            return abs.toRealPath();
        } catch (IOException ignored) {
            var tail = new ArrayList<Path>();
            var cur = abs;
            while (cur != null && !Files.exists(cur)) {
                var fileName = cur.getFileName();
                if (fileName != null) tail.add(fileName);
                cur = cur.getParent();
            }
            if (cur == null) return abs;
            Path resolved;
            try {
                resolved = cur.toRealPath();
            } catch (IOException e) {
                return abs;
            }
            for (int i = tail.size() - 1; i >= 0; i--) {
                resolved = resolved.resolve(tail.get(i));
            }
            return resolved.normalize();
        }
    }
}
