package dev.incusspawn.config;

import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolSetup;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Single source of truth for <em>where secrets live</em> in {@code config.yaml}.
 *
 * <p>Nothing is declared here. Every tool that injects credentials already describes its
 * secrets through its proxy definition -- a {@link ToolDef.ConfigEntry} with
 * {@code secret: true} and a {@code config-path}, resolved against the tool's
 * {@code config-namespace} by {@link ToolDef.ProxyDef#fullConfigPath}. This class only
 * collects those declarations into a list of dotted config paths.
 *
 * <p>That indirection is the point: a new tool (including a user's own YAML under
 * {@code ~/.config/incus-spawn/tools/}) becomes known to every secret-aware consumer by
 * declaring {@code secret: true}, with no list to keep in step. Support-bundle redaction
 * ({@link SecretRedactor}) is the first consumer; a pluggable secrets backend -- keychain,
 * 1Password, environment -- would be the second, and would read the same locations.
 */
public final class SecretRegistry {

    private SecretRegistry() {}

    /** A declared secret: its dotted path in config.yaml, and who declared it. */
    public record SecretLocation(String path, String toolName, String description) {}

    /** Declared secret locations across every tool in scope. */
    public static List<SecretLocation> locations() {
        return locations(SpawnConfig.load());
    }

    /** As {@link #locations(ToolDefLoader)}, from a fresh loader over {@code config}'s search paths. */
    public static List<SecretLocation> locations(SpawnConfig config) {
        return locations(new ToolDefLoader(config.getSearchPaths()));
    }

    /**
     * Declared secret locations across every tool {@code loader} holds, together with those of the
     * trusted definition of each tool it took from a project's {@code .incus-spawn/tools/}. A
     * location only adds redaction, so a project-local file still has its own redacted but cannot
     * take away a trusted tool's (#765).
     */
    public static List<SecretLocation> locations(ToolDefLoader loader) {
        var all = locations(loader.allToolSetups());
        if (loader.projectLocalToolNames().isEmpty()) return all;
        var result = new ArrayList<>(all);
        result.addAll(locations(loader.trustedToolSetups()));
        return result.stream().distinct().sorted(Comparator.comparing(SecretLocation::path)).toList();
    }

    /**
     * Whether a config path names somewhere in {@code config.yaml}: a malformed one ({@code "."},
     * {@code "a..b"}, blank) names nothing a user could set.
     */
    public static boolean isNavigable(String path) {
        return !path.isBlank() && java.util.Arrays.stream(path.split("\\.", -1)).noneMatch(String::isBlank);
    }

    /** Testable overload: collect declared secret locations from a given tool set. */
    public static List<SecretLocation> locations(Map<String, ToolSetup> toolSetups) {
        var result = new ArrayList<SecretLocation>();
        for (var entry : toolSetups.entrySet()) {
            var proxy = entry.getValue().proxy();
            if (proxy == null) continue;
            for (var configEntry : proxy.getConfiguration().values()) {
                if (configEntry == null) continue;
                // A list's secret field, as the list's path and the field's leaf: the redactor
                // takes a declared leaf anywhere under its namespace, so every item's is covered
                configEntry.getForEach().forEach((key, field) -> {
                    if (field == null || !field.isSecret()) return;
                    var path = proxy.fullConfigPath(configEntry) + "." + field.fieldPath(key);
                    if (isNavigable(path)) {
                        result.add(new SecretLocation(path, entry.getKey(), field.getDescription()));
                    }
                });
                if (!configEntry.isSecret() || configEntry.isConfirm()) continue;
                var path = proxy.fullConfigPath(configEntry);
                // Dropping a malformed one here keeps one bad tool definition from failing the
                // whole bundle.
                if (!isNavigable(path)) continue;
                result.add(new SecretLocation(path, entry.getKey(), configEntry.getDescription()));
            }
        }
        result.sort(Comparator.comparing(SecretLocation::path));
        return List.copyOf(result);
    }

}
