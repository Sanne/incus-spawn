package dev.incusspawn.command;

import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What the build's guest provisioning reports when it goes on without something (#1703). */
class GuestProvisioningOutputTest {

    private static final IncusClient.ExecResult OK = new IncusClient.ExecResult(0, "", "");

    /** A .claude.json it cannot update is one warning, which the TUI's log and a recorder keep. */
    @Test
    void aClaudeJsonItCannotUpdateIsAWarning() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec(eq("test"), eq("sh"), eq("-c"), eq(Container.READ_IF_PRESENT), eq("sh"), anyString())).thenReturn(new IncusClient.ExecResult(0, "\"a string\"", ""));
        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/quarkusio/quarkus.git");
        repo.setPath("~/quarkus");
        var imageDef = new ImageDef();
        imageDef.setName("tpl-quarkus");
        imageDef.setRepos(List.of(repo));

        var recorded = RecordingOutput.during(() ->
                GuestProvisioning.updateClaudeJsonTrust(Container.forBuildSteps(incus, "test"), imageDef, Map.of()));

        var warnings = recorded.events(RecordingOutput.Kind.WARN);
        assertEquals(1, warnings.size(), recorded.events().toString());
        assertEquals("Claude Code may ask whether to trust the template's repositories: could not update"
                + " /home/agentuser/.claude.json", warnings.getFirst().msg());
        assertEquals(1, warnings.getFirst().details().size(), warnings.getFirst().toString());
    }

    /** A package name a template declares is listed on one line that cannot drive the terminal (#3163). */
    @Test
    void aPackageNameIsListedOnOneSafeLine() {
        var incus = mock(IncusClient.class, call ->
                call.getMethod().getReturnType() == IncusClient.ExecResult.class ? OK : null);
        var imageDef = new ImageDef();
        imageDef.setPackages(List.of("foo\u001b]0;pwned\u0007\nbar"));

        var recorded = RecordingOutput.during(() -> {
            try {
                GuestProvisioning.installAllPackages(GuestFlushes.KEPT, Container.forBuildSteps(incus, "test"), imageDef,
                        List.of(), List.of(), Map.of());
            } catch (RuntimeException ignored) {
                // Only the list is under test: what the mocked dnf answers does not matter
            }
        });

        assertEquals(List.of("foo ]0;pwned  bar"), recorded.events(RecordingOutput.Kind.LIST).getFirst().details());
    }

    /** Masking services is work the build did, so a live step that ends in its ✓ (#1791). */
    @Test
    void maskingServicesIsALiveStep() {
        var incus = mock(IncusClient.class, call ->
                call.getMethod().getReturnType() == IncusClient.ExecResult.class ? OK : null);
        var imageDef = new ImageDef();
        imageDef.setMaskServices(List.of("dnf-makecache.timer"));

        var recorded = RecordingOutput.during(() -> GuestProvisioning.maskServices(Container.forBuildSteps(incus, "test"), imageDef));

        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.STEP_START, "Masking unnecessary services"),
                new RecordingOutput.Event(RecordingOutput.Kind.STEP_DONE, null)), recorded.events());
    }

    @Test
    void removePackagesAndMaskServicesShellQuoteArguments() {
        var incus = mock(IncusClient.class, call ->
                call.getMethod().getReturnType() == IncusClient.ExecResult.class ? OK : null);
        var imageDef = new ImageDef();
        imageDef.setRemovePackages(List.of("nano", "foo;touch /pwn"));
        imageDef.setMaskServices(List.of("dnf-makecache.timer", "bad$(id).service"));

        RecordingOutput.during(() -> {
            GuestProvisioning.removePackages(Container.forBuildSteps(incus, "test"), imageDef);
            GuestProvisioning.maskServices(Container.forBuildSteps(incus, "test"), imageDef);
        });

        org.mockito.Mockito.verify(incus).shellExec(eq("test"), eq("sh"), eq("-c"),
                eq("dnf remove -y --setopt=clean_requirements_on_remove=True -- 'nano' 'foo;touch' '/pwn' 2>/dev/null; true"));
        org.mockito.Mockito.verify(incus).shellExec(eq("test"), eq("sh"), eq("-c"),
                eq("systemctl mask -- 'dnf-makecache.timer' 'bad$(id).service' 2>/dev/null; true"));
    }

    /** One empty name makes systemctl mask nothing at all, and its message goes to /dev/null. */
    @Test
    void blankNamesAreLeftOutOfRemovalsAndMasks() {
        var incus = mock(IncusClient.class, call ->
                call.getMethod().getReturnType() == IncusClient.ExecResult.class ? OK : null);
        var some = new ImageDef();
        some.setRemovePackages(List.of("", "nano"));
        some.setMaskServices(List.of("tmp.mount", " "));
        var none = new ImageDef();
        none.setRemovePackages(List.of(""));
        none.setMaskServices(List.of(" "));

        var recorded = RecordingOutput.during(() -> {
            for (var imageDef : List.of(some, none)) {
                GuestProvisioning.removePackages(Container.forBuildSteps(incus, "test"), imageDef);
                GuestProvisioning.maskServices(Container.forBuildSteps(incus, "test"), imageDef);
            }
        });

        org.mockito.Mockito.verify(incus).shellExec(eq("test"), eq("sh"), eq("-c"),
                eq("dnf remove -y --setopt=clean_requirements_on_remove=True -- 'nano' 2>/dev/null; true"));
        org.mockito.Mockito.verify(incus).shellExec(eq("test"), eq("sh"), eq("-c"),
                eq("systemctl mask -- 'tmp.mount' 2>/dev/null; true"));
        assertEquals(2, recorded.events(RecordingOutput.Kind.STEP_START).size(),
                "a list of blank names alone is no step");
    }

    /** Quoted as one word, "a b" names no package or unit, and the tools' complaint is not shown. */
    @Test
    void anItemHoldingSeveralNamesStillMeansEachOfThem() {
        var incus = mock(IncusClient.class, call ->
                call.getMethod().getReturnType() == IncusClient.ExecResult.class ? OK : null);
        var imageDef = new ImageDef();
        imageDef.setRemovePackages(List.of("nano vim-minimal"));
        imageDef.setMaskServices(List.of(" tmp.mount  dnf-makecache.timer "));

        RecordingOutput.during(() -> {
            GuestProvisioning.removePackages(Container.forBuildSteps(incus, "test"), imageDef);
            GuestProvisioning.maskServices(Container.forBuildSteps(incus, "test"), imageDef);
        });

        org.mockito.Mockito.verify(incus).shellExec(eq("test"), eq("sh"), eq("-c"),
                eq("dnf remove -y --setopt=clean_requirements_on_remove=True -- 'nano' 'vim-minimal' 2>/dev/null; true"));
        org.mockito.Mockito.verify(incus).shellExec(eq("test"), eq("sh"), eq("-c"),
                eq("systemctl mask -- 'tmp.mount' 'dnf-makecache.timer' 2>/dev/null; true"));
    }

    /**
     * A login lookup that fails leaves the {github.login} remote's URL unfilled and warns: the remote is
     * optional, and a lookup the build does not need for its identity never fails it (#343, #2396).
     */
    @Test
    void aLoginLookupThatFailsWarnsAndBuildsOn() {
        var incus = mock(IncusClient.class, call ->
                call.getMethod().getReturnType() == IncusClient.ExecResult.class ? OK : null);
        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://git.example.com/example-org/example-repo.git");
        repo.setPath("~/quarkus");
        repo.setRemotes(Map.of("origin", "https://git.example.com/{github.login}/example-repo.git"));
        var imageDef = new ImageDef();
        imageDef.setName("tpl-quarkus");
        imageDef.setRepos(List.of(repo));
        var gh = new dev.incusspawn.tool.GhSetup() {
            @Override
            public String githubLogin(Container c, dev.incusspawn.config.SpawnConfig config, String accountName) {
                throw new dev.incusspawn.incus.IncusException("Could not ask GitHub for the account's login (HTTP 503)");
            }
        };

        var recorded = RecordingOutput.during(() -> GuestProvisioning.setLoginRemotes(Container.forBuildSteps(incus, "test"),
                imageDef, Map.of(), List.of(new BuildTools.ResolvedTool("gh", gh, Map.of()))));

        var warnings = recorded.events(RecordingOutput.Kind.WARN);
        assertEquals(1, warnings.size(), recorded.events().toString());
        assertTrue(warnings.getFirst().msg().endsWith("remote 'origin' in /home/agentuser/quarkus"), warnings.getFirst().msg());
        assertTrue(warnings.getFirst().details().getFirst().contains("HTTP 503"), warnings.getFirst().details().toString());
        org.mockito.Mockito.verify(incus).execInContainer(eq("test"), eq("agentuser"),
                org.mockito.ArgumentMatchers.contains("login=''"));
    }

    /** A fill that fails, as in a recorded clone that is no longer a work tree, is a warning, not a failed build. */
    @Test
    void aFillThatFailsWarnsAndBuildsOn() {
        var incus = mock(IncusClient.class, call ->
                call.getMethod().getReturnType() == IncusClient.ExecResult.class ? OK : null);
        when(incus.execInContainer(eq("test"), eq("agentuser"), org.mockito.ArgumentMatchers.contains("login=")))
                .thenReturn(new IncusClient.ExecResult(1, "", "fatal: not a git repository"));
        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://git.example.com/example-org/example-repo.git");
        repo.setPath("~/quarkus");
        repo.setRemotes(Map.of("origin", "https://git.example.com/{github.login}/example-repo.git"));
        var imageDef = new ImageDef();
        imageDef.setName("tpl-quarkus");
        imageDef.setRepos(List.of(repo));

        var recorded = RecordingOutput.during(() -> GuestProvisioning.setLoginRemotes(Container.forBuildSteps(incus, "test"),
                imageDef, Map.of(), List.of()));

        var warnings = recorded.events(RecordingOutput.Kind.WARN);
        assertEquals(1, warnings.size(), recorded.events().toString());
        assertEquals("Could not set the remotes whose URL names the GitHub account's login", warnings.getFirst().msg());
    }

    /** No DNF cache to mount is a warning naming why; none when there is no reason. */
    @Test
    void anUnmountableDnfCacheIsAWarning() {
        var recorded = RecordingOutput.during(() -> {
            GuestProvisioning.warnDnfCacheUnavailable("no pool");
            GuestProvisioning.warnDnfCacheUnavailable(null);
        });
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.WARN,
                "Could not mount the DNF cache, so builds are slower.", List.of("no pool"))), recorded.events());
    }

    /**
     * An ID mapping clash names the other instance on the cache and how to free it, before Incus's
     * words, without calling it a leftover: it can be another template's build still running.
     */
    @Test
    void anIdMappingClashNamesTheInstanceHoldingTheDnfCache() {
        var reason = "Failed to start device \"dnf-cache\": Idmaps of container \"tpl-firefox-rebuilding\""
                + " and storage volume \"dnf-cache\" are not identical";
        var recorded = RecordingOutput.during(() -> GuestProvisioning.warnDnfCacheUnavailable(reason));
        var details = recorded.events().getFirst().details();
        var text = String.join(" ", details);
        assertTrue(details.getFirst().startsWith("The instance tpl-firefox-rebuilding also uses the cache"), details.toString());
        assertTrue(text.contains("If it is a failed build you no longer need, this frees the cache:"), text);
        assertTrue(details.contains("isx destroy tpl-firefox-rebuilding"), details.toString());
        assertFalse(text.contains("still holds"), text);
        assertTrue(text.contains("are not identical"), text);
    }
}
