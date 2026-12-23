package dev.incusspawn.tool;

import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.util.Subprocess;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValues;
import dev.incusspawn.proxy.ProofToken;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OpencodeSetupTest {

    private static final IncusClient.ExecResult OK = new IncusClient.ExecResult(0, "", "");
    private static final String CONTAINER = "test-container";

    private static Map<String, String> resolved(Map<String, String> given) {
        return ParameterResolver.resolve(new OpencodeSetup().parameters(), given).resolvedValues();
    }

    /** Each entry as {@code NAME=value}: EnvEntry has no equals. */
    private static List<String> env(Map<String, String> given) {
        return new OpencodeSetup().envEntries(resolved(given)).stream()
                .map(e -> e.getName() + "=" + e.getValue()).toList();
    }

    private static JqObject config(Map<String, String> given) {
        return (JqObject) JqValues.parseStrict(OpencodeSetup.configJson(resolved(given)));
    }

    @Test
    void installRunsThePostinstallNpmWasToldToSkip() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        when(incus.execInContainer(anyString(), anyString(), anyString())).thenReturn(OK);

        new OpencodeSetup().install(Container.forBuildSteps(incus, CONTAINER), resolved(Map.of()));

        var order = inOrder(incus);
        order.verify(incus).shellExec(eq(CONTAINER),
                eq("npm"), eq("install"), eq("-g"), eq("--ignore-scripts"), eq("--loglevel=verbose"), eq("opencode-ai"));
        // Without it 'opencode' is a stub that only says the postinstall did not run
        order.verify(incus).shellExec(eq(CONTAINER), eq("sh"), eq("-c"), argThat(arg ->
                arg.contains("cd \"$root/opencode-ai\"") && arg.contains("node postinstall.mjs")
                        // It runs the binary: root's /tmp/opencode would be one agentuser cannot write
                        && arg.contains("HOME=\"$scratch\" TMPDIR=\"$scratch\"")
                        && arg.contains("rm -rf \"$scratch\"")));
        // Without it a first run fails on a model newer than opencode's release
        order.verify(incus).execInContainer(eq(CONTAINER), eq("agentuser"), contains("opencode models --refresh"));
    }

    @Test
    void aFailedPostinstallFailsTheInstall() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        when(incus.execInContainer(anyString(), anyString(), anyString())).thenReturn(OK);
        when(incus.shellExec(eq(CONTAINER), eq("sh"), eq("-c"), argThat(arg -> arg.contains("postinstall.mjs"))))
                .thenReturn(new IncusClient.ExecResult(1, "", "It seems your package manager failed"));

        var e = assertThrows(IncusException.class,
                () -> new OpencodeSetup().install(Container.forBuildSteps(incus, CONTAINER), resolved(Map.of())));
        assertTrue(e.getMessage().contains("Failed to install opencode's binary"), e.getMessage());
    }

    @Test
    void aModelListThatCannotBeFetchedOnlyWarns() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        when(incus.execInContainer(anyString(), anyString(), anyString())).thenReturn(OK);
        when(incus.execInContainer(eq(CONTAINER), eq("agentuser"), contains("opencode models --refresh")))
                .thenReturn(new IncusClient.ExecResult(1, "", "no route to host"));
        var out = new RecordingOutput();

        new OpencodeSetup().install(Container.forBuildSteps(incus, CONTAINER, out), resolved(Map.of()));

        assertTrue(out.events(RecordingOutput.Kind.WARN).stream()
                .anyMatch(w -> w.msg().contains("opencode's model list")));
    }

    /** opencode exits 0 offline and keeps the list it has, such as the parent template's. */
    @Test
    void onlyAModelListWrittenByThisRunCounts(@TempDir Path dir) throws Exception {
        var list = Files.createDirectories(dir.resolve("cache/opencode")).resolve("models.json");
        writeOldList(list);
        var script = OpencodeSetup.MODELS_SCRIPT.replace("/home/agentuser/.cache", dir.resolve("cache").toString());

        assertNotEquals(0, runWithFakeOpencode(script, ":"), "a list left from before");
        // Dated ahead, so a coarse file clock cannot make it as old as the run's start; -t, since -d is GNU's
        assertEquals(0, runWithFakeOpencode(script, "touch -t 209901010000 '" + list + "'"));
    }

    /** opencode prefers a stored list to its release's own, so one from an older release must not stay. */
    @Test
    void afterAnUpgradeTheModelListIsReplacedOrDeleted(@TempDir Path dir) throws Exception {
        var list = Files.createDirectories(dir.resolve("cache/opencode")).resolve("models.json");
        var script = OpencodeSetup.MODELS_OR_NONE_SCRIPT
                .replace("/home/agentuser/.cache", dir.resolve("cache").toString());

        writeOldList(list);
        assertEquals(0, runWithFakeOpencode(script, "echo new > '" + list + "'; touch -t 209901010000 '" + list + "'"));
        assertEquals("new", Files.readString(list).strip());

        writeOldList(list);
        assertNotEquals(0, runWithFakeOpencode(script, ":"));
        assertFalse(Files.exists(list), "the list from before the update");
    }

    private static void writeOldList(Path list) throws Exception {
        Files.writeString(list, "{}");
        Files.setLastModifiedTime(list, FileTime.from(Instant.now().minusSeconds(3600)));
    }

    @Test
    void opencodesStderrIsPassedOnOnlyWhenItFails(@TempDir Path dir) {
        var script = OpencodeSetup.MODELS_SCRIPT.replace("/home/agentuser/.cache", dir.resolve("cache").toString());

        // Offline, opencode exits 0 and still says it refreshed the list
        assertEquals("", runFakeOpencode(script, "echo 'Models cache refreshed' >&2").out().stderr().forParsing().strip());
        assertEquals("boom", runFakeOpencode(script, "echo boom >&2; return 1").out().stderr().forParsing().strip());
    }

    private static int runWithFakeOpencode(String script, String fake) {
        return runFakeOpencode(script, fake).code();
    }

    /** The script's {@code timeout opencode ...} runs {@code fake} in its place. */
    private static Subprocess.Outcome.Exited runFakeOpencode(String script, String fake) {
        var command = List.of("bash", "-c", "timeout() { " + fake + "; }\n" + script);
        return Subprocess.command(command).timeout(Duration.ofSeconds(30)).noInput().capture(1024, 1024).run()
                .orThrow(IllegalStateException::new);
    }

    @Test
    void theDefaultProviderGetsSonnetAndTheClaudeProof() {
        // Unpinned, opencode 1.19 picks claude-sonnet-4-6
        var config = config(Map.of());
        assertEquals("anthropic/" + OpencodeSetup.DEFAULT_MODEL, config.getField("model").toJsonString().replace("\"", ""));
        assertEquals("\"{env:OPENCODE_ANTHROPIC_API_KEY}\"", ((JqObject) ((JqObject) ((JqObject) config.getField("provider")).getField("anthropic"))
                        .getField("options")).getField("apiKey").toJsonString());
        assertEquals(List.of("OPENCODE_ANTHROPIC_API_KEY=sk-ant-placeholder"), env(Map.of()));
        assertEquals(Set.of(SpawnConfig.ClaudeConfig.NAMESPACE), new OpencodeSetup().credentialNamespaces(resolved(Map.of())));
    }

    @Test
    void anotherProviderWithoutModelLeavesItToOpencode() {
        var config = config(Map.of("provider", "openai"));
        assertFalse(config.keys().contains("model"));
        assertFalse(config.keys().contains("provider"));
        assertEquals(List.of("OPENAI_API_KEY=sk-placeholder"), env(Map.of("provider", "openai")));
        assertEquals(Set.of("gemini"), new OpencodeSetup().credentialNamespaces(resolved(Map.of("provider", "google"))));
    }

    @Test
    void theGoogleProviderReadsTheGeminiProofThroughItsSettings() {
        // opencode 1.19.6's google provider takes GOOGLE_GENERATIVE_AI_API_KEY alone from the
        // environment: with GEMINI_API_KEY only it fails with "API key is missing". The setting
        // names GEMINI_API_KEY, the variable whose static placeholder the start's proof replaces.
        var config = config(Map.of("provider", "google"));
        assertEquals("\"{env:GEMINI_API_KEY}\"", ((JqObject) ((JqObject) ((JqObject) config.getField("provider")).getField("google"))
                        .getField("options")).getField("apiKey").toJsonString());
        assertEquals(List.of("GEMINI_API_KEY=" + GeminiSetup.PLACEHOLDER_API_KEY), env(Map.of("provider", "google")));
    }

    @Test
    void smallModelIsPinnedOnlyWhenAskedFor() {
        var onlyModel = config(Map.of("model", "claude-haiku-4-5"));
        assertEquals("\"anthropic/claude-haiku-4-5\"", onlyModel.getField("model").toJsonString());
        assertFalse(onlyModel.keys().contains("small_model"));
        assertFalse(config(Map.of()).keys().contains("small_model"));
        var both = config(Map.of("model", "claude-sonnet-5-5", "small-model", "claude-haiku-4-5"));
        assertEquals("\"anthropic/claude-haiku-4-5\"", both.getField("small_model").toJsonString());
    }

    @Test
    void effortIsTheVariantOfThePrimaryAgentsOnTheirModel() {
        assertFalse(config(Map.of()).keys().contains("agent"));
        // opencode applies an agent's variant only while the agent runs its own model
        var config = config(Map.of("provider", "openai", "model", "gpt-6-luna", "effort", "high"));
        var agents = (JqObject) config.getField("agent");
        assertEquals(List.of("build", "plan"), List.copyOf(agents.keys()));
        for (var agent : List.of("build", "plan")) {
            var entry = agents.getField(agent);
            assertEquals("openai/gpt-6-luna", entry.pathText("model", null), agent);
            assertEquals("high", entry.pathText("variant", null), agent);
        }
        // The default provider's model counts as set
        assertEquals("anthropic/" + OpencodeSetup.DEFAULT_MODEL,
                config(Map.of("effort", "max")).getField("agent").getField("build").pathText("model", null));
    }

    @Test
    void effortWithoutAModelFailsTheBuild() {
        var e = assertThrows(IllegalStateException.class,
                () -> OpencodeSetup.configJson(resolved(Map.of("provider", "openai", "effort", "high"))));
        assertTrue(e.getMessage().contains("needs a model"), e.getMessage());
    }

    @Test
    void effortTakesOnlyAVariantLevel() {
        var parameters = new OpencodeSetup().parameters();
        assertTrue(parameters.get("effort").isReconfigurable());
        for (var value : new String[]{"none", "minimal", "low", "medium", "high", "xhigh", "max"}) {
            assertFalse(ParameterResolver.resolve(parameters, Map.of("effort", value)).hasErrors(), value);
        }
        for (var value : new String[]{"HIGH", "high\"", "turbo"}) {
            assertTrue(ParameterResolver.resolve(parameters, Map.of("effort", value)).hasErrors(), value);
        }
    }

    /** Each provider of the template gets its placeholder, and its settings entry when opencode needs one (#2674). */
    @Test
    void everyProviderOfTheTemplateGetsItsKey() {
        var given = Map.of("provider", "openai", "providers", "google,anthropic");
        assertEquals(List.of("OPENAI_API_KEY=sk-placeholder", "GEMINI_API_KEY=" + GeminiSetup.PLACEHOLDER_API_KEY,
                "OPENCODE_ANTHROPIC_API_KEY=sk-ant-placeholder"), env(given));
        assertEquals(List.of("claude", "openai", "gemini"), List.copyOf(new OpencodeSetup().credentialNamespaces(resolved(given))));

        var providers = (JqObject) config(given).getField("provider");
        assertEquals(Set.of("google", "anthropic"), Set.copyOf(providers.keys()), "openai's key opencode reads itself");
        assertEquals("\"{env:GEMINI_API_KEY}\"",
                ((JqObject) ((JqObject) providers.getField("google")).getField("options")).getField("apiKey").toJsonString());
        assertEquals("\"{env:OPENCODE_ANTHROPIC_API_KEY}\"",
                ((JqObject) ((JqObject) providers.getField("anthropic")).getField("options")).getField("apiKey").toJsonString());
        // The default provider alone decides the model
        assertFalse(config(given).keys().contains("model"));
        assertEquals("\"anthropic/" + OpencodeSetup.DEFAULT_MODEL + "\"", config(Map.of("providers", "openai")).getField("model").toJsonString());
    }

    @Test
    void providersTakesOnlyTheProvidersIsxManages() {
        for (var bad : List.of("ollama", "vertex", "openai,", "")) {
            assertFalse(ParameterResolver.resolve(new OpencodeSetup().parameters(), Map.of("providers", bad)).errors().isEmpty(), bad);
        }
        assertTrue(ParameterResolver.resolve(new OpencodeSetup().parameters(), Map.of("providers", "openai,google")).errors().isEmpty());
    }

    @Test
    void aProviderIsxDoesNotManageGetsNoCredential() {
        var params = resolved(Map.of("provider", "openrouter", "model", "some-model"));
        assertEquals(List.of(), env(params));
        assertEquals(Set.of(), new OpencodeSetup().credentialNamespaces(params));
        assertEquals("\"openrouter/some-model\"", config(params).getField("model").toJsonString());
    }

    @Test
    void configAllowsWhatOpencodeAsksAboutAndReadsTheInstructions() {
        var config = config(Map.of());
        assertEquals("{\"read\":\"allow\",\"external_directory\":\"allow\",\"doom_loop\":\"allow\"}",
                config.getField("permission").toJsonString());
        assertEquals("[\"/AGENTS.md\"]", config.getField("instructions").toJsonString());
        assertEquals("false", config.getField("autoupdate").toJsonString());
        assertEquals("\"disabled\"", config.getField("share").toJsonString());
        assertEquals("/AGENTS.md", new OpencodeSetup().environmentContextPath());
    }

    @Test
    void declaresItsOwnClaudePlaceholder() {
        assertEquals(List.of(new dev.incusspawn.proxy.ProofToken.Placeholder(
                        "OPENCODE_ANTHROPIC_API_KEY", "sk-ant-", SpawnConfig.ClaudeConfig.NAMESPACE)),
                new OpencodeSetup().placeholders());
    }

    /**
     * The variables opencode's providers read get a proof without Codex or Gemini CLI in the
     * image: a start fills the placeholders of every tool the proxy serves, every built-in tool
     * without a feature gate among them, so theirs cover opencode's.
     */
    @Test
    void everyProviderKeyIsFilledWithoutTheToolThatDeclaresIt() {
        var ungated = ToolDefLoader.CDI_TOOLS.stream().filter(t -> t.feature() == null).toList();
        var declared = ProofToken.declaredBy(ungated).stream()
                .collect(Collectors.toMap(ProofToken.Placeholder::env, p -> p));
        for (var provider : List.of("anthropic", "openai", "google")) {
            var params = resolved(Map.of("provider", provider));
            var namespace = new OpencodeSetup().credentialNamespaces(params).iterator().next();
            for (var entry : new OpencodeSetup().envEntries(params)) {
                var what = provider + ": " + entry.getName();
                var placeholder = declared.get(entry.getName());
                assertNotNull(placeholder, what);
                assertEquals(namespace, placeholder.namespace(), what);
                // A guard could hold only where the declaring tool is installed
                assertEquals("", placeholder.guard(), what);
                // The start replaces only a value that starts with the declared static placeholder
                assertTrue(entry.getValue().startsWith(placeholder.staticValuePrefix()), what + "=" + entry.getValue());
            }
        }
    }

    @Test
    void reconfigureRewritesTheConfig() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        when(incus.execInContainer(anyString(), anyString(), anyString())).thenReturn(OK);

        new OpencodeSetup().reconfigure(Container.forBuildSteps(incus, CONTAINER), resolved(Map.of("model", "claude-opus-5-5")));

        verify(incus).shellExec(eq(CONTAINER), eq("sh"), eq("-c"), argThat(arg ->
                arg.contains("/home/agentuser/.config/opencode/opencode.json")
                        && arg.contains("\"model\": \"anthropic/claude-opus-5-5\"")));
        verify(incus).execInContainer(eq(CONTAINER), eq("agentuser"), contains("opencode models --refresh"));
        verify(incus, never()).shellExec(eq(CONTAINER), eq("npm"), any(), any(), any(), any(), any());
    }
}
