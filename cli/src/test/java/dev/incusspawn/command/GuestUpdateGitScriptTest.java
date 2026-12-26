package dev.incusspawn.command;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static dev.incusspawn.git.GitTestUtils.git;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the update's git scripts in a home of real clones (#3285): an update without its primes only
 * fetches, and one with them moves each clone on only where that is safe.
 */
class GuestUpdateGitScriptTest {

    @TempDir
    Path tmp;
    private Path upstream;
    private Path home;
    private String first;
    private String second;

    @BeforeEach
    void clones() throws Exception {
        upstream = tmp.resolve("upstream");
        home = tmp.resolve("home");
        Files.createDirectories(home);
        git(tmp, "init", "-q", "-b", "main", upstream.toString());
        first = commit("first");
        git(upstream, "tag", "v1");
        var url = upstream.toUri().toString();
        for (var name : List.of("tracking", "tag", "dirty", "diverged", "blocked")) {
            git(home, "clone", "-q", url, name);
        }
        git(home, "clone", "-q", "--depth", "1", url, "shallow");
        git(home.resolve("tag"), "checkout", "-q", "v1");
        Files.writeString(home.resolve("dirty/file"), "changed\n");
        Files.writeString(home.resolve("diverged/local"), "local\n");
        git(home.resolve("diverged"), "add", "local");
        git(home.resolve("diverged"), "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "local");
        second = commit("second");
        // Untracked here, and the file the upstream adds
        Files.writeString(home.resolve("blocked/added"), "generated\n");
    }

    @Test
    void anUpdateWithoutPrimesOnlyFetches() throws Exception {
        run(GuestUpdate.GIT_FETCH_SCRIPT);

        var tracking = home.resolve("tracking");
        assertEquals(first, git(tracking, "rev-parse", "HEAD"), "the checkout stays at what the build primed");
        assertEquals(second, git(tracking, "rev-parse", "origin/main"));
    }

    @Test
    void aProfileThatChangesHomeHidesNoClone() throws Exception {
        // The build clones under agentuser's home whatever HOME is; the update runs in a login shell
        run(GuestUpdate.GIT_FETCH_SCRIPT, Files.createDirectories(tmp.resolve("other")));

        assertEquals(second, git(home.resolve("tracking"), "rev-parse", "origin/main"));
    }

    @Test
    void anUpdateWithPrimesFastForwardsOnlyWhatCanMoveSafely() throws Exception {
        var output = run(GuestUpdate.GIT_FAST_FORWARD_SCRIPT);

        assertEquals(second, git(home.resolve("tracking"), "rev-parse", "HEAD"));
        assertEquals("", git(home.resolve("tracking"), "status", "--porcelain"));
        assertEquals(first, git(home.resolve("tag"), "rev-parse", "HEAD"), "a tag stays");
        assertEquals(first, git(home.resolve("shallow"), "rev-parse", "HEAD"), "a clone with its own depth stays");
        assertEquals(first, git(home.resolve("dirty"), "rev-parse", "HEAD"), "local changes stay");
        assertEquals("changed", Files.readString(home.resolve("dirty/file")).strip());
        var diverged = home.resolve("diverged");
        assertEquals(first, git(diverged, "rev-parse", "HEAD~1"), "a diverged branch keeps its own commit");
        assertEquals(second, git(diverged, "rev-parse", "origin/main"), "and is still fetched");
        assertEquals(first, git(home.resolve("blocked"), "rev-parse", "HEAD"), "a refused fast-forward stays, and fails nothing");

        var kept = output.lines().filter(l -> l.startsWith(GuestUpdate.KEPT)).sorted().toList();
        assertEquals(List.of(GuestUpdate.KEPT + "changes " + home + "/dirty/", GuestUpdate.KEPT + "diverged " + home + "/diverged/",
                GuestUpdate.KEPT + "refused " + home + "/blocked/"), kept, "only the clones a person may not expect to stay are named");
    }

    private String commit(String message) throws Exception {
        Files.writeString(upstream.resolve("file"), message + "\n");
        if (message.equals("second")) Files.writeString(upstream.resolve("added"), "upstream\n");
        git(upstream, "add", ".");
        git(upstream, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", message);
        return git(upstream, "rev-parse", "HEAD");
    }

    private String run(String script) throws Exception {
        return run(script, home);
    }

    /**
     * Runs {@code script} as the guest's login shell would, with {@link #home} for agentuser's home
     * and {@code HOME} at {@code shellHome}, and returns its output once it succeeded.
     */
    private String run(String script, Path shellHome) throws Exception {
        var pb = new ProcessBuilder("bash", "-c", script.replace("/home/agentuser", home.toString())).redirectErrorStream(true);
        var env = pb.environment();
        env.keySet().removeIf(k -> k.startsWith("GIT_"));
        env.put("HOME", shellHome.toString());
        env.put("GIT_CONFIG_NOSYSTEM", "1");
        env.put("GIT_CONFIG_GLOBAL", "/dev/null");
        var process = pb.start();
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the script ended");
        assertEquals(0, process.exitValue(), output);
        return output;
    }
}
