package dev.incusspawn;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * isx deletes a host file through {@code HostFile.delete} (common {@code util}), whose first stage
 * says why the path is isx's to delete: inside one of its own directories, made by the same code,
 * or for a named reason while it is still the entry isx looked at (#3194, design/host-files.md).
 * The compiler cannot keep a {@code Files.deleteIfExists} out, so this test does: a delete appears
 * only in {@code HostFile}, in {@code FileTrees}, the walk its tree delete runs, and in the files
 * {@link #EXEMPT} names, each with why. An entry that no longer deletes a file itself fails too, so
 * the list only shrinks. Test sources are not read: a test deletes in its own temporary directory.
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

    private static final String NOT_YET = " (not moved to HostFile.delete yet, #3194)";
    /** Evicts or replaces entries of a cache in isx's cache directory, at a rate a real-path check would show in. */
    private static final String CACHE = "evicts or replaces entries of a cache in isx's cache directory" + NOT_YET;
    /** Removes a scratch file, staging directory or temporary copy the same code made. */
    private static final String SCRATCH = "removes a scratch file, a staging directory or a temporary copy it made" + NOT_YET;
    /** Removes a file of its own in isx's state or configuration directory. */
    private static final String OWN = "removes a file of its own in isx's state or configuration directory" + NOT_YET;
    /** Removes a file isx wrote outside its own directories, such as a service unit, a launch agent or another program's entry. */
    private static final String OUTSIDE = "removes a file isx wrote outside its own directories, which needs a check that it is still isx's" + NOT_YET;

    /** Who may still delete a file without {@code HostFile.delete}, each with why. */
    static final Map<String, String> EXEMPT = Map.ofEntries(
            Map.entry("cli/src/main/java/dev/incusspawn/command/BuildCommand.java", SCRATCH),
            Map.entry("cli/src/main/java/dev/incusspawn/command/DoctorCommand.java", SCRATCH),
            Map.entry("cli/src/main/java/dev/incusspawn/command/HostSetup.java", OWN),
            Map.entry("cli/src/main/java/dev/incusspawn/command/KeptReads.java", SCRATCH),
            Map.entry("cli/src/main/java/dev/incusspawn/command/SessionMerge.java", CACHE),
            Map.entry("cli/src/main/java/dev/incusspawn/command/SkillInstaller.java", SCRATCH),
            Map.entry("cli/src/main/java/dev/incusspawn/command/SupportBundle.java", SCRATCH),
            Map.entry("cli/src/main/java/dev/incusspawn/command/ToolsCommand.java",
                    "removes a tool file the person was editing, in a directory that may be a search path" + NOT_YET),
            Map.entry("cli/src/main/java/dev/incusspawn/command/UpdateBaseCommand.java", SCRATCH),
            Map.entry("cli/src/main/java/dev/incusspawn/tui/FlockInstanceLockManager.java", OWN),
            Map.entry("cli/src/main/java/dev/incusspawn/tui/TerminalThemeDetector.java", CACHE),
            Map.entry("cli/src/main/java/dev/incusspawn/tui/Tui.java", SCRATCH),
            Map.entry("common/src/main/java/dev/incusspawn/git/AutoRemoteService.java", OWN),
            Map.entry("common/src/main/java/dev/incusspawn/git/GitPreparation.java", CACHE),
            Map.entry("common/src/main/java/dev/incusspawn/git/PreparationGit.java", SCRATCH),
            Map.entry("common/src/main/java/dev/incusspawn/incus/VmAgentFailure.java", OWN),
            Map.entry("common/src/main/java/dev/incusspawn/lifecycle/HcIntegration.java", OWN),
            Map.entry("common/src/main/java/dev/incusspawn/lifecycle/HerdrIntegration.java", OWN),
            Map.entry("common/src/main/java/dev/incusspawn/lifecycle/RexIntegration.java", OWN),
            Map.entry("common/src/main/java/dev/incusspawn/lifecycle/ZmxSocketForward.java", OWN),
            Map.entry("common/src/main/java/dev/incusspawn/proxy/CertificateAuthority.java", OWN),
            Map.entry("common/src/main/java/dev/incusspawn/proxy/EventLogFold.java", OWN),
            Map.entry("common/src/main/java/dev/incusspawn/proxy/HostRouteSecret.java", OWN),
            Map.entry("common/src/main/java/dev/incusspawn/proxy/ProxyService.java", OUTSIDE),
            Map.entry("common/src/main/java/dev/incusspawn/proxy/SessionStore.java", OWN),
            Map.entry("common/src/main/java/dev/incusspawn/tool/DownloadCache.java", CACHE),
            Map.entry("common/src/main/java/dev/incusspawn/tool/PinnedSkills.java", CACHE),
            Map.entry("common/src/main/java/dev/incusspawn/tool/SkillsCache.java", CACHE),
            Map.entry("common/src/main/java/dev/incusspawn/tool/YamlToolSetup.java", SCRATCH),
            Map.entry("common/src/main/java/dev/incusspawn/util/MacKeychainTrust.java", SCRATCH),
            Map.entry("common/src/main/java/dev/incusspawn/util/RootFile.java", SCRATCH),
            Map.entry("common/src/main/java/dev/incusspawn/vm/VmManager.java", OWN),
            Map.entry("proxy/src/main/java/dev/incusspawn/proxy/ArtifactCacheHandler.java", CACHE),
            Map.entry("proxy/src/main/java/dev/incusspawn/proxy/ConfirmedCacheHandler.java", CACHE),
            Map.entry("proxy/src/main/java/dev/incusspawn/proxy/ConfirmedCacheStore.java", CACHE),
            Map.entry("proxy/src/main/java/dev/incusspawn/proxy/EventLog.java", OWN),
            Map.entry("proxy/src/main/java/dev/incusspawn/proxy/ManifestCache.java", CACHE),
            Map.entry("proxy/src/main/java/dev/incusspawn/proxy/PrivatePartitions.java", CACHE),
            Map.entry("proxy/src/main/java/dev/incusspawn/proxy/SpoolStore.java", CACHE),
            Map.entry("proxy/src/main/java/dev/incusspawn/proxy/VerifiedArtifactStore.java", CACHE));

    @Test
    void hostFilesAreDeletedThroughHostFile() throws IOException {
        var strays = new StringBuilder();
        for (var source : RawOutputGateTest.sources("src/main/java").entrySet()) {
            var path = source.getKey();
            if (HELPERS.contains(path) || EXEMPT.containsKey(path)) continue;
            var uses = RawOutputGateTest.lines(DELETES_A_FILE, RawOutputGateTest.blank(source.getValue()));
            if (!uses.isEmpty()) strays.append(path).append(" at lines ").append(uses).append('\n');
        }
        assertEquals("", strays.toString(),
                "delete a host file through HostFile.delete(path), which says why the path is isx's to delete:"
                        + " insideOwnDirectory(), madeHere() or because(why, seen); a file that cannot yet goes in EXEMPT with why");
    }

    @Test
    void everyExemptFileStillDeletesAFileItself() throws IOException {
        var sources = RawOutputGateTest.sources("src/main/java");
        var unneeded = new StringBuilder();
        for (var path : new TreeMap<>(EXEMPT).keySet()) {
            var source = sources.get(path);
            if (source == null || RawOutputGateTest.lines(DELETES_A_FILE, RawOutputGateTest.blank(source)).isEmpty()) {
                unneeded.append(path).append('\n');
            }
        }
        assertEquals("", unneeded.toString(), "drop these from EXEMPT: they no longer delete a file themselves");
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
