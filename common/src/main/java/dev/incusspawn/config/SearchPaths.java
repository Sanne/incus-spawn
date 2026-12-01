package dev.incusspawn.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Which of config.yaml's {@code searchPaths} gives isx nothing to read (#2848). isx reads a search
 * path only through its {@code images/} and {@code tools/} subdirectories, so a directory without
 * either, or one that does not exist, is skipped; these say so, rather than leaving a person to
 * wonder where their templates went.
 */
public final class SearchPaths {

    private SearchPaths() {}

    /** Why each of {@code searchPaths} holds no definitions isx reads, in their order; empty when each does. */
    public static List<String> problems(List<String> searchPaths) {
        return searchPaths.stream()
                .map(path -> problem(path, Path.of(HostResourceSetup.expandHostTilde(path))))
                .filter(Objects::nonNull)
                .toList();
    }

    /** Why the search path {@code named} as written, found at {@code dir}, holds no definitions, or null. */
    static String problem(String named, Path dir) {
        if (!Files.isDirectory(dir)) {
            var what = Files.exists(dir) ? "is not a directory" : "does not exist";
            return "Search path " + named + " in config.yaml " + what + ", so isx does not read any templates or tools from it";
        }
        if (Files.isDirectory(dir.resolve("images")) || Files.isDirectory(dir.resolve("tools"))) return null;
        var problem = "Search path " + named + " in config.yaml has neither an images/ directory for templates"
                + " nor a tools/ directory for tools, so isx does not read anything from it";
        return holdsYaml(dir) ? problem + ". Move the .yaml files at its top level into images/ or tools/." : problem;
    }

    private static boolean holdsYaml(Path dir) {
        try (var entries = Files.list(dir)) {
            return entries.anyMatch(p -> {
                var name = p.getFileName().toString();
                return (name.endsWith(".yaml") || name.endsWith(".yml")) && Files.isRegularFile(p);
            });
        } catch (IOException e) {
            return false;
        }
    }
}
