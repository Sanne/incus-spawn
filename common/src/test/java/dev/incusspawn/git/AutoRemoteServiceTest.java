package dev.incusspawn.git;

import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.Metadata;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static dev.incusspawn.git.GitTestUtils.runGit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AutoRemoteServiceTest {

    @TempDir
    Path tempDir;

    private String originalUserHome;

    @BeforeEach
    void setup() {
        // Set user.home to tempDir so SpawnConfig.load() (called by AutoRemoteService)
        // finds our test config at tempDir/.config/incus-spawn/config.yaml
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
    }

    @AfterEach
    void tearDown() {
        if (originalUserHome != null) {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    void addRemotesChecksAllRemotesNotJustOrigin() throws IOException, InterruptedException {
        // Setup: create host repo with fork as origin, upstream as canonical
        var repoDir = tempDir.resolve("incus-spawn");
        repoDir.toFile().mkdirs();
        runGit(repoDir, "init");
        runGit(repoDir, "config", "user.name", "Test User");
        runGit(repoDir, "config", "user.email", "test@example.com");
        runGit(repoDir, "commit", "--allow-empty", "-m", "Initial commit");
        runGit(repoDir, "remote", "add", "origin", "git@github.com:yrodiere/incus-spawn.git");
        runGit(repoDir, "remote", "add", "upstream", "https://github.com/Sanne/incus-spawn.git");

        // Create config directory and files (user.home is set to tempDir in @BeforeEach)
        var configDir = tempDir.resolve(".config/incus-spawn");
        configDir.toFile().mkdirs();
        Files.writeString(configDir.resolve("config.yaml"), "host-path: \"" + tempDir + "\"");

        // Create image definition that declares the upstream repo
        var imagesDir = configDir.resolve("images");
        imagesDir.toFile().mkdirs();
        var imageDef = """
                name: tpl-incus-spawn
                parent: tpl-minimal
                repos:
                  - url: https://github.com/Sanne/incus-spawn/
                    path: /home/agentuser/incus-spawn
                """;
        Files.writeString(imagesDir.resolve("incus-spawn.yaml"), imageDef);

        // Mock IncusClient to return parent template
        var incus = mock(IncusClient.class);
        when(incus.instanceMetadataOrThrow("test-instance"))
                .thenReturn(instance("tpl-incus-spawn", ""));

        // Call AutoRemoteService.addRemotes - this should add the remote despite origin not matching
        AutoRemoteService.addRemotes(incus, "test-instance", RecordingOutput.QUIET);

        // Verify: remote was added because upstream (not origin) matches the template repo
        var remotes = runGit(repoDir, "remote", "-v");
        assertThat(remotes)
                .as("Remote 'test-instance' should have been added")
                .contains("test-instance")
                .contains("isx://test-instance//home/agentuser/incus-spawn");
    }

    @Test
    void addRemotesFindsMultipleClonesOfSameRepo() throws IOException, InterruptedException {
        // Setup: create three host repos that all have a remote matching the same URL
        var upstream = tempDir.resolve("upstream/cxf");
        var upstreamAlt = tempDir.resolve("upstream/cxf-4.1");
        var downstream = tempDir.resolve("downstream/cxf");
        for (var dir : List.of(upstream, upstreamAlt, downstream)) {
            dir.toFile().mkdirs();
            runGit(dir, "init");
            runGit(dir, "config", "user.name", "Test User");
            runGit(dir, "config", "user.email", "test@example.com");
            runGit(dir, "commit", "--allow-empty", "-m", "Initial commit");
            runGit(dir, "remote", "add", "origin", "https://github.com/apache/cxf.git");
        }

        // Create config pointing at both base directories
        var configDir = tempDir.resolve(".config/incus-spawn");
        configDir.toFile().mkdirs();
        Files.writeString(configDir.resolve("config.yaml"),
                "host-paths:\n  - \"" + tempDir.resolve("upstream") + "\"\n  - \"" + tempDir.resolve("downstream") + "\"");

        // Create image definition with the repo
        var imagesDir = configDir.resolve("images");
        imagesDir.toFile().mkdirs();
        Files.writeString(imagesDir.resolve("cxf.yaml"), """
                name: tpl-cxf
                parent: tpl-minimal
                repos:
                  - url: https://github.com/apache/cxf.git
                    path: /home/agentuser/cxf
                """);

        var incus = mock(IncusClient.class);
        when(incus.instanceMetadataOrThrow("my-fix")).thenReturn(instance("tpl-cxf", ""));

        var said = new RecordingOutput();
        AutoRemoteService.addRemotes(incus, "my-fix", said);
        var messages = said.events(RecordingOutput.Kind.STEP);

        // All three host repos should have gotten the remote
        assertThat(messages).hasSize(3);
        for (var dir : List.of(upstream, upstreamAlt, downstream)) {
            var remotes = runGit(dir, "remote", "-v");
            assertThat(remotes)
                    .as("Remote 'my-fix' should have been added in " + dir)
                    .contains("my-fix")
                    .contains("isx://my-fix//home/agentuser/cxf");
        }
    }

    @Test
    void addRemotesFindsRenamedDirectory() throws IOException, InterruptedException {
        // Setup: host repo in ~/work/cq but the container repo URL is for camel-quarkus
        var repoDir = tempDir.resolve("work/cq");
        repoDir.toFile().mkdirs();
        runGit(repoDir, "init");
        runGit(repoDir, "config", "user.name", "Test User");
        runGit(repoDir, "config", "user.email", "test@example.com");
        runGit(repoDir, "commit", "--allow-empty", "-m", "Initial commit");
        runGit(repoDir, "remote", "add", "origin", "https://github.com/apache/camel-quarkus.git");

        var configDir = tempDir.resolve(".config/incus-spawn");
        configDir.toFile().mkdirs();
        Files.writeString(configDir.resolve("config.yaml"),
                "host-path: \"" + tempDir.resolve("work") + "\"");

        var imagesDir = configDir.resolve("images");
        imagesDir.toFile().mkdirs();
        Files.writeString(imagesDir.resolve("cq.yaml"), """
                name: tpl-cq
                parent: tpl-minimal
                repos:
                  - url: https://github.com/apache/camel-quarkus.git
                    path: /home/agentuser/camel-quarkus
                """);

        var incus = mock(IncusClient.class);
        when(incus.instanceMetadataOrThrow("my-branch")).thenReturn(instance("tpl-cq", ""));

        var said = new RecordingOutput();
        AutoRemoteService.addRemotes(incus, "my-branch", said);
        var messages = said.events(RecordingOutput.Kind.STEP);

        assertThat(messages).hasSize(1);
        var remotes = runGit(repoDir, "remote", "-v");
        assertThat(remotes)
                .contains("my-branch")
                .contains("isx://my-branch//home/agentuser/camel-quarkus");
    }

    @Test
    void anExistingRemoteIsReportedThroughTheCallersWarningSink() throws Exception {
        // The TUI adds remotes while it draws, where a line on stderr scrambles the screen (#1624).
        var repoDir = existingRemoteFixture("/home/agentuser/app");
        var incus = mock(IncusClient.class);
        when(incus.instanceMetadataOrThrow("work")).thenReturn(instance("tpl-app", ""));

        var said = new RecordingOutput();
        // Only there: nothing reaches the bound output, the terminal under the TUI
        var bound = RecordingOutput.during(() -> AutoRemoteService.addRemotes(incus, "work", said));
        var warnings = said.warnings();

        assertThat(bound.events()).isEmpty();
        assertThat(said.events(RecordingOutput.Kind.STEP)).isEmpty();
        assertThat(warnings).containsExactly("remote 'work' already exists in " + repoDir
                + "; to add it manually: git -C " + repoDir + " remote add <name> isx://work//home/agentuser/app");
    }

    @Test
    void aWarningShowsTheTemplatesRepositoryPathAsText() throws Exception {
        // A template, project-local included, decides the path the warning quotes (#1624).
        existingRemoteFixture("/home/agentuser/\\e]0;pwned\\a\\e[2Japp");
        var incus = mock(IncusClient.class);
        when(incus.instanceMetadataOrThrow("work")).thenReturn(instance("tpl-app", ""));

        var said = new RecordingOutput();
        AutoRemoteService.addRemotes(incus, "work", said);
        var warnings = said.warnings();

        assertThat(warnings).hasSize(1);
        assertThat(warnings.getFirst()).endsWith("isx://work//home/agentuser/ ]0;pwned  [2Japp");
    }

    /** A host checkout of a template's repository that already has a remote named {@code work}. */
    private Path existingRemoteFixture(String containerPath) throws Exception {
        var repoDir = tempDir.resolve("src/app");
        repoDir.toFile().mkdirs();
        runGit(repoDir, "init");
        runGit(repoDir, "remote", "add", "origin", "https://github.com/owner/app.git");
        runGit(repoDir, "remote", "add", "work", "https://example.com/other.git");
        var configDir = tempDir.resolve(".config/incus-spawn");
        configDir.toFile().mkdirs();
        Files.writeString(configDir.resolve("config.yaml"), "host-path: \"" + tempDir.resolve("src") + "\"");
        var imagesDir = configDir.resolve("images");
        imagesDir.toFile().mkdirs();
        Files.writeString(imagesDir.resolve("app.yaml"), """
                name: tpl-app
                parent: tpl-minimal
                repos:
                  - url: https://github.com/owner/app.git
                    path: "%s"
                """.formatted(containerPath));
        return repoDir;
    }

    @Test
    void removeRemotesFindsOldStyleSingleSlashAbsoluteUrls() throws Exception {
        var host = tempDir.resolve("repo");
        Files.createDirectories(host);
        runGit(host, "init");
        runGit(host, "remote", "add", "origin", "https://github.com/owner/repo.git");
        // Old-style single-slash absolute URL
        runGit(host, "remote", "add", "old-inst", "isx://old-inst/home/agentuser/repo");
        var configDir = tempDir.resolve(".config/incus-spawn");
        configDir.toFile().mkdirs();
        Files.writeString(configDir.resolve("config.yaml"), "host-path: \"" + tempDir + "\"");

        AutoRemoteService.removeRemotes("old-inst", RecordingOutput.QUIET);

        assertThat(runGit(host, "remote").strip().lines().toList()).containsExactly("origin");
    }

    /** A cleanup that fails says so on its warning sink, unmarked, and its progress stays progress (#1703). */
    @Test
    void aFailedCleanupWarnsOnItsOwnSink() throws Exception {
        // A directory where the cleanup record should be cannot be read as one
        Files.createDirectories(HostRepoSources.cleanupFile("old-inst"));
        assertThat(HostRepoSources.cleanupFile("old-inst")).startsWith(tempDir);
        var said = new RecordingOutput();

        AutoRemoteService.removeRemotes("old-inst", said);

        assertThat(said.events()).hasSize(1);
        assertThat(said.events().getFirst().kind()).isEqualTo(RecordingOutput.Kind.WARN);
        assertThat(said.events().getFirst().msg()).startsWith("could not read host-source remote cleanup record: ");
    }

    private static io.hyperfoil.tools.jjq.value.JqValue instance(String template, String sources) {
        return io.hyperfoil.tools.jjq.value.JqValues.fromJavaObject(
                java.util.Map.of("config", java.util.Map.of(Metadata.PARENT, template,
                        Metadata.HOST_REPOSITORIES, sources)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void hostSourceRemotesNeedNoGlobalMappingAndCleanupSurvivesTemplateRemoval(boolean bare) throws Exception {
        var host = tempDir.resolve("private");
        Files.createDirectories(host);
        runGit(host, bare ? new String[]{"init", "--bare"} : new String[]{"init"});
        runGit(host, "remote", "add", "origin", "ssh://corporate.invalid/private");
        var incus = mock(IncusClient.class);
        var sources = io.hyperfoil.tools.jjq.value.JqValues.serialize(io.hyperfoil.tools.jjq.value.JqValues.fromJavaObject(java.util.Map.of("/home/agentuser/private", host.toString())));
        when(incus.instanceMetadataOrThrow("work")).thenReturn(instance("missing-template", sources));
        AutoRemoteService.addRemotes(incus, "work", RecordingOutput.QUIET);
        assertThat(runGit(host, "remote", "get-url", "work")).contains("isx://work//home/agentuser/private");
        // Cleanup follows the URL even if the user renamed the remote, and preserves other instances.
        runGit(host, "remote", "rename", "work", "renamed");
        runGit(host, "remote", "add", "other", "isx://other//home/agentuser/private");
        // Cleanup receives only the name, after Incus has already destroyed the instance.
        AutoRemoteService.removeRemotes("work", RecordingOutput.QUIET);
        assertThat(runGit(host, "remote").strip().lines().toList()).containsExactly("origin", "other");
        assertThat(HostRepoSources.cleanupFile("work")).doesNotExist();
        assertThat(runGit(host, "remote", "get-url", "origin")).contains("corporate.invalid");
    }

}
