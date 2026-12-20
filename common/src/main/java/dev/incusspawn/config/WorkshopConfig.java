package dev.incusspawn.config;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * {@code workshop:} in config.yaml (#3335): host-side settings for {@code isx workshop}.
 *
 * <pre>
 * workshop:
 *   templates-dir: ~/incus-spawn-templates/images
 *   tools-dir: ~/incus-spawn-templates/tools
 * </pre>
 *
 * <p>Kept as the raw YAML value on {@link SpawnConfig}, like {@link Drivers} and
 * {@link GitIdentity}: a mistyped section must not fail the whole {@code config.yaml}. An unknown
 * key or wrong value is ignored with a warning and falls back to the defaults, so a typo never
 * redirects templates or tools silently.
 *
 * @param templatesDir configured default destination directory for new templates, or null for
 *                     {@code ~/.config/incus-spawn/images}
 * @param toolsDir     configured default destination directory for new tools (#3341), or null for
 *                     {@code ~/.config/incus-spawn/tools}
 */
public record WorkshopConfig(String templatesDir, String toolsDir) {

    /** The key in config.yaml. */
    public static final String KEY = "workshop";

    /** Keys accepted under {@code workshop:}; held equal to {@code site/schema/config.json} by {@code EditorSchemasTest}. */
    static final Set<String> KEYS = Set.of("templates-dir", "tools-dir");

    /** Default settings: new templates go to {@code ~/.config/incus-spawn/images}, new tools to its {@code tools}. */
    public static final WorkshopConfig DEFAULT = new WorkshopConfig(null, null);

    /** Only a templates directory set. */
    public WorkshopConfig(String templatesDir) {
        this(templatesDir, null);
    }

    /**
     * The workshop settings {@code raw} declares, or {@link #DEFAULT} when absent or wrong
     * (reported through {@code warn}).
     */
    static WorkshopConfig of(Object raw, Consumer<String> warn) {
        if (raw == null) return DEFAULT;
        if (!(raw instanceof Map<?, ?> map)) {
            warn.accept("Ignoring " + KEY + ": in config.yaml (expected templates-dir: or tools-dir: under it)");
            return DEFAULT;
        }
        for (var key : map.keySet()) {
            if (!KEYS.contains(String.valueOf(key))) {
                warn.accept("Ignoring " + KEY + ": in config.yaml: "
                        + MappedDefinition.unknownKey(key, List.copyOf(KEYS), " (expected templates-dir: or tools-dir:)"));
                return DEFAULT;
            }
        }
        try {
            return new WorkshopConfig(directory(map, "templates-dir"), directory(map, "tools-dir"));
        } catch (IllegalArgumentException refused) {
            warn.accept(refused.getMessage());
            return DEFAULT;
        }
    }

    /** The directory {@code key} names, or null when unset; refused, with why, when it is no path. */
    private static String directory(Map<?, ?> map, String key) {
        var rawDir = map.get(key);
        if (rawDir == null) return null;
        if (!(rawDir instanceof String s) || s.isBlank()) {
            throw new IllegalArgumentException("Ignoring " + KEY + "." + key + " in config.yaml (expected a directory path)");
        }
        var dir = s.strip();
        if (dir.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Ignoring " + KEY + "." + key + " in config.yaml: path holds a control character");
        }
        return dir;
    }

    /** The section as config.yaml holds it, or null when nothing is set. */
    Map<String, Object> toYaml() {
        var map = new LinkedHashMap<String, Object>();
        if (templatesDir != null && !templatesDir.isBlank()) map.put("templates-dir", templatesDir);
        if (toolsDir != null && !toolsDir.isBlank()) map.put("tools-dir", toolsDir);
        return map.isEmpty() ? null : map;
    }
}
