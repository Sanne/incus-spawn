package dev.incusspawn.tool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The {@code idea-warm-up} command the built-in {@code idea-backend} installs (#2828), run in a
 * local shell against a stand-in backend that writes project files the way an IDE open does.
 * Linux only, as the guest is: it uses {@code flock}.
 */
@EnabledOnOs(OS.LINUX)
class IdeaWarmUpTest {

    @TempDir
    Path home;

    /** Installs the command under {@code home}, its backend a script that runs {@code backend}. */
    private Path install(String backend) throws Exception {
        ToolDef def;
        try (var in = IdeaWarmUpTest.class.getResourceAsStream("/tools/idea-backend.yaml")) {
            def = ToolDef.loadFromStream(in);
        }
        var step = def.getRun().stream().filter(s -> s.contains("idea-warm-up << ")).findFirst().orElseThrow();
        var bin = Files.createDirectories(home.resolve("opt-idea/bin"));
        var server = bin.resolve("remote-dev-server.sh");
        Files.writeString(server, "#!/bin/sh\n[ \"$1\" = warm-up ] || exit 9\n" + backend + "\n");
        assertTrue(server.toFile().setExecutable(true));
        var command = home.resolve("idea-warm-up");
        GuestShell.run(home, Map.of(), "sh", "-c", step
                .replace("/usr/local/bin/idea-warm-up", command.toString())
                .replace("/opt/idea/", home.resolve("opt-idea") + "/")
                .replace("/tmp/idea-warm-up.lock", home.resolve("warm-up.lock").toString()));
        return command;
    }

    private Path repository() throws Exception {
        var repo = Files.createDirectories(home.resolve("repo"));
        GuestShell.run(home, Map.of(), "git", "init", "-q", repo.toString());
        Files.writeString(repo.resolve("notes.txt"), "mine\n");
        return repo;
    }

    @Test
    void whatTheIdeWritesStaysOutOfGitStatus() throws Exception {
        var command = install("mkdir -p \"$2/.idea\" && touch \"$2/.idea/misc.xml\" \"$2/repo.iml\"");
        var repo = repository();

        GuestShell.run(home, Map.of(), command.toString(), repo.toString());

        // The file that was untracked before stays shown; the IDE's are excluded, in this clone alone.
        assertEquals("?? notes.txt\n", GuestShell.exec(home, Map.of(), "git", "-C", repo.toString(), "status", "--porcelain").output());
        assertEquals("/.idea/\n/repo.iml\n", excluded(repo));
    }

    @Test
    void aSubdirectorysFilesAreExcludedWhereTheyAre() throws Exception {
        // The exclude lines are anchored at the repository's root, so they must name the subdirectory.
        var command = install("mkdir -p \"$2/.idea\" && touch \"$2/core.iml\"");
        var repo = repository();
        var module = Files.createDirectories(repo.resolve("modules/core"));
        Files.writeString(module.resolve("Main.java"), "class Main {}\n");
        GuestShell.run(home, Map.of(), "git", "-C", repo.toString(), "add", "modules");

        GuestShell.run(home, Map.of(), command.toString(), module.toString());

        assertEquals("A  modules/core/Main.java\n?? notes.txt\n",
                GuestShell.exec(home, Map.of(), "git", "-C", repo.toString(), "status", "--porcelain").output());
        assertEquals("/modules/core/.idea/\n/modules/core/core.iml\n", excluded(repo));
    }

    @Test
    void namesWithPatternOrNonAsciiCharactersAreExcludedToo() throws Exception {
        var command = install("touch \"$2/foo[1].iml\" \"$2/m\u00f3dulo.iml\" \"$2/#x.iml\" \"$2/!y.iml\" \"$2/a*b.iml\"");
        var repo = repository();

        GuestShell.run(home, Map.of(), command.toString(), repo.toString());

        assertEquals("?? notes.txt\n",
                GuestShell.exec(home, Map.of(), "git", "-C", repo.toString(), "status", "--porcelain").output());
    }

    private static String excluded(Path repo) throws Exception {
        return Files.readString(repo.resolve(".git/info/exclude"))
                .lines().filter(l -> !l.startsWith("#")).map(l -> l + "\n").reduce("", String::concat);
    }

    @Test
    void aFailedWarmUpFailsThePrime() throws Exception {
        var command = install("exit 3");
        var repo = repository();

        var result = GuestShell.exec(home, Map.of(), "sh", "-c", "cd \"$1\" && \"$2\"", "sh", repo.toString(), command.toString());

        assertEquals(3, result.exitCode(), result.output());
    }
}
