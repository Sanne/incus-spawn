package dev.incusspawn.util;

import dev.incusspawn.Environment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** A delete through {@link HostFile#delete} says why the path is isx's, and is refused when it is not (#3194). */
class HostFileDeleteTest {

    @TempDir
    Path temp;

    private String originalHome;
    private Path home;

    @BeforeEach
    void ownHome() throws IOException {
        originalHome = System.getProperty("user.home");
        home = Files.createDirectory(temp.resolve("home")).toRealPath();
        System.setProperty("user.home", home.toString());
        Files.createDirectories(Environment.configDir());
        Files.createDirectories(Environment.cacheDir());
    }

    @AfterEach
    void restoreHome() {
        System.setProperty("user.home", originalHome);
    }

    @Test
    void aFileInsideAnOwnDirectoryIsDeleted() throws IOException {
        var file = Files.writeString(Environment.cacheDir().resolve("x"), "x");
        assertTrue(HostFile.delete(file).insideOwnDirectory().ifPresent());
        assertFalse(Files.exists(file, LinkOption.NOFOLLOW_LINKS));
        assertFalse(HostFile.delete(file).insideOwnDirectory().ifPresent(), "nothing left to delete");
    }

    @Test
    void anOwnDirectoryItselfMayBeDeleted() throws IOException {
        Files.writeString(Environment.cacheDir().resolve("x"), "x");
        HostFile.delete(Environment.cacheDir()).insideOwnDirectory().tree();
        assertFalse(Files.exists(Environment.cacheDir()));
    }

    @Test
    void aFileOutsideIsxsDirectoriesIsRefused() throws IOException {
        var file = Files.writeString(home.resolve("notes.txt"), "mine");
        var refused = assertThrows(HostFile.Failure.class, () -> HostFile.delete(file).insideOwnDirectory().ifPresent());
        assertEquals("isx did not delete " + file + ": it is not in isx's own directories.", refused.getMessage());
        assertTrue(Files.exists(file));
    }

    @Test
    void aTreeOutsideIsxsDirectoriesIsRefused() throws IOException {
        var dir = Files.createDirectory(home.resolve("work"));
        Files.writeString(dir.resolve("a"), "a");
        assertThrows(HostFile.Failure.class, () -> HostFile.delete(dir).insideOwnDirectory().tree());
        assertTrue(Files.exists(dir.resolve("a")));
    }

    @Test
    void aLinkedDirectoryOnTheWayCannotLeadTheDeleteOutside() throws IOException {
        var elsewhere = Files.createDirectory(home.resolve("elsewhere"));
        var precious = Files.writeString(elsewhere.resolve("precious"), "mine");
        Files.createSymbolicLink(Environment.cacheDir().resolve("link"), elsewhere);
        var through = Environment.cacheDir().resolve("link/precious");
        assertThrows(HostFile.Failure.class, () -> HostFile.delete(through).insideOwnDirectory().ifPresent());
        assertTrue(Files.exists(precious));
    }

    @Test
    void dotDotCannotLeadTheDeleteOutside() throws IOException {
        var dir = Files.createDirectory(home.resolve("work"));
        var through = Environment.cacheDir().resolve("..").resolve("..").resolve("work");
        assertThrows(HostFile.Failure.class, () -> HostFile.delete(through.resolve("..")).insideOwnDirectory().tree());
        assertThrows(HostFile.Failure.class, () -> HostFile.delete(through).insideOwnDirectory().tree());
        assertTrue(Files.exists(dir));
    }

    @Test
    void aLinkInsideIsDeletedItselfNeverItsTarget() throws IOException {
        var precious = Files.writeString(home.resolve("precious"), "mine");
        var link = Files.createSymbolicLink(Environment.cacheDir().resolve("link"), precious);
        assertTrue(HostFile.delete(link).insideOwnDirectory().ifPresent());
        assertFalse(Files.exists(link, LinkOption.NOFOLLOW_LINKS));
        assertTrue(Files.exists(precious));
    }

    @Test
    void aLinkedOwnDirectoryIsDeletedAsALink() throws IOException {
        var dotfiles = Files.createDirectory(home.resolve("dotfiles"));
        Files.writeString(dotfiles.resolve("config.yaml"), "x");
        Files.delete(Environment.configDir());
        Files.createSymbolicLink(Environment.configDir(), dotfiles);
        // Inside it, by its real path
        assertTrue(HostFile.delete(Environment.configDir().resolve("config.yaml")).insideOwnDirectory().ifPresent());
        HostFile.delete(Environment.configDir()).insideOwnDirectory().tree();
        assertFalse(Files.exists(Environment.configDir(), LinkOption.NOFOLLOW_LINKS));
        assertTrue(Files.isDirectory(dotfiles), "the link goes, its target stays");
    }

    @Test
    void aMissingDirectoryIsNothingToDelete() throws IOException {
        assertFalse(HostFile.delete(home.resolve("gone/file")).insideOwnDirectory().ifPresent());
    }

    @Test
    void aTreeKeepsWhatItIsTold() throws IOException {
        var dir = Files.createDirectories(Environment.cacheDir().resolve("t/kept"));
        Files.writeString(dir.resolve("a"), "a");
        Files.writeString(Environment.cacheDir().resolve("t/b"), "b");
        HostFile.delete(Environment.cacheDir().resolve("t")).insideOwnDirectory().tree(List.of(dir));
        assertTrue(Files.exists(dir.resolve("a")));
        assertFalse(Files.exists(Environment.cacheDir().resolve("t/b")));
    }

    @Test
    void aFileMadeHereIsDeletedWherever() throws IOException {
        var file = Files.writeString(home.resolve("scratch"), "x");
        assertTrue(HostFile.delete(file).madeHere().ifPresent());
        assertFalse(Files.exists(file));
    }

    @Test
    void aFileUnderItsRootIsDeleted() throws IOException {
        var root = Files.createDirectory(home.resolve("store"));
        var file = Files.writeString(Files.createDirectory(root.resolve("ab")).resolve("entry"), "x");
        assertTrue(HostFile.delete(file).under(root).ifPresent());
        assertFalse(Files.exists(file));
    }

    @Test
    void aDeleteUnderARootRefusesWhatDotDotLeadsOutOf() throws IOException {
        var root = Files.createDirectory(home.resolve("store"));
        var file = Files.writeString(home.resolve("notes.txt"), "mine");
        var refused = assertThrows(HostFile.Failure.class,
                () -> HostFile.delete(root.resolve("../notes.txt")).under(root).ifPresent());
        assertEquals("isx did not delete " + root.resolve("../notes.txt") + ": it is not under " + root + ".",
                refused.getMessage());
        assertTrue(Files.exists(file));
    }

    /** The system follows {@code sub} before the {@code ..} after it, so the path is refused, never resolved. */
    @Test
    void aDeleteUnderARootRefusesDotDotEvenWhenItsSpellingStaysInside(@TempDir Path elsewhere) throws IOException {
        var root = Files.createDirectory(home.resolve("store"));
        Files.createSymbolicLink(root.resolve("sub"), Files.createDirectory(elsewhere.resolve("dir")));
        var victim = Files.writeString(elsewhere.resolve("victim"), "mine");
        Files.writeString(root.resolve("victim"), "isx's");
        assertThrows(HostFile.Failure.class, () -> HostFile.delete(root.resolve("sub/../victim")).under(root).ifPresent());
        assertEquals("mine", Files.readString(victim));
        assertTrue(Files.exists(root.resolve("victim")));
    }

    @Test
    void aDeleteUnderARootRefusesTheRootItselfAndItsSiblings() throws IOException {
        var root = Files.createDirectory(home.resolve("store"));
        var sibling = Files.writeString(home.resolve("store-old"), "x");
        assertThrows(HostFile.Failure.class, () -> HostFile.delete(root).under(root).tree());
        assertThrows(HostFile.Failure.class, () -> HostFile.delete(sibling).under(root).ifPresent());
        assertFalse(HostFile.delete(sibling).under(root).quietly());
        assertTrue(Files.exists(root));
        assertTrue(Files.exists(sibling));
    }

    @Test
    void aDeleteBecauseGoesWhileTheFileIsTheOneSeen() throws IOException {
        var file = Files.writeString(home.resolve("key"), "broken");
        var seen = HostFile.look(file);
        assertTrue(HostFile.delete(file).because("ssh-keygen refused it", seen).ifPresent());
        assertFalse(Files.exists(file));
    }

    @Test
    void aDeleteBecauseIsRefusedOnceTheFileChanged() throws IOException {
        var file = Files.writeString(home.resolve("key"), "broken");
        var seen = HostFile.look(file);
        Files.delete(file);
        Files.writeString(file, "a new key another isx made");
        var refused = assertThrows(HostFile.Failure.class,
                () -> HostFile.delete(file).because("ssh-keygen refused it", seen).ifPresent());
        assertEquals("isx did not delete " + file + ", which it deletes only because ssh-keygen refused it:"
                + " it changed since isx looked at it.", refused.getMessage());
        assertEquals("a new key another isx made", Files.readString(file));
    }

    @Test
    void aDeleteBecauseOfAnAbsentFileLeavesOneMadeSince() throws IOException {
        var file = home.resolve("key.pub");
        var seen = HostFile.look(file);
        assertFalse(seen.present());
        Files.writeString(file, "made meanwhile");
        assertThrows(HostFile.Failure.class, () -> HostFile.delete(file).because("it has no pair", seen).ifPresent());
        assertTrue(Files.exists(file));
    }

    @Test
    void aDeleteBecauseNamesWhy() {
        var file = home.resolve("x");
        assertThrows(IllegalArgumentException.class, () -> HostFile.delete(file).because(" ", HostFile.look(file)));
        assertThrows(IllegalArgumentException.class,
                () -> HostFile.delete(file).because("why", HostFile.look(home.resolve("y"))));
    }
}
