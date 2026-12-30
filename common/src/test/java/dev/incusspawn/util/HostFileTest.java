package dev.incusspawn.util;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.FileTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

class HostFileTest {

    @TempDir
    Path temp;

    /**
     * The temporary directory by its real path, as {@link HostFile}'s messages name a directory:
     * on macOS {@code /var} is a link to {@code /private/var}.
     */
    private Path dir;

    @BeforeEach
    void resolveTemp() throws IOException {
        dir = temp.toRealPath();
    }

    private static List<String> temporaries(Path dir) throws IOException {
        try (var left = Files.list(dir)) {
            return left.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".tmp")).toList();
        }
    }

    private static String mode(Path file) throws IOException {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS));
    }

    /** Root reads and writes past every mode, so a test of what a mode refuses cannot run as root. */
    private static void assumeNotRoot() {
        assumeFalse("root".equals(System.getProperty("user.name")), "root is refused nothing by a mode");
    }

    @Test
    void eachModeIsTheOneChosenWhateverTheUmask() throws Exception {
        HostFile.at(dir.resolve("secret")).durable().followingLinks().ownerOnly().replace("s");
        HostFile.at(dir.resolve("unit")).durable().followingLinks().readable().replace("u");
        HostFile.at(dir.resolve("script")).durable().followingLinks().executable().replace("x");
        assertEquals("rw-------", mode(dir.resolve("secret")));
        assertEquals("rw-r--r--", mode(dir.resolve("unit")));
        assertEquals("rwxr-xr-x", mode(dir.resolve("script")));
        assertEquals("x", Files.readString(dir.resolve("script")));
        assertEquals(List.of(), temporaries(dir));
    }

    @Test
    void aReplaceWritesTheWholeNewContentOverTheOld() throws Exception {
        var file = dir.resolve("config.yaml");
        Files.writeString(file, "an old and longer content");
        HostFile.at(file).remadeWhenLost().followingLinks().ownerOnly().replace("new");
        assertEquals("new", Files.readString(file));
        assertEquals(List.of(), temporaries(dir));
    }

    @Test
    void aWriterThatFailsLeavesTheOldFileAndNoTemporary() throws Exception {
        var file = dir.resolve("config.yaml");
        Files.writeString(file, "old");
        var e = assertThrows(HostFile.Failure.class, () -> HostFile.at(file).durable().followingLinks().ownerOnly()
                .replace(out -> {
                    out.write("half".getBytes());
                    throw new IOException("No space left on device");
                }));
        assertEquals("isx could not write " + file + ": the file system it is on is full.", e.getMessage());
        assertEquals("old", Files.readString(file));
        assertEquals(List.of(), temporaries(dir));
    }

    @Test
    void followingALinkWritesItsTargetAndKeepsTheLink() throws Exception {
        var target = dir.resolve("dotfiles").resolve("config.yaml");
        var link = dir.resolve("config.yaml");
        Files.createSymbolicLink(link, Path.of("dotfiles", "config.yaml"));
        HostFile.at(link).durable().followingLinks().ownerOnly().replace("x");
        assertTrue(Files.isSymbolicLink(link), "the link stays a link");
        assertEquals("x", Files.readString(target), "a dangling link's target is made, its directory with it");
    }

    @Test
    void aDurableWriteThroughALinkedDirectorySyncsItsTarget() throws Exception {
        Files.createDirectories(dir.resolve("dotfiles").resolve("isx"));
        var linked = Files.createSymbolicLink(dir.resolve("incus-spawn"), Path.of("dotfiles", "isx"));
        HostFile.at(linked.resolve("config.yaml")).durable().followingLinks().ownerOnly().replace("x");
        assertEquals("x", Files.readString(dir.resolve("dotfiles").resolve("isx").resolve("config.yaml")));
        assertTrue(HostFile.at(linked.resolve("route.secret")).durable().followingLinks().ownerOnly().createOnce("s"));
    }

    @Test
    void notFollowingALinkReplacesTheLinkAndLeavesItsTargetAlone() throws Exception {
        var outside = dir.resolve("outside");
        Files.writeString(outside, "theirs");
        var link = dir.resolve("template.yaml");
        Files.createSymbolicLink(link, outside);
        HostFile.at(link).durable().notFollowingLinks().readable().replace("ours");
        assertFalse(Files.isSymbolicLink(link));
        assertEquals("ours", Files.readString(link));
        assertEquals("theirs", Files.readString(outside));
    }

    @Test
    void notFollowingLinksNeverMakesTheDirectory() {
        var file = dir.resolve("missing").resolve("template.yaml");
        var e = assertThrows(HostFile.Failure.class,
                () -> HostFile.at(file).durable().notFollowingLinks().readable().replace("x"));
        assertEquals("isx could not write " + file + ": its directory " + file.getParent() + " does not exist.",
                e.getMessage());
        assertFalse(Files.exists(file.getParent()));
    }

    @Test
    void createOnceNeverReplacesAndTheFirstWriterWins() throws Exception {
        var file = dir.resolve("route.secret");
        assertTrue(HostFile.at(file).durable().followingLinks().ownerOnly().createOnce("first"));
        assertFalse(HostFile.at(file).durable().followingLinks().ownerOnly().createOnce("second"));
        assertEquals("first", Files.readString(file));
        assertEquals("rw-------", mode(file));
        assertEquals(List.of(), temporaries(dir));
    }

    @Test
    void createOnceNotFollowingLinksRefusesALinkEvenADanglingOne() throws Exception {
        var link = dir.resolve("template.yaml");
        var target = dir.resolve("elsewhere");
        Files.createSymbolicLink(link, target);
        var e = assertThrows(HostFile.Failure.class,
                () -> HostFile.at(link).durable().notFollowingLinks().readable().createOnce("x"));
        assertEquals("isx could not write " + link + ": it is a link, which isx does not write through here.",
                e.getMessage());
        assertFalse(Files.exists(target, LinkOption.NOFOLLOW_LINKS), "the link's target is not made");
    }

    @Test
    void aFileAnotherProgramWroteIsLandedItselfNeverCopied() throws Exception {
        var file = dir.resolve("backup.tar.gz");
        var scratch = Files.writeString(dir.resolve("backup.tar.gz.1.partial"), "archive");
        Files.setPosixFilePermissions(scratch, PosixFilePermissions.fromString("rw-r--r--"));
        var inode = Files.readAttributes(scratch, java.nio.file.attribute.BasicFileAttributes.class).fileKey();
        assertTrue(HostFile.at(file).durable().notFollowingLinks().ownerOnly().createOnceFrom(scratch));
        assertEquals("archive", Files.readString(file));
        assertEquals("rw-------", mode(file));
        assertEquals(inode, Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class).fileKey(),
                "the scratch file itself, so the content is never on the disk twice");
        try (var left = Files.list(dir)) {
            assertEquals(List.of(file), left.toList(), "no copy, hidden or not, is left beside it");
        }
    }

    @Test
    void aFileAnotherProgramWroteNeverReplacesOneThereAndIsRemoved() throws Exception {
        var file = Files.writeString(dir.resolve("backup.tar.gz"), "theirs");
        var scratch = Files.writeString(dir.resolve("backup.tar.gz.1.partial"), "archive");
        assertFalse(HostFile.at(file).durable().notFollowingLinks().ownerOnly().createOnceFrom(scratch));
        assertEquals("theirs", Files.readString(file));
        assertFalse(Files.exists(scratch), "the scratch file holds what was being written, so it goes");
    }

    @Test
    void aScratchFileNotBesideTheTargetIsRefused() throws Exception {
        var other = Files.createDirectory(dir.resolve("other"));
        var scratch = Files.writeString(other.resolve("backup.tar.gz.1.partial"), "archive");
        assertThrows(HostFile.Failure.class, () -> HostFile.at(dir.resolve("backup.tar.gz")).durable()
                .notFollowingLinks().ownerOnly().createOnceFrom(scratch));
        assertFalse(Files.exists(dir.resolve("backup.tar.gz")));
    }

    @Test
    void theLeftoversOfACutOffWriteAreTheOnesRemoved() throws Exception {
        var file = dir.resolve("session.json");
        // A write cut off after its temporary copy was made: the copy is the one the write named
        String[] made = new String[1];
        assertThrows(HostFile.Failure.class, () -> HostFile.at(file).durable().followingLinks().ownerOnly()
                .replace(out -> {
                    made[0] = temporaries(dir).getFirst();
                    throw new IOException("cut off");
                }));
        Files.writeString(dir.resolve(made[0]), "tokens");
        var others = List.of(".other.json.1.tmp", ".session.json.backup.1.tmp", ".session.json.tmp");
        for (var other : others) Files.writeString(dir.resolve(other), "theirs");
        HostFile.removeLeftovers(file);
        assertEquals(others.stream().sorted().toList(), temporaries(dir).stream().sorted().toList(),
                "only this file's own copies go");
    }

    @Test
    void aCopyAnotherWriterMayStillBeMakingIsLeftWhenNoLockIsHeld() throws Exception {
        var file = dir.resolve("work.secret");
        var stale = Files.writeString(dir.resolve(HostFile.temporaryPrefix(file) + "1.tmp"), "a second name for a secret");
        Files.setLastModifiedTime(stale, FileTime.fromMillis(System.currentTimeMillis() - 7_200_000L));
        var fresh = Files.writeString(dir.resolve(HostFile.temporaryPrefix(file) + "2.tmp"), "being written");
        HostFile.removeStaleLeftovers(file);
        assertFalse(Files.exists(stale), "a crash's copy goes");
        assertTrue(Files.exists(fresh), "one another process may still be writing is left alone");
    }

    /** A killed isx left config.yaml's copy, credentials and all: the next write of the file deletes it (#3650). */
    @Test
    void aWriteDeletesTheStaleCopiesAKilledOneLeft() throws Exception {
        var file = Files.writeString(dir.resolve("config.yaml"), "old");
        var twoHoursAgo = FileTime.fromMillis(System.currentTimeMillis() - 7_200_000L);
        var stale = Files.writeString(dir.resolve(".config.yaml.1.tmp"), "a credential");
        var fresh = Files.writeString(dir.resolve(".config.yaml.2.tmp"), "being written");
        var another = Files.writeString(dir.resolve(".mcp.yaml.1.tmp"), "another file's");
        for (var old : List.of(stale, another)) Files.setLastModifiedTime(old, twoHoursAgo);

        HostFile.at(file).durable().followingLinks().ownerOnly().replace("new");

        assertEquals("new", Files.readString(file));
        assertFalse(Files.exists(stale), "the killed write's copy is still there");
        assertTrue(Files.exists(fresh), "one another process may still be writing is left alone");
        assertTrue(Files.exists(another), "another file's copy is left to that file's own write");
    }

    /** What cannot be deleted is left for the next write, and never fails this one. */
    @Test
    void aStaleCopyThatCannotGoDoesNotFailTheWrite() throws Exception {
        var file = dir.resolve("config.yaml");
        var stuck = Files.createDirectories(dir.resolve(".config.yaml.1.tmp/inside")).getParent();
        Files.setLastModifiedTime(stuck, FileTime.fromMillis(System.currentTimeMillis() - 7_200_000L));

        HostFile.at(file).durable().notFollowingLinks().ownerOnly().replace("new");

        assertEquals("new", Files.readString(file));
    }

    @Test
    void aNameThatWouldBeAGlobPatternRemovesOnlyItsOwnCopies() throws Exception {
        for (var name : List.of("a[b", "a{b", "a*", "a?")) {
            var file = dir.resolve(name);
            var own = dir.resolve(HostFile.temporaryPrefix(file) + "123.tmp");
            Files.writeString(own, "mine");
            var other = Files.writeString(dir.resolve(".ab.123.tmp"), "theirs");
            HostFile.removeLeftovers(file);
            assertFalse(Files.exists(own), name);
            assertTrue(Files.exists(other), name + " took another file's copy");
        }
    }

    @Test
    void aFileWhoseNameFitsIsWrittenHoweverLongAndItsCopiesAreFoundAgain() throws Exception {
        // A leaf for a long domain: 251 bytes, which the file system takes but not with a copy's ending
        var file = dir.resolve("x".repeat(247) + ".key");
        HostFile.at(file).remadeWhenLost().notFollowingLinks().ownerOnly().replace("key");
        assertEquals("key", Files.readString(file));
        assertEquals(List.of(), temporaries(dir));

        var prefix = HostFile.temporaryPrefix(file);
        assertTrue(prefix.length() <= 200, prefix);
        assertNotEquals(prefix, HostFile.temporaryPrefix(dir.resolve("x".repeat(247) + ".crt")),
                "two long names never share their copies' prefix");
        var left = Files.writeString(dir.resolve(prefix + "42.tmp"), "key");
        HostFile.removeLeftovers(file);
        assertFalse(Files.exists(left));
    }

    @Test
    void noNameTakesALongNamesShortenedPrefix() {
        var longName = dir.resolve("x".repeat(247) + ".key");
        var shortened = HostFile.temporaryPrefix(longName);
        // A file named after that prefix's core would otherwise share it, and lose its copies to it
        var lookalike = dir.resolve(shortened.substring(1, shortened.length() - 1));
        assertNotEquals(shortened, HostFile.temporaryPrefix(lookalike));
    }

    @Test
    void aLongNameIsShortenedWholeCharactersAtATime() {
        var prefix = HostFile.temporaryPrefix(Path.of("é".repeat(150)));
        assertTrue(prefix.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 200, prefix);
        var kept = prefix.substring(1, prefix.length() - "~0123456789abcdef.".length());
        assertEquals("é".repeat(kept.length()), kept, "no character is cut in half");
        assertEquals('~', prefix.charAt(1 + kept.length()), prefix);
    }

    @Test
    void aLinkCycleFailsRatherThanLoops() throws Exception {
        var a = dir.resolve("a.yaml");
        var b = dir.resolve("b.yaml");
        Files.createSymbolicLink(a, b.getFileName());
        Files.createSymbolicLink(b, a.getFileName());
        var e = assertThrows(HostFile.Failure.class,
                () -> HostFile.at(a).durable().followingLinks().ownerOnly().replace("x"));
        assertTrue(e.getMessage().contains("too many links, or round a loop of them"), e.getMessage());
        try (var left = Files.list(dir)) {
            assertEquals(2, left.count(), "nothing is written when the chain does not end");
        }
    }

    @Test
    void aChainAtTheLimitIsFollowed() throws Exception {
        var target = dir.resolve("target");
        var next = target;
        for (int i = 0; i < HostFile.MAX_LINKS; i++) {
            var link = dir.resolve("link" + i);
            Files.createSymbolicLink(link, next.getFileName());
            next = link;
        }
        HostFile.at(next).durable().followingLinks().ownerOnly().replace("x");
        assertEquals("x", Files.readString(target));
        assertEquals(List.of(), temporaries(dir));
    }

    @Test
    void aDirectorySyncThatFailsIsReportedUnlessTheFileSystemCannotSyncOne() {
        assertThrows(IOException.class, () -> HostFile.forceDirectory(dir.resolve("gone")),
                "a directory that cannot be opened is not read as a durable save");
        assertTrue(HostFile.isUnsupportedSync(new IOException("Invalid argument")), "fsync's EINVAL is let be");
        assertFalse(HostFile.isUnsupportedSync(new IOException("Input/output error")), "EIO is thrown");
    }

    @Test
    void readIfPresentIsEmptyOnlyWhenTheFileIsAbsent() throws Exception {
        assertTrue(HostFile.readStringIfPresent(dir.resolve("missing")).isEmpty());
        Files.writeString(dir.resolve("there"), "content");
        assertEquals("content", HostFile.readStringIfPresent(dir.resolve("there")).orElseThrow());
    }

    @Test
    void aLinkWhoseTargetIsMissingIsNeverReadAsAbsent() throws Exception {
        var link = Files.createSymbolicLink(dir.resolve("ca.key"), Path.of("dotfiles", "ca.key"));
        var e = assertThrows(HostFile.Failure.class, () -> HostFile.readIfPresent(link));
        assertEquals("isx could not read " + link + ": it is a link to dotfiles/ca.key, which does not exist.",
                e.getMessage());
        var missing = assertThrows(HostFile.Failure.class, () -> HostFile.requireReadable(link));
        assertEquals(e.getMessage(), missing.getMessage(), "a program isx runs is told the same");
    }

    @Test
    void aWriterThatClosesItsStreamStillHasItsFileSynced() throws Exception {
        var file = dir.resolve("config.yaml");
        HostFile.at(file).durable().followingLinks().ownerOnly().replace(out -> {
            out.write("x".getBytes());
            out.close();
        });
        assertEquals("x", Files.readString(file));
    }

    @Test
    void aDenialBehindAClosedDirectoryNamesTheNearestOneThatRefused() throws Exception {
        assumeNotRoot();
        var config = Files.createDirectory(dir.resolve("incus-spawn"));
        Files.createDirectory(config.resolve("ssh"));
        Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("---------"));
        try {
            var key = config.resolve("ssh").resolve("id_ed25519");
            var e = assertThrows(HostFile.Failure.class, () -> HostFile.readIfPresent(key));
            assertEquals("chmod u+rwx '" + config + "'", e.fix(), e.getMessage());
        } finally {
            Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void aDenialOfALinkedFileJudgesItsTargetNotTheLink() throws Exception {
        assumeNotRoot();
        var target = Files.writeString(dir.resolve("dotfiles-config.yaml"), "x");
        var link = Files.createSymbolicLink(dir.resolve("config.yaml"), target);
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("---------"));
        try {
            var e = assertThrows(HostFile.Failure.class, () -> HostFile.readIfPresent(link));
            assertEquals("chmod u+rw '" + target.toRealPath() + "'", e.fix(), e.getMessage());
        } finally {
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
        }
    }

    @Test
    void aRefusalThroughARelativeLinkNamesTheRealPaths() throws Exception {
        assumeNotRoot();
        var config = Files.createDirectories(dir.resolve(".config").resolve("incus-spawn"));
        var dotfiles = Files.createDirectory(dir.resolve("dotfiles"));
        var link = Files.createSymbolicLink(config.resolve("config.yaml"), Path.of("..", "..", "dotfiles", "config.yaml"));
        Files.setPosixFilePermissions(dotfiles, PosixFilePermissions.fromString("r-x------"));
        try {
            var real = dotfiles.toRealPath();
            var e = assertThrows(HostFile.Failure.class,
                    () -> HostFile.at(link).durable().followingLinks().ownerOnly().replace("x"));
            assertEquals("isx could not write " + real.resolve("config.yaml") + ": permission denied in " + real
                    + ", which you own. Run chmod u+rwx '" + real + "' to let isx use it again.", e.getMessage());
        } finally {
            Files.setPosixFilePermissions(dotfiles, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void aLinkIntoAClosedDirectoryOfYoursGetsThatDirectorysChmodNeverMissingOrAnAcl() throws Exception {
        assumeNotRoot();
        var closed = Files.createDirectory(dir.resolve("closed"));
        Files.writeString(closed.resolve("key"), "key");
        var link = Files.createSymbolicLink(dir.resolve("id_ed25519"), closed.resolve("key"));
        Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rw-------"));
        try {
            var expected = "permission denied in " + closed + ", which you own."
                    + " Run chmod u+rwx '" + closed + "' to let isx use it again.";
            var forProgram = assertThrows(HostFile.Failure.class, () -> HostFile.requireReadable(link));
            assertEquals("isx could not read " + link + ": " + expected, forProgram.getMessage());
            var forJava = assertThrows(HostFile.Failure.class, () -> HostFile.readIfPresent(link));
            assertEquals("isx could not read " + link + ": " + expected, forJava.getMessage());
        } finally {
            Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void aWriteThroughADirectoryLinkedIntoAClosedDirectoryGetsThatDirectorysChmod() throws Exception {
        assumeNotRoot();
        var closed = Files.createDirectories(dir.resolve("closed").resolve("isx")).getParent();
        var config = Files.createDirectory(dir.resolve(".config"));
        var linked = Files.createSymbolicLink(config.resolve("incus-spawn"), Path.of("..", "closed", "isx"));
        Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rw-------"));
        try {
            var e = assertThrows(HostFile.Failure.class, () -> HostFile.at(linked.resolve("config.yaml"))
                    .durable().followingLinks().ownerOnly().replace("x"));
            assertEquals("chmod u+rwx '" + closed + "'", e.fix(), e.getMessage());
        } finally {
            Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void aDirectoryLinkedToAMissingCheckoutIsNeverReadAsAbsent() throws Exception {
        var config = Files.createDirectory(dir.resolve(".config"));
        var linked = Files.createSymbolicLink(config.resolve("incus-spawn"), Path.of("..", "dotfiles", "isx"));
        var file = linked.resolve("config.yaml");
        var expected = "isx could not read " + file + ": its directory " + linked
                + " is a link to ../dotfiles/isx, which does not exist.";
        assertEquals(expected, assertThrows(HostFile.Failure.class, () -> HostFile.readIfPresent(file)).getMessage());
        assertEquals(expected, assertThrows(HostFile.Failure.class, () -> HostFile.isAbsent(file)).getMessage());
        assertTrue(HostFile.isAbsent(config.resolve("other").resolve("config.yaml")),
                "a directory that is plainly missing is absence");
    }

    @Test
    void anUnreadableFileOfYoursIsAnErrorWithItsChmodNeverAbsent() throws Exception {
        assumeNotRoot();
        var key = dir.resolve("id_ed25519");
        Files.writeString(key, "key");
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("---------"));
        var e = assertThrows(HostFile.Failure.class, () -> HostFile.readIfPresent(key));
        assertEquals("isx could not read " + key + ": permission denied, which you own."
                + " Run chmod u+rw '" + key + "' to let isx use it again.", e.getMessage());
        assertEquals("chmod u+rw '" + key + "'", e.fix());
        assertFalse(HostFile.isAbsent(key));
        assertThrows(HostFile.Failure.class, () -> HostFile.requireReadable(key),
                "a program isx runs is not handed a file it cannot read");
    }

    @Test
    void aDirectoryOfYoursThatRefusesAWriteGetsItsChmod() throws Exception {
        assumeNotRoot();
        var locked = Files.createDirectory(dir.resolve("ssh"));
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("r-x------"));
        try {
            var file = locked.resolve("id_ed25519.pub");
            var e = assertThrows(HostFile.Failure.class,
                    () -> HostFile.at(file).durable().followingLinks().readable().replace("pub"));
            assertEquals("isx could not write " + file + ": permission denied in " + locked + ", which you own."
                    + " Run chmod u+rwx '" + locked + "' to let isx use it again.", e.getMessage());
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void aDenialTheModeAllowsIsAnAclOrAPolicyAndGetsNoCommand() throws Exception {
        var file = Files.writeString(dir.resolve("config.yaml"), "x");
        assumeFalse(!System.getProperty("user.name").equals(Files.getOwner(file).getName()));
        var advice = HostFile.advice(file, new AccessDeniedException(file.toString()));
        assertEquals("permission denied, which you own and whose mode allows it:"
                + " an ACL or a security policy such as SELinux refused", advice.reason());
        assertNull(advice.fix());
    }

    @Test
    void aFileAnotherUserOwnsInsideTheHomeGetsSudoChown() throws Exception {
        var rootOwned = Path.of("/etc/passwd");
        assumeFalse(!Files.exists(rootOwned) || "root".equals(System.getProperty("user.name")));
        var real = rootOwned.toRealPath();
        var home = System.getProperty("user.home");
        System.setProperty("user.home", real.getParent().toString());
        try {
            var advice = HostFile.advice(rootOwned, new AccessDeniedException(rootOwned.toString()));
            assertEquals("permission denied, which root owns", advice.reason());
            // By its real path, as the advice names it: /private/etc/passwd on macOS
            assertEquals("sudo chown \"$USER\" '" + real + "' && chmod u+rw '" + real + "'", advice.fix());
            assertEquals("make it yours again", advice.fixDoes());
        } finally {
            System.setProperty("user.home", home);
        }
    }

    @Test
    void aLinkIntoAnotherUsersDirectoryOutsideTheHomeNamesItsOwnerAndOffersNoCommand() throws Exception {
        var root = Path.of("/root");
        assumeFalse("root".equals(System.getProperty("user.name")) || !Files.isDirectory(root) || Files.isExecutable(root),
                "needs a directory another user owns that this user cannot enter");
        var link = Files.createSymbolicLink(dir.resolve("id_ed25519"), root.resolve("key"));
        var real = root.toRealPath();
        var owner = Files.getOwner(real).getName();
        var expected = "isx could not read " + link + ": permission denied in " + real + ", which " + owner
                + " owns and which is outside your home.";
        var e = assertThrows(HostFile.Failure.class, () -> HostFile.readIfPresent(link));
        assertEquals(expected, e.getMessage());
        assertNull(e.fix(), "never sudo chown another user's directory");
        assertEquals(expected, assertThrows(HostFile.Failure.class, () -> HostFile.requireReadable(link)).getMessage());
    }

    @Test
    void aPathThatLeavesTheHomeByDotsOrDoesNotResolveIsNotInsideIt() throws Exception {
        var home = Files.createDirectories(dir.resolve("home"));
        var other = Files.createDirectories(dir.resolve("other"));
        var was = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        try {
            assertTrue(HostFile.insideHome(Files.createDirectories(home.resolve("config"))));
            // Written under the home, but leading out of it
            assertFalse(HostFile.insideHome(home.resolve("../other")), "left the home by ..");
            assertFalse(HostFile.insideHome(home.resolve("../../root/x")), "does not resolve");
            Files.createSymbolicLink(home.resolve("out"), other);
            assertFalse(HostFile.insideHome(home.resolve("out")), "a link out of the home");
            System.setProperty("user.home", Files.createSymbolicLink(dir.resolve("root"), Path.of("/")).toString());
            assertFalse(HostFile.insideHome(home), "a home linked to the root takes in no path");
        } finally {
            System.setProperty("user.home", was);
        }
    }

    @Test
    void theJdksOwnWordingOfALoopGetsTheLoopAdvice() {
        var file = dir.resolve("config.yaml");
        assertEquals("its path goes through too many links, or round a loop of them", HostFile.advice(file,
                new FileSystemException(file.toString(), null,
                        "Too many levels of symbolic links or unable to access attributes of symbolic link")).reason());
    }

    @Test
    void aFileSystemThatRefusesIsNamedInThePersonsTerms() {
        var file = dir.resolve("config.yaml");
        assertEquals("the file system it is on is read-only",
                HostFile.advice(file, new FileSystemException(file.toString(), null, "Read-only file system")).reason());
        assertEquals("the file system it is on is full",
                HostFile.advice(file, new FileSystemException(file.toString(), null, "Disk quota exceeded")).reason());
        assertEquals("the disk reported an input/output error",
                HostFile.advice(file, new IOException("Input/output error")).reason());
        assertNull(HostFile.advice(file, new IOException("Input/output error")).fix());
    }

    @Test
    void isAbsentCountsADanglingLinkAsThereAndAFailureToLookAsAnError() throws Exception {
        assertTrue(HostFile.isAbsent(dir.resolve("missing")));
        var link = Files.createSymbolicLink(dir.resolve("link"), dir.resolve("missing"));
        assertFalse(HostFile.isAbsent(link));
        assumeNotRoot();
        var closed = Files.createDirectory(dir.resolve("closed"));
        Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("---------"));
        try {
            var e = assertThrows(HostFile.Failure.class, () -> HostFile.isAbsent(closed.resolve("ca.key")),
                    "a file isx cannot look at is never taken as absent");
            assertEquals("isx could not look at " + closed.resolve("ca.key") + ": permission denied in " + closed
                    + ", which you own. Run chmod u+rwx '" + closed + "' to let isx use it again.", e.getMessage());
        } finally {
            Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwx------"));
        }
    }
}
