package dev.incusspawn.config;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class SpawnConfigTest {


    /** A config.yaml that does not parse reads as empty, and that empty config is never saved over it (#2523). */
    @Test
    void anUnreadableFileReadsAsEmptyAndIsNotSavedOver(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var file = dir.resolve("config.yaml");
        var broken = "claude:\n  accounts:\n    work: {apiKey: x\n";
        java.nio.file.Files.writeString(file, broken);
        SpawnConfig.useBenchFile(file);
        try {
            var config = SpawnConfig.load();
            assertTrue(config.getSearchPaths().isEmpty());
            config.setSearchPaths(java.util.List.of("/somewhere"));
            var refused = assertThrows(IllegalStateException.class, config::save);
            assertTrue(refused.getMessage().contains("left as it is"), refused.getMessage());
            var stopped = assertThrows(IllegalStateException.class, () -> SpawnConfig.loadToChange("try again"));
            assertTrue(stopped.getMessage().endsWith("so fix it and try again"), stopped.getMessage());
            assertEquals(broken, java.nio.file.Files.readString(file));
        } finally {
            SpawnConfig.useBenchFile(null);
        }
    }

    /** loadStrict reads as empty only a config.yaml that is not there, never one it cannot look at. */
    @Test
    void loadStrictThrowsForAConfigItCannotLookAt(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeFalse("root".equals(System.getProperty("user.name")),
                "root looks into a directory its mode closes");
        var closed = java.nio.file.Files.createDirectory(dir.resolve("closed"));
        java.nio.file.Files.writeString(closed.resolve("config.yaml"), "searchPaths:\n- /tpls\n");
        java.nio.file.Files.setPosixFilePermissions(closed, java.util.Set.of());
        SpawnConfig.useBenchFile(closed.resolve("config.yaml"));
        try {
            assertThrows(java.io.IOException.class, SpawnConfig::loadStrict);
        } finally {
            SpawnConfig.useBenchFile(null);
            java.nio.file.Files.setPosixFilePermissions(closed,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        }
    }

    /** A config.yaml that links to a file not there yet is the person's, so loadStrict throws rather than read it as empty. */
    @Test
    void loadStrictThrowsForADanglingLink(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var file = java.nio.file.Files.createSymbolicLink(dir.resolve("config.yaml"), dir.resolve("dotfiles/config.yaml"));
        SpawnConfig.useBenchFile(file);
        try {
            assertThrows(java.io.IOException.class, SpawnConfig::loadStrict);
        } finally {
            SpawnConfig.useBenchFile(null);
        }
    }

    /** loadStrict reads a config.yaml that is not there as empty. */
    @Test
    void loadStrictReadsAnAbsentConfigAsEmpty(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        SpawnConfig.useBenchFile(dir.resolve("config.yaml"));
        try {
            assertTrue(SpawnConfig.loadStrict().getSearchPaths().isEmpty());
        } finally {
            SpawnConfig.useBenchFile(null);
        }
    }

    /**
     * A config.yaml that does not parse is said to the person, once however often it is read,
     * and with why: read as empty in silence, it dropped every template search path (#2848).
     */
    @Test
    void anUnreadableFileIsWarnedOfOnce(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var file = dir.resolve("config.yaml");
        java.nio.file.Files.writeString(file, "searchPaths:\n- /tpls\nsearchPaths: []\n");
        SpawnConfig.useBenchFile(file);
        try {
            var warned = dev.incusspawn.util.RecordingOutput.during(() -> {
                SpawnConfig.load();
                SpawnConfig.load();
            }).events(dev.incusspawn.util.RecordingOutput.Kind.WARN_ASIDE);
            assertEquals(1, warned.size(), warned.toString());
            var message = warned.get(0).msg();
            assertTrue(message.startsWith("config.yaml cannot be read, so isx ignores every setting in it"), message);
            assertTrue(message.contains("config.yaml:3: duplicate key 'searchPaths'"), message);
        } finally {
            SpawnConfig.useBenchFile(null);
        }
    }

    /** A file that parses is not warned of. */
    @Test
    void aReadableFileIsNotWarnedOf(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var file = dir.resolve("config.yaml");
        java.nio.file.Files.writeString(file, "searchPaths:\n- /tpls\n");
        SpawnConfig.useBenchFile(file);
        try {
            assertEquals(java.util.List.of(), dev.incusspawn.util.RecordingOutput.during(SpawnConfig::load).events());
        } finally {
            SpawnConfig.useBenchFile(null);
        }
    }

    /** A file that parses is saved as before: the guard is only for one that did not. */
    @Test
    void aReadableFileIsSaved(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var file = dir.resolve("config.yaml");
        java.nio.file.Files.writeString(file, "claude:\n  accounts:\n    work: {apiKey: x}\n");
        SpawnConfig.useBenchFile(file);
        try {
            var config = SpawnConfig.loadToChange("try again");
            config.setSearchPaths(java.util.List.of("/somewhere"));
            config.save();
            var saved = SpawnConfig.load();
            assertEquals(java.util.List.of("/somewhere"), saved.getSearchPaths());
            assertEquals("x", AccountResolver.navigate(saved.tree(), "claude.accounts.work.apiKey"));
        } finally {
            SpawnConfig.useBenchFile(null);
        }
    }

    @Test
    void saveSwapsTheLinkedFileWholeAndOwnerOnly(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var realDir = java.nio.file.Files.createDirectories(dir.resolve("dotfiles"));
        var target = java.nio.file.Files.writeString(realDir.resolve("config.yaml"), "search-paths: [/old]\n");
        var link = dir.resolve("config.yaml");
        java.nio.file.Files.createSymbolicLink(link, target);
        var before = java.nio.file.Files.readAttributes(target, java.nio.file.attribute.BasicFileAttributes.class).fileKey();
        SpawnConfig.useBenchFile(link);
        try {
            var config = new SpawnConfig();
            config.setSearchPaths(java.util.List.of("/linked"));
            config.save();
            assertTrue(java.nio.file.Files.isSymbolicLink(link), "save() must preserve dotfiles symlink");
            var after = java.nio.file.Files.readAttributes(target, java.nio.file.attribute.BasicFileAttributes.class).fileKey();
            assertNotEquals(before, after, "a new file is renamed over the old one, never written in place");
            var perms = java.nio.file.Files.getPosixFilePermissions(target);
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(perms));
            try (var left = java.nio.file.Files.list(realDir)) {
                assertEquals(java.util.List.of(target), left.toList(), "no temporary file is left behind");
            }
            assertEquals(java.util.List.of("/linked"), SpawnConfig.load().getSearchPaths());
        } finally {
            SpawnConfig.useBenchFile(null);
        }
    }

    @Test
    void deserializeWithHostPath() throws Exception {
        var yaml = """
                host-path: ~/projects
                repo-paths:
                  quarkus: ~/work/quarkus
                  hibernate: /opt/hibernate
                """;
        var config = Jjq.spawnConfig(yaml);
        assertEquals("~/projects", config.getHostPath());
        assertEquals(java.util.List.of("~/projects"), config.getHostPaths());
        assertEquals(2, config.getRepoPaths().size());
        assertEquals("~/work/quarkus", config.getRepoPaths().get("quarkus"));
        assertEquals("/opt/hibernate", config.getRepoPaths().get("hibernate"));
    }

    @Test
    void deserializeWithHostPaths() throws Exception {
        var yaml = """
                host-paths:
                  - ~/projects
                  - ~/workspace
                repo-paths:
                  quarkus: ~/work/quarkus
                  hibernate: /opt/hibernate
                """;
        var config = Jjq.spawnConfig(yaml);
        assertEquals(2, config.getHostPaths().size());
        assertEquals("~/projects", config.getHostPaths().get(0));
        assertEquals("~/workspace", config.getHostPaths().get(1));
        assertEquals(java.util.List.of("~/projects", "~/workspace"), config.getHostPaths());
        assertEquals(2, config.getRepoPaths().size());
        assertEquals("~/work/quarkus", config.getRepoPaths().get("quarkus"));
        assertEquals("/opt/hibernate", config.getRepoPaths().get("hibernate"));
    }

    @Test
    void deserializeWithoutNewFields() throws Exception {
        var yaml = """
                claude:
                  apiKey: test-key
                github:
                  token: gh-token
                """;
        var config = Jjq.spawnConfig(yaml);
        assertEquals("", config.getHostPath());
        assertTrue(config.getHostPaths().isEmpty());
        assertTrue(config.getRepoPaths().isEmpty());
        assertEquals("test-key", config.getClaude().getApiKey());
        assertEquals("gh-token", config.getGithub().getToken());
    }

    @Test
    void deserializeEmptyYaml() throws Exception {
        var config = Jjq.spawnConfig("{}");
        assertEquals("", config.getHostPath());
        assertTrue(config.getHostPaths().isEmpty());
        assertTrue(config.getRepoPaths().isEmpty());
    }

    @Test
    void settersHandleNull() {
        var config = new SpawnConfig();
        config.setHostPath(null);
        assertEquals("", config.getHostPath());
        config.setHostPaths(null);
        assertTrue(config.getHostPaths().isEmpty());
        config.setRepoPaths(null);
        assertTrue(config.getRepoPaths().isEmpty());
    }

    @Test
    void bothHostPathAndHostPathsMergedOnDeserialize() throws Exception {
        var yaml = """
                host-path: ~/projects
                host-paths:
                  - ~/workspace
                """;
        var config = Jjq.spawnConfig(yaml);
        config.migrateHostPath();
        assertEquals("", config.getHostPath());
        assertEquals(java.util.List.of("~/projects", "~/workspace"), config.getHostPaths());
    }

    @Test
    void deserializeIncusBridgeGateway() throws Exception {
        var yaml = """
                incus-bridge-gateway: "10.166.11.1"
                """;
        var config = Jjq.spawnConfig(yaml);
        assertEquals("10.166.11.1", config.getIncusBridgeGateway());
    }

    @Test
    void incusBridgeGatewayDefaultsToEmpty() throws Exception {
        var config = Jjq.spawnConfig("{}");
        assertEquals("", config.getIncusBridgeGateway());
    }

    @Test
    void incusBridgeGatewaySetterHandlesNull() {
        var config = new SpawnConfig();
        config.setIncusBridgeGateway(null);
        assertEquals("", config.getIncusBridgeGateway());
        config.setIncusBridgeGateway("10.1.2.3");
        assertEquals("10.1.2.3", config.getIncusBridgeGateway());
    }

    @Test
    void tuiLiveRefreshDefaultsToOn() throws Exception {
        assertTrue(Jjq.spawnConfig("{}").tuiLiveRefreshEnabled());
    }

    @Test
    void tuiLiveRefreshCanBeTurnedOff() throws Exception {
        assertFalse(Jjq.spawnConfig("tui-live-refresh: false").tuiLiveRefreshEnabled());
        assertTrue(Jjq.spawnConfig("tui-live-refresh: true").tuiLiveRefreshEnabled());
    }

    @Test
    void tuiLiveRefreshCanBeRemoved() throws Exception {
        // removeConfigPath rebuilds the object via copyFrom; a field it skips keeps its old value,
        // so removing the switch would silently leave live refresh off.
        var config = Jjq.spawnConfig("""
                tui-live-refresh: false
                incus-bridge-gateway: "10.1.2.3"
                """);
        config.removeConfigPath("incus-bridge-gateway");
        assertFalse(config.tuiLiveRefreshEnabled(), "an unrelated removal must not touch it");
        config.removeConfigPath("tui-live-refresh");
        assertTrue(config.tuiLiveRefreshEnabled(), "removing it restores the default");
    }

    @Test
    void tuiLiveRefreshDefaultIsNotWrittenBack() throws Exception {
        assertFalse(Jjq.toYaml(new SpawnConfig()).contains("live-refresh"));
        var off = new SpawnConfig();
        off.setTuiLiveRefresh(false);
        var yaml = Jjq.toYaml(off);
        assertTrue(yaml.contains("tui-live-refresh: false"), yaml);
        assertFalse(Jjq.spawnConfig(yaml).tuiLiveRefreshEnabled());
    }

    @Test
    void artifactCacheIsAbsentByDefaultAndNotWrittenBack() throws Exception {
        assertNull(Jjq.spawnConfig("{}").artifactCache());
        assertFalse(Jjq.toYaml(new SpawnConfig()).contains("artifact-cache"));
    }

    @Test
    void artifactCacheRoundTrips() throws Exception {
        var config = Jjq.spawnConfig("""
                artifact-cache:
                  fresh: 30m
                  max-stale: 3d
                """);
        assertEquals("30m", config.artifactCache().fresh());
        assertEquals("3d", config.artifactCache().maxStale());
        var again = Jjq.spawnConfig(Jjq.toYaml(config));
        assertEquals("30m", again.artifactCache().fresh());
        assertEquals("3d", again.artifactCache().maxStale());

        // Only the key that was set is written back
        var partial = Jjq.spawnConfig("artifact-cache: {fresh: 1h}");
        assertFalse(Jjq.toYaml(partial).contains("max-stale"));
    }

    @Test
    void artifactCacheSurvivesAnUnrelatedRemoval() throws Exception {
        var config = Jjq.spawnConfig("""
                artifact-cache: {fresh: 1h}
                incus-bridge-gateway: "10.1.2.3"
                """);
        config.removeConfigPath("incus-bridge-gateway");
        assertEquals("1h", config.artifactCache().fresh());
    }

    @Test
    void mistypedArtifactCacheDoesNotLoseTheRestOfTheConfig() throws Exception {
        // Following "set both to 0" too literally must not fail the whole file: load() would
        // then return an empty config, and the proxy would lose every credential
        for (var value : new String[] {"0", "off", "[2h, 7d]"}) {
            var config = Jjq.spawnConfig("artifact-cache: " + value + "\nincus-bridge-gateway: \"10.1.2.3\"\n");
            assertEquals("10.1.2.3", config.getIncusBridgeGateway(), value);
            assertFalse(config.artifactCache().wellFormed(), value);
            assertTrue(Jjq.toYaml(config).contains("artifact-cache"), "written back as it was");
        }
        var numbers = Jjq.spawnConfig("artifact-cache: {fresh: 0, max-stale: 0}");
        assertEquals("0", numbers.artifactCache().fresh());
    }

    @Test
    void artifactCacheDurations() {
        assertEquals(Duration.ZERO, ArtifactCacheConfig.parseDuration("0"));
        assertEquals(Duration.ofSeconds(45), ArtifactCacheConfig.parseDuration("45s"));
        assertEquals(Duration.ofMinutes(30), ArtifactCacheConfig.parseDuration("30m"));
        assertEquals(Duration.ofHours(2), ArtifactCacheConfig.parseDuration(" 2H "));
        assertEquals(Duration.ofDays(7), ArtifactCacheConfig.parseDuration("7d"));
        for (var bad : new String[] {null, "", "2", "2x", "-1h", "1.5h", "2h30m", "99999999999999999999d", "999999999999999d"}) {
            assertNull(ArtifactCacheConfig.parseDuration(bad), String.valueOf(bad));
        }
    }

    @Test
    void deserializeFeatures() throws Exception {
        var yaml = """
                features:
                  - aider
                  - cursor
                """;
        var config = Jjq.spawnConfig(yaml);
        assertEquals(java.util.List.of("aider", "cursor"), config.getFeatures());
        assertTrue(config.isFeatureEnabled("aider"));
        assertTrue(config.isFeatureEnabled("cursor"));
        assertFalse(config.isFeatureEnabled("unknown"));
    }

    @Test
    void featuresDefaultsToEmpty() throws Exception {
        var config = Jjq.spawnConfig("{}");
        assertTrue(config.getFeatures().isEmpty());
        assertFalse(config.isFeatureEnabled("aider"));
    }

    @Test
    void configuredCredentialsDoNotImplicitlyEnableAFeature() throws Exception {
        // The features list is the only switch. OpenAI used to be implicitly enabled
        // by a configured key while codex was gated; codex is now always available,
        // so no credential enables a feature on its own.
        var yaml = """
                openai:
                  apiKey: sk-test-key
                """;
        var config = Jjq.spawnConfig(yaml);
        assertTrue(config.getFeatures().isEmpty());
        assertFalse(config.isFeatureEnabled("openai"));
    }

    @Test
    void featuresSetterHandlesNull() {
        var config = new SpawnConfig();
        config.setFeatures(null);
        assertTrue(config.getFeatures().isEmpty());
    }

    @Test
    void deserializeSearchPaths() throws Exception {
        var yaml = """
                searchPaths:
                  - ~/my-templates
                  - /absolute/path
                """;
        var config = Jjq.spawnConfig(yaml);
        var paths = config.getSearchPaths();
        assertEquals(2, paths.size());
        assertEquals("~/my-templates", paths.get(0));
        assertEquals("/absolute/path", paths.get(1));
    }

    @Test
    void credentialSettersStripWhitespace() {
        var config = new SpawnConfig();
        config.getClaude().setOauthToken("  sk-ant-oat01-abc\n");
        config.getGithub().setToken("\tghp_abc ");
        assertEquals("sk-ant-oat01-abc", config.getClaude().getOauthToken());
        assertEquals("ghp_abc", config.getGithub().getToken());
    }

    @Test
    void deserializeRepairsPaddedCredential() throws Exception {
        // A config.yaml written by an isx that did not trim pasted secrets is healed on load,
        // so the proxy never injects a credential with stray whitespace.
        var yaml = """
                claude:
                  oauthToken: "sk-ant-oat01-abc "
                """;
        var config = Jjq.spawnConfig(yaml);
        assertEquals("sk-ant-oat01-abc", config.getClaude().getOauthToken());
    }

    @Test
    void placeholderOauthTokenCarriesThePrefix() {
        assertTrue(SpawnConfig.ClaudeConfig.PLACEHOLDER_OAUTH_TOKEN
                .startsWith(SpawnConfig.ClaudeConfig.OAUTH_TOKEN_PREFIX));
    }

    @Test
    void setConfigByPathUpdatesTypedFields() {
        var config = new SpawnConfig();
        config.setConfigByPath("bob.apiKey", "test-key");
        assertEquals("test-key", config.getBob().getApiKey());
        assertTrue(config.getBob().hasAuth());
    }

    @Test
    void setConfigByPathUpdatesExtras() {
        var config = new SpawnConfig();
        config.setConfigByPath("myTool.secret", "s3cret");
        assertEquals("s3cret", config.getExtras().get("myTool")
                instanceof java.util.Map m ? m.get("secret") : null);
    }

    // --- host-path migration tests ---

    @Test
    void migrateHostPathMovesToHostPaths() {
        var config = new SpawnConfig();
        config.setHostPath("~/projects");
        config.migrateHostPath();
        assertEquals("", config.getHostPath());
        assertEquals(java.util.List.of("~/projects"), config.getHostPaths());
    }

    @Test
    void migrateHostPathNoOpWhenAlreadyEmpty() {
        var config = new SpawnConfig();
        config.migrateHostPath();
        assertEquals("", config.getHostPath());
        assertTrue(config.getHostPaths().isEmpty());
    }

    @Test
    void migrateHostPathNoOpWhenHostPathsAlreadySet() {
        var config = new SpawnConfig();
        config.setHostPaths(java.util.List.of("~/workspace"));
        config.migrateHostPath();
        assertEquals("", config.getHostPath());
        assertEquals(java.util.List.of("~/workspace"), config.getHostPaths());
    }

    @Test
    void migrateHostPathMergesBothWithDedup() {
        var config = new SpawnConfig();
        config.setHostPath("~/old");
        config.setHostPaths(java.util.List.of("~/new"));
        config.migrateHostPath();
        assertEquals("", config.getHostPath());
        assertEquals(java.util.List.of("~/old", "~/new"), config.getHostPaths());
    }

    @Test
    void migrateHostPathDeduplicatesWhenAlreadyInList() {
        var config = new SpawnConfig();
        config.setHostPath("~/same");
        config.setHostPaths(java.util.List.of("~/same", "~/other"));
        config.migrateHostPath();
        assertEquals("", config.getHostPath());
        assertEquals(java.util.List.of("~/same", "~/other"), config.getHostPaths());
    }

    @Test
    void serializationOmitsHostPath() throws Exception {
        var config = new SpawnConfig();
        config.setHostPaths(java.util.List.of("~/projects"));
        var yaml = Jjq.toYaml(config);
        assertFalse(yaml.contains("host-path:"), "host-path (singular) should not appear in output");
        assertTrue(yaml.contains("host-paths:"), "host-paths (plural) should appear in output");
    }

    @Test
    void legacyHostPathRoundTripsToHostPaths() throws Exception {
        var yaml = """
                host-path: ~/projects
                incus-bridge-gateway: "10.166.11.1"
                """;
        var config = Jjq.spawnConfig(yaml);
        assertEquals("~/projects", config.getHostPath());
        assertEquals(java.util.List.of("~/projects"), config.getHostPaths());

        config.migrateHostPath();
        assertEquals("", config.getHostPath());
        assertEquals(java.util.List.of("~/projects"), config.getHostPaths());

        var written = Jjq.toYaml(config);
        assertFalse(written.contains("host-path:"), "re-serialized config should not contain host-path");
        assertTrue(written.contains("host-paths:"));

        var reloaded = Jjq.spawnConfig(written);
        assertEquals("", reloaded.getHostPath());
        assertEquals(java.util.List.of("~/projects"), reloaded.getHostPaths());
        assertEquals("10.166.11.1", reloaded.getIncusBridgeGateway());
    }

    @Test
    void modernHostPathsRoundTripsCleanly() throws Exception {
        var yaml = """
                host-paths:
                  - ~/projects
                  - ~/workspace
                """;
        var config = Jjq.spawnConfig(yaml);
        config.migrateHostPath();
        var written = Jjq.toYaml(config);
        assertFalse(written.contains("host-path:"), "should not produce host-path singular");
        assertTrue(written.contains("host-paths:"));

        var reloaded = Jjq.spawnConfig(written);
        assertEquals(java.util.List.of("~/projects", "~/workspace"), reloaded.getHostPaths());
    }

}
