package dev.incusspawn.tool;

import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.HostShare;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.MachineType;
import io.hyperfoil.tools.jjq.value.JqBoolean;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Antigravity CLI in its Gemini API key mode (#2366). */
class AntigravitySetupTest {

    @Test
    void itSpendsGeminiClisAccountThroughThePlaceholderGeminiCliDeclares() {
        var tool = new ToolDefLoader().allToolSetups().get("antigravity");
        assertInstanceOf(AntigravitySetup.class, tool);
        assertTrue(tool.codingAgent());
        assertEquals(Set.of("gemini"), tool.credentialNamespaces());
        assertNull(tool.proxy(), "no credential of its own");
        assertEquals(List.of(), tool.placeholders(), "GEMINI_API_KEY is Gemini CLI's declaration");
        assertTrue(new GeminiSetup().placeholders().stream().anyMatch(p -> p.env().equals("GEMINI_API_KEY")
                && p.namespace().equals("gemini")));

        var env = tool.envEntries(Map.of());
        assertEquals(List.of("GEMINI_API_KEY", "AGY_CLI_DISABLE_AUTO_UPDATE"), env.stream().map(e -> e.getName()).toList());
        assertEquals(GeminiSetup.PLACEHOLDER_API_KEY, env.get(0).getValue());
        assertEquals("true", env.get(1).getValue(), "the pin is what runs");
    }

    /** The template's model and effort travel as login variables, which the action and the runner read (#2474). */
    @Test
    void itExportsTheTemplatesModelAndEffortAsDeclaredParameters() {
        var tool = new AntigravitySetup();
        assertEquals(List.of("model", "effort"), List.copyOf(tool.parameters().keySet()));
        assertTrue(tool.parameters().values().stream().allMatch(p -> p.isOptional() && p.isReconfigurable()));
        var env = tool.envEntries(Map.of("model", "gemini-4-carbon", "effort", "high"));
        assertEquals("gemini-4-carbon", env.stream().filter(e -> e.getName().equals("ISX_AGY_MODEL")).findFirst().orElseThrow().getValue());
        assertEquals("high", env.stream().filter(e -> e.getName().equals("ISX_AGY_EFFORT")).findFirst().orElseThrow().getValue());
    }

    /** agy installs the CLIs it recommends itself, as a transitive tool (#2451). */
    @Test
    void itRequiresTheAgentCliToolsWhichInstallEveryCommandItNames() {
        var loader = new ToolDefLoader();
        assertEquals(List.of("agent-cli-tools"), loader.allToolSetups().get("antigravity").requires());
        var cli = loader.allToolSetups().get("agent-cli-tools");
        assertNotNull(cli);
        assertTrue(cli.packages().containsAll(List.of("ripgrep", "fd-find", "jq", "yq", "tree", "difftastic")));
        assertTrue(cli.verifyCommand(Map.of()).contains("ast-grep"));
    }

    @Test
    void settingsSelectTheApiKeyModeAndKeepTheUsersOwn() {
        var fresh = JqValues.parseStrict(AntigravitySetup.settingsJson(""));
        assertEquals("gemini", fresh.getField("modelProvider").asText());
        assertEquals("", fresh.getField("agentMode").asText(), "default mode avoids agy 1.5.7+'s auto badge");
        assertEquals("always-proceed", fresh.getField("toolPermission").asText());
        assertEquals("always-proceed", fresh.getField("artifactReviewPolicy").asText());
        assertEquals(JqBoolean.TRUE, fresh.getField("allowNonWorkspaceAccess"));
        assertEquals(JqBoolean.FALSE, fresh.getField("enableTerminalSandbox"));
        assertEquals(JqBoolean.FALSE, fresh.getField("showTips"));
        assertEquals("[\"/home/agentuser\"]", fresh.getField("trustedWorkspaces").toJsonString());
        var statusLine = (JqObject) fresh.getField("statusLine");
        assertEquals("command", statusLine.getField("type").asText());
        assertEquals(AntigravitySetup.STATUSLINE_PATH, statusLine.getField("command").asText());
        assertEquals(JqBoolean.TRUE, statusLine.getField("stack_with_default"));
        assertFalse(AntigravitySetup.settingsJson("").contains("placeholder"), "no credential in its settings");

        var mine = """
                {"colorScheme": "dark", "modelProvider": "", "agentMode": "auto", "trustedWorkspaces": ["/home/agentuser/app"], "statusLine": {"type": "command", "command": "/home/agentuser/my-status.sh"}}
                """;
        var merged = (JqObject) JqValues.parseStrict(AntigravitySetup.settingsJson(mine));
        assertEquals("dark", merged.getField("colorScheme").asText());
        assertEquals("gemini", merged.getField("modelProvider").asText());
        assertEquals("", merged.getField("agentMode").asText());
        assertEquals("[\"/home/agentuser/app\",\"/home/agentuser\"]", merged.getField("trustedWorkspaces").toJsonString());
        assertEquals("/home/agentuser/my-status.sh", merged.getField("statusLine").getField("command").asText(),
                "a user's own statusLine is preserved");
        assertEquals(AntigravitySetup.settingsJson(mine),
                AntigravitySetup.settingsJson(AntigravitySetup.settingsJson(mine)), "a second build changes nothing");
        assertThrows(IllegalStateException.class, () -> AntigravitySetup.settingsJson("[]"));
    }

    /** The status line script renders isx's version and container name in the same green banner as Claude Code. */
    @Test
    void theStatusLineScriptPrintsTheUnconstrainedBanner() throws Exception {
        assertEquals("\033[1;32mRunning unconstrained in isx 1.2.3 \033[22m[dev-box]\033[0m",
                runStatusLine(Map.of("ISX_VERSION", "1.2.3", "ISX_CONTAINER", "dev-box")));
        assertEquals("\033[1;32mRunning unconstrained in isx dev \033[22m[container]\033[0m",
                runStatusLine(Map.of()));
    }

    private static String runStatusLine(Map<String, String> env) throws Exception {
        var process = new ProcessBuilder("sh", "-c", ClaudeSetup.STATUSLINE_SH).redirectErrorStream(true);
        process.environment().remove("ISX_VERSION");
        process.environment().remove("ISX_CONTAINER");
        process.environment().putAll(env);
        var started = process.start();
        var output = new String(started.getInputStream().readAllBytes());
        assertTrue(started.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, started.exitValue(), output);
        return output;
    }

    /** A Google account leaves agy to sign in: no {@code modelProvider}, whatever the user's own said (#2443). */
    @Test
    void aGoogleAccountDropsTheApiKeyModeFromTheSettings() {
        var google = (JqObject) JqValues.parseStrict(AntigravitySetup.settingsJson("", true));
        assertFalse(google.keys().contains("modelProvider"), google.toJsonString());
        assertEquals("always-proceed", google.getField("toolPermission").asText());
        var mine = "{\"colorScheme\": \"dark\", \"modelProvider\": \"gemini\"}";
        var merged = (JqObject) JqValues.parseStrict(AntigravitySetup.settingsJson(mine, true));
        assertFalse(merged.keys().contains("modelProvider"), "agy exits on modelProvider gemini with no key");
        assertEquals("dark", merged.getField("colorScheme").asText());
        assertEquals("gemini", JqValues.parseStrict(AntigravitySetup.settingsJson(AntigravitySetup.settingsJson("", true), false))
                .getField("modelProvider").asText(), "a move back to an API key account puts it back");
    }

    /** The build derives the mode from the account, and can re-derive it on a built instance. */
    @Test
    void theBakedIdentityIsTheModeNotTheAccount() throws Exception {
        var config = new dev.incusspawn.config.SpawnConfig();
        dev.incusspawn.config.NamespaceAccounts.put(config, "gemini", "home", "type", "google");
        dev.incusspawn.config.NamespaceAccounts.put(config, "gemini", "work", "apiKey", "gemini-k1");
        dev.incusspawn.config.NamespaceAccounts.put(config, "gemini", "other", "apiKey", "gemini-k2");
        // Asked of the namespace's owner: account selection never asks agy, which declares no proxy entry
        var tool = new GeminiSetup();
        assertEquals("google", tool.bakedAccountIdentity(config, "home"));
        assertEquals("api-key", tool.bakedAccountIdentity(config, "work"));
        assertEquals(tool.bakedAccountIdentity(config, "work"), tool.bakedAccountIdentity(config, "other"),
                "two key accounts leave the image the same");
        assertEquals("", tool.bakedAccountIdentity(config, "missing"));
        // No account named is the one the namespace resolves to: a build that pins none used it
        var configured = dev.incusspawn.config.AccountResolver.effectiveAccount(config, "gemini", null);
        assertEquals(tool.bakedAccountIdentity(config, configured), tool.bakedAccountIdentity(config, ""));
        assertEquals(tool.bakedAccountIdentity(config, configured), tool.bakedAccountIdentity(config, null));
        assertEquals("", tool.bakedAccountIdentity(new dev.incusspawn.config.SpawnConfig(), null),
                "no gemini account configured at all bakes nothing");
        assertTrue(tool.canRebakeForAccount(), "settings and the login script are read when agy starts");
    }

    /**
     * The login script seeds agy's token file from the proof in {@code GEMINI_API_KEY}, brings an
     * isx look-alike of another digest to this login's, and leaves a real token alone.
     */
    @Test
    void theLoginScriptDerivesTheTokenFileFromTheProof(@TempDir Path home) throws Exception {
        var digest = "0123456789abcdef0123456789abcdef";
        var token = home.resolve(".gemini/antigravity-cli/antigravity-oauth-token-unified");
        var fileFlag = home.resolve(".gemini/antigravity-cli/antigravity-oauth-token-unified-session");
        var keyringFlag = home.resolve(".gemini/antigravity-unified-session");

        assertEquals(0, login(home, "gemini-isx_" + digest), "a home agy is not configured in gets no file");
        assertFalse(Files.exists(token), "root's login shell leaves no stray file");
        Files.createDirectories(token.getParent());
        assertEquals(0, login(home, "gemini-isx_" + digest), "seeded");
        var seeded = JqValues.parseStrict(Files.readString(token));
        assertEquals("ya29.isx_" + digest, seeded.getField("token").pathText("access_token", ""));
        assertEquals("1//isx_" + digest, seeded.getField("token").pathText("refresh_token", ""));
        assertEquals("1970-01-01T00:00:00Z", seeded.getField("token").pathText("expiry", ""), "expired: agy refreshes first");
        assertEquals("consumer", seeded.pathText("auth_method", ""));
        assertTrue(seeded.path("unified").asBoolean(false), "what agy marks its own with");
        for (var flag : List.of(fileFlag, keyringFlag)) {
            assertEquals("", Files.readString(flag), "agy reads the unified file only beside its flag (#3805)");
            Files.delete(flag);
        }
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(token)));

        var other = "fedcba9876543210fedcba9876543210";
        Files.writeString(token, "{\"token\":{\"access_token\":\"ya29.isx_" + other + "\",\"refresh_token\":\"1//isx_" + other
                + "\",\"expiry\":\"2030-01-01T00:00:00Z\"},\"id_token_email\":\"me@example.invalid\"}");
        assertEquals(0, login(home, "gemini-isx_" + digest), "patched");
        var patched = Files.readString(token);
        assertFalse(patched.contains(other), patched);
        assertTrue(patched.contains("ya29.isx_" + digest) && patched.contains("1//isx_" + digest), patched);
        assertTrue(patched.contains("2030-01-01T00:00:00Z") && patched.contains("me@example.invalid"), "the rest is kept: " + patched);
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(token)),
                "the copy the edit makes is owner-only too");
        try (var entries = Files.list(token.getParent())) {
            assertEquals(java.util.Set.of(token, fileFlag), entries.collect(java.util.stream.Collectors.toSet()),
                    "no temp file left beside token");
        }
        assertTrue(Files.exists(keyringFlag), "a flag that went missing is made again");
        // Safe under set -u when GEMINI_API_KEY is unset.
        var nounset = new ProcessBuilder("sh", "-u", "-c", AntigravitySetup.LOGIN_SCRIPT).redirectErrorStream(true);
        nounset.environment().put("HOME", home.toString());
        nounset.environment().remove("GEMINI_API_KEY");
        var startedNounset = nounset.start();
        var nounsetOut = new String(startedNounset.getInputStream().readAllBytes());
        assertTrue(startedNounset.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, startedNounset.exitValue(), nounsetOut);

        var real = "{\"token\":{\"access_token\":\"ya29.a-real-token\",\"refresh_token\":\"1//a-real-token\"}}";
        Files.writeString(token, real);
        Files.delete(fileFlag);
        assertEquals(0, login(home, "gemini-isx_" + digest), "left alone");
        assertEquals(real, Files.readString(token));
        assertFalse(Files.exists(fileFlag), "isx makes agy read no real token");

        Files.delete(token);
        assertEquals(0, login(home, "gemini-placeholder"), "a static placeholder seeds nothing");
        assertFalse(Files.exists(token));
        assertEquals(0, login(home, "gemini-isx_$(touch " + home.resolve("pwned") + ")"), "an unhex digest runs nothing");
        assertFalse(Files.exists(token));
        assertFalse(Files.exists(home.resolve("pwned")));
    }

    /** An instance built with agy before 1.5.30 and moved to a Google account opens signed in too (#3805). */
    @Test
    void theLoginScriptSeedsTheFileTheInstalledReleaseReads(@TempDir Path home) throws Exception {
        var digest = "0123456789abcdef0123456789abcdef";
        var older = home.resolve(".gemini/antigravity-cli/antigravity-oauth-token");
        var unified = older.resolveSibling("antigravity-oauth-token-unified");
        var installed = home.resolve("opt");
        var command = home.resolve("agy");
        var script = AntigravitySetup.LOGIN_SCRIPT.replace(AntigravitySetup.INSTALL_DIR, installed.toString())
                .replace(AntigravitySetup.COMMAND, command.toString());
        Files.createDirectories(older.getParent());
        for (var version : List.of("1.5.12", "1.5.29", "1.5.30", "1.6.4")) {
            Files.createDirectories(installed.resolve(version));
            Files.writeString(installed.resolve(version + "/antigravity"), "");
            Files.deleteIfExists(command); // an earlier release stays unpacked beside the one agy links to
            Files.createSymbolicLink(command, installed.resolve(version + "/antigravity"));

            assertEquals(0, login(home, "gemini-isx_" + digest, script));

            var readsOlder = List.of("1.5.12", "1.5.29").contains(version);
            assertEquals(readsOlder, Files.exists(older), version);
            assertEquals(!readsOlder, Files.exists(unified), version);
            var seeded = JqValues.parseStrict(Files.readString(readsOlder ? older : unified));
            assertEquals("1//isx_" + digest, seeded.getField("token").pathText("refresh_token", ""), version);
            Files.delete(readsOlder ? older : unified);
        }
    }

    /** With a later agy, the older release's token file is brought up to date and never made. */
    @Test
    void theLoginScriptKeepsAnOlderReleasesTokenFileCurrent(@TempDir Path home) throws Exception {
        var digest = "0123456789abcdef0123456789abcdef";
        var older = home.resolve(".gemini/antigravity-cli/antigravity-oauth-token");
        Files.createDirectories(older.getParent());
        assertEquals(0, login(home, "gemini-isx_" + digest));
        assertFalse(Files.exists(older));

        Files.writeString(older, "{\"token\":{\"refresh_token\":\"1//isx_fedcba9876543210fedcba9876543210\"}}");
        assertEquals(0, login(home, "gemini-isx_" + digest));
        assertEquals("{\"token\":{\"refresh_token\":\"1//isx_" + digest + "\"}}", Files.readString(older));
    }

    /** A rewrite that cannot replace the token file keeps the file and leaves no copy beside it. */
    @Test
    void aFailedRewriteOfTheTokenFileLeavesNoTempFile(@TempDir Path home) throws Exception {
        var token = home.resolve(".gemini/antigravity-cli/antigravity-oauth-token-unified");
        Files.createDirectories(token.getParent());
        var old = "{\"token\":{\"access_token\":\"ya29.isx_fedcba9876543210fedcba9876543210\"}}";
        Files.writeString(token, old);
        var bin = Files.createDirectories(home.resolve("bin"));
        var mv = Files.writeString(bin.resolve("mv"), "#!/bin/sh\ntouch \"$HOME/mv-ran\"\nexit 1\n");
        assertTrue(mv.toFile().setExecutable(true));

        assertEquals("", GuestShell.login(home, AntigravitySetup.LOGIN_SCRIPT,
                Map.of("GEMINI_API_KEY", "gemini-isx_0123456789abcdef0123456789abcdef",
                        "PATH", bin + ":" + System.getenv("PATH")), "true"));

        assertTrue(Files.exists(home.resolve("mv-ran")), "the rewrite reached the failing mv");
        assertEquals(old, Files.readString(token));
        try (var entries = Files.list(token.getParent())) {
            assertEquals(java.util.Set.of(token, token.resolveSibling("antigravity-oauth-token-unified-session")),
                    entries.collect(java.util.stream.Collectors.toSet()), "no temp file left beside token");
        }
    }

    private static int login(Path home, String geminiApiKey) throws Exception {
        return login(home, geminiApiKey, AntigravitySetup.LOGIN_SCRIPT);
    }

    private static int login(Path home, String geminiApiKey, String script) throws Exception {
        var process = new ProcessBuilder("sh", "-c", script).redirectErrorStream(true);
        process.environment().put("HOME", home.toString());
        process.environment().put("GEMINI_API_KEY", geminiApiKey);
        var started = process.start();
        var output = new String(started.getInputStream().readAllBytes());
        assertTrue(started.waitFor(30, TimeUnit.SECONDS));
        assertEquals("", output, output);
        return started.exitValue();
    }

    @Test
    void eachArchitectureHasItsPinnedTarball() {
        for (var arch : List.of("x86_64", "amd64", "aarch64", "arm64")) {
            var download = AntigravitySetup.download(arch);
            assertTrue(download.url().startsWith("https://storage.googleapis.com/antigravity-public/antigravity-cli/"
                    + AntigravitySetup.VERSION + "-"), download.url());
            assertTrue(download.sha256().matches("[0-9a-f]{64}"), download.sha256());
        }
        assertNotEquals(AntigravitySetup.download("x86_64"), AntigravitySetup.download("aarch64"));
        assertThrows(IllegalStateException.class, () -> AntigravitySetup.download("riscv64"));
    }

    /** The script unpacks only the binary, from the tarball's single entry, and links it as agy. */
    @Test
    void theInstallScriptPutsAgyOnThePath(@TempDir Path dir) throws Exception {
        var staged = Files.createDirectories(dir.resolve("staged"));
        Files.writeString(staged.resolve("antigravity"), "#!/bin/sh\necho agy\n");
        var tarball = dir.resolve("cli.tar.gz");
        assertEquals(0, new ProcessBuilder("tar", "-czf", tarball.toString(), "-C", staged.toString(), "antigravity")
                .inheritIO().start().waitFor());
        var script = AntigravitySetup.installScript(dir.resolve("opt/1.0").toString(), tarball.toString())
                .replace(AntigravitySetup.COMMAND, dir.resolve("agy").toString());

        var process = new ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start();
        var output = new String(process.getInputStream().readAllBytes());
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), output);

        assertTrue(Files.isExecutable(dir.resolve("agy")));
        assertEquals(dir.resolve("opt/1.0/antigravity"), Files.readSymbolicLink(dir.resolve("agy")));
        assertFalse(Files.exists(tarball), "the tarball is removed");
    }

    /**
     * agy reads global skills only from {@code ~/.gemini/config/skills}, never {@code ~/.agents/skills},
     * so the skills isx installs reach it through a link (#2472).
     */
    @Test
    void itsSkillsDirectoryIsALinkToTheSharedOne(@TempDir Path home) throws Exception {
        var shared = home.resolve(".agents/skills");
        var link = home.resolve(".gemini/config/skills");
        Files.createDirectories(link.getParent());

        runLinkScript(shared, link);
        assertEquals(shared, Files.readSymbolicLink(link), "a fresh home gets the link");
        assertTrue(Files.isDirectory(shared), "and the directory it names, so agy can write a skill through it");

        Files.createDirectories(shared.resolve("demo"));
        Files.writeString(shared.resolve("demo/SKILL.md"), "isx's");
        runLinkScript(shared, link);
        assertEquals(shared, Files.readSymbolicLink(link), "a second run leaves the link as it is");
        assertEquals("isx's", Files.readString(link.resolve("demo/SKILL.md")));

        Files.delete(link);
        Files.createDirectories(link.resolve("mine"));
        Files.writeString(link.resolve("mine/SKILL.md"), "the user's");
        Files.createDirectories(link.resolve("demo"));
        Files.writeString(link.resolve("demo/SKILL.md"), "agy's");
        Files.writeString(link.resolve("demo/helper.sh"), "agy's");
        runLinkScript(shared, link);
        assertEquals(shared, Files.readSymbolicLink(link), "a real directory is replaced by the link");
        assertEquals("the user's", Files.readString(shared.resolve("mine/SKILL.md")), "and its skills are kept");
        assertEquals("isx's", Files.readString(shared.resolve("demo/SKILL.md")), "isx's skill of the same name wins");
        assertFalse(Files.exists(shared.resolve("demo/helper.sh")), "and keeps no file of the other");

        Files.delete(link);
        Files.createSymbolicLink(link, home.resolve("elsewhere"));
        runLinkScript(shared, link);
        assertEquals(shared, Files.readSymbolicLink(link), "a link elsewhere is replaced");
    }

    private static void runLinkScript(Path shared, Path link) throws Exception {
        var process = new ProcessBuilder("sh", "-c", AntigravitySetup.linkSkillsScript(shared.toString(), link.toString()))
                .redirectErrorStream(true).start();
        var output = new String(process.getInputStream().readAllBytes());
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), output);
    }

    /** The build runs it as agentuser, in the exec that already creates agy's directories. */
    @Test
    void theDefaultLinkIsAgysGlobalSkillsDirectory() {
        assertEquals(AntigravitySetup.linkSkillsScript("/home/agentuser/.agents/skills", "/home/agentuser/.gemini/config/skills"),
                AntigravitySetup.linkSkillsScript());
    }

    /** Its rule directory loads a file only with front matter, before the heading isx recognises. */
    @Test
    void theInstructionsAreAnAlwaysOnRule() {
        var tool = new AntigravitySetup();
        assertEquals("/home/agentuser/.gemini/config/rules/isx.md", tool.environmentContextPath());
        assertEquals("---\ntrigger: always_on\n---\n# incus-spawn environment\nv1\n",
                tool.renderEnvironmentContext("# incus-spawn environment\nv1\n"));
    }

    /** A VM build stages the tarball through a read-only disk, never a slow push over vsock. */
    @Test
    void installCliStagesTheTarballThroughADiskOnAVm(@TempDir Path tempDir) throws IOException {
        var incus = cliGuest(tempDir, MachineType.VM);
        var tarball = tempDir.resolve("agy.tar.gz");

        new AntigravitySetup(cacheServing(tarball)).installCli(Container.forBuildSteps(incus, "c"));

        verify(incus).deviceAdd(eq("c"), eq("dl-file-antigravity"), eq("disk"), any(HostShare.class), any(String[].class));
        verify(incus).shellExec(eq("c"), eq("sh"), eq("-c"),
                contains("cp -- '/mnt/isx-download-file/agy.tar.gz' '/tmp/antigravity-cli.tar.gz'"));
        verify(incus).deviceRemove("c", "dl-file-antigravity");
        verify(incus, never()).filePush(any(), any(), any());
    }

    @Test
    void installCliPushesTheTarballIntoAContainer(@TempDir Path tempDir) throws IOException {
        var incus = cliGuest(tempDir, MachineType.CONTAINER);
        var tarball = tempDir.resolve("agy.tar.gz");

        new AntigravitySetup(cacheServing(tarball)).installCli(Container.forBuildSteps(incus, "c"));

        verify(incus).filePush(tarball.toString(), "c", "/tmp/antigravity-cli.tar.gz");
        verify(incus, never()).deviceAdd(any(), any(), any(), any(HostShare.class), any(String[].class));
    }

    /** Configuring agy installs its root-owned status line script and marks it executable. */
    @Test
    void configureInstallsTheStatusLineScript() {
        var incus = mock(IncusClient.class);
        var ok = new IncusClient.ExecResult(0, "", "");
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(ok);
        when(incus.execInContainer(anyString(), anyString(), anyString())).thenReturn(ok);

        assertTrue(AntigravitySetup.rebakeIfInstalled(Container.forBuildSteps(incus, "c"), true));

        verify(incus).shellExec(eq("c"), eq("sh"), eq("-c"),
                argThat(cmd -> cmd.contains("mkdir -p " + AntigravitySetup.STATUSLINE_DIR)
                        && cmd.contains(AntigravitySetup.STATUSLINE_PATH)
                        && cmd.contains("Running unconstrained in isx")
                        && cmd.contains("chmod +x " + AntigravitySetup.STATUSLINE_PATH)));
    }

    private static IncusClient cliGuest(Path dir, MachineType type) throws IOException {
        Files.writeString(dir.resolve("agy.tar.gz"), "tarball");
        var incus = mock(IncusClient.class);
        when(incus.machineType("c")).thenReturn(type);
        when(incus.getInstanceArchitecture("c")).thenReturn("x86_64");
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(new IncusClient.ExecResult(0, "", ""));
        return incus;
    }

    private static DownloadCache cacheServing(Path file) throws IOException {
        var cache = mock(DownloadCache.class);
        when(cache.download(anyString(), any())).thenReturn(file);
        return cache;
    }
}
