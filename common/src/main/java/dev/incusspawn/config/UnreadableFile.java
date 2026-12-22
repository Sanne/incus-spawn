package dev.incusspawn.config;

/**
 * Why the config.yaml a {@link SpawnConfig} stands for could not be read, or null when it was.
 * {@link SpawnConfig#load} reads such a file as empty, and {@link SpawnConfig#save} refuses to
 * write that empty configuration over it, which would drop every account the file holds (#2523).
 *
 * <p>{@code transient} for the reason {@link UndeclaredKeys}' map is: a key of that name in the file
 * is kept like any other.
 */
abstract class UnreadableFile extends UndeclaredKeys {
    transient String unreadable;

    /** Why config.yaml could not be read, or null when it was: then this configuration is an empty stand-in. */
    public String unreadableReason() {
        return unreadable;
    }
}
