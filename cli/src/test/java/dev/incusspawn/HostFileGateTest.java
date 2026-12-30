package dev.incusspawn;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * isx writes a file of its own on the host through {@code HostFile} (common {@code util}), whose
 * staged builder makes durability, links, mode, and replace-or-create each a choice, and whose
 * failures name the file and the command that fixes it (#3114, design/host-files.md).
 * The compiler cannot keep a {@code Files.writeString} out, so this test does: a write to a file,
 * an {@code ATOMIC_MOVE} or a hand-made {@code link(2)} appears only in {@code HostFile} and in the
 * files {@link #EXEMPT} names, each with why. An entry that no longer writes a file itself fails
 * too, so the list only shrinks.
 */
class HostFileGateTest {

    /**
     * The ways Java writes a file's bytes, renames one over another with {@code ATOMIC_MOVE}, or links
     * one into place, as far as source text shows them: a {@code PrintWriter} or {@code PrintStream}
     * is a file's only when its first argument is a literal name, a {@code new File} or a
     * {@code toFile()}, since one built on a stream or writer looks the same. A {@code FileChannel.open}
     * or {@code Files.newByteChannel} is a write when its statement names an option that writes;
     * one whose options are held in a constant is not seen. Every {@code Files.copy} is matched
     * (design/host-files.md).
     */
    static final Pattern WRITES_A_FILE = Pattern.compile(
            "\\bATOMIC_MOVE\\b"
                    + "|\\bFiles\\s*\\.\\s*(?:writeString|write|newOutputStream|newBufferedWriter|createLink)\\s*\\("
                    + "|\\bnew\\s+(?:java\\.io\\.)?(?:FileOutputStream|FileWriter|RandomAccessFile)\\b"
                    + "|\\b(?:FileChannel\\s*\\.\\s*open|Files\\s*\\.\\s*newByteChannel)\\s*\\("
                    + "(?=[^;]*\\b(?:WRITE|APPEND|CREATE|CREATE_NEW|TRUNCATE_EXISTING)\\b)"
                    + "|\\bFiles\\s*\\.\\s*copy\\s*\\("
                    + "|\\bnew\\s+(?:java\\.io\\.)?Print(?:Writer|Stream)\\s*\\(\\s*"
                    + "(?:\"|new\\s+(?:java\\.io\\.)?File\\s*\\(|(?:[\\w.]|\\([^()]*\\))+\\s*\\.\\s*toFile\\s*\\(\\s*\\)\\s*[,)])");

    private static final String HELPER = "common/src/main/java/dev/incusspawn/util/HostFile.java";

    /** A lock file, opened for flock: nothing reads what it holds. */
    private static final String LOCK = "opens a lock file for flock, whose content nothing reads";
    /** A large or streamed cache, verified on read, where a sync would cost throughput. */
    private static final String CACHE = "a large or streamed cache, verified on read (#3114 group F)";
    /** An append-only log, or a diagnostic report written once for a person to read. */
    private static final String LOG = "an append-only log or a diagnostic report (#3114 group G)";
    /** The VM's disks and kernel: sparse files grown to size, and an unpacked disk checked before its rename. */
    private static final String VM_DISKS = "makes the VM's sparse disk images and checks an unpacked disk before its rename, which HostFile's content cannot";
    /** Fills a directory that is published whole by a rename, or input a program it runs reads once. */
    private static final String STAGING = "fills a staging or scratch directory published whole, or a program's input";

    /** Who may still write a file without {@code HostFile}, each with why. */
    static final Map<String, String> EXEMPT = Map.ofEntries(
            Map.entry("cli/src/main/java/dev/incusspawn/command/BuildCommand.java", LOG),
            Map.entry("cli/src/main/java/dev/incusspawn/command/BuildLog.java", LOG),
            Map.entry("cli/src/main/java/dev/incusspawn/command/SupportBundle.java", STAGING),
            Map.entry("cli/src/main/java/dev/incusspawn/tui/FlockInstanceLockManager.java", LOCK),
            Map.entry("cli/src/main/java/dev/incusspawn/mcp/StdioGuard.java",
                    "points System.out at standard error's descriptor, not at a file"),
            Map.entry("common/src/main/java/dev/incusspawn/git/GitPreparation.java", STAGING),
            Map.entry("common/src/main/java/dev/incusspawn/git/PreparationCache.java", STAGING),
            Map.entry("common/src/main/java/dev/incusspawn/incus/VmAgentFailure.java", LOG),
            Map.entry("common/src/main/java/dev/incusspawn/lifecycle/ZmxSocketForward.java",
                    "hard-links a guest's socket, checks the new entry and renames it into place: an inode, not content (#1832)"),
            Map.entry("common/src/main/java/dev/incusspawn/proxy/ApiTrafficLog.java", LOG),
            Map.entry("common/src/main/java/dev/incusspawn/proxy/SessionStore.java", LOCK),
            Map.entry("common/src/main/java/dev/incusspawn/tool/DownloadCache.java", CACHE),
            Map.entry("common/src/main/java/dev/incusspawn/tool/LocalSkills.java", STAGING),
            Map.entry("common/src/main/java/dev/incusspawn/tool/PinnedSkills.java", STAGING),
            Map.entry("common/src/main/java/dev/incusspawn/tool/YamlToolSetup.java", STAGING),
            Map.entry("common/src/main/java/dev/incusspawn/util/HostLock.java", LOCK),
            Map.entry("common/src/main/java/dev/incusspawn/util/RollingLog.java", LOG),
            Map.entry("common/src/main/java/dev/incusspawn/vm/VmManager.java", VM_DISKS),
            Map.entry("proxy/src/main/java/dev/incusspawn/proxy/ArtifactCacheHandler.java", CACHE),
            Map.entry("proxy/src/main/java/dev/incusspawn/proxy/ConfirmedCacheStore.java", CACHE),
            Map.entry("proxy/src/main/java/dev/incusspawn/proxy/EventLog.java", LOG),
            Map.entry("proxy/src/main/java/dev/incusspawn/proxy/ManifestCache.java", CACHE),
            Map.entry("proxy/src/main/java/dev/incusspawn/proxy/VerifiedArtifactStore.java", CACHE));

    /**
     * A temporary file or directory made in a directory the caller names. One whose first argument is
     * a literal prefix is in the system's temporary directory, which the system cleans.
     */
    static final Pattern MAKES_A_TEMPORARY = Pattern.compile(
            "\\bFiles\\s*\\.\\s*createTemp(?:File|Directory)\\s*\\(\\s*(?!\")");

    /**
     * Who may make a temporary file or directory of its own, each with what deletes it after isx
     * was killed. The same leftover was fixed four times, a place at a time (#3650).
     */
    static final Map<String, String> TEMPORARIES = Map.ofEntries(
            Map.entry("cli/src/main/java/dev/incusspawn/command/ConfigBackup.java",
                    "nothing, on purpose: it holds the credentials, so it is not hidden and the person deletes it"),
            Map.entry("common/src/main/java/dev/incusspawn/lifecycle/ZmxSocketForward.java",
                    "the system: it is in the runtime directory or /tmp"),
            Map.entry("common/src/main/java/dev/incusspawn/proxy/HostRouteSecret.java",
                    "nothing: an empty file, there only while its owner is read"),
            Map.entry("common/src/main/java/dev/incusspawn/ssh/SshKeyManager.java",
                    "removeStaleStaging, before the next key is made"),
            Map.entry("common/src/main/java/dev/incusspawn/tool/DownloadCache.java",
                    "sweep, at the cache's next use"),
            Map.entry("common/src/main/java/dev/incusspawn/tool/PinnedSkills.java",
                    "isx clean cache: at most one pack's skill, of text"),
            Map.entry("common/src/main/java/dev/incusspawn/util/MacKeychainTrust.java",
                    "the system: it is in the system's temporary directory"),
            Map.entry("proxy/src/main/java/dev/incusspawn/proxy/ArtifactCacheHandler.java",
                    "deleteTrash, at the proxy's next start: the directory it is in goes whole"),
            Map.entry("proxy/src/main/java/dev/incusspawn/proxy/CacheTemps.java",
                    "its sweep, which takes the names from the same list"),
            Map.entry("proxy/src/main/java/dev/incusspawn/proxy/ConfirmedCacheStore.java",
                    "evict, by the ending every one of them has"));

    @Test
    void aTemporaryFileSaysWhatDeletesItAfterAKill() throws IOException {
        var made = new java.util.TreeSet<String>();
        for (var source : RawOutputGateTest.sources("src/main/java").entrySet()) {
            if (!source.getKey().equals(HELPER)
                    && !RawOutputGateTest.lines(MAKES_A_TEMPORARY, RawOutputGateTest.blank(source.getValue())).isEmpty()) {
                made.add(source.getKey());
            }
        }
        assertEquals(String.join("\n", new java.util.TreeSet<>(TEMPORARIES.keySet())), String.join("\n", made),
                "write the file through HostFile.at(file), whose next write deletes what a killed one left;"
                        + " code that cannot goes in TEMPORARIES with what deletes its leftovers, and one that no longer"
                        + " makes any is dropped from it");
    }

    @Test
    void theGateSeesATemporaryMadeInANamedDirectory() {
        var source = """
                Files.createTempFile(dir, ".x-", ".tmp");
                java.nio.file.Files.createTempDirectory(target.getParent(),
                        ".staging-");
                Files.createTempDirectory("isx-doctor-");
                // Files.createTempFile(dir, "in a comment", null)
                """;
        assertEquals(List.of(1, 2),
                RawOutputGateTest.lines(MAKES_A_TEMPORARY, RawOutputGateTest.blank(source)));
    }

    @Test
    void hostFilesAreWrittenThroughHostFile() throws IOException {
        var strays = new StringBuilder();
        for (var source : RawOutputGateTest.sources("src/main/java").entrySet()) {
            var path = source.getKey();
            if (path.equals(HELPER) || EXEMPT.containsKey(path)) continue;
            var uses = RawOutputGateTest.lines(WRITES_A_FILE, RawOutputGateTest.blank(source.getValue()));
            if (!uses.isEmpty()) strays.append(path).append(" at lines ").append(uses).append('\n');
        }
        assertEquals("", strays.toString(),
                "write a host file through HostFile.at(file), which makes its durability, links and mode a choice"
                        + " and words what to do when it fails; a file that cannot yet goes in EXEMPT with why");
    }

    @Test
    void everyExemptFileStillWritesAFileItself() throws IOException {
        var sources = RawOutputGateTest.sources("src/main/java");
        var unneeded = new StringBuilder();
        for (var path : new TreeMap<>(EXEMPT).keySet()) {
            var source = sources.get(path);
            if (source == null || RawOutputGateTest.lines(WRITES_A_FILE, RawOutputGateTest.blank(source)).isEmpty()) {
                unneeded.append(path).append('\n');
            }
        }
        assertEquals("", unneeded.toString(), "drop these from EXEMPT: they no longer write a file themselves");
    }

    @Test
    void theGateSeesTheWaysToWriteAFile() {
        var source = """
                Files.writeString(path, "x");
                Files.write(path, bytes);
                java.nio.file.Files.newOutputStream(path);
                Files.newBufferedWriter(path);
                Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE);
                Files.createLink(path, tmp);
                new FileOutputStream(file);
                new java.io.FileWriter(file);
                new PrintWriter("out.txt");
                new java.io.PrintStream(new File(name), "UTF-8");
                new PrintWriter(path.toFile());
                new PrintStream(dir.resolve("log").toFile());
                new PrintWriter(writer);
                new PrintStream(OutputStream.nullOutputStream());
                FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                java.nio.channels.FileChannel.open(path,
                        APPEND);
                Files.newByteChannel(path, Set.of(WRITE));
                Files.copy(source, target);
                Files.copy(in, target, REPLACE_EXISTING);
                FileChannel.open(path, StandardOpenOption.READ);
                Files.newByteChannel(path);
                FileChannel.open(path, OPTIONS);
                // Files.writeString(path, "in a comment")
                String s = "Files.write(";
                Files.readString(path);
                Files.writeStringOf(path);
                """;
        assertEquals(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 15, 16, 18, 19, 20),
                RawOutputGateTest.lines(WRITES_A_FILE, RawOutputGateTest.blank(source)));
    }
}
