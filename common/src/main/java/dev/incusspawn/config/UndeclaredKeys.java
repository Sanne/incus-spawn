package dev.incusspawn.config;

import io.hyperfoil.tools.jjq.mapper.JqAnyGetter;
import io.hyperfoil.tools.jjq.mapper.JqAnySetter;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Keeps the keys of {@code config.yaml} that a mapped class does not declare, so a save writes
 * them back rather than deleting them, and {@link UnreadConfigKeys} can name them (#1876).
 *
 * <p>The map is {@code transient} because the generated mapping counts any other field with a public
 * accessor as a known key, an inherited or {@code @JqIgnore} one too: a key named {@code extras} in
 * the file would be neither bound nor kept.
 */
abstract class UndeclaredKeys {
    private final transient Map<String, Object> extras = new LinkedHashMap<>();

    @JqAnySetter
    public void setExtra(String key, Object value) { extras.put(key, value); }

    @JqAnyGetter
    public Map<String, Object> getExtras() { return extras; }
}
