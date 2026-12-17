package dev.incusspawn.lifecycle;

import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dev.incusspawn.git.GitTestUtils.runGit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A branch adds the host checkouts' {@code isx://} remotes while it starts, and is done with
 * them before it returns, failed or not: their steps are reported, and a failed branch's cleanup
 * finds every remote added (design/git.md "Auto-remote: added while the branch starts").
 */
@ExtendWith(TempHome.class)
class BranchHostRemotesTest {

    private Path checkout;

    @BeforeEach
    void hostCheckout() throws Exception {
        var home = Path.of(System.getProperty("user.home"));
        checkout = home.resolve("code/app");
        Files.createDirectories(checkout);
        runGit(checkout, "init");
        runGit(checkout, "remote", "add", "origin", "https://github.com/owner/app.git");
        var configDir = home.resolve(".config/incus-spawn");
        Files.createDirectories(configDir.resolve("images"));
        Files.writeString(configDir.resolve("config.yaml"), "host-path: \"" + home.resolve("code") + "\"\n");
        Files.writeString(configDir.resolve("images/app.yaml"), """
                name: tpl-app
                parent: tpl-minimal
                repos:
                  - url: https://github.com/owner/app.git
                    path: /home/agentuser/app
                """);
    }

    private static FakeIncusDaemon daemon() {
        return new FakeIncusDaemon().container("tpl-app",
                Map.of(Metadata.TYPE, Metadata.TYPE_BASE, Metadata.PROFILE, "tpl-app"));
    }

    /** Airgapped and not started, so the branch is only its configuration. */
    private static void branch(FakeIncusDaemon daemon, Path inbox) {
        var request = new BranchFlow.Request("tpl-app", "dev-1", false, false, NetworkMode.AIRGAP,
                inbox, null, null, null, List.of(), false, Map.of(), null);
        BranchFlow.create(daemon.client(), BranchFlow.preflight(daemon.client(), request, ImageDef.loadAll()));
    }

    private String added() {
        return "Added git remote 'dev-1' in " + checkout;
    }

    @Test
    void aBranchHasItsRemotesWhenItReturns() throws Exception {
        var said = RecordingOutput.during(() -> branch(daemon(), null));

        assertThat(said.events(RecordingOutput.Kind.STEP)).extracting(RecordingOutput.Event::msg).contains(added());
        assertThat(runGit(checkout, "remote", "get-url", "dev-1")).contains("isx://dev-1//home/agentuser/app");
    }

    @Test
    void aFailedBranchIsDoneWithItsRemotesBeforeItFails() throws Exception {
        // The inbox is attached after the remotes started, and its write is refused
        var inbox = Files.createDirectories(Path.of(System.getProperty("user.home")).resolve("inbox"));
        var daemon = daemon().refuseWritesContaining(InstanceLifecycle.INBOX_PATH);

        var said = RecordingOutput.during(() ->
                assertThatThrownBy(() -> branch(daemon, inbox)).isInstanceOf(RuntimeException.class));

        // Reported only by the wait, so the failure came after it
        assertThat(said.events(RecordingOutput.Kind.STEP)).extracting(RecordingOutput.Event::msg).contains(added());
        assertThat(runGit(checkout, "remote", "get-url", "dev-1")).contains("isx://dev-1//home/agentuser/app");
    }

    /**
     * The branch's start does not wait for the remotes: the add is held (its checkout's Git config
     * includes a pipe nobody has written to) until the branch has reached the inbox, a step of the
     * configured branch that follows the remotes' start. Where the remotes were added first, the
     * add finishes before the branch gets there, and the watchdog only keeps that run from hanging.
     */
    @Test
    void theBranchGetsPastItsStartWhileItsRemotesAreStillBeingAdded() throws Exception {
        var gate = Path.of(System.getProperty("user.home")).resolve("gate");
        runProcess("mkfifo", gate.toString());
        runGit(checkout, "config", "include.path", gate.toString());
        var inbox = Files.createDirectories(Path.of(System.getProperty("user.home")).resolve("inbox"));
        var reached = new java.util.concurrent.CountDownLatch(1);
        var remoteAddedAtInbox = new java.util.concurrent.atomic.AtomicBoolean();
        var daemon = daemon().onWriteContaining(InstanceLifecycle.INBOX_PATH, () -> {
            remoteAddedAtInbox.set(readConfig().contains("[remote \"dev-1\"]"));
            reached.countDown();
        });
        // Opens the pipe for each Git process that reads the config, once the branch has got past
        var feeder = Thread.ofPlatform().daemon().start(() -> {
            try {
                reached.await(10, java.util.concurrent.TimeUnit.SECONDS);
                while (!Thread.currentThread().isInterrupted()) {
                    Files.writeString(gate, "");
                }
            } catch (Exception e) {
                // Stopped
            }
        });
        try {
            RecordingOutput.during(() -> branch(daemon, inbox));
        } finally {
            feeder.interrupt();
            // The pipe is not served any more: Git must not read it again
            Files.writeString(checkout.resolve(".git/config"),
                    readConfig().replaceAll("(?m)^\\[include\\]\\R\\s*path = .*\\R", ""));
        }

        assertThat(remoteAddedAtInbox).as("the remote was already added when the branch attached its inbox").isFalse();
        assertThat(runGit(checkout, "remote")).contains("dev-1");
    }

    private String readConfig() {
        try {
            return Files.readString(checkout.resolve(".git/config"));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static void runProcess(String... command) throws Exception {
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        assertThat(process.waitFor()).isZero();
    }
}
