package dev.incusspawn.git;

import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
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
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static dev.incusspawn.git.GitTestUtils.runGit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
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
        AutoRemoteService.addRemotes(incus, InstanceName.of("test-instance"), RecordingOutput.QUIET);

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
        AutoRemoteService.addRemotes(incus, InstanceName.of("my-fix"), said);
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
        AutoRemoteService.addRemotes(incus, InstanceName.of("my-branch"), said);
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
        var bound = RecordingOutput.during(() -> AutoRemoteService.addRemotes(incus, InstanceName.of("work"), said));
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
        AutoRemoteService.addRemotes(incus, InstanceName.of("work"), said);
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

    /**
     * A record directory that cannot be searched is not taken for no record (#3114): a cleanup that went on
     * without it would leave the remotes it names, so it warns with what fixes the directory.
     */
    @Test
    void aCleanupRecordThatCannotBeReadIsNeverTakenForNone() throws Exception {
        assumeFalse("root".equals(System.getProperty("user.name")), "root is refused nothing by a mode");
        var record = HostRepoSources.cleanupFile("old-inst");
        Files.createDirectories(record.getParent());
        Files.writeString(record, "{}");
        Files.setPosixFilePermissions(record.getParent(), PosixFilePermissions.fromString("rw-------"));
        var said = new RecordingOutput();
        try {
            AutoRemoteService.removeRemotes("old-inst", said);
        } finally {
            Files.setPosixFilePermissions(record.getParent(), PosixFilePermissions.fromString("rwx------"));
        }

        assertThat(said.warnings()).hasSize(1);
        assertThat(said.warnings().getFirst())
                .startsWith("could not read host-source remote cleanup record: ")
                .contains("chmod u+rwx '" + record.getParent().toRealPath() + "'");
        assertThat(record).exists();
    }

    /**
     * More checkouts than are added at once: each gets its remote, and they are reported in the
     * order the scan found them, however the parallel adds finished.
     */
    @Test
    void everyCheckoutGetsItsRemoteAndTheyAreReportedInTheOrderFound() throws Exception {
        var count = AutoRemoteService.PARALLEL_ADDS * 2 + 1;
        var dirs = new java.util.ArrayList<Path>();
        for (int i = 0; i < count; i++) {
            var dir = tempDir.resolve("code/app-" + i);
            Files.createDirectories(dir);
            runGit(dir, "init");
            runGit(dir, "remote", "add", "origin", "https://github.com/owner/app.git");
            dirs.add(dir);
        }
        appTemplate("host-path: \"" + tempDir.resolve("code") + "\"");
        var found = GitRemoteUtils.findAllCandidateRepoDirs(dev.incusspawn.config.SpawnConfig.load());
        var incus = mock(IncusClient.class);
        when(incus.instanceMetadataOrThrow("work")).thenReturn(instance("tpl-app", ""));

        var said = new RecordingOutput();
        AutoRemoteService.addRemotes(incus, InstanceName.of("work"), said);

        assertThat(said.warnings()).isEmpty();
        assertThat(said.events(RecordingOutput.Kind.STEP)).extracting(RecordingOutput.Event::msg)
                .containsExactlyElementsOf(found.stream().map(d -> "Added git remote 'work' in " + d).toList());
        for (var dir : dirs) {
            assertThat(runGit(dir, "remote", "get-url", "work")).contains("isx://work//home/agentuser/app");
        }
    }

    /**
     * A worktree shares its main checkout's config, and a symlink reaches the same one: the remote
     * is added to that config once, since two adds of one name to one config at once would race for its lock.
     */
    @Test
    void oneConfigFileIsOneTarget() throws Exception {
        var main = tempDir.resolve("code/app");
        Files.createDirectories(main);
        runGit(main, "init");
        runGit(main, "config", "user.name", "Test User");
        runGit(main, "config", "user.email", "test@example.com");
        runGit(main, "commit", "--allow-empty", "-m", "Initial commit");
        var worktree = tempDir.resolve("code/app-wt");
        runGit(main, "worktree", "add", worktree.toString());
        var link = Files.createSymbolicLink(tempDir.resolve("link"), main);
        var other = tempDir.resolve("code/other");
        Files.createDirectories(other);
        runGit(other, "init");

        var targets = AutoRemoteService.distinctConfigs(List.of(
                new AutoRemoteService.Target(main, "/a"), new AutoRemoteService.Target(worktree, "/b"),
                new AutoRemoteService.Target(link, "/c"), new AutoRemoteService.Target(other, "/d")));

        assertThat(targets).extracting(AutoRemoteService.Target::containerPath).containsExactly("/a", "/d");
    }

    /** Adding in the background reports nothing until finished, then each remote once, on the finisher's output. */
    @Test
    void backgroundRemotesAreReportedWhenFinishedAndOnlyOnce() throws Exception {
        var dir = tempDir.resolve("code/app");
        Files.createDirectories(dir);
        runGit(dir, "init");
        runGit(dir, "remote", "add", "origin", "https://github.com/owner/app.git");
        appTemplate("host-path: \"" + tempDir.resolve("code") + "\"");

        var bound = RecordingOutput.during(() -> {
            var pending = AutoRemoteService.addRemotesInBackground(InstanceName.of("work"), instance("tpl-app", ""), null, null);
            var said = new RecordingOutput();
            pending.finish(said);
            pending.finish(said);

            assertThat(said.events(RecordingOutput.Kind.STEP)).extracting(RecordingOutput.Event::msg)
                    .containsExactly("Added git remote 'work' in " + dir);
            assertThat(said.warnings()).isEmpty();
        });
        // The background thread reports through the finisher, never the bound output
        assertThat(bound.events()).isEmpty();
        assertThat(runGit(dir, "remote", "get-url", "work")).contains("isx://work//home/agentuser/app");
    }

    /** The remotes are a convenience: a failure in the background is a warning, never the branch's failure. */
    @Test
    void aBackgroundFailureIsAWarning() {
        var pending = AutoRemoteService.addRemotesInBackground(InstanceName.of("work"), instance("tpl-app", "[1]"), null, null);
        var said = new RecordingOutput();

        pending.finish(said);

        assertThat(said.warnings()).singleElement().asString().contains("work");
    }

    /** {@code config.yaml} with {@code configYaml}, and a template {@code tpl-app} that clones owner/app. */
    private void appTemplate(String configYaml) throws IOException {
        var configDir = tempDir.resolve(".config/incus-spawn");
        Files.createDirectories(configDir.resolve("images"));
        Files.writeString(configDir.resolve("config.yaml"), configYaml);
        Files.writeString(configDir.resolve("images/app.yaml"), """
                name: tpl-app
                parent: tpl-minimal
                repos:
                  - url: https://github.com/owner/app.git
                    path: /home/agentuser/app
                """);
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
        AutoRemoteService.addRemotes(incus, InstanceName.of("work"), RecordingOutput.QUIET);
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

    @Test
    void aFailedCodeDirectoryScanStillAddsTheHostSourceRemotes() throws Exception {
        var host = tempDir.resolve("private");
        Files.createDirectories(host);
        runGit(host, "init");
        // A code directory is configured, so the scan runs after the host sources were found
        var configDir = tempDir.resolve(".config/incus-spawn");
        Files.createDirectories(configDir);
        Files.writeString(configDir.resolve("config.yaml"), "host-path: \"" + tempDir + "\"\n");
        // What an ambiguous repository name does in the scan: it throws
        java.util.Map<String, dev.incusspawn.config.ImageDef> defs = new java.util.HashMap<>() {
            @Override
            public dev.incusspawn.config.ImageDef get(Object key) {
                throw new IllegalStateException("Found multiple host directories for repo 'app'");
            }
        };
        var sources = io.hyperfoil.tools.jjq.value.JqValues.serialize(io.hyperfoil.tools.jjq.value.JqValues.fromJavaObject(
                java.util.Map.of("/home/agentuser/private", host.toString())));

        var messages = AutoRemoteService.add(InstanceName.of("work"), instance("tpl-app", sources), null, defs);

        assertThat(runGit(host, "remote", "get-url", "work")).contains("isx://work//home/agentuser/private");
        assertThat(messages).anyMatch(m -> m.warning() && m.text().toString().contains("Found multiple host directories"));
        assertThat(messages).anyMatch(m -> !m.warning() && m.text().toString().contains("Added git remote 'work'"));
    }

    /**
     * A workshop's template says nothing about its project, so no checkout gets its remote (#3519),
     * whether it matches the template's {@code repos:} or is recorded as a host source.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyAWorkshopInstanceGetsNoRemotes(boolean workshop) throws Exception {
        var matching = tempDir.resolve("code/app");
        Files.createDirectories(matching);
        runGit(matching, "init");
        runGit(matching, "remote", "add", "origin", "https://github.com/owner/app.git");
        var hostSource = tempDir.resolve("private");
        Files.createDirectories(hostSource);
        runGit(hostSource, "init");
        appTemplate("host-path: \"" + tempDir.resolve("code") + "\"");
        var config = new java.util.HashMap<String, Object>(java.util.Map.of(
                Metadata.PARENT, "tpl-app",
                Metadata.HOST_REPOSITORIES, io.hyperfoil.tools.jjq.value.JqValues.serialize(
                        io.hyperfoil.tools.jjq.value.JqValues.fromJavaObject(
                                java.util.Map.of("/home/agentuser/private", hostSource.toString())))));
        if (workshop) config.put(Metadata.WORKSHOP_SESSION, Metadata.newWorkshopSession());
        var instance = io.hyperfoil.tools.jjq.value.JqValues.fromJavaObject(java.util.Map.of("config", config));

        var said = new RecordingOutput();
        AutoRemoteService.addRemotes(InstanceName.of("work"), instance, said);

        for (var dir : List.of(matching, hostSource)) {
            assertThat(runGit(dir, "remote").lines().toList().contains("work")).as("%s", dir).isEqualTo(!workshop);
        }
        assertThat(Files.exists(HostRepoSources.cleanupFile("work"))).isEqualTo(!workshop);
        if (workshop) assertThat(said.events()).isEmpty();
    }

}
