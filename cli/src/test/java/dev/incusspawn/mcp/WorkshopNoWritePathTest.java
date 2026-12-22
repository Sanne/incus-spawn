package dev.incusspawn.mcp;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a workshop agent can never do through the workshop server (#3338), pinned at the source
 * level as {@link McpNoWritePathTest} pins the package's: on top of that test, which reads these
 * files too, the workshop's files never apply a staged change, answer a read request in the
 * person's place, discard a session, branch or build, reach a coordinator's tools, or read
 * {@code mcp.yaml}. Its one write is the session's manifest, through the staging store's
 * proposal methods. A change that needs more changes the trust model, and should have to delete
 * a line here to happen.
 */
class WorkshopNoWritePathTest {

    private static final Path PACKAGE = Path.of("src/main/java/dev/incusspawn/mcp");

    /** Forbidden text, and the one workshop file (if any) allowed to contain it. */
    private static final Map<String, Set<String>> FORBIDDEN = Map.ofEntries(
            // Applying is the person's, on the host (isx workshop review)
            Map.entry("StagingApplier", Set.of()),
            Map.entry("applyReviewed", Set.of()),
            Map.entry("removeAppliedEntries", Set.of()),
            Map.entry("unstageAll", Set.of()),
            Map.entry("discardSession", Set.of()),
            Map.entry("updateCandidateYaml", Set.of()),
            Map.entry("createSession", Set.of()),
            // Answering a read request is the person's
            Map.entry("approveRead", Set.of()),
            Map.entry("denyRead", Set.of()),
            Map.entry("setReadTier", Set.of()),
            // No branch, build or instance change
            Map.entry("BranchFlow", Set.of()),
            Map.entry("BuildCommand", Set.of()),
            Map.entry("WorkshopReview", Set.of()),
            Map.entry("backend.create", Set.of()),
            Map.entry("backend.fork", Set.of()),
            Map.entry("backend.destroy", Set.of()),
            Map.entry("backend.stamp", Set.of()),
            Map.entry("backend.exec", Set.of()),
            Map.entry("backend.probe", Set.of()),
            Map.entry("backend.start", Set.of()),
            Map.entry("backend.stop", Set.of()),
            Map.entry("backend.giveSecret", Set.of()),
            // Never a coordinator's tools or policy
            Map.entry("McpTools", Set.of()),
            Map.entry("McpSession", Set.of()),
            Map.entry("Tasks", Set.of()),
            Map.entry("McpConfig", Set.of()),
            Map.entry("HostToolRunner", Set.of()),
            // Never the whole config, nor isx ask's dump of every definition
            Map.entry("tree()", Set.of()),
            Map.entry("HelpContext.definitions", Set.of()),
            Map.entry("HelpContext.documentation", Set.of()),
            Map.entry("redactConfig(config).yaml", Set.of()),
            // The only place it reads a host file, behind the definition-file check
            Map.entry("HostFile.read", Set.of("WorkshopTools.java")),
            // No host file written or removed, a tools/ or images/ file included (#3341): staging
            // writes the session's manifest alone, and the person's review writes the definitions
            Map.entry("HostFile.at", Set.of()),
            Map.entry("HostFile.delete", Set.of()),
            Map.entry("HostFile.forceDirectory", Set.of()),
            Map.entry("HostFile.remove", Set.of()),
            Map.entry("FileTrees", Set.of()),
            Map.entry("Files.write", Set.of()),
            Map.entry("Files.delete", Set.of()),
            Map.entry("Files.copy", Set.of()),
            Map.entry("Files.move", Set.of()),
            Map.entry("Files.create", Set.of()),
            Map.entry("Files.newOutputStream", Set.of()),
            Map.entry("Files.newBufferedWriter", Set.of()),
            Map.entry("Files.read", Set.of()),
            Map.entry("Files.newInputStream", Set.of()));

    private static List<Path> workshopSources() throws IOException {
        try (var files = Files.list(PACKAGE)) {
            return files.filter(p -> p.getFileName().toString().startsWith("Workshop") && p.toString().endsWith(".java"))
                    .sorted().toList();
        }
    }

    @Test
    void theWorkshopServerHasNoWritePathBeyondItsSessionAndRunsNothing() throws IOException {
        var sources = workshopSources();
        assertTrue(sources.size() >= 4, sources.toString());
        var violations = new ArrayList<String>();
        for (var source : sources) {
            var text = Files.readString(source);
            var file = source.getFileName().toString();
            FORBIDDEN.forEach((needle, allowedIn) -> {
                if (text.contains(needle) && !allowedIn.contains(file)) violations.add(file + " contains " + needle);
            });
        }
        assertEquals(List.of(), violations);
    }

    /** The tools the workshop serves are its own: none of a coordinator's names an instance to act on. */
    @Test
    void theWorkshopServesNoCoordinatorTool() {
        var names = new WorkshopTools(null, new FakeBackend(), null, null).all().stream().map(McpTool::name).toList();
        assertEquals(List.of("search_docs", "read_doc", "list_templates", "read_template", "list_tools", "read_tool",
                "list_accounts", "validate_template", "stage_template", "stage_delete_template", "validate_tool", "stage_tool",
                "stage_delete_tool", "list_staged", "unstage", "wait_for_read_answer"), names);
    }
}
