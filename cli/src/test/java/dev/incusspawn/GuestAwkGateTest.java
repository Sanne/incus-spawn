package dev.incusspawn;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The Fedora base image has no awk, so a guest command that uses one fails quietly: its pipeline
 * exits 127, and a check warns falsely or a figure goes missing. That reached users twice (#3396,
 * #3445), and {@code FakeIncusDaemon} runs no shell to notice it (#3473).
 * A guest script is often a constant or a resource far from the exec that runs it, so this reads
 * every string literal and every resource of the three modules, not the exec calls alone. What runs
 * on the host, or brings its own awk, is in {@link #EXEMPT} with why; an entry that names no awk
 * any more fails too. A name put together at run time is not seen.
 */
class GuestAwkGateTest {

    /** An awk by any of its names. In a literal, the letter of a {@code \n} or {@code \t} may come right before it. */
    private static final Pattern AWK = Pattern.compile("(?:\\b|(?<=\\\\[nrt]))[gmn]?awk\\b");

    /** A whole-line comment of a shell script or a YAML file, but not a {@code #!} line. */
    private static final Pattern COMMENT_LINE = Pattern.compile("(?m)^[ \\t]*#(?!!).*$");

    /** Who may name awk, each with why. */
    private static final Map<String, String> EXEMPT = Map.of(
            "cli/src/main/java/dev/incusspawn/command/UfwScript.java", "edits the host's UFW rules, on the host",
            "cli/src/main/java/dev/incusspawn/command/HostSetup.java", "writes the host's sudoers entry, on the host",
            "common/src/main/resources/tools/orca.yaml", "installs gawk itself, which Orca's own scripts call");

    @Test
    void noGuestCommandUsesAwk() throws IOException {
        var strays = new StringBuilder();
        for (var text : texts().entrySet()) {
            if (EXEMPT.containsKey(text.getKey())) continue;
            var uses = uses(text.getValue());
            if (!uses.isEmpty()) strays.append(text.getKey()).append(" at lines ").append(uses).append('\n');
        }
        assertEquals("", strays.toString(),
                "the base image has no awk: use grep, sed, cut or the shell in a guest command;"
                        + " a file whose script runs on the host, or that installs awk, goes in EXEMPT with why");
    }

    @Test
    void everyExemptFileStillNamesAwk() throws IOException {
        var texts = texts();
        var unneeded = EXEMPT.keySet().stream().sorted()
                .filter(path -> !texts.containsKey(path) || uses(texts.get(path)).isEmpty()).toList();
        assertEquals(List.of(), unneeded, "drop these from EXEMPT: they no longer name awk");
    }

    @Test
    void theGateSeesAwkInLiteralsAndScriptsButNotInComments() {
        var source = """
                // awk in a comment
                /* and "awk" in a block */
                var a = "getent hosts x | awk '{print $1}'";
                var b = "set -e\\nawk 1 f; true\\ngawk 1 f";
                var c = List.of("/usr/bin/mawk", "nawk");
                var d = "hawk awkward";
                var e = \"""
                    # the base image has no awk
                    x=$(awk 1 f)
                    \""";
                """;
        assertEquals(List.of(3, 4, 4, 5, 5, 9), uses(literals(source)));
        assertEquals(List.of(1, 3), uses("#!/usr/bin/awk -f\n  # no awk here\n  - gawk\n"));
    }

    private static List<Integer> uses(String text) {
        return RawOutputGateTest.lines(AWK, COMMENT_LINE.matcher(text).replaceAll(""));
    }

    /** The Java source with its comments blanked and its literals kept. */
    private static String literals(String source) {
        return RawOutputGateTest.blankDecoded(RawOutputGateTest.unicodeDecoded(source), true);
    }

    /** Every main source, its comments blanked, and every main resource, by repository path. */
    private static Map<String, String> texts() throws IOException {
        var texts = new TreeMap<String, String>();
        RawOutputGateTest.sources("src/main/java").forEach((path, source) -> texts.put(path, literals(source)));
        var repo = RawOutputGateTest.repo();
        for (var module : List.of("cli", "common", "proxy")) {
            var resources = repo.resolve(module).resolve("src/main/resources");
            if (!Files.isDirectory(resources)) continue;
            try (var files = Files.walk(resources)) {
                for (var file : files.filter(Files::isRegularFile).toList()) {
                    texts.put(repo.relativize(file).toString().replace('\\', '/'), Files.readString(file));
                }
            }
        }
        return texts;
    }
}
