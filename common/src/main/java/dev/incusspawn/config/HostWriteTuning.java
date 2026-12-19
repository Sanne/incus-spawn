package dev.incusspawn.config;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * {@code host-write-tuning:} in config.yaml (#3370): whether {@code isx doctor} still offers to
 * write the host's write tuning, the sysctl half of docs/dev/MIGRATIONS.md "Host write tuning".
 *
 * <pre>
 * host-write-tuning:
 *   offer: false
 * </pre>
 *
 * <p>Doctor writes {@code offer: false} when a person declines; removing the section brings the
 * offer back. Kept as the raw YAML value on {@link SpawnConfig}, like {@link WorkshopConfig}: a
 * mistyped section must not fail the whole {@code config.yaml}. An unknown key or a wrong value is
 * ignored with a warning and reads as the default, which offers.
 */
public record HostWriteTuning(boolean offer) {

    /** The key in config.yaml. */
    public static final String KEY = "host-write-tuning";

    /** Keys accepted under {@code host-write-tuning:}; held equal to {@code site/schema/config.json} by {@code EditorSchemasTest}. */
    static final Set<String> KEYS = Set.of("offer");

    /** The default: doctor offers the tuning. */
    public static final HostWriteTuning OFFER = new HostWriteTuning(true);

    /** What a person's no is kept as. */
    public static final HostWriteTuning DECLINED = new HostWriteTuning(false);

    static HostWriteTuning of(Object raw, Consumer<String> warn) {
        if (raw == null) return OFFER;
        if (!(raw instanceof Map<?, ?> map)) {
            warn.accept("Ignoring " + KEY + ": in config.yaml (expected offer: under it)");
            return OFFER;
        }
        for (var key : map.keySet()) {
            if (!KEYS.contains(String.valueOf(key))) {
                warn.accept("Ignoring " + KEY + ": in config.yaml: "
                        + MappedDefinition.unknownKey(key, List.copyOf(KEYS), " (expected offer:)"));
                return OFFER;
            }
        }
        var offer = map.get("offer");
        if (offer == null || Boolean.TRUE.equals(offer)) return OFFER;
        if (Boolean.FALSE.equals(offer)) return DECLINED;
        warn.accept("Ignoring " + KEY + ".offer in config.yaml (expected true or false)");
        return OFFER;
    }

    /** The section as config.yaml holds it, or null when it holds only the default. */
    Map<String, Object> toYaml() {
        if (offer) return null;
        var map = new LinkedHashMap<String, Object>();
        map.put("offer", false);
        return map;
    }
}
