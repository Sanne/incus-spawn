package dev.incusspawn.incus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The archive a directory push sends (#3020), read back by the host's own {@code tar}: GNU tar on
 * Linux, bsdtar on macOS. What one extracts is what a guest's GNU tar extracts.
 */
class TarStreamTest {

    @TempDir Path tmp;

    @Test
    void aTreeComesOutOfTarAsItWent() throws Exception {
        var root = Files.createDirectories(tmp.resolve("src"));
        Files.writeString(root.resolve("top.txt"), "top");
        var bin = Files.createDirectories(root.resolve("bin"));
        var tool = Files.writeString(bin.resolve("tool"), "#!/bin/sh\necho tool\n");
        Files.setPosixFilePermissions(tool, PosixFilePermissions.fromString("rwxr-xr-x"));
        var secret = Files.writeString(root.resolve("private"), "mine");
        Files.setPosixFilePermissions(secret, PosixFilePermissions.fromString("rw-------"));
        Files.createDirectories(root.resolve("empty"));
        Files.writeString(root.resolve("with space and été.txt"), "spaced");
        var deep = Files.createDirectories(root.resolve("a".repeat(60)).resolve("b".repeat(60)));
        var longName = "c".repeat(150) + ".txt";
        Files.writeString(deep.resolve(longName), "deep");
        var large = new byte[300_000];
        for (int i = 0; i < large.length; i++) large[i] = (byte) (i * 31);
        Files.write(root.resolve("large.bin"), large);
        Files.write(root.resolve("zero"), new byte[0]);
        Files.createSymbolicLink(root.resolve("tool-link"), Path.of("bin/tool"));
        var longTarget = Path.of("a".repeat(60), "b".repeat(60), longName);
        Files.createSymbolicLink(root.resolve("deep-link"), longTarget);

        var out = extract(root, TarStream.Links.KEEP);

        assertEquals("top", Files.readString(out.resolve("top.txt")));
        assertEquals("rwxr-xr-x", perms(out.resolve("bin/tool")));
        assertEquals("rw-------", perms(out.resolve("private")));
        assertTrue(Files.isDirectory(out.resolve("empty")));
        assertEquals("spaced", Files.readString(out.resolve("with space and été.txt")));
        assertEquals("deep", Files.readString(out.resolve(root.relativize(deep)).resolve(longName)));
        assertArrayEquals(large, Files.readAllBytes(out.resolve("large.bin")));
        assertEquals(0, Files.size(out.resolve("zero")));
        assertEquals(Path.of("bin/tool"), Files.readSymbolicLink(out.resolve("tool-link")));
        assertEquals(longTarget, Files.readSymbolicLink(out.resolve("deep-link")));
        assertEquals("deep", Files.readString(out.resolve("deep-link")));
    }

    @Test
    void keptLinksAreNeverReadOnTheHost() throws Exception {
        var outside = Files.writeString(tmp.resolve("host-secret"), "host-only-bytes");
        var root = Files.createDirectories(tmp.resolve("src"));
        Files.createSymbolicLink(root.resolve("leak"), outside);

        var archive = archive(root, TarStream.Links.KEEP);

        assertFalse(new String(archive, StandardCharsets.ISO_8859_1).contains("host-only-bytes"),
                "a symlink in a pushed archive must not send the file it points to");
        var out = extract(root, TarStream.Links.KEEP);
        assertTrue(Files.isSymbolicLink(out.resolve("leak")));
        assertEquals(outside, Files.readSymbolicLink(out.resolve("leak")));
    }

    @Test
    void followedLinksSendWhatAFilePushSent() throws Exception {
        var outside = Files.writeString(tmp.resolve("dotfile"), "linked");
        var root = Files.createDirectories(tmp.resolve("src"));
        Files.createSymbolicLink(root.resolve("rc"), outside);
        Files.createDirectories(tmp.resolve("elsewhere/inner"));
        Files.createSymbolicLink(root.resolve("dir-link"), tmp.resolve("elsewhere"));

        var out = extract(root, TarStream.Links.FOLLOW_FILES);

        assertFalse(Files.isSymbolicLink(out.resolve("rc")));
        assertEquals("linked", Files.readString(out.resolve("rc")));
        // As the per-file push made it: mkdir, and nothing below it
        assertTrue(Files.isDirectory(out.resolve("dir-link"), LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(out.resolve("dir-link/inner")));
    }

    @Test
    void aFileThatGrowsWhileSentFailsTheArchive() throws Exception {
        var root = Files.createDirectories(tmp.resolve("src"));
        var file = Files.writeString(root.resolve("log"), "before");
        var entries = TarStream.list(root, TarStream.Links.KEEP);
        Files.writeString(file, "before and after");

        assertFailsPartWay(new TarStream(entries, TarStream.Links.KEEP), "got longer");
    }

    @Test
    void aFileThatShrinksWhileSentFailsTheArchive() throws Exception {
        var root = Files.createDirectories(tmp.resolve("src"));
        var file = Files.writeString(root.resolve("log"), "before and after");
        var entries = TarStream.list(root, TarStream.Links.KEEP);
        Files.writeString(file, "before");

        assertFailsPartWay(new TarStream(entries, TarStream.Links.KEEP), "got shorter");
    }

    @Test
    void aPaxRecordCountsItsOwnLength() {
        for (int n = 0; n < 1200; n++) {
            var out = new ByteArrayOutputStream();
            TarStream.paxRecord(out, "path", "x".repeat(n));
            var record = out.toString(StandardCharsets.UTF_8);
            int declared = Integer.parseInt(record.substring(0, record.indexOf(' ')));
            assertEquals(record.getBytes(StandardCharsets.UTF_8).length, declared, record);
        }
    }

    private static void assertFailsPartWay(TarStream stream, String why) {
        var e = assertThrows(IOException.class, () -> stream.transferTo(OutputStream.nullOutputStream()));
        assertTrue(e.getMessage().contains(why), e.getMessage());
        assertSame(e, stream.failure());
        assertFalse(stream.complete());
    }

    private static byte[] archive(Path root, TarStream.Links links) throws IOException {
        try (var stream = new TarStream(TarStream.list(root, links), links)) {
            var bytes = stream.readAllBytes();
            assertTrue(stream.complete());
            assertNull(stream.failure());
            assertEquals(0, bytes.length % TarStream.BLOCK);
            return bytes;
        }
    }

    private Path extract(Path root, TarStream.Links links) throws Exception {
        return extractArchive(archive(root, links), Files.createTempDirectory(tmp, "out"));
    }

    /** {@code archive} extracted by the host's tar into {@code out}. */
    static Path extractArchive(byte[] archive, Path out) throws Exception {
        var tar = new ProcessBuilder("tar", "-x", "-p", "-f", "-", "-C", out.toString())
                .redirectErrorStream(true).start();
        try (var in = tar.getOutputStream()) {
            in.write(archive);
        }
        var said = new String(tar.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(tar.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, tar.exitValue(), said);
        return out;
    }

    private static String perms(Path p) throws IOException {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p));
    }
}
