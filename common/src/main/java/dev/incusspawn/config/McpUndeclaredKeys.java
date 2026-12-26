package dev.incusspawn.config;

import java.util.ArrayList;
import java.util.List;

/**
 * The keys of {@code mcp.yaml} isx does not know, only to refuse them, and the retired ones, only
 * to name them; never written back.
 *
 * <p>{@code transient} for the reason {@link UndeclaredKeys}' map is: a key named {@code unknown} or
 * {@code retired} is refused like any other isx does not know (#1889). {@link #fromFile} is here
 * for the same reason.
 */
abstract class McpUndeclaredKeys {
    final transient List<String> unknown = new ArrayList<>();
    final transient List<String> retired = new ArrayList<>();
    /** Whether {@link McpConfig#load} read this from the file, rather than answering defaults for a missing one. */
    transient boolean fromFile;
}
