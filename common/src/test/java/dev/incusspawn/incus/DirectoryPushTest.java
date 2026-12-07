package dev.incusspawn.incus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A directory push is one exec that extracts a tar archive from its stdin (#3020), rather than a
 * request per file and directory: hundreds of them for a JDK or a skill pack.
 */
@Timeout(30)
class DirectoryPushTest {

    private static final String NAME = "build";

    @TempDir Path tmp;

    private final FakeIncusDaemon daemon = new FakeIncusDaemon().container(NAME, Map.of()).servesExecs();

    @Test
    void aToolDirectoryIsOneExecOfTar() throws Exception {
        var tool = toolTree(20);

        daemon.client().filePushRecursive(tool.toString(), NAME, "/opt");

        assertEquals(List.of(new FakeIncusDaemon.Exec(
                List.of("sh", "-c", IncusApi.TAR_EXTRACT, "sh", "/opt/jdk"), daemon.execs().getFirst().environment())),
                daemon.execs());
        assertTrue(daemon.requests().stream().noneMatch(r -> r.contains("/files?")),
                () -> "no request per file: " + daemon.requests());
        var out = TarStreamTest.extractArchive(daemon.execStdin(), Files.createDirectory(tmp.resolve("guest")));
        assertEquals("file 19", Files.readString(out.resolve("lib/f19")));
        assertTrue(Files.isExecutable(out.resolve("bin/java")));
        assertEquals(Path.of("../lib/f0"), Files.readSymbolicLink(out.resolve("bin/f0-link")));
    }

    @Test
    void aHostResourceDirectoryIsOneExecOfTarIntoItsPath() throws Exception {
        var source = toolTree(20);

        daemon.client().filePushDirectory(source.toString(), NAME, "/home/agentuser/.dotfiles");

        assertEquals(List.of("sh", "-c", IncusApi.TAR_EXTRACT, "sh", "/home/agentuser/.dotfiles"),
                daemon.execs().getFirst().command());
        var out = TarStreamTest.extractArchive(daemon.execStdin(), Files.createDirectory(tmp.resolve("guest")));
        // A host resource's symlink is followed, as its per-file push followed it
        assertEquals("file 0", Files.readString(out.resolve("bin/f0-link")));
        assertFalse(Files.isSymbolicLink(out.resolve("bin/f0-link")));
    }

    @Test
    void aFileThatChangesSizeWhileSentIsPushedAFileAtATime() throws Exception {
        var proc = Path.of("/proc/self/status");
        assumeTrue(Files.isReadable(proc), "needs a file whose listed size is not its length");
        var source = toolTree(20);
        // Listed with size 0, read with content: the archive's header no longer holds it
        Files.createSymbolicLink(source.resolve("status"), proc);

        daemon.client().filePushDirectory(source.toString(), NAME, "/home/agentuser/.res");

        assertEquals(1, daemon.execs().size(), "the stream was tried first");
        assertTrue(daemon.pushedContent(NAME, "/home/agentuser/.res/status").contains("Pid:"));
        assertEquals("file 19", daemon.pushedContent(NAME, "/home/agentuser/.res/lib/f19"));
    }

    @Test
    void aHostResourceThatIsASymlinkPushesTheDirectoryItNames() throws Exception {
        var dotfiles = Files.createDirectories(tmp.resolve("src/dotfiles"));
        Files.writeString(dotfiles.resolve("vimrc"), "set nu");
        var link = Files.createSymbolicLink(tmp.resolve("dotfiles-link"), dotfiles);

        daemon.client().filePushDirectory(link.toString(), NAME, "/home/agentuser/.dotfiles");

        assertEquals("set nu", daemon.pushedContent(NAME, "/home/agentuser/.dotfiles/vimrc"));
    }

    @Test
    void aSmallTreeIsPushedAFileAtATime() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("skill"));
        Files.writeString(dir.resolve("SKILL.md"), "# skill");

        daemon.client().filePushRecursive(dir.toString(), NAME, "/skills");

        assertTrue(daemon.execs().isEmpty());
        assertEquals("# skill", daemon.pushedContent(NAME, "/skills/skill/SKILL.md"));
    }

    @Test
    void aGuestWithoutGnuTarIsPushedAFileAtATime() throws Exception {
        daemon.execExit("GNU tar", IncusApi.NO_GNU_TAR);
        var tool = toolTree(20);

        daemon.client().filePushRecursive(tool.toString(), NAME, "/opt");

        assertEquals("file 19", daemon.pushedContent(NAME, "/opt/jdk/lib/f19"));
        assertEquals("0755", daemon.pushedMode(NAME, "/opt/jdk/bin/java"));
        assertEquals("symlink", daemon.pushedMode(NAME, "/opt/jdk/bin/f0-link"));
        assertEquals("../lib/f0", daemon.pushedContent(NAME, "/opt/jdk/bin/f0-link"));
    }

    @Test
    void aGuestWithoutGnuTarIsAskedOnceUntilAnotherCommandRuns() throws Exception {
        daemon.execExit("GNU tar", IncusApi.NO_GNU_TAR);
        var tool = toolTree(20);
        var client = daemon.client();

        client.filePushRecursive(tool.toString(), NAME, "/opt");
        client.filePushRecursive(tool.toString(), NAME, "/srv");
        assertEquals(1, tarExecs(), "a second tree into the same tar-less guest skips the probe");

        // Another command, such as a tool's package install, may have put tar in place.
        client.shellExec(NAME, "true");
        client.filePushRecursive(tool.toString(), NAME, "/usr/local");
        assertEquals(2, tarExecs(), "after another command the guest is asked again");
        assertEquals("file 19", daemon.pushedContent(NAME, "/usr/local/jdk/lib/f19"));
    }

    private long tarExecs() {
        return daemon.execs().stream().filter(e -> e.command().contains(IncusApi.TAR_EXTRACT)).count();
    }

    @Test
    void aTopLevelLinkOfAnArchiveIsPushedAsALink() throws Exception {
        var outside = Files.writeString(tmp.resolve("host-secret"), "host-only-bytes");
        var extracted = Files.createDirectories(tmp.resolve("extracted"));
        var link = Files.createSymbolicLink(extracted.resolve("evil"), outside);

        daemon.client().filePushRecursive(link.toString(), NAME, "/opt");

        assertEquals("symlink", daemon.pushedMode(NAME, "/opt/evil"));
        assertEquals(outside.toString(), daemon.pushedContent(NAME, "/opt/evil"));
    }

    @Test
    void aLinkPushedAFileAtATimeReplacesWhatIsThere() throws Exception {
        daemon.execExit("GNU tar", IncusApi.NO_GNU_TAR);
        var tool = toolTree(20);
        daemon.client().filePushRecursive(tool.toString(), NAME, "/opt");
        Files.delete(tool.resolve("bin/f0-link"));
        Files.createSymbolicLink(tool.resolve("bin/f0-link"), Path.of("../lib/f1"));

        // A later layer pushes the same tree again, its link now pointing elsewhere
        daemon.client().filePushRecursive(tool.toString(), NAME, "/opt");

        assertEquals("../lib/f1", daemon.pushedContent(NAME, "/opt/jdk/bin/f0-link"));
    }

    @Test
    void aLinkRefusedForAnotherReasonRemovesNothing() throws Exception {
        daemon.execExit("GNU tar", IncusApi.NO_GNU_TAR);
        var tool = toolTree(20);
        daemon.client().filePushRecursive(tool.toString(), NAME, "/opt");
        daemon.refuseFilePushTo("f0-link", 500, "sftp: \"symlink: permission denied\" (SSH_FX_FAILURE)");

        assertThrows(IncusException.class, () -> daemon.client().filePushRecursive(tool.toString(), NAME, "/opt"));

        assertTrue(daemon.requests().stream().noneMatch(r -> r.startsWith("DELETE") && r.contains("f0-link")),
                () -> "a refusal other than \"file exists\" must not remove the path: " + daemon.requests());
        assertEquals("../lib/f0", daemon.pushedContent(NAME, "/opt/jdk/bin/f0-link"));
    }

    @Test
    void aFailedExtractFailsThePush() throws Exception {
        daemon.execExit("GNU tar", 2).execStderr("GNU tar", "tar: lib/f3: Cannot write: No space left on device");
        var tool = toolTree(20);

        var e = assertThrows(IncusException.class,
                () -> daemon.client().filePushRecursive(tool.toString(), NAME, "/opt"));
        assertTrue(e.getMessage().contains("No space left on device"), e.getMessage());
        assertTrue(daemon.requests().stream().noneMatch(r -> r.contains("/files?")),
                "a failed extract is not retried a file at a time: " + daemon.requests());
    }

    /** {@code jdk/} holding {@code bin/java} and {@code files} files under {@code lib/}, and a link to one. */
    private Path toolTree(int files) throws Exception {
        var jdk = Files.createDirectories(tmp.resolve("jdk"));
        var lib = Files.createDirectories(jdk.resolve("lib"));
        for (int i = 0; i < files; i++) Files.writeString(lib.resolve("f" + i), "file " + i);
        var bin = Files.createDirectories(jdk.resolve("bin"));
        var java = Files.writeString(bin.resolve("java"), "#!/bin/sh\n");
        java.toFile().setExecutable(true, false);
        Files.createSymbolicLink(bin.resolve("f0-link"), Path.of("../lib/f0"));
        return jdk;
    }
}
