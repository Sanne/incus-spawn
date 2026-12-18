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
 * </pre>
 *
 * <p>Kept as the raw YAML value on {@link SpawnConfig}, like {@link Drivers} and
 * {@link GitIdentity}: a mistyped section must not fail the whole {@code config.yaml}. An unknown
 * key or wrong value is ignored with a warning and falls back to the defaults, so a typo never
 * redirects templates silently.
 *
 * @param templatesDir configured default destination directory for new templates, or null for
 *                     {@code ~/.config/incus-spawn/images}
 */
public record WorkshopConfig(String templatesDir) {

    /** The key in config.yaml. */
    public static final String KEY = "workshop";

    /** Keys accepted under {@code workshop:}; held equal to {@code site/schema/config.json} by {@code EditorSchemasTest}. */
    static final Set<String> KEYS = Set.of("templates-dir");

    /** Default settings: new templates go to {@code ~/.config/incus-spawn/images}. */
    public static final WorkshopConfig DEFAULT = new WorkshopConfig(null);

    /**
     * The workshop settings {@code raw} declares, or {@link #DEFAULT} when absent or wrong
     * (reported through {@code warn}).
     */
    static WorkshopConfig of(Object raw, Consumer<String> warn) {
        if (raw == null) return DEFAULT;
        if (!(raw instanceof Map<?, ?> map)) {
            warn.accept("Ignoring " + KEY + ": in config.yaml (expected templates-dir: under it)");
            return DEFAULT;
        }
        for (var key : map.keySet()) {
            if (!KEYS.contains(String.valueOf(key))) {
                warn.accept("Ignoring " + KEY + ": in config.yaml: "
                        + MappedDefinition.unknownKey(key, List.copyOf(KEYS), " (expected templates-dir:)"));
                return DEFAULT;
            }
        }
        var rawDir = map.get("templates-dir");
        if (rawDir == null) return DEFAULT;
        if (!(rawDir instanceof String s) || s.isBlank()) {
            warn.accept("Ignoring " + KEY + ".templates-dir in config.yaml (expected a directory path)");
            return DEFAULT;
        }
        var dir = s.strip();
        if (dir.chars().anyMatch(Character::isISOControl)) {
            warn.accept("Ignoring " + KEY + ".templates-dir in config.yaml: path holds a control character");
            return DEFAULT;
        }
        return new WorkshopConfig(dir);
    }

    /** The section as config.yaml holds it, or null when nothing is set. */
    Map<String, Object> toYaml() {
        if (templatesDir == null || templatesDir.isBlank()) return null;
        var map = new LinkedHashMap<String, Object>();
        map.put("templates-dir", templatesDir);
        return map;
    }
}
