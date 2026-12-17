package dev.incusspawn;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * isx deletes a host file through {@code HostFile.delete} (common {@code util}), whose first stage
 * says why the path is isx's to delete: inside one of its own directories, made by the same code,
 * or for a named reason while it is still the entry isx looked at (#3194, design/host-files.md).
 * The compiler cannot keep a {@code Files.deleteIfExists} out, so this test does: a delete appears
 * only in {@code HostFile} and in {@code FileTrees}, the walk its tree delete runs. Test sources
 * are not read: a test deletes in its own temporary directory.
 */
class HostFileDeleteGateTest {

    /**
     * The ways Java deletes a file, as far as source text shows them: {@code Files.delete} and
     * {@code deleteIfExists}, {@code FileTrees}' recursive deletes, a {@code java.io.File}'s
     * {@code delete} or {@code deleteOnExit} reached through {@code toFile()}, and
     * {@code deleteOnExit} anywhere. A {@code delete()} on a variable holding a {@code File} is not
     * seen, since it reads like any other {@code delete()}.
     */
    static final Pattern DELETES_A_FILE = Pattern.compile(
            "\\bFiles\\s*\\.\\s*(?:delete|deleteIfExists)\\s*\\("
                    + "|\\bFileTrees\\s*\\.\\s*delete\\w*\\s*\\("
                    + "|\\btoFile\\s*\\(\\s*\\)\\s*\\.\\s*delete\\s*\\("
                    + "|\\bdeleteOnExit\\s*\\("
                    + "|\\bimport\\s+static\\s+java\\s*\\.\\s*nio\\s*\\.\\s*file\\s*\\.\\s*Files\\s*\\.\\s*(?:delete\\w*|\\*)\\s*;");

    /** The delete itself, and the walk its tree delete runs. */
    private static final List<String> HELPERS = List.of(
            "common/src/main/java/dev/incusspawn/util/HostFile.java",
            "common/src/main/java/dev/incusspawn/FileTrees.java");

    @Test
    void hostFilesAreDeletedThroughHostFile() throws IOException {
        var strays = new StringBuilder();
        for (var source : RawOutputGateTest.sources("src/main/java").entrySet()) {
            var path = source.getKey();
            if (HELPERS.contains(path)) continue;
            var uses = RawOutputGateTest.lines(DELETES_A_FILE, RawOutputGateTest.blank(source.getValue()));
            if (!uses.isEmpty()) strays.append(path).append(" at lines ").append(uses).append('\n');
        }
        assertEquals("", strays.toString(),
                "delete a host file through HostFile.delete(path), which says why the path is isx's to delete:"
                        + " insideOwnDirectory(), under(root), madeHere() or because(why, seen)");
    }

    @Test
    void theGateSeesTheWaysToDeleteAFile() {
        var source = """
                Files.delete(path);
                Files.deleteIfExists(path);
                java.nio.file.Files.deleteIfExists(path);
                FileTrees.delete(root);
                FileTrees.deleteQuietlyGivingOwnerWrite(root);
                path.toFile().delete();
                file.deleteOnExit();
                import static java.nio.file.Files.deleteIfExists;
                import static java.nio.file.Files.*;
                incus.delete(name, true);
                volume.delete();
                HostFile.delete(path).madeHere().ifPresent();
                // Files.delete(path) in a comment
                String s = "Files.delete(";
                FileTrees.leadsToAny(dir, keep);
                """;
        assertEquals(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9),
                RawOutputGateTest.lines(DELETES_A_FILE, RawOutputGateTest.blank(source)));
    }
}
