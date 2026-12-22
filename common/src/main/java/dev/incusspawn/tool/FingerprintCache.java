package dev.incusspawn.tool;

import dev.incusspawn.config.MappedDefinition;

/**
 * The {@link ToolDef#contentFingerprint()} once computed.
 *
 * <p>{@code transient}, so the generated mapping does not count it as a known key: a key named
 * {@code cachedFingerprint} in a tool gets the unknown-key warning (#1889).
 */
abstract class FingerprintCache extends MappedDefinition {
    private transient volatile String cachedFingerprint;

    String cachedFingerprint() { return cachedFingerprint; }
    void cacheFingerprint(String fingerprint) { cachedFingerprint = fingerprint; }
}
