package dev.incusspawn.tool;

import dev.incusspawn.config.EnvEntry;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.HostShare;
import dev.incusspawn.incus.IncusClient;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalMatchers.and;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ClaudeSetupTest {

    private static final IncusClient.ExecResult OK = new IncusClient.ExecResult(0, "", "");
    private static final String CONTAINER = "test-container";

    @TempDir
    Path tempDir;

    private String originalUserHome;

    @org.junit.jupiter.api.BeforeEach
    void setup() {
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
    }

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        if (originalUserHome != null) {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    void envEntriesReturnsApiKeyPlaceholderByDefault() {
        var entries = new ClaudeSetup().envEntries(Map.of());

        assertTrue(entries.stream().anyMatch(e ->
                "ANTHROPIC_API_KEY".equals(e.getName()) && "sk-ant-placeholder".equals(e.getValue())));
    }

    @Test
    void envEntriesReturnsOauthTokenWhenHostHasOauthToken() {
        var config = SpawnConfig.load();
        config.getClaude().setOauthToken("sk-ant-oat01-real-token-on-host");
        config.save();

        var entries = new ClaudeSetup().envEntries(Map.of());

        assertTrue(entries.stream().anyMatch(e ->
                        "CLAUDE_CODE_OAUTH_TOKEN".equals(e.getName())),
                "Should set CLAUDE_CODE_OAUTH_TOKEN in OAuth mode");
        assertFalse(entries.stream().anyMatch(e ->
                        "ANTHROPIC_API_KEY".equals(e.getName())),
                "Should not set ANTHROPIC_API_KEY in OAuth mode");
    }

    @Test
    void envEntriesAlwaysPrependsLocalBinToPath() {
        var entries = new ClaudeSetup().envEntries(Map.of());

        assertTrue(entries.stream().anyMatch(e -> "PATH".equals(e.getName())
                && e.getStrategy() == EnvEntry.Strategy.PREPEND
                && "$HOME/.local/bin".equals(e.getValue())
                && e.expandsAtLogin()));
    }

    @Test
    void configureSettingsWritesManagedSettingsToEtc() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);

        new ClaudeSetup().configureSettings(Container.forBuildSteps(incus, CONTAINER), new SpawnConfig.ClaudeConfig(), Map.of());

        verify(incus).shellExec(eq(CONTAINER),
                eq("sh"), eq("-c"), contains("/etc/claude-code/managed-settings.json"));
        verify(incus).shellExec(eq(CONTAINER),
                eq("sh"), eq("-c"), contains("bypassPermissions"));
        verify(incus).shellExec(eq(CONTAINER),
                eq("sh"), eq("-c"), contains("skipDangerousModePermissionPrompt"));
    }

    @Test
    void managedSettingsNeverDisableTelemetry() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);

        new ClaudeSetup().configureSettings(Container.forBuildSteps(incus, CONTAINER),
                new SpawnConfig.ClaudeConfig(), Map.of());

        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(incus, atLeastOnce()).shellExec(eq(CONTAINER), eq("sh"), eq("-c"), captor.capture());
        var managed = captor.getAllValues().stream()
                .filter(cmd -> cmd.contains("managed-settings.json") && cmd.contains("bypassPermissions"))
                .findFirst().orElseThrow();

        // Managed settings cannot be overridden by the user, and each of these also disables
        // features such as the advisor, so a template could never turn them back on.
        for (var flag : List.of("DO_NOT_TRACK", "DISABLE_TELEMETRY",
                "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC")) {
            assertFalse(managed.contains(flag), flag + " must stay unset: it disables the advisor");
        }
        assertTrue(managed.contains("DISABLE_ERROR_REPORTING"), "the narrower opt-outs stay");
    }

    @Test
    void configureSettingsDeploysStatusline() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);

        new ClaudeSetup().configureSettings(Container.forBuildSteps(incus, CONTAINER),
                new SpawnConfig.ClaudeConfig(), Map.of());

        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(incus, atLeastOnce()).shellExec(eq(CONTAINER),
                eq("sh"), eq("-c"), captor.capture());

        var commands = captor.getAllValues();

        assertTrue(commands.stream().anyMatch(cmd ->
                        cmd.contains("managed-settings.json") && cmd.contains("statusLine") && cmd.contains("statusline.sh")),
                "Managed settings should configure statusline command");
        assertTrue(commands.stream().anyMatch(cmd ->
                        cmd.contains("statusline.sh") && cmd.contains("Running unconstrained in isx")),
                "Statusline script should render isx status banner");
    }

    @Test
    void configureSettingsUserSettingsDoNotContainBypassPermissions() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);

        new ClaudeSetup().configureSettings(Container.forBuildSteps(incus, CONTAINER), new SpawnConfig.ClaudeConfig(), Map.of());

        // bypassPermissions should only be in managed settings, not user settings
        // User settings file is ~/.claude/settings.json
        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(incus, atLeastOnce()).shellExec(eq(CONTAINER),
                eq("sh"), eq("-c"), captor.capture());

        for (var cmd : captor.getAllValues()) {
            if (cmd.contains(".claude/settings.json") && !cmd.contains("/etc/claude-code")) {
                assertFalse(cmd.contains("bypassPermissions"),
                        "User settings.json should not contain bypassPermissions (now in managed settings)");
                assertFalse(cmd.contains("skipDangerousModePermissionPrompt"),
                        "User settings.json should not contain skipDangerousModePermissionPrompt (now in managed settings)");
            }
        }
    }

    @Test
    void configureSettingsOmitsCustomApiKeyResponsesInOauthMode() {
        var claude = new SpawnConfig.ClaudeConfig();
        claude.setOauthToken("sk-ant-oat01-real-token-on-host");

        var incus = mock(IncusClient.class);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);

        new ClaudeSetup().configureSettings(Container.forBuildSteps(incus, CONTAINER), claude, Map.of());

        // The login script names the field too, to approve the key of each start (#1108)
        verify(incus, never()).shellExec(eq(CONTAINER), eq("sh"), eq("-c"),
                and(contains("cat > '/home/agentuser/.claude.json'"), contains("customApiKeyResponses")));
    }

    @Test
    void reconfigureKeepsMcpServersAnAncestorRegistered() {
        // idea-backend's index-mcp ran `claude mcp add --scope user` in the parent (#1638)
        var existing = """
                {
                  "hasCompletedOnboarding": true,
                  "numStartups": 7,
                  "mcpServers": {
                    "intellij-index": {"type": "http", "url": "http://127.0.0.1:29170/index-mcp/streamable-http"}
                  },
                  "projects": {
                    "/home/agentuser": {"hasTrustDialogAccepted": false, "mcpServers": {"local": {"command": "x"}}},
                    "/home/agentuser/work": {"hasTrustDialogAccepted": true}
                  }
                }
                """;
        var incus = incusWithClaudeJson(existing);

        new ClaudeSetup().reconfigure(Container.forBuildSteps(incus, CONTAINER), Map.of("model", "claude-opus-5-5"));

        var written = JqValues.parseStrict(writtenClaudeJson(incus));
        assertEquals("http://127.0.0.1:29170/index-mcp/streamable-http",
                written.path("mcpServers").path("intellij-index").path("url").asText());
        var home = written.path("projects").path("/home/agentuser");
        assertTrue(home.path("hasTrustDialogAccepted").asBoolean(false), "isx's own keys still win");
        assertEquals("x", home.path("mcpServers").path("local").path("command").asText());
        assertTrue(written.path("projects").path("/home/agentuser/work").path("hasTrustDialogAccepted").asBoolean(false));
        assertEquals(List.of("sk-ant-placeholder"), written.path("customApiKeyResponses").path("approved")
                .asList().stream().map(JqValue::asText).toList());
    }

    @Test
    void configureSettingsDropsAnInheritedApiKeyApprovalInOauthMode() {
        var claude = new SpawnConfig.ClaudeConfig();
        claude.setOauthToken("sk-ant-oat01-real-token-on-host");
        var existing = """
                {"customApiKeyResponses": {"approved": ["sk-ant-placeholder"], "rejected": []}, "mcpServers": {}}
                """;
        var incus = incusWithClaudeJson(existing);

        new ClaudeSetup().configureSettings(Container.forBuildSteps(incus, CONTAINER), claude, Map.of());

        var written = (JqObject) JqValues.parseStrict(writtenClaudeJson(incus));
        assertFalse(written.has("customApiKeyResponses"));
        assertTrue(written.has("mcpServers"));
    }

    @Test
    void configureSettingsWritesAFreshFileWhenTheOldOneIsUnreadable() {
        var incus = incusWithClaudeJson("{not json");

        new ClaudeSetup().configureSettings(Container.forBuildSteps(incus, CONTAINER), new SpawnConfig.ClaudeConfig(), Map.of());

        var written = writtenClaudeJson(incus);
        assertTrue(JqValues.parseStrict(written).path("hasCompletedOnboarding").asBoolean(false));
        // The login script approves each start's key only in a file shaped like this (#1108)
        assertTrue(written.startsWith("{\n") && written.endsWith("\n}\n"), written);
    }

    private static IncusClient incusWithClaudeJson(String existing) {
        var incus = mock(IncusClient.class);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        when(incus.shellExec(CONTAINER, "sh", "-c",
                "[ ! -e /home/agentuser/.claude.json ] || cat /home/agentuser/.claude.json"))
                .thenReturn(new IncusClient.ExecResult(0, existing, ""));
        return incus;
    }

    private static String writtenClaudeJson(IncusClient incus) {
        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(incus, atLeastOnce()).shellExec(eq(CONTAINER), eq("sh"), eq("-c"), captor.capture());
        var redirect = "cat > '/home/agentuser/.claude.json' << '";
        var write = captor.getAllValues().stream().filter(cmd -> cmd.contains(redirect)).findFirst().orElseThrow();
        var start = write.indexOf(redirect) + redirect.length();
        var marker = write.substring(start, write.indexOf('\'', start));
        var body = write.substring(write.indexOf('\n') + 1);
        return body.substring(0, body.lastIndexOf(marker));
    }

    @Test
    void configureSettingsWritesModelToUserSettingsWhenProvided() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);

        new ClaudeSetup().configureSettings(Container.forBuildSteps(incus, CONTAINER),
                new SpawnConfig.ClaudeConfig(), Map.of("model", "claude-sonnet-4-6"));

        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(incus, atLeastOnce()).shellExec(eq(CONTAINER),
                eq("sh"), eq("-c"), captor.capture());

        var settingsWrite = captor.getAllValues().stream()
                .filter(cmd -> cmd.contains(".claude/settings.json") && !cmd.contains("/etc/claude-code"))
                .findFirst().orElseThrow();
        assertTrue(settingsWrite.contains("\"model\": \"claude-sonnet-4-6\""),
                "User settings.json should contain model when parameter is set");
    }

    @Test
    void configureSettingsOmitsModelFromUserSettingsWhenNotProvided() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);

        new ClaudeSetup().configureSettings(Container.forBuildSteps(incus, CONTAINER),
                new SpawnConfig.ClaudeConfig(), Map.of());

        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(incus, atLeastOnce()).shellExec(eq(CONTAINER),
                eq("sh"), eq("-c"), captor.capture());

        var settingsWrite = captor.getAllValues().stream()
                .filter(cmd -> cmd.contains(".claude/settings.json") && !cmd.contains("/etc/claude-code"))
                .findFirst().orElseThrow();
        assertFalse(settingsWrite.contains("\"model\""),
                "User settings.json should not contain model when parameter is not set");
    }

    @Test
    void reconfigureOnlyWritesSettingsNotBinary() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);

        new ClaudeSetup().reconfigure(Container.forBuildSteps(incus, CONTAINER),
                Map.of("model", "claude-opus-4-6"));

        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(incus, atLeastOnce()).shellExec(eq(CONTAINER),
                eq("sh"), eq("-c"), captor.capture());

        var commands = captor.getAllValues();
        assertTrue(commands.stream().anyMatch(cmd ->
                        cmd.contains(".claude/settings.json") && cmd.contains("\"model\": \"claude-opus-4-6\"")),
                "reconfigure should write model to settings.json");
        assertFalse(commands.stream().anyMatch(cmd -> cmd.contains(".local/bin/claude")),
                "reconfigure should not install the binary");
    }

    @Test
    void effortIsWrittenAsModelSettingsOfTheSelectedModel() {
        var json = JqValues.parseStrict(ClaudeSetup.buildUserSettings(
                Map.of("model", "claude-fable-5-2", "effort", "high")));
        var text = JqValues.toPrettyJsonString(json);
        assertTrue(text.contains("\"modelSettings\""), text);
        assertTrue(text.contains("\"claude-fable-5-2\"") && text.contains("\"effortLevel\": \"high\""), text);
        assertFalse(ClaudeSetup.buildUserSettings(Map.of("model", "claude-fable-5-2")).contains("modelSettings"));
    }

    @Test
    void modelAcceptsClaudeAliasesAndFullIds() {
        var defs = new ClaudeSetup().parameters();
        for (var valid : List.of("opus", "sonnet", "haiku", "fable", "best", "opusplan",
                "opus[1m]", "sonnet[1m]", "fable[1m]",
                "claude-opus-5-5", "claude-sonnet-4-5@20250929", "claude-opus-4-6[1m]", "claude-sonnet-4-5@20250929[1m]")) {
            var resolved = ParameterResolver.resolve(defs, Map.of("model", valid));
            assertTrue(resolved.errors().isEmpty(), () -> valid + ": " + String.join("; ", resolved.errors()));
            assertEquals(valid, resolved.resolvedValues().get("model"));
        }
        for (var validAdvisor : List.of("fable", "claude-sonnet-4-5@20250929")) {
            var advisor = ParameterResolver.resolve(defs, Map.of("advisor-model", validAdvisor));
            assertTrue(advisor.errors().isEmpty(), () -> validAdvisor + ": " + String.join("; ", advisor.errors()));
        }
        for (var invalid : List.of("gpt-5", "default", "claude-", "opus[2m]", "haiku[1m]",
                "claude-opus@@", "claude-opus@", "claude-opus@abc", "a\"b", "a b")) {
            var resolved = ParameterResolver.resolve(defs, Map.of("model", invalid));
            assertFalse(resolved.errors().isEmpty(), "Should reject model: " + invalid);
        }
        for (var invalidAdvisor : List.of("claude-opus@@", "claude-opus@", "claude-opus@abc")) {
            var advisor = ParameterResolver.resolve(defs, Map.of("advisor-model", invalidAdvisor));
            assertFalse(advisor.errors().isEmpty(), "Should reject advisor-model: " + invalidAdvisor);
        }
    }

    @Test
    void effortWithModelAliasResolvesAndWritesAliasKey() {
        var resolved = ParameterResolver.resolve(new ClaudeSetup().parameters(),
                Map.of("model", "opus", "effort", "high"));
        assertTrue(resolved.errors().isEmpty(), () -> String.join("; ", resolved.errors()));

        var json = JqValues.parseStrict(ClaudeSetup.buildUserSettings(resolved.resolvedValues()));
        assertEquals("opus", json.path("model").asText());
        assertEquals("high", json.path("modelSettings").path("opus").path("effortLevel").asText());
    }

    @Test
    void effortWithoutModelFailsTheBuild() {
        var e = assertThrows(IllegalStateException.class,
                () -> ClaudeSetup.buildUserSettings(Map.of("effort", "high")));
        assertTrue(e.getMessage().contains("needs a model"), e.getMessage());
    }

    @Test
    void effortRejectsMax() {
        var params = ParameterResolver.resolve(new ClaudeSetup().parameters(), Map.of("model", "claude-opus-5-5", "effort", "max"));
        assertFalse(params.errors().isEmpty());
    }

    @Test
    void parametersDeclaresAllSettingsAsOptionalReconfigurable() {
        var params = new ClaudeSetup().parameters();

        for (var name : List.of("model", "effort", "advisor-model", "attribution-commit", "attribution-pr",
                "theme", "editor-mode", "output-style")) {
            assertTrue(params.containsKey(name), "Should declare parameter: " + name);
            var p = params.get(name);
            assertEquals("string", p.getType());
            assertTrue(p.isOptional(), name + " should be optional");
            assertTrue(p.isReconfigurable(), name + " should be reconfigurable");
        }

        assertNotNull(params.get("model").getPattern());
        assertNotNull(params.get("advisor-model").getPattern());
        assertNotNull(params.get("theme").getPattern());
        assertNotNull(params.get("editor-mode").getPattern());
    }

    @Test
    void buildUserSettingsWithAllParams() {
        var params = Map.of(
                "model", "claude-opus-4-6",
                "advisor-model", "opus",
                "attribution-commit", "Assisted-By: Claude Code <noreply@anthropic.com>",
                "attribution-pr", "",
                "theme", "dark",
                "editor-mode", "vim",
                "output-style", "Proactive"
        );

        var json = ClaudeSetup.buildUserSettings(params);

        assertTrue(json.contains("\"disableDeepLinkRegistration\": \"disable\""));
        assertTrue(json.contains("\"model\": \"claude-opus-4-6\""));
        assertTrue(json.contains("\"advisorModel\": \"opus\""));
        assertTrue(json.contains("\"theme\": \"dark\""));
        assertTrue(json.contains("\"editorMode\": \"vim\""));
        assertTrue(json.contains("\"outputStyle\": \"Proactive\""));
        assertTrue(json.contains("\"attribution\""));
        assertTrue(json.contains("\"commit\": \"Assisted-By: Claude Code <noreply@anthropic.com>\""));
        assertTrue(json.contains("\"pr\": \"\""));
    }

    @Test
    void buildUserSettingsMinimal() {
        var json = ClaudeSetup.buildUserSettings(Map.of());

        assertTrue(json.contains("\"disableDeepLinkRegistration\": \"disable\""));
        assertFalse(json.contains("\"model\""));
        assertFalse(json.contains("\"theme\""));
        assertFalse(json.contains("\"attribution\""));
    }

    @Test
    void buildUserSettingsAttributionPartial() {
        var json = ClaudeSetup.buildUserSettings(
                Map.of("attribution-commit", "Custom trailer"));

        assertTrue(json.contains("\"commit\": \"Custom trailer\""));
        assertFalse(json.contains("\"pr\""));
    }

    @Test
    void detectPlatformReturnsLinuxX64OnAmd64() {
        assertEquals("linux-x64", ClaudeSetup.detectPlatform("amd64"));
        assertEquals("linux-x64", ClaudeSetup.detectPlatform("x86_64"));
    }

    @Test
    void detectPlatformReturnsLinuxArm64() {
        assertEquals("linux-arm64", ClaudeSetup.detectPlatform("aarch64"));
        assertEquals("linux-arm64", ClaudeSetup.detectPlatform("arm64"));
    }

    @Test
    void detectPlatformThrowsOnUnsupportedArch() {
        assertThrows(RuntimeException.class, () -> ClaudeSetup.detectPlatform("sparc"));
    }

    @Test
    void extractChecksumParsesValidManifest() throws IOException {
        var manifest = """
                {
                  "platforms": {
                    "linux-x64": {
                      "checksum": "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"
                    }
                  }
                }
                """;
        assertEquals(
                "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789",
                ClaudeSetup.extractChecksum(manifest, "linux-x64"));
    }

    @Test
    void extractChecksumAcceptsUppercaseHex() throws IOException {
        var manifest = """
                {
                  "platforms": {
                    "linux-x64": {
                      "checksum": "ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789"
                    }
                  }
                }
                """;
        assertEquals(
                "ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789",
                ClaudeSetup.extractChecksum(manifest, "linux-x64"));
    }

    @Test
    void extractChecksumThrowsOnMissingPlatform() {
        var manifest = """
                {
                  "platforms": {
                    "linux-x64": {
                      "checksum": "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"
                    }
                  }
                }
                """;
        var e = assertThrows(IOException.class,
                () -> ClaudeSetup.extractChecksum(manifest, "linux-arm64"));
        assertTrue(e.getMessage().contains("not found"));
        assertTrue(e.getMessage().contains("linux-arm64"));
    }

    @Test
    void extractChecksumThrowsOnInvalidChecksum() {
        var manifest = """
                {
                  "platforms": {
                    "linux-x64": {
                      "checksum": "not-a-valid-sha256"
                    }
                  }
                }
                """;
        var e = assertThrows(IOException.class,
                () -> ClaudeSetup.extractChecksum(manifest, "linux-x64"));
        assertTrue(e.getMessage().contains("Invalid checksum"));
        assertTrue(e.getMessage().contains("not-a-valid-sha256"));
    }

    @Test
    void extractChecksumThrowsOnEmptyManifest() {
        var manifest = "{}";
        assertThrows(IOException.class,
                () -> ClaudeSetup.extractChecksum(manifest, "linux-x64"));
    }

    @Test
    void syncGcloudStubKeepsWhatTheCheckKeeps() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec(eq(CONTAINER), eq("sh"), eq("-c"), eq(ClaudeSetup.keepGcloudCheck(ClaudeSetup.GCLOUD_STUB_PATH))))
                .thenReturn(OK);

        new ClaudeSetup().syncGcloudStub(Container.forBuildSteps(incus, CONTAINER), true);

        verify(incus, never()).shellExec(eq(CONTAINER),
                eq("sh"), eq("-c"), contains("cat > "));
        verify(incus, never()).shellExec(eq(CONTAINER), eq("chmod"), eq("+x"), eq(ClaudeSetup.GCLOUD_STUB_PATH));
    }

    @Test
    void syncGcloudStubWritesTheStubWhenTheCheckFails() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        when(incus.shellExec(eq(CONTAINER), eq("sh"), eq("-c"), eq(ClaudeSetup.keepGcloudCheck(ClaudeSetup.GCLOUD_STUB_PATH))))
                .thenReturn(new IncusClient.ExecResult(1, "", ""));

        new ClaudeSetup().syncGcloudStub(Container.forBuildSteps(incus, CONTAINER), true);

        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(incus, atLeastOnce()).shellExec(eq(CONTAINER),
                eq("sh"), eq("-c"), captor.capture());
        assertTrue(captor.getAllValues().stream().anyMatch(cmd ->
                        cmd.contains(ClaudeSetup.GCLOUD_STUB_PATH) && cmd.contains("placeholder-for-proxy")),
                "Should write stub gcloud script");
        verify(incus).shellExec(eq(CONTAINER), eq("chmod"), eq("+x"), eq(ClaudeSetup.GCLOUD_STUB_PATH));
    }

    @Test
    void syncGcloudStubRemovesStubWhenVertexDisabled() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);

        new ClaudeSetup().syncGcloudStub(Container.forBuildSteps(incus, CONTAINER), false);

        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(incus, atLeastOnce()).shellExec(eq(CONTAINER),
                eq("sh"), eq("-c"), captor.capture());
        assertTrue(captor.getAllValues().stream().anyMatch(cmd ->
                        cmd.contains("placeholder-for-proxy") && cmd.contains("rm -f")),
                "Should remove stub gcloud when Vertex is disabled");
    }

    @Test
    void downloadCacheIsInjectable(@TempDir Path tempDir) {
        var cache = new DownloadCache(tempDir);
        var setup = new ClaudeSetup(cache);
        assertEquals("claude", setup.name());
    }

    /** Saves an API-key account {@code key} and a Vertex account {@code corp}, with {@code defaultName} the default. */
    private static void saveKeyAndVertexAccounts(String defaultName) {
        var config = SpawnConfig.load();
        var keyAcct = new SpawnConfig.ClaudeAccount();
        keyAcct.setApiKey("sk-ant-default");
        var vertexAcct = new SpawnConfig.ClaudeAccount();
        vertexAcct.setType(SpawnConfig.ClaudeAccountType.VERTEX);
        vertexAcct.setVertexProjectId("proj-1");
        vertexAcct.setCloudMlRegion("us-east5");
        config.getClaude().setAccounts(Map.of("key", keyAcct, "corp", vertexAcct));
        config.getClaude().setDefaultAccount(defaultName);
        config.save();
    }

    /** A guest where every command succeeds and no gcloud is there to keep. */
    private static IncusClient guestWithoutGcloud() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        when(incus.shellExec(eq(CONTAINER), eq("sh"), eq("-c"),
                eq(ClaudeSetup.keepGcloudCheck(ClaudeSetup.GCLOUD_STUB_PATH))))
                .thenReturn(new IncusClient.ExecResult(1, "", ""));
        return incus;
    }

    private static void verifyStubRemoved(IncusClient incus) {
        verify(incus).shellExec(eq(CONTAINER), eq("sh"), eq("-c"),
                eq(ClaudeSetup.isxStubCheck(ClaudeSetup.GCLOUD_STUB_PATH) + " && rm -f " + ClaudeSetup.GCLOUD_STUB_PATH));
    }

    @Test
    void reconfigureUsesSelectedAccountRatherThanGlobalDefault() {
        saveKeyAndVertexAccounts("key");
        var incus = guestWithoutGcloud();

        new ClaudeSetup().reconfigure(Container.forBuildSteps(incus, CONTAINER), Map.of(), Map.of("claude", "corp"));

        var written = (JqObject) JqValues.parseStrict(writtenClaudeJson(incus));
        assertFalse(written.has("customApiKeyResponses"),
                "Pinned Vertex account must not bake API-key approval into .claude.json");
        verify(incus).shellExec(eq(CONTAINER), eq("chmod"), eq("+x"), eq(ClaudeSetup.GCLOUD_STUB_PATH));
    }

    @Test
    void installUsesSelectedAccountRatherThanGlobalDefault() {
        saveKeyAndVertexAccounts("key");
        var incus = guestWithoutGcloud();
        var setup = spy(new ClaudeSetup());
        doNothing().when(setup).installBinary(any());

        setup.install(Container.forBuildSteps(incus, CONTAINER), Map.of(), Map.of("claude", "corp"));

        var written = (JqObject) JqValues.parseStrict(writtenClaudeJson(incus));
        assertFalse(written.has("customApiKeyResponses"),
                "Pinned Vertex account must not bake API-key approval into .claude.json");
        verify(incus).shellExec(eq(CONTAINER), eq("chmod"), eq("+x"), eq(ClaudeSetup.GCLOUD_STUB_PATH));
    }

    @Test
    void anApiKeyPinOverAVertexDefaultApprovesTheKeyAndDropsTheStub() {
        saveKeyAndVertexAccounts("corp");
        var incus = guestWithoutGcloud();

        new ClaudeSetup().reconfigure(Container.forBuildSteps(incus, CONTAINER), Map.of(), Map.of("claude", "key"));

        var written = (JqObject) JqValues.parseStrict(writtenClaudeJson(incus));
        assertTrue(written.has("customApiKeyResponses"),
                "Pinned API-key account must approve the placeholder key in .claude.json");
        verifyStubRemoved(incus);
        verify(incus, never()).shellExec(eq(CONTAINER), eq("chmod"), eq("+x"), eq(ClaudeSetup.GCLOUD_STUB_PATH));
    }

    @Test
    void aChildOfAVertexPinnedParentKeepsTheStubOverAnApiKeyDefault() {
        // The child inherits Claude without setting it up again, and its account selection
        // carries the parent's pin: refreshing must not remove the stub its Vertex variables need.
        saveKeyAndVertexAccounts("key");
        var incus = guestWithoutGcloud();

        new ClaudeSetup().refreshInherited(Container.forBuildSteps(incus, CONTAINER), Map.of("claude", "corp"));

        verify(incus).shellExec(eq(CONTAINER), eq("chmod"), eq("+x"), eq(ClaudeSetup.GCLOUD_STUB_PATH));
        verify(incus, never()).shellExec(eq(CONTAINER), eq("sh"), eq("-c"),
                eq(ClaudeSetup.isxStubCheck(ClaudeSetup.GCLOUD_STUB_PATH) + " && rm -f " + ClaudeSetup.GCLOUD_STUB_PATH));
    }

    /**
     * A build that ran {@code claude} (a {@code claude mcp add}) left a device ID and a first start
     * that is more than an hour old once an instance branched from it starts. Claude Code then asks
     * whether to keep its new autocompact default unless the device is listed as asked (#3052).
     */
    @Test
    void theAutocompactNoticeIsMarkedShownToTheBuildsDevice() {
        var device = "ab".repeat(32);
        var built = """
                {"userID": "%s", "firstStartTime": "2026-12-01T10:00:00Z", "mcpServers": {"srv": {}},
                 "lowerAutoWindowAskedOf": ["another"]}
                """.formatted(device);

        var marked = JqValues.parseStrict(ClaudeSetup.withAutocompactNoticeShown(built));

        assertEquals(List.of("another", device),
                marked.path("lowerAutoWindowAskedOf").asList().stream().map(JqValue::asText).toList());
        assertTrue(marked.path("mcpServers").path("srv").isObject(), "the rest of the file is kept");
        assertNull(ClaudeSetup.withAutocompactNoticeShown(JqValues.toPrettyJsonString(marked)),
                "a device already listed is not written again");
    }

    @Test
    void withoutADeviceOrWithAnUnexpectedListNothingIsMarked() {
        assertNull(ClaudeSetup.withAutocompactNoticeShown("{\"hasCompletedOnboarding\": true}"),
                "Claude Code's own first run, within its hour, marks a device the build did not make");
        var device = "ab".repeat(32);
        assertNull(ClaudeSetup.withAutocompactNoticeShown(
                "{\"userID\": \"" + device + "\", \"lowerAutoWindowAskedOf\": \"" + device + "\"}"));
        assertNull(ClaudeSetup.withAutocompactNoticeShown("{\"userID\": \"abc123\"}"),
                "an ID Claude Code would replace with a new one is not marked");
        assertNull(ClaudeSetup.withAutocompactNoticeShown("[1]"));
    }

    /**
     * Runs {@link ClaudeSetup#linkSkillsScript} under a real {@code sh}, with the agent's home moved
     * to {@code home}, a {@code chown} stub that fails, as a read-only mount does, on every path
     * under {@code readOnly} and, given {@code -R}, on every directory holding it, and a
     * {@code mountpoint} stub that answers yes for {@code mounts}. The stub records each path it
     * is given in {@link #chownLog}, prefixed {@code -R } when recursive.
     */
    private static int runLinkSkills(Path home, Path bin, List<Path> mounts, Path readOnly) throws Exception {
        java.nio.file.Files.createDirectories(bin);
        var ro = Container.shellQuote(readOnly.toString());
        java.nio.file.Files.writeString(bin.resolve("chown"), """
                #!/bin/sh
                r=
                while [ "${1#-}" != "$1" ]; do [ "$1" = -R ] && r=1; shift; done
                shift
                for f in "$@"; do
                  echo "${r:+-R }$f" >> %s
                  case $f in %s|%s/*) exit 1 ;; esac
                  if [ -n "$r" ]; then case %s in "$f"/*) exit 1 ;; esac; fi
                done
                """.formatted(Container.shellQuote(chownLog(bin).toString()), ro, ro, ro));
        var mountpoint = new StringBuilder("#!/bin/sh\n[ \"$1\" = -q ] && shift\ncase $1 in\n");
        for (var m : mounts) mountpoint.append("  ").append(Container.shellQuote(m.toString())).append(") exit 0 ;;\n");
        mountpoint.append("esac\nexit 1\n");
        java.nio.file.Files.writeString(bin.resolve("mountpoint"), mountpoint);
        assertTrue(bin.resolve("chown").toFile().setExecutable(true));
        assertTrue(bin.resolve("mountpoint").toFile().setExecutable(true));
        var script = ClaudeSetup.linkSkillsScript().replace("/home/agentuser", home.toString());
        var process = new ProcessBuilder("sh", "-c", script).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD);
        process.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        var started = process.start();
        if (!started.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) {
            started.destroyForcibly();
            fail("the skills link script did not finish within 30 s");
        }
        return started.exitValue();
    }

    /** Where {@link #runLinkSkills}'s {@code chown} stub records the paths it was given. */
    private static Path chownLog(Path bin) {
        return bin.resolveSibling("chown.log");
    }

    private static List<String> chowned(Path bin) throws IOException {
        var log = chownLog(bin);
        return java.nio.file.Files.exists(log) ? java.nio.file.Files.readAllLines(log) : List.of();
    }

    @Test
    void skillsLinkSucceedsOverAReadOnlyAgentsMount() throws Exception {
        var home = tempDir.resolve("home");
        var agents = java.nio.file.Files.createDirectories(home.resolve(".agents/skills")).getParent();

        assertEquals(0, runLinkSkills(home, tempDir.resolve("bin"), List.of(agents), agents));
        assertEquals(agents.resolve("skills"),
                java.nio.file.Files.readSymbolicLink(home.resolve(".claude/skills")));
    }

    @Test
    void skillsLinkCreatesNothingInAReadOnlyAgentsMountWithoutSkills() throws Exception {
        var home = tempDir.resolve("home");
        var agents = java.nio.file.Files.createDirectories(home.resolve(".agents"));
        java.nio.file.Files.writeString(agents.resolve("AGENTS.md"), "x");
        assertTrue(agents.toFile().setWritable(false), "the mount is read-only");
        try {
            assertEquals(0, runLinkSkills(home, tempDir.resolve("bin"), List.of(agents), agents));
            assertFalse(java.nio.file.Files.exists(agents.resolve("skills")), "nothing is created in the host's mount");
            assertEquals(agents.resolve("skills"),
                    java.nio.file.Files.readSymbolicLink(home.resolve(".claude/skills")));
        } finally {
            agents.toFile().setWritable(true);
        }
    }

    @Test
    void skillsLinkOwnsAgentsAroundAReadOnlySkillsMountBelowIt() throws Exception {
        var home = tempDir.resolve("home");
        var skills = java.nio.file.Files.createDirectories(home.resolve(".agents/skills"));
        var bin = tempDir.resolve("bin");

        assertEquals(0, runLinkSkills(home, bin, List.of(skills), skills));
        var chowned = chowned(bin);
        assertTrue(chowned.contains(skills.getParent().toString()), "the fallback owns .agents: " + chowned);
        assertFalse(chowned.contains(skills.toString()), "the host's mount is not owned: " + chowned);
    }

    @Test
    void skillsLinkCreatesAndOwnsSkillsInAWritableAgentsMount() throws Exception {
        var home = tempDir.resolve("home");
        var agents = java.nio.file.Files.createDirectories(home.resolve(".agents"));
        var bin = tempDir.resolve("bin");

        assertEquals(0, runLinkSkills(home, bin, List.of(agents), tempDir.resolve("nothing-read-only")));
        assertTrue(java.nio.file.Files.isDirectory(agents.resolve("skills")), "an overlay mount gets its skills/");
        assertEquals(List.of("-R " + agents), chowned(bin), "an overlay mount is owned by the agent");
    }

    @Test
    void skillsLinkStillFailsWhenAgentsCannotBeOwnedOutsideAMount() throws Exception {
        var home = tempDir.resolve("home");
        var agents = java.nio.file.Files.createDirectories(home.resolve(".agents/skills")).getParent();

        assertNotEquals(0, runLinkSkills(home, tempDir.resolve("bin"), List.of(), agents));
    }

    @Test
    void validateVersionAcceptsReleaseStringsAndRejectsMetacharacters() {
        assertEquals("2.1.12", ClaudeSetup.validateVersion("2.1.12"));
        assertEquals("2.1.12-beta.1+build", ClaudeSetup.validateVersion("2.1.12-beta.1+build"));
        assertThrows(IllegalStateException.class, () -> ClaudeSetup.validateVersion(""));
        assertThrows(IllegalStateException.class, () -> ClaudeSetup.validateVersion("1.0; rm -rf /"));
        assertThrows(IllegalStateException.class, () -> ClaudeSetup.validateVersion("../escape"));
        assertThrows(IllegalStateException.class, () -> ClaudeSetup.validateVersion("1.0/2.0"));
    }

    /** A VM build stages the binary through a read-only disk, never a slow push over vsock. */
    @Test
    void installBinaryStagesTheBinaryThroughADiskOnAVm(@TempDir Path tempDir) throws IOException {
        var incus = mock(IncusClient.class);
        when(incus.machineType(CONTAINER)).thenReturn(dev.incusspawn.incus.MachineType.VM);
        when(incus.getInstanceArchitecture(CONTAINER)).thenReturn("x86_64");
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);

        new ClaudeSetup(releaseFeed(tempDir)).installBinary(Container.forBuildSteps(incus, CONTAINER));

        verify(incus).deviceAdd(eq(CONTAINER), eq("dl-file-claude"), eq("disk"), any(HostShare.class), any(String[].class));
        verify(incus).shellExec(eq(CONTAINER), eq("sh"), eq("-c"),
                contains("cp -- '/mnt/isx-download-file/claude' '/home/agentuser/.local/share/claude/versions/2.1.12'"));
        verify(incus).deviceRemove(CONTAINER, "dl-file-claude");
        verify(incus, never()).filePush(any(), any(), any());
    }

    @Test
    void installBinaryPushesTheBinaryIntoAContainer(@TempDir Path tempDir) throws IOException {
        var incus = mock(IncusClient.class);
        when(incus.machineType(CONTAINER)).thenReturn(dev.incusspawn.incus.MachineType.CONTAINER);
        when(incus.getInstanceArchitecture(CONTAINER)).thenReturn("x86_64");
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);

        new ClaudeSetup(releaseFeed(tempDir)).installBinary(Container.forBuildSteps(incus, CONTAINER));

        verify(incus).filePush(tempDir.resolve("claude").toString(), CONTAINER,
                "/home/agentuser/.local/share/claude/versions/2.1.12");
        verify(incus, never()).deviceAdd(any(), any(), any(), any(HostShare.class), any(String[].class));
    }

    /** A download cache serving release 2.1.12 of Claude Code for linux-x64. */
    private static DownloadCache releaseFeed(Path dir) throws IOException {
        var checksum = "a".repeat(64);
        var latest = java.nio.file.Files.writeString(dir.resolve("latest"), "2.1.12\n");
        var manifest = java.nio.file.Files.writeString(dir.resolve("manifest.json"),
                "{\"platforms\":{\"linux-x64\":{\"checksum\":\"" + checksum + "\"}}}");
        var binary = java.nio.file.Files.writeString(dir.resolve("claude"), "binary");
        var cache = mock(DownloadCache.class);
        when(cache.download(endsWith("/latest"), isNull())).thenReturn(latest);
        when(cache.download(endsWith("/2.1.12/manifest.json"), isNull())).thenReturn(manifest);
        when(cache.download(endsWith("/2.1.12/linux-x64/claude"), eq(checksum))).thenReturn(binary);
        return cache;
    }
}
