package dev.incusspawn;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The build writes a line about a section through that section's handle (#1935).
 * A static {@code BuildOutput.step}, {@code note} and the like lands wherever the cursor happens
 * to be, which is how a note about the Tools group once printed after the DNS check, outside the
 * group it was about. So on the build path a line inside a section goes through the
 * {@code Output.Group} the section's code holds ({@code group.stepStart}, {@code group.note}),
 * and a tool setup reports its progress only through the group it is handed
 * ({@code ToolSetup.install(Container, Map, Map, Output.Group)}).
 * Code that plans a build returns data and prints nothing; its warnings go through
 * {@code Warnings.warn}. Comments and string contents are not scanned.
 */
class SectionOutputGateTest {

    /** A static call of a line-level kind: what may print outside the section it is about. */
    private static final Pattern SECTION_LINE = Pattern.compile(
            "\\bBuildOutput\\s*(?:\\.|::)\\s*(?:step|stepStart|stepDone|stepNote|stepProgress|stepWarn|stepBreak|stepFail"
                    + "|note|list|ok|liveStep)\\b");

    /** Any use of {@code BuildOutput}, for the code that only plans. */
    private static final Pattern ANY_OUTPUT = Pattern.compile("\\bBuildOutput\\s*(?:\\.|::)");

    /**
     * The build path's files that still make static line-level calls, each with how many it may
     * make, and the commands the gate covers next (branch, start, update-all). The count only goes
     * down: a file that makes more fails, and one that makes fewer fails until its count here is
     * lowered, so a line moved onto a handle cannot come back. The build's calls left are mostly
     * its own steps directly under its header, which belong to no group.
     */
    private static final Map<String, Integer> BUILD_PATH = Map.ofEntries(
            Map.entry("cli/src/main/java/dev/incusspawn/command/BuildCommand.java", 47),
            Map.entry("cli/src/main/java/dev/incusspawn/command/GuestProvisioning.java", 7),
            Map.entry("cli/src/main/java/dev/incusspawn/command/GuestFlushes.java", 6),
            Map.entry("cli/src/main/java/dev/incusspawn/command/BuildProgress.java", 3),
            Map.entry("cli/src/main/java/dev/incusspawn/command/RepoCloner.java", 1),
            Map.entry("cli/src/main/java/dev/incusspawn/command/SkillInstaller.java", 0),
            Map.entry("cli/src/main/java/dev/incusspawn/command/McpServerRegistration.java", 0),
            Map.entry("common/src/main/java/dev/incusspawn/tool/ToolVerifier.java", 0),
            Map.entry("common/src/main/java/dev/incusspawn/tool/NpmGlobalInstall.java", 0),
            Map.entry("cli/src/main/java/dev/incusspawn/command/BranchCommand.java", 4),
            Map.entry("cli/src/main/java/dev/incusspawn/command/StartCommand.java", 0),
            Map.entry("cli/src/main/java/dev/incusspawn/command/UpdateAllCommand.java", 7));

    /** Every tool's setup, a built-in Java tool's or the YAML tools', which runs inside its step of the Tools group. */
    private static final Pattern TOOL_SETUP = Pattern.compile("common/src/main/java/dev/incusspawn/tool/[^/]*Setup\\.java");

    /** The code that plans a build: it resolves and returns data, and the code that renders a section prints it. */
    private static final List<String> PLANNING = List.of(
            "cli/src/main/java/dev/incusspawn/command/BuildTools.java",
            "cli/src/main/java/dev/incusspawn/command/BuildDownloads.java",
            "common/src/main/java/dev/incusspawn/tool/ToolDefLoader.java",
            "common/src/main/java/dev/incusspawn/tool/ChainParameters.java",
            "common/src/main/java/dev/incusspawn/config/LayeredDefinitions.java",
            "common/src/main/java/dev/incusspawn/config/ImageDef.java");

    @Test
    void theBuildPathWritesASectionsLinesThroughItsHandle() throws IOException {
        var failures = new StringBuilder();
        for (var entry : new TreeMap<>(BUILD_PATH).entrySet()) {
            var found = calls(entry.getKey(), SECTION_LINE);
            if (found.size() > entry.getValue()) {
                failures.append(entry.getKey()).append(": ").append(found.size()).append(" static line-level calls, ")
                        .append(entry.getValue()).append(" allowed, at lines ").append(found).append('\n');
            } else if (found.size() < entry.getValue()) {
                failures.append(entry.getKey()).append(": lower its count in BUILD_PATH to ").append(found.size())
                        .append(", so the line moved onto a handle cannot come back\n");
            }
        }
        assertEquals("", failures.toString(),
                "write a line inside a section through the group that section's code holds (group.step, group.note),"
                        + " never the static BuildOutput call (.claude/rules/terminal-output.md)");
    }

    @Test
    void aToolSetupReportsOnlyThroughTheGroupItIsHanded() throws IOException {
        var failures = new StringBuilder();
        try (Stream<java.nio.file.Path> files = Files.list(RawOutputGateTest.repo().resolve("common/src/main/java/dev/incusspawn/tool"))) {
            for (var path : files.map(f -> RawOutputGateTest.repo().relativize(f).toString()).sorted().toList()) {
                if (!TOOL_SETUP.matcher(path).matches()) continue;
                var found = calls(path, SECTION_LINE);
                if (!found.isEmpty()) failures.append(path).append(": static line-level calls at lines ").append(found).append('\n');
            }
        }
        assertEquals("", failures.toString(),
                "a setup runs inside the build's step for its tool: report progress through the Output.Group"
                        + " install and reconfigure are handed (tools.stepProgress), and never label the step");
    }

    @Test
    void planningCodePrintsNothing() throws IOException {
        var failures = new StringBuilder();
        for (var path : PLANNING) {
            var found = calls(path, ANY_OUTPUT);
            if (!found.isEmpty()) failures.append(path).append(": BuildOutput at lines ").append(found).append('\n');
        }
        assertEquals("", failures.toString(),
                "planning returns data for the section that renders it, and warns through Warnings.warn");
    }

    /** The one-based lines of {@code path} where {@code pattern} matches its code. */
    private static List<Integer> calls(String path, Pattern pattern) throws IOException {
        var file = RawOutputGateTest.repo().resolve(path);
        if (!Files.exists(file)) throw new AssertionError(path + " is gone: update SectionOutputGateTest");
        var code = RawOutputGateTest.blank(Files.readString(file));
        return pattern.matcher(code).results()
                .map(m -> (int) code.substring(0, m.start()).chars().filter(c -> c == '\n').count() + 1)
                .toList();
    }
}
