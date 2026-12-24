package dev.incusspawn.config;

import dev.incusspawn.util.MemorySize;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * {@code vm:} in config.yaml (#3568): how isx sizes the VM that runs Incus on macOS.
 *
 * <pre>
 * vm:
 *   memory: 50%      # a share of this computer's RAM, or a size such as 20GiB
 * </pre>
 *
 * <p>Kept as the raw YAML value on {@link SpawnConfig}, like {@link WorkshopConfig}: a mistyped
 * section must not fail the whole {@code config.yaml}. An unknown key or a value that is not a size
 * is ignored with a warning, and the VM then gets the default size. Whether a size fits this
 * computer is for {@code VmManager} to say, which knows the computer's RAM.
 *
 * @param memory the size as written, which {@link MemorySize#ofLimit} reads; null for the default
 */
public record VmConfig(String memory) {

    /** The key in config.yaml. */
    public static final String KEY = "vm";

    /** Keys accepted under {@code vm:}; held equal to {@code site/schema/config.json} by {@code EditorSchemasTest}. */
    static final Set<String> KEYS = Set.of("memory");

    /** No setting: isx sizes the VM itself. */
    public static final VmConfig DEFAULT = new VmConfig(null);

    static VmConfig of(Object raw, Consumer<String> warn) {
        if (raw == null) return DEFAULT;
        if (!(raw instanceof Map<?, ?> map)) {
            warn.accept("Ignoring " + KEY + ": in config.yaml (expected memory: under it)");
            return DEFAULT;
        }
        for (var key : map.keySet()) {
            if (!KEYS.contains(String.valueOf(key))) {
                warn.accept("Ignoring " + KEY + ": in config.yaml: "
                        + MappedDefinition.unknownKey(key, List.copyOf(KEYS), " (expected memory:)"));
                return DEFAULT;
            }
        }
        var memory = map.get("memory");
        if (memory == null) return DEFAULT;
        if (!(memory instanceof String text) || !isSize(text)) {
            warn.accept("Ignoring " + KEY + ".memory: " + memory + " in config.yaml (expected a share of this computer's RAM,"
                    + " such as 50%, or a size with its unit, such as 20GiB)");
            return DEFAULT;
        }
        return new VmConfig(text.strip());
    }

    /** Whether {@code memory:} takes {@code text}: a share, or a size with its unit. */
    public static boolean isSize(String text) {
        // A bare number would be bytes, which nobody means here. 1 stands in for the RAM: only the form is checked.
        return MemorySize.ofLimit(text, 1) >= 0 && !text.strip().chars().allMatch(Character::isDigit);
    }

    /** The section as config.yaml holds it, or null when it sets nothing. */
    Map<String, Object> toYaml() {
        return memory == null ? null : Map.of("memory", memory);
    }
}
