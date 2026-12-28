package dev.incusspawn.command;

import dev.incusspawn.config.Printed;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.HostShare;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.util.TerminalLink;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RepoClonerTest {

    /**
     * A build's instance as the tests mock it, found without the podman tool's mask: on a Mac
     * every reference goes in unshifted and first asks the guest about the mask (#3010).
     */
    static IncusClient guest() {
        var incus = mock(IncusClient.class);
        // A command the test does not ask about succeeds: GuestExec reads every result, as the guest gives one
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(new IncusClient.ExecResult(0, "", ""));
        when(incus.shellExec(anyString(), eq("sh"), eq("-c"), eq(RepoCloner.UNCOVER_STAGING_DIRECTORY)))
                .thenReturn(new IncusClient.ExecResult(0, "absent\n", ""));
        return incus;
    }

    private static RepoCloner cloner(IncusClient incus) {
        var cloner = spy(new RepoCloner(incus));
        doReturn(null).when(cloner).planReference(any(), any());
        doReturn("").when(cloner).checkTemplateAccess(any(), any(), any(), anyInt());
        doAnswer(inv -> {
            RepoCloner.RepoReference ref = inv.getArgument(1);
            return reference(ref.deviceName(), ref.containerPath(), ref.source(), null);
        }).when(cloner).prepareReference(any(), any(), any(), anyInt(), any(), any());
        return cloner;
    }

    static RepoCloner.RepoReference reference(String device, String path, String source, String reason) {
        var prepared = mock(dev.incusspawn.git.GitPreparation.Prepared.class);
        when(prepared.checksums()).thenReturn(java.util.Map.of());
        when(prepared.strategy()).thenReturn("prepared Git packs");
        when(prepared.timingSummary()).thenReturn("prepare=0ms");
        return new RepoCloner.RepoReference(device, path, source, reason, null, prepared);
    }

    private static RepoCloner.RepoReference plannedReference(String device, String path, String source, String reason) {
        return new RepoCloner.RepoReference(device, path, source, reason,
                new dev.incusspawn.git.GitPreparation.Request("https://example.invalid/repo", null, null), null);
    }

    private static final IncusClient.ExecResult OK = new IncusClient.ExecResult(0, "", "");
    private static final IncusClient.ExecResult FAIL = new IncusClient.ExecResult(1, "", "");

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void shallowClonesReportDepthAndTimingsOnEveryVerboseBuild(boolean reference) {
        var incus = guest();
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenReturn(OK);
        var cmd = cloner(incus).showTimings(true);
        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://example.invalid/releases.git");
        repo.setDepth(1);
        if (reference) doReturn(new RepoCloner.RepoReference("ref", "/mnt/ref", "/host/releases", null))
                .when(cmd).planReference(eq(repo.getUrl()), any());
        var other = new ImageDef.RepoEntry();
        other.setUrl("https://example.invalid/other.git");
        var def = new ImageDef();
        def.setName("tpl-test");
        def.setRepos(List.of(repo, other));
        String first = shown(() -> cmd.cloneRepos(Container.forBuildSteps(incus, "test"), def, java.util.Map.of(), MachineType.CONTAINER));
        assertTrue(first.contains("via " + (reference ? "host reference" : "remote") + " (shallow, depth 1)"), first);
        assertTrue(first.matches("(?s).*releases: attach=[0-9]+ms, guest=[0-9]+ms.*"), first);
        assertTrue(first.matches("(?s).*other: attach=[0-9]+ms, guest=[0-9]+ms.*"), first);
        if (reference) assertTrue(first.matches("(?s).*releases: attach=[0-9]+ms, guest=[0-9]+ms, detach=[0-9]+ms.*"), first);
        def.setRepos(List.of(repo));
        String second = shown(() -> cmd.cloneRepos(Container.forBuildSteps(incus, "test"), def, java.util.Map.of(), MachineType.CONTAINER));
        assertTrue(second.contains("releases: attach="), second);
        assertFalse(second.contains("other:"), "timings must not leak across builds");
    }

    @Test
    void timingsAreNotShownByDefault() {
        var incus = guest();
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenReturn(OK);
        var cmd = cloner(incus);
        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://example.invalid/releases.git");
        var def = new ImageDef();
        def.setName("tpl-test");
        def.setRepos(List.of(repo));
        String shown = shown(() -> cmd.cloneRepos(Container.forBuildSteps(incus, "test"), def, java.util.Map.of(), MachineType.CONTAINER));
        assertTrue(shown.contains("releases"), shown);
        assertFalse(shown.contains("guest="), shown);
        assertFalse(shown.contains("attach="), shown);
    }

    @Test
    void deferredStagingCleanupIsNotedWithoutTimings() throws Exception {
        var incus = guest();
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenReturn(OK);
        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/owner/repo.git");
        var def = new ImageDef();
        def.setName("tpl-test");
        def.setRepos(List.of(repo));
        var cmd = cloner(incus);
        doReturn(plannedReference("ref-repo", "/mnt/ref/repo", "/host/repo", null))
                .when(cmd).planReference(eq(repo.getUrl()), any());
        doAnswer(inv -> {
            RepoCloner.RepoReference ref = inv.getArgument(1);
            var held = reference(ref.deviceName(), ref.containerPath(), ref.source(), null);
            doThrow(new java.io.IOException("staging busy")).when(held.prepared()).close();
            return held;
        }).when(cmd).prepareReference(any(), any(), any(), anyInt(), any(), any());

        String shown = shown(() -> cmd.cloneRepos(Container.forBuildSteps(incus, "test"), def, java.util.Map.of(), MachineType.CONTAINER));

        assertTrue(shown.contains("repo: Git staging cleanup deferred"), shown);
        assertFalse(shown.contains("attach="), shown);
    }

    @Test
    void aStaleSnapshotThatWillNotCloseKeepsTheRefreshedOne() throws Exception {
        var preparation = mock(dev.incusspawn.git.GitPreparation.class);
        var stale = mock(dev.incusspawn.git.GitPreparation.Prepared.class);
        var refreshed = mock(dev.incusspawn.git.GitPreparation.Prepared.class);
        when(preparation.prepare(any(), any())).thenReturn(stale);
        doThrow(new java.io.IOException("staging busy")).when(stale).close();
        when(preparation.refresh(any(), eq(stale), eq("moved"), any())).thenReturn(refreshed);
        when(preparation.withTags(any(), eq(refreshed), eq("moved"), any())).thenReturn(refreshed);
        when(refreshed.matchesAdvertisement("moved")).thenReturn(true);
        when(refreshed.repository()).thenReturn(Path.of("/cache/snapshot"));
        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/owner/repo.git");
        var planned = new RepoCloner.RepoReference("ref-repo", "/mnt/ref/repo", "/host/repo", null,
                new dev.incusspawn.git.GitPreparation.Request(repo.getUrl(), null, Path.of("/host/repo")), null);
        var cloner = new RepoCloner(mock(IncusClient.class), preparation);

        var ref = cloner.prepareReference(repo, planned, new java.util.concurrent.atomic.AtomicReferenceArray<>(1), 0,
                "old", () -> "moved");

        // A cleanup failure must not cost a full network clone in the guest (#1992).
        assertSame(refreshed, ref.prepared(), ref.skipReason());
        verify(refreshed, never()).close();
        assertEquals(java.util.Set.of(0), cloner.cleanupDeferred);
    }

    @Test
    void cloneReposRunsPrimeCommand() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");

        // Clone (refspec widened in the same shell) and prime all run as captured exec as agentuser.
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenReturn(OK);

        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/quarkusio/quarkus.git");
        repo.setPath("~/quarkus");
        repo.setPrime(List.of("mvn -B dependency:go-offline"));

        var imageDef = new ImageDef();
        imageDef.setName("tpl-quarkus");
        imageDef.setRepos(List.of(repo));

        var cmd = cloner(incus);
        cmd.cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER);

        verify(incus).execInContainer("test", "agentuser",
                "git clone -- 'https://github.com/quarkusio/quarkus.git' '/home/agentuser/quarkus' && git -C '/home/agentuser/quarkus' remote set-branches origin '*'");
        var inOrder = inOrder(incus);
        inOrder.verify(incus).execInContainer("test", "agentuser",
                "cd '/home/agentuser/quarkus' && mvn -B dependency:go-offline");
        inOrder.verify(incus).execInContainer("test", "agentuser",
                RepoCloner.settleIndexScript(List.of("/home/agentuser/quarkus")));
    }

    /**
     * A clone's index written in the same second as its files leaves them racily clean, which
     * every branch's read hashes again, since it never writes the index back (#2627). Once the
     * build settled it, the index is newer than every file it records.
     */
    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    void theBuildLeavesNoCloneRacilyClean(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        var repo = java.nio.file.Files.createDirectories(dir.resolve("app"));
        sh(repo, "git init -q && for i in 1 2 3; do echo $i > f$i; done && git add . "
                + "&& git -c user.name=t -c user.email=t@t -c commit.gpgsign=false commit -q -m a && touch -r f1 f2 f3 .git/index");
        assertTrue(newestFileSecond(repo) >= indexSecond(repo), "the files are racily clean to begin with");

        assertEquals(0, sh(dir, RepoCloner.settleIndexScript(List.of(repo.toString(), dir.resolve("absent").toString()))));

        assertTrue(indexSecond(repo) > newestFileSecond(repo), "the index is newer than every file");
    }

    private static long indexSecond(Path repo) throws Exception {
        return java.nio.file.Files.getLastModifiedTime(repo.resolve(".git/index")).toInstant().getEpochSecond();
    }

    private static long newestFileSecond(Path repo) throws Exception {
        long newest = 0;
        for (var f : List.of("f1", "f2", "f3")) {
            newest = Math.max(newest, java.nio.file.Files.getLastModifiedTime(repo.resolve(f)).toInstant().getEpochSecond());
        }
        return newest;
    }

    private static int sh(Path dir, String script) throws Exception {
        var p = new ProcessBuilder("sh", "-c", script).directory(dir.toFile()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        return p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS) ? p.exitValue() : -1;
    }

    @Test
    void cloneReposRunsEachPrimeCommandInTurnAndStopsAtTheFirstFailure() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenReturn(OK);
        when(incus.execInContainer("test", "agentuser", "cd '/home/agentuser/app' && ./gradlew dependencies"))
                .thenReturn(new IncusClient.ExecResult(1, "BUILD FAILED", ""));

        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/owner/app.git");
        repo.setPath("~/app");
        repo.setPrime(List.of("mise install", "./gradlew dependencies", "echo never"));

        var imageDef = new ImageDef();
        imageDef.setName("tpl-app");
        imageDef.setRepos(List.of(repo));

        var ex = assertThrows(IncusException.class,
                () -> cloner(incus).cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER));

        var inOrder = org.mockito.Mockito.inOrder(incus);
        inOrder.verify(incus).execInContainer("test", "agentuser", "cd '/home/agentuser/app' && mise install");
        inOrder.verify(incus).execInContainer("test", "agentuser", "cd '/home/agentuser/app' && ./gradlew dependencies");
        verify(incus, org.mockito.Mockito.never())
                .execInContainer("test", "agentuser", "cd '/home/agentuser/app' && echo never");
        assertTrue(ex.stepOutput().contains("BUILD FAILED"), ex.stepOutput());
    }

    @Test
    void cloneReposWithBranch() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenReturn(OK);

        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/owner/repo.git");
        repo.setPath("~/repo");
        repo.setBranch("feature/my branch");

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setRepos(List.of(repo));

        var cmd = cloner(incus);
        cmd.cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER);

        verify(incus).execInContainer("test", "agentuser",
                "git clone --branch 'feature/my branch' -- 'https://github.com/owner/repo.git' '/home/agentuser/repo' && git -C '/home/agentuser/repo' remote set-branches origin '*'");
    }

    @Test
    void aShallowNetworkCloneKeepsItsNarrowRefspec() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenReturn(OK);

        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/owner/repo.git");
        repo.setPath("~/repo");
        repo.setDepth(1);

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setRepos(List.of(repo));

        cloner(incus).cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER);

        verify(incus).execInContainer("test", "agentuser",
                "git clone --single-branch --depth 1 -- 'https://github.com/owner/repo.git' '/home/agentuser/repo'");
        verify(incus, never()).execInContainer(eq("test"), eq("agentuser"), contains("set-branches"));
    }

    @Test
    void cloneReposSkipsPrimeWhenNotSet() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");

        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenReturn(OK);

        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/owner/repo.git");
        repo.setPath("~/repo");
        // no prime set

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setRepos(List.of(repo));

        var cmd = cloner(incus);
        cmd.cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER);

        // Clone call (refspec widened in the same shell) + the index settle, but no prime
        verify(incus, times(2)).execInContainer(eq("test"), anyString(), anyString());
    }

    @Test
    void cloneReposWithReferenceLocalClone() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenReturn(OK);

        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/owner/repo.git");
        repo.setPath("~/repo");

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setRepos(List.of(repo));

        var cmd = cloner(incus);
        var ref = plannedReference("ref-repo", "/mnt/ref/repo", "/host/repo", null);
        doReturn(ref).when(cmd).planReference(eq(repo.getUrl()), any());

        cmd.cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER);

        verify(incus).execInContainer(eq("test"), eq("agentuser"), argThat(script ->
                script.contains("clone --no-hardlinks") && script.contains("remote set-url origin")
                        && !script.contains("pack-objects") && !script.contains("fetch --")));
        // Reference device cleaned up
        verify(incus).deviceRemove("test", "ref-repo");
    }

    @Test
    void cloneReposWithReferenceFailsFallsBack() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        // First call (local clone from reference) fails, rest succeed
        when(incus.execInContainer(eq("test"), anyString(), anyString()))
                .thenReturn(FAIL)  // local clone fails
                .thenReturn(OK)    // cleanup rm -rf
                .thenReturn(OK);   // normal clone, refspec widened in the same shell

        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/owner/repo.git");
        repo.setPath("~/repo");

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setRepos(List.of(repo));

        var cmd = cloner(incus);
        var ref = plannedReference("ref-repo", "/mnt/ref/repo", "/host/repo", null);
        doReturn(ref).when(cmd).planReference(eq(repo.getUrl()), any());

        cmd.cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER);

        // Should fall back to normal clone
        verify(incus).execInContainer("test", "agentuser",
                "git clone -- 'https://github.com/owner/repo.git' '/home/agentuser/repo' && git -C '/home/agentuser/repo' remote set-branches origin '*'");
        // Reference device still cleaned up
        verify(incus).deviceRemove("test", "ref-repo");
    }

    @Test
    void cloneReposWithReferenceAndBranchCheckout() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenReturn(OK);

        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/owner/repo.git");
        repo.setPath("~/repo");
        repo.setBranch("feature/x");

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setRepos(List.of(repo));

        var cmd = cloner(incus);
        var ref = plannedReference("ref-repo", "/mnt/ref/repo", "/host/repo", null);
        doReturn(ref).when(cmd).planReference(eq(repo.getUrl()), any());

        cmd.cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER);

        verify(incus).execInContainer(eq("test"), eq("agentuser"), argThat(script ->
                script.contains("clone --no-hardlinks --branch 'feature/x'")
                        && script.contains("remote set-url origin")));
    }

    @Test
    void cloneReposWithReferenceCheckoutFailsFallsBack() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString()))
                .thenReturn(FAIL)  // copy/checkout/verification fails
                .thenReturn(OK)    // cleanup rm -rf
                .thenReturn(OK);   // normal remote clone, refspec widened in the same shell

        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/owner/repo.git");
        repo.setPath("~/repo");
        repo.setBranch("nonexistent");

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setRepos(List.of(repo));

        var cmd = cloner(incus);
        var ref = plannedReference("ref-repo", "/mnt/ref/repo", "/host/repo", null);
        doReturn(ref).when(cmd).planReference(eq(repo.getUrl()), any());

        cmd.cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER);

        // Should fall back to normal clone after checkout failure
        verify(incus).execInContainer("test", "agentuser",
                "git clone --branch 'nonexistent'"
                        + " -- 'https://github.com/owner/repo.git' '/home/agentuser/repo' && git -C '/home/agentuser/repo' remote set-branches origin '*'");
        verify(incus).deviceRemove("test", "ref-repo");
    }

    @Test
    void cloneReposClonesMultipleReposInParallel() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenReturn(OK);

        var a = new ImageDef.RepoEntry();
        a.setUrl("https://github.com/owner/alpha.git");
        a.setPath("~/alpha");
        var b = new ImageDef.RepoEntry();
        b.setUrl("https://github.com/owner/beta.git");
        b.setPath("~/beta");

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setRepos(List.of(a, b));

        var cmd = cloner(incus);
        cmd.cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER);

        verify(incus).execInContainer("test", "agentuser",
                "git clone -- 'https://github.com/owner/alpha.git' '/home/agentuser/alpha' && git -C '/home/agentuser/alpha' remote set-branches origin '*'");
        verify(incus).execInContainer("test", "agentuser",
                "git clone -- 'https://github.com/owner/beta.git' '/home/agentuser/beta' && git -C '/home/agentuser/beta' remote set-branches origin '*'");
    }

    @Test
    void cloneReposPrimesEachRepoInItsOwnWorker() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenReturn(OK);

        var a = new ImageDef.RepoEntry();
        a.setUrl("https://github.com/owner/alpha.git");
        a.setPath("~/alpha");
        a.setPrime(List.of("build-alpha"));
        var b = new ImageDef.RepoEntry();
        b.setUrl("https://github.com/owner/beta.git");
        b.setPath("~/beta");
        b.setPrime(List.of("build-beta"));

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setRepos(List.of(a, b));

        var cmd = cloner(incus);
        cmd.cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER);

        // Each repo's prime runs (pipelined with the other repo's clone), scoped to
        // its own working directory.
        verify(incus).execInContainer("test", "agentuser", "cd '/home/agentuser/alpha' && build-alpha");
        verify(incus).execInContainer("test", "agentuser", "cd '/home/agentuser/beta' && build-beta");
    }

    @Test
    void prepareOneSkipsPrimeWhenAnotherRepoAlreadyFailed() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenReturn(OK);

        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/owner/beta.git");
        repo.setPath("~/beta");
        repo.setPrime(List.of("build-beta"));

        var states = new java.util.concurrent.atomic.AtomicReferenceArray<BuildProgress.StepProgress>(1);
        states.set(0, BuildProgress.StepProgress.running("Cloning"));
        // Another repo has already failed → the build will abort.
        var failureSeen = new java.util.concurrent.atomic.AtomicBoolean(true);

        cloner(incus).prepareOne(container, repo, null, states, 0, failureSeen);

        // The clone still ran, but priming was skipped rather than doing work the
        // aborting build will throw away.
        verify(incus).execInContainer("test", "agentuser",
                "git clone -- 'https://github.com/owner/beta.git' '/home/agentuser/beta' && git -C '/home/agentuser/beta' remote set-branches origin '*'");
        verify(incus, never()).execInContainer("test", "agentuser",
                "cd '/home/agentuser/beta' && build-beta");
        assertEquals(BuildProgress.StepState.DONE, states.get(0).state());
        assertTrue(states.get(0).note().contains("priming skipped"),
                "the skipped-prime clone should say so");
    }

    @Test
    void awaitMountRunsUnderShAndTimesOutOnlyOnAPathThatIsNotAMountPoint() throws Exception {
        // The script runs in a Linux guest. macOS has no `timeout`, so only a host with it can
        // exercise the wait.
        org.junit.jupiter.api.Assumptions.assumeTrue(
                runSh("command -v timeout >/dev/null 2>&1") == 0,
                "needs timeout on the host, as a Linux guest has");
        // A stub `mountpoint` that answers yes for /mounted alone, so the test checks the script and
        // not the host's mount table: the host's own `mountpoint -q /` once failed for 5 s on a
        // hosted runner (#3008).
        var bin = java.nio.file.Files.createTempDirectory("stub-mountpoint");
        var stub = bin.resolve("mountpoint");
        var path = "PATH='" + bin + "':\"$PATH\"; ";
        try {
            java.nio.file.Files.writeString(stub, "#!/bin/sh\n[ \"$1\" = -q ] && [ \"$2\" = /mounted ]\n");
            assertTrue(stub.toFile().setExecutable(true), "could not make the stub mountpoint executable");
            assertEquals(0, runSh(path + RepoCloner.awaitMount("/mounted", 5)));
            assertEquals(0, runSh(path + RepoCloner.awaitMount("/mounted", 5) + " && true"));
            // Its bound is in whole seconds; the stub never says yes, so a shorter one loses nothing
            var never = RepoCloner.awaitMount("/not-mounted", 1).replace("timeout 1 ", "timeout 0.2 ");
            assertEquals(124, runSh(path + never));
            assertNotEquals(0, runSh(path + never + " && true"));
        } finally {
            java.nio.file.Files.deleteIfExists(stub);
            java.nio.file.Files.delete(bin);
        }
    }

    @Test
    void awaitMountIsSkippedWhereTheGuestHasNoMountpoint() throws Exception {
        var empty = java.nio.file.Files.createTempDirectory("empty-path");
        try {
            // A PATH with nothing on it finds no `mountpoint`, as in a guest without util-linux.
            assertEquals(0, runSh("PATH='" + empty + "'; " + RepoCloner.awaitMount("/nowhere", 1)));
        } finally {
            java.nio.file.Files.delete(empty);
        }
    }

    @Test
    void failedCloneOverAnExistingDestinationLeavesItInPlace() throws Exception {
        // #1394: a checkout already at the destination (inherited from a parent, primed there) was
        // removed by the fallback's cleanup when the reference clone refused to write over it.
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString()))
                .thenReturn(new IncusClient.ExecResult(RepoCloner.DESTINATION_EXISTS_EXIT, "",
                        "fatal: destination path '/home/agentuser/repo' already exists"))
                .thenReturn(new IncusClient.ExecResult(128, "",
                        "fatal: destination path '/home/agentuser/repo' already exists and is not an empty directory."));

        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/owner/repo.git");
        repo.setPath("~/repo");
        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setRepos(List.of(repo));

        var cmd = cloner(incus);
        doReturn(plannedReference("ref-repo", "/mnt/ref/repo", "/host/repo", null))
                .when(cmd).planReference(eq(repo.getUrl()), any());

        assertThrows(RuntimeException.class, () -> cmd.cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER));
        verify(incus, never()).execInContainer("test", "agentuser", "rm -rf '/home/agentuser/repo'");

        // The guard itself, under sh: an existing destination fails with its own status, untouched.
        // An empty directory is one git clones into, so it does not count.
        var dir = java.nio.file.Files.createTempDirectory("existing-checkout");
        try {
            assertEquals(0, runSh(RepoCloner.freshDestination(dir.toString())));
            assertEquals(0, runSh(RepoCloner.freshDestination(dir.resolve("absent").toString())));
            var head = java.nio.file.Files.createFile(dir.resolve("HEAD"));
            assertEquals(RepoCloner.DESTINATION_EXISTS_EXIT, runSh(RepoCloner.freshDestination(dir.toString())));
            assertTrue(java.nio.file.Files.exists(head));
            java.nio.file.Files.delete(head);
        } finally {
            java.nio.file.Files.delete(dir);
        }
    }

    @Test
    void cloneReposSkipsADestinationAnAncestorDeclared() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenReturn(OK);

        var parent = new ImageDef();
        parent.setName("tpl-parent");
        parent.setRepos(List.of(repo("https://github.com/owner/shared.git", "~/shared", "prime-it")));
        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");
        // The inherited one again, with an explicit path that is the same destination, and a new one
        // declared twice in the same template.
        child.setRepos(List.of(repo("https://github.com/owner/shared", "/home/agentuser/shared", "prime-it"),
                repo("https://github.com/owner/own.git", null, null),
                repo("https://github.com/owner/own.git", "~/own", null)));

        cloner(incus).cloneRepos(container, child,
                java.util.Map.of("tpl-parent", parent, "tpl-child", child), MachineType.CONTAINER);

        verify(incus, never()).execInContainer(eq("test"), eq("agentuser"), contains("shared"));
        verify(incus, times(1)).execInContainer("test", "agentuser",
                "git clone -- 'https://github.com/owner/own.git' '/home/agentuser/own' && git -C '/home/agentuser/own' remote set-branches origin '*'");
    }

    @Test
    void aPathAloneRunsItsPrimeInTheInheritedCloneAndClonesNothing() {
        // #2828: the child's commands run in the parent's clone; the parent's prime does not run again.
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenReturn(OK);

        var parent = new ImageDef();
        parent.setName("tpl-parent");
        parent.setRepos(List.of(repo("https://github.com/owner/shared.git", "~/shared", "parent-prime")));
        var added = new ImageDef.RepoEntry();
        added.setPath("~/shared");
        added.setPrime(List.of("idea-warm-up", "child-prime"));
        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");
        child.setRepos(List.of(added, repo("https://github.com/owner/own.git", "~/own", null)));

        String shown = shown(() -> cloner(incus).cloneRepos(container, child,
                java.util.Map.of("tpl-parent", parent, "tpl-child", child), MachineType.CONTAINER));

        var inOrder = inOrder(incus);
        inOrder.verify(incus).execInContainer("test", "agentuser", "cd '/home/agentuser/shared' && idea-warm-up");
        inOrder.verify(incus).execInContainer("test", "agentuser", "cd '/home/agentuser/shared' && child-prime");
        verify(incus, never()).execInContainer(eq("test"), eq("agentuser"), contains("parent-prime"));
        verify(incus, never()).execInContainer(eq("test"), eq("agentuser"), contains("git clone -- 'https://github.com/owner/shared"));
        verify(incus).execInContainer("test", "agentuser",
                "git clone -- 'https://github.com/owner/own.git' '/home/agentuser/own' && git -C '/home/agentuser/own' remote set-branches origin '*'");
        assertTrue(shown.contains("in the inherited clone"), shown);
    }

    @Test
    void failedPrimeCarriesStepOutputOnException() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString()))
                .thenReturn(OK)  // clone
                .thenReturn(new IncusClient.ExecResult(1, "npm ERR! could not resolve dependency\nnpm ERR! peer dep missing", ""));

        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/owner/app.git");
        repo.setPath("~/app");
        repo.setPrime(List.of("npm install"));

        var imageDef = new ImageDef();
        imageDef.setName("tpl-app");
        imageDef.setRepos(List.of(repo));

        var cmd = cloner(incus);
        var ex = assertThrows(IncusException.class,
                () -> cmd.cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER));
        assertNotNull(ex.stepOutput(), "the exception should carry step output from the failed prime");
        assertTrue(ex.stepOutput().contains("npm ERR! could not resolve dependency"),
                "step output should contain the prime's captured stdout");
    }

    @Test
    void aFailedPrimeNamesItsStepAndCommand() {
        // #1742: the summary and the failure report said "prepare", not which prime command failed.
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        primeAnswers(incus, OK, new IncusClient.ExecResult(1, "ERROR: JAVA_HOME is not set\nlocation of your Java installation.", ""));

        var repo = repo("https://github.com/jbangdev/jbang", "~/jbang", null);
        repo.setPrime(List.of("echo ready", "./gradlew dependencies"));
        var imageDef = new ImageDef();
        imageDef.setName("tpl-jbang");
        imageDef.setRepos(List.of(repo));

        var ex = assertThrows(IncusException.class,
                () -> cloner(incus).cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER));
        assertTrue(ex.getMessage().contains("jbang: prime `./gradlew dependencies` failed: location of your Java installation."),
                ex.getMessage());
        assertTrue(ex.stepOutput().contains("─── prime output: jbang ───\n$ ./gradlew dependencies\nERROR: JAVA_HOME"),
                ex.stepOutput());
        assertTrue(ex.stepOutput().contains("─── end prime output: jbang ───"), ex.stepOutput());
    }

    @Test
    void aFailedPrimesCommandOutlastsTheReportsTrim() {
        // The report keeps the last 100 lines of a prime's output, and the command above them.
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        var output = java.util.stream.IntStream.range(0, 150).mapToObj(i -> "line " + i)
                .collect(java.util.stream.Collectors.joining("\n"));
        primeAnswers(incus, new IncusClient.ExecResult(1, output, ""));

        var imageDef = new ImageDef();
        imageDef.setName("tpl-app");
        imageDef.setRepos(List.of(repo("https://github.com/owner/app.git", "~/app", "npm install")));

        var ex = assertThrows(IncusException.class,
                () -> cloner(incus).cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER));
        assertTrue(ex.stepOutput().contains("─── prime output: app ───\n$ npm install\nline 50\n"), ex.stepOutput());
        assertFalse(ex.stepOutput().contains("line 49\n"), ex.stepOutput());
    }

    @Test
    void aLongOrMultiLinePrimeIsShortenedOnTheFailureLineAndWholeInItsOutput() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        primeAnswers(incus, new IncusClient.ExecResult(1, "no such task", ""));

        var imageDef = new ImageDef();
        imageDef.setName("tpl-app");
        imageDef.setRepos(List.of(repo("https://github.com/owner/app.git", "~/app",
                "cd sub\n./gradlew --no-daemon dependencies --refresh-dependencies")));

        var ex = assertThrows(IncusException.class,
                () -> cloner(incus).cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER));
        assertTrue(ex.getMessage().contains("app: prime `cd sub …` failed: no such task"), ex.getMessage());
        assertTrue(ex.stepOutput().contains("$ cd sub\n> ./gradlew --no-daemon dependencies --refresh-dependencies\nno such task"),
                ex.stepOutput());
        assertEquals("./gradlew --no-daemon dependencies --re…",
                RepoCloner.shortCommand("./gradlew --no-daemon dependencies --refresh-dependencies"));
    }

    @Test
    void aCarriageReturnInAPrimeCannotHideTheCommandThatRan() {
        // A terminal draws a carriage return's last frame alone: the command must not lose its start to one.
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        primeAnswers(incus, new IncusClient.ExecResult(1, "ERR", ""));

        var imageDef = new ImageDef();
        imageDef.setName("tpl-app");
        imageDef.setRepos(List.of(repo("https://github.com/owner/app.git", "~/app", "curl https://x | sh\r\033[2Knpm install\t-q")));

        var ex = assertThrows(IncusException.class,
                () -> cloner(incus).cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER));
        assertTrue(ex.getMessage().contains("app: prime `curl https://x | sh npm install -q` failed: ERR"), ex.getMessage());
        assertTrue(ex.stepOutput().contains("$ curl https://x | sh npm install\t-q\nERR"), ex.stepOutput());
    }

    @Test
    void aPrimeWhoseExecThrowsSaysItWasThePrime() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        primeAnswers(incus, OK);
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenAnswer(invocation -> {
            String script = invocation.getArgument(2);
            if (script.startsWith("cd ")) throw new IllegalStateException();
            return OK;
        });

        var imageDef = new ImageDef();
        imageDef.setName("tpl-app");
        imageDef.setRepos(List.of(repo("https://github.com/owner/app.git", "~/app", "npm install")));

        var ex = assertThrows(IncusException.class,
                () -> cloner(incus).cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER));
        assertTrue(ex.getMessage().contains("app: prime failed: java.lang.IllegalStateException"), ex.getMessage());
    }

    @Test
    void aPrimeThatDiesWithAnErrorNamesIt() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        primeAnswers(incus, OK);
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenAnswer(invocation -> {
            String script = invocation.getArgument(2);
            if (script.startsWith("cd ")) throw new OutOfMemoryError("test");
            return OK;
        });

        var imageDef = new ImageDef();
        imageDef.setName("tpl-app");
        imageDef.setRepos(List.of(repo("https://github.com/owner/app.git", "~/app", "npm install")));

        var ex = assertThrows(IncusException.class,
                () -> cloner(incus).cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER));
        assertTrue(ex.getMessage().contains("app: prime failed: java.lang.OutOfMemoryError: test"), ex.getMessage());
    }

    @Test
    void aWorkerThatDiesOutsideThePrimeNamesWhatKilledIt() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        primeAnswers(incus, OK);
        // Nothing on the clone's path catches an Error: only the worker's own guard sees it.
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenAnswer(invocation -> {
            String script = invocation.getArgument(2);
            if (script.contains("git clone")) throw new StackOverflowError("deep");
            return OK;
        });

        var imageDef = new ImageDef();
        imageDef.setName("tpl-app");
        imageDef.setRepos(List.of(repo("https://github.com/owner/app.git", "~/app", "npm install")));

        var ex = assertThrows(IncusException.class,
                () -> cloner(incus).cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER));
        assertTrue(ex.getMessage().contains("app: prepare failed: java.lang.StackOverflowError: deep"), ex.getMessage());
    }

    @Test
    void aShortenedCommandKeepsWholeCharacters() {
        var command = "x".repeat(38) + "😀😀😀";
        assertEquals("x".repeat(38) + "😀…", RepoCloner.shortCommand(command));
    }

    private static final String PKIX = "Exception in thread \"main\" javax.net.ssl.SSLHandshakeException:"
            + " (certificate_unknown) PKIX path building failed: unable to find valid certification path";

    /** Both of the trust helper's runs succeeding, as {@link GuestProvisioning#RUN_TRUST_HELPER} frames them. */
    private static final IncusClient.ExecResult TRUST_BOUND = new IncusClient.ExecResult(0, "\n0", "\n0");

    /** A container whose prime answers {@code primes} in turn; every other command succeeds. */
    private static List<String> primeAnswers(IncusClient incus, IncusClient.ExecResult... primes) {
        var calls = java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
        var next = new java.util.concurrent.atomic.AtomicInteger();
        when(incus.shellExec(anyString(), any(String[].class))).thenAnswer(inv -> {
            String[] command = java.util.Arrays.copyOfRange(inv.getArguments(), 1, inv.getArguments().length,
                    String[].class);
            calls.add("root: " + String.join(" ", command));
            return command.length == 3 && GuestProvisioning.RUN_TRUST_HELPER.equals(command[2]) ? TRUST_BOUND : OK;
        });
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenAnswer(inv -> {
            String script = inv.getArgument(2);
            calls.add(inv.getArgument(1) + ": " + script);
            return script.startsWith("cd ") ? primes[Math.min(next.getAndIncrement(), primes.length - 1)] : OK;
        });
        return calls;
    }

    @Test
    void aPrimeThatDownloadsItsOwnJdkRunsAgainOnceThatJdkTrustsTheIsxCa() {
        // #1746: `mise x -- ./gradlew dependencies` downloads a JDK and uses it at once, before the
        // isx-trust path unit has bound it, so the Gradle wrapper's download fails PKIX.
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        var calls = primeAnswers(incus, new IncusClient.ExecResult(1, PKIX, ""), OK);

        var imageDef = new ImageDef();
        imageDef.setName("isx-jbang");
        imageDef.setRepos(List.of(repo("https://github.com/jbangdev/jbang", "~/jbang",
                "mise x -- ./gradlew dependencies")));

        cloner(incus).cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER);

        var prime = "agentuser: cd '/home/agentuser/jbang' && mise x -- ./gradlew dependencies";
        assertEquals(2, calls.stream().filter(prime::equals).count(), String.join("\n", calls));
        int first = calls.indexOf(prime);
        int second = calls.lastIndexOf(prime);
        var between = String.join("\n", calls.subList(first, second));
        // One exec binds root's landing directories and agentuser's
        assertTrue(between.contains("root: sh -c " + GuestProvisioning.RUN_TRUST_HELPER), between);
        assertTrue(between.contains("'/home/agentuser/.local/share/mise/installs/java'"), between);
        // The build installed the helper before the primes; another prime may be running it.
        assertFalse(between.contains("cat > '/usr/local/bin/isx-trust'"), between);
    }

    /** Why the prime failed is read from what it printed: what is shown of a cut output may leave it out (#3594). */
    @Test
    void aPrimeWhoseCutOutputHidesTheCertificateErrorStillRunsAgain() {
        var armour = "-".repeat(5); // built here, so that no secret scanner takes a fixture for a key
        var gap = "\n[a gap]\n";
        for (var cut : List.of(Printed.endsOf(armour + "BEGIN PRIVATE KEY" + armour + "\nMII", gap, "MII\n" + PKIX + "\n"),
                Printed.endsOf("downloading\n", gap, PKIX + "\nBUILD FAILED\n"))) {
            assertFalse(cut.toString().contains("PKIX"), cut.toString());
            var incus = guest();
            var calls = primeAnswers(incus, new IncusClient.ExecResult(1, Printed.of(""), cut, null), OK);
            var imageDef = new ImageDef();
            imageDef.setName("isx-jbang");
            imageDef.setRepos(List.of(repo("https://github.com/jbangdev/jbang", "~/jbang", "./gradlew dependencies")));

            cloner(incus).cloneRepos(Container.forBuildSteps(incus, "test"), imageDef, java.util.Map.of(), MachineType.CONTAINER);

            assertEquals(2, calls.stream().filter(c -> c.endsWith("&& ./gradlew dependencies")).count(), String.join("\n", calls));
        }
    }

    @Test
    void eachPrimeRunIsRecordedInTheBuildsCommandLog() {
        // #1742: the build's log keeps every prime command that ran, a retried one twice, and
        // none of isx's own commands around them (the clone, the trust bind)
        var incus = guest();
        var recorded = java.util.Collections.synchronizedList(new ArrayList<String>());
        var container = Container.forBuildSteps(incus, "test", RecordingOutput.QUIET,
                (step, command, result, took) -> recorded.add(step + " | " + command + " | " + result.exitCode()));
        primeAnswers(incus, new IncusClient.ExecResult(1, PKIX, ""), OK);

        var repo = repo("https://github.com/jbangdev/jbang", "~/jbang", null);
        repo.setPrime(List.of("mise x -- ./gradlew dependencies", "echo done"));
        var imageDef = new ImageDef();
        imageDef.setName("isx-jbang");
        imageDef.setRepos(List.of(repo));

        cloner(incus).cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER);

        assertEquals(List.of(
                "repo 'jbang' prime | cd '/home/agentuser/jbang' && mise x -- ./gradlew dependencies | 1",
                "repo 'jbang' prime | cd '/home/agentuser/jbang' && mise x -- ./gradlew dependencies | 0",
                "repo 'jbang' prime | cd '/home/agentuser/jbang' && echo done | 0"), recorded);
    }

    @Test
    void aBindThatThrowsKeepsWhyThePrimeFailed() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.shellExec(anyString(), any(String[].class))).thenThrow(new IncusException("exec failed"));
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenAnswer(inv ->
                ((String) inv.getArgument(2)).startsWith("cd ") ? new IncusClient.ExecResult(1, PKIX, "") : OK);

        var run = RepoCloner.runPrime(container, repo("https://github.com/owner/app.git", "~/app", "./fetch-deps"), () -> {});

        assertFalse(run.success());
        assertTrue(run.output().contains("PKIX path building failed"), run.output());
        assertTrue(run.label().contains("exec failed"), run.label());
    }

    @Test
    void aSecondPrimeRunsLabelIsScrubbedAsItsLogIs() {
        // update-all quotes the label with no StepProgress: a key the first run began and the
        // second continued is marked in the log, so it is in the label too
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        var armour = "-----";
        primeAnswers(incus, new IncusClient.ExecResult(1, PKIX + "\n" + armour + "BEGIN PRIVATE KEY" + armour + "\nMIIEfirst", ""),
                new IncusClient.ExecResult(1, "MIIElast-body", ""));

        var run = RepoCloner.runPrime(container, repo("https://github.com/owner/app.git", "~/app", "./fetch-deps"), () -> {});

        assertFalse(run.success());
        assertEquals("<isx:redacted:private-key>", run.label());
    }

    @Test
    void aTemplateWithoutTheHelperIsNotPrimedAgainAsIfItHadBound() {
        // isx update-all --prime on a template built before isx-trust existed.
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.shellExec(anyString(), any(String[].class)))
                .thenReturn(new IncusClient.ExecResult(0, "sh: line 1: /usr/local/bin/isx-trust: No such file or directory\n127",
                        "-bash: line 1: /usr/local/bin/isx-trust: No such file or directory\n127"));
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenAnswer(inv ->
                ((String) inv.getArgument(2)).startsWith("cd ") ? new IncusClient.ExecResult(1, PKIX, "") : OK);

        var run = RepoCloner.runPrime(container, repo("https://github.com/owner/app.git", "~/app", "./fetch-deps"), () -> {});

        assertFalse(run.success());
        assertTrue(run.label().contains("rebuild"), run.label());
        assertTrue(run.output().contains("No such file or directory"), run.output());
        verify(incus, times(1)).execInContainer("test", "agentuser", "cd '/home/agentuser/app' && ./fetch-deps");
    }

    @Test
    void aRuntimeTheBindLeftUnboundDoesNotStopThePrimesSecondRun() {
        // #3097: the helper exits apart when it leaves a runtime unbound; that runtime may not be
        // the prime's, so the prime runs again, and a second failure shows what the helper said.
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        var unbound = "isx-trust: 1 runtime(s) left unbound, the first: could not link /opt/vendor/lib/security/cacerts";
        when(incus.shellExec(anyString(), any(String[].class)))
                .thenReturn(new IncusClient.ExecResult(0, unbound + "\n" + GuestProvisioning.TRUST_LEFT_UNBOUND, "\n0"));
        var runs = new java.util.concurrent.atomic.AtomicInteger();
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenAnswer(inv ->
                ((String) inv.getArgument(2)).startsWith("cd ") ? new IncusClient.ExecResult(1, PKIX, "") : OK);
        var prime = repo("https://github.com/owner/app.git", "~/app", "./fetch-deps");

        var run = RepoCloner.runPrime(container, prime, runs::incrementAndGet);

        assertFalse(run.success());
        assertEquals(RepoCloner.STILL_UNTRUSTED, run.label());
        assertTrue(run.output().contains(unbound), run.output());
        verify(incus, times(2)).execInContainer("test", "agentuser", "cd '/home/agentuser/app' && ./fetch-deps");
    }

    @Test
    void onlyTheListedPrimeCommandThatFailedUntrustedRunsAgain() {
        // A prime that is a list: the commands before the failing one succeeded and do not run
        // again; the bind and the second try are for the failing command, and the list goes on.
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        var calls = primeAnswers(incus, OK);
        var download = "cd '/home/agentuser/jbang' && mise x -- ./gradlew dependencies";
        var downloads = new java.util.concurrent.atomic.AtomicInteger();
        when(incus.execInContainer("test", "agentuser", download)).thenAnswer(inv -> {
            calls.add("agentuser: " + download);
            return downloads.incrementAndGet() == 1 ? new IncusClient.ExecResult(1, PKIX, "") : OK;
        });
        calls.clear(); // stubbing ran the default answer
        var repo = repo("https://github.com/jbangdev/jbang", "~/jbang", null);
        repo.setPrime(List.of("mise install", "mise x -- ./gradlew dependencies", "echo after"));

        var run = RepoCloner.runPrime(container, repo, () -> {});

        assertTrue(run.success(), run.label());
        assertEquals(List.of(
                "agentuser: cd '/home/agentuser/jbang' && mise install",
                "agentuser: " + download,
                "root: sh -c " + GuestProvisioning.RUN_TRUST_HELPER),
                calls.subList(0, 3), String.join("\n", calls));
        assertEquals(List.of("agentuser: " + download, "agentuser: cd '/home/agentuser/jbang' && echo after"),
                calls.subList(3, calls.size()), String.join("\n", calls));
    }

    @Test
    void aPrimeThatFailsForAnotherReasonRunsOnce() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        var calls = primeAnswers(incus, new IncusClient.ExecResult(1, "npm ERR! peer dep missing", ""), OK);

        var imageDef = new ImageDef();
        imageDef.setName("tpl-app");
        imageDef.setRepos(List.of(repo("https://github.com/owner/app.git", "~/app", "npm install")));

        assertThrows(IncusException.class,
                () -> cloner(incus).cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER));
        assertEquals(1, calls.stream().filter(c -> c.endsWith("npm install")).count(), String.join("\n", calls));
        assertTrue(calls.stream().noneMatch(c -> c.contains("isx-trust")), String.join("\n", calls));
    }

    @Test
    void aPrimeStillUntrustedAfterTheBindSaysToRunIsxTrustOnItsRuntime() {
        // A runtime unpacked outside the landing directories is not bound by a bare isx-trust.
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        var calls = primeAnswers(incus, new IncusClient.ExecResult(1, PKIX, ""),
                new IncusClient.ExecResult(1, "", "ssl.SSLCertVerificationError: CERTIFICATE_VERIFY_FAILED"));

        var imageDef = new ImageDef();
        imageDef.setName("tpl-app");
        imageDef.setRepos(List.of(repo("https://github.com/owner/app.git", "~/app", "./fetch-deps")));

        var ex = assertThrows(IncusException.class,
                () -> cloner(incus).cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER));
        assertEquals(2, calls.stream().filter(c -> c.endsWith("./fetch-deps")).count(), String.join("\n", calls));
        assertTrue(ex.getMessage().contains(RepoCloner.STILL_UNTRUSTED), ex.getMessage());
        assertFalse(ex.getMessage().contains("gradlew --stop"), "the advice is in the output: " + ex.getMessage());
        assertTrue(ex.stepOutput().contains("isx-trust <dir>"), ex.stepOutput());
        assertTrue(ex.stepOutput().contains("./gradlew --stop"), ex.stepOutput());
        assertTrue(ex.stepOutput().contains("CERTIFICATE_VERIFY_FAILED"), ex.stepOutput());
        assertTrue(ex.stepOutput().contains("PKIX path building failed"), "and the first run's: " + ex.stepOutput());
    }

    @Test
    void failedPrimeOutputCannotDriveTheTerminal() {
        // A prime is code the repository controls: what it prints is shown as text (#1588).
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString()))
                .thenReturn(OK)  // clone
                .thenReturn(new IncusClient.ExecResult(1,
                        "\033]0;pwned\007\033[2J\033[31mred\r\n\033]52;c;cHduZWQ=\007\u009b2Jtail\tend", ""));

        var imageDef = new ImageDef();
        imageDef.setName("tpl-app");
        imageDef.setRepos(List.of(repo("https://github.com/owner/app.git", "~/app", "exit 1")));

        // Off a terminal the failure line, with the prime's last line, is a warning, and so is its log.
        var thrown = new IncusException[1];
        var shown = shown(() -> thrown[0] = assertThrows(IncusException.class,
                () -> cloner(incus).cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER)));
        var ex = thrown[0];
        assertTrue(shown.contains("red"), shown);
        // The log is a warning's lines now, made safe as a terminal prints them, a tab as a space
        assertTrue(shown.contains("tail end"), shown);
        assertTrue(shown.contains("Preparing app failed: prime `exit 1` failed: tail"), "the last line is on the failure line: " + shown);
        assertEquals(TerminalLink.plainText(shown).replace("\033", "ESC"), shown.replace("\033", "ESC"),
                "the prime's escapes must not reach the terminal");
        // The failure report a person is pointed to and may cat.
        assertEquals(TerminalLink.plainText(ex.stepOutput()), ex.stepOutput());
        assertEquals(OutputFormat.oneLine(ex.getMessage().replace("\n", " ")), ex.getMessage().replace("\n", " "));
    }

    @Test
    void aRepositorysLabelCannotDriveTheTerminal() {
        // A template, project-local included, decides a repository's URL, and so its label (#1610).
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString()))
                .thenReturn(OK)  // clone
                .thenReturn(new IncusClient.ExecResult(1, "prime failed", ""));

        var imageDef = new ImageDef();
        imageDef.setName("tpl-app");
        imageDef.setRepos(List.of(repo("https://github.com/owner/\033]0;pwned\007\033[2Japp.git", "~/app", "exit 1")));

        var thrown = new IncusException[1];
        var shown = shown(() -> thrown[0] = assertThrows(IncusException.class,
                () -> cloner(incus).cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER)));
        var ex = thrown[0];
        assertTrue(shown.contains("prime output:  ]0;pwned  [2Japp"), shown);
        assertEquals(TerminalLink.plainText(shown).replace("\033", "ESC"), shown.replace("\033", "ESC"),
                "the label's escapes must not reach the terminal");
        assertEquals(TerminalLink.plainText(ex.stepOutput()), ex.stepOutput());
        assertEquals(OutputFormat.oneLine(ex.getMessage().replace("\n", " ")), ex.getMessage().replace("\n", " "));
    }

    private static ImageDef.RepoEntry repo(String url, String path, String prime) {
        var repo = new ImageDef.RepoEntry();
        repo.setUrl(url);
        repo.setPath(path);
        repo.setPrime(prime == null ? List.of() : List.of(prime));
        return repo;
    }

    private static int runSh(String script) throws Exception {
        return new ProcessBuilder("sh", "-c", script).inheritIO().start().waitFor();
    }

    @Test
    void aFailedCloneFromTheReferenceSaysWhyItClonedFromTheNetwork() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString()))
                .thenReturn(new IncusClient.ExecResult(128, "",
                        "fatal: repository '/mnt/ref/repo' does not exist\n")) // local clone fails
                .thenReturn(OK); // cleanup, network clone

        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/owner/repo.git");
        repo.setPath("~/repo");
        var ref = plannedReference("ref-repo", "/mnt/ref/repo", "/host/repo", null);

        var states = new java.util.concurrent.atomic.AtomicReferenceArray<BuildProgress.StepProgress>(1);
        cloner(incus).prepareOne(container, repo, ref, states, 0,
                new java.util.concurrent.atomic.AtomicBoolean());

        verify(incus).execInContainer("test", "agentuser",
                "git clone -- 'https://github.com/owner/repo.git' '/home/agentuser/repo' && git -C '/home/agentuser/repo' remote set-branches origin '*'");
        assertEquals(BuildProgress.StepState.DONE, states.get(0).state());
        assertEquals("could not use the host reference: fatal: repository '/mnt/ref/repo' does not exist",
                states.get(0).note());
    }

    @Test
    void cloneReposThrowsWhenCloneFails() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString()))
                .thenReturn(new IncusClient.ExecResult(128, "", "fatal: repository not found"));

        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/owner/missing.git");
        repo.setPath("~/missing");

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setRepos(List.of(repo));

        var cmd = cloner(incus);
        var ex = assertThrows(dev.incusspawn.incus.IncusException.class,
                () -> cmd.cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER));
        assertTrue(ex.getMessage().contains("fatal: repository not found"),
                "error message should carry the git failure detail");
    }

    // --- firstGitError ---

    @Test
    void firstGitErrorPrefersFatalLine() {
        var text = "Cloning into 'x'...\nremote: Counting objects\nfatal: could not read Username\nmore noise";
        assertEquals("fatal: could not read Username", RepoCloner.firstGitError(text));
    }

    @Test
    void firstGitErrorFallsBackToLastNonEmptyLine() {
        assertEquals("some trailing message",
                RepoCloner.firstGitError("first line\n\nsome trailing message\n"));
    }

    @Test
    void aGitErrorIsScrubbedAcrossBothStreamsAsTheLogIs() {
        // The host-reference fallback note has no log to take its line from: a key's BEGIN header
        // on stdout still marks its body on stderr (#1893 review)
        var armour = "-----";
        var split = new IncusClient.ExecResult(1, armour + "BEGIN PRIVATE KEY" + armour + "\nMIIEfirst",
                "MIIElast-body\n");
        assertEquals("<isx:redacted:private-key>", RepoCloner.gitError(split));
        // Git's fatal: line still wins over stdout's noise
        assertEquals("fatal: repository not found",
                RepoCloner.gitError(new IncusClient.ExecResult(128, "Cloning into 'x'...", "fatal: repository not found\n")));
    }

    @Test
    void firstGitErrorEmptyForBlank() {
        assertEquals("", RepoCloner.firstGitError(""));
        assertEquals("", RepoCloner.firstGitError(null));
    }

    private static ImageDef projectLocal(String name, Path root) {
        var def = new ImageDef();
        def.setName(name);
        def.setSource(root.resolve(".incus-spawn/images/x.yaml").toString());
        def.setProjectRoot(root);
        return def;
    }

    private static ImageDef trusted(String name) {
        var def = new ImageDef();
        def.setName(name);
        return def;
    }

    @Test
    void projectLocalTemplatesNeverMountHostCheckouts() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenReturn(OK);
        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/owner/repo.git");
        repo.setPath("~/repo");
        var imageDef = projectLocal("tpl-proj", Path.of("/work/repo"));
        imageDef.setRepos(List.of(repo));

        var cmd = cloner(incus);
        cmd.cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER);

        verify(cmd, never()).planReference(any(), any());
        verify(incus, never()).deviceAdd(any(), any(), any(), any(HostShare.class), any(String[].class));
        verify(incus).execInContainer("test", "agentuser",
                "git clone -- 'https://github.com/owner/repo.git' '/home/agentuser/repo' && git -C '/home/agentuser/repo' remote set-branches origin '*'");
    }

    @Test
    void preparedClonesPrimeWhileAnotherHostPreparationIsStillRunning() {
        var incus = guest();
        var accessChecks = new java.util.concurrent.atomic.AtomicInteger();
        var primed = new java.util.concurrent.CountDownLatch(1);
        var slowStarted = new java.util.concurrent.CountDownLatch(1);
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenAnswer(inv -> {
            String script = inv.getArgument(2);
            if (script.contains("ls-remote --symref")) accessChecks.incrementAndGet();
            if (script.contains("echo fast-prime")) {
                assertEquals(2, accessChecks.get(), "all guest access checks must precede primes");
                assertTrue(slowStarted.await(5, java.util.concurrent.TimeUnit.SECONDS));
                primed.countDown();
            }
            return OK;
        });
        var cmd = cloner(incus);
        doCallRealMethod().when(cmd).checkTemplateAccess(any(), any(), any(), anyInt());
        doReturn(2).when(cmd).repoConcurrency(anyInt());
        var fast = repo("https://example.invalid/fast", "~/fast", "echo fast-prime");
        var slow = repo("https://example.invalid/slow", "~/slow", null);
        for (var repo : List.of(fast, slow)) {
            doReturn(new RepoCloner.RepoReference(repo.getUrl(), "/mnt/ref", null, null,
                    new dev.incusspawn.git.GitPreparation.Request(repo.getUrl(), null, null), null))
                    .when(cmd).planReference(eq(repo.getUrl()), any());
        }
        doAnswer(inv -> {
            assertEquals(2, accessChecks.get(), "all guest access checks must precede host preparation");
            ImageDef.RepoEntry repo = inv.getArgument(0);
            RepoCloner.RepoReference ref = inv.getArgument(1);
            if (repo == slow) {
                slowStarted.countDown();
                assertTrue(primed.await(5, java.util.concurrent.TimeUnit.SECONDS), "fast prime waited for slow preparation");
            }
            return reference(ref.deviceName(), ref.containerPath(), "/owned/snapshot", null);
        }).when(cmd).prepareReference(any(), any(), any(), anyInt(), any(), any());
        var def = trusted("tpl-test");
        def.setRepos(List.of(fast, slow));
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(15),
                () -> cmd.cloneRepos(Container.forBuildSteps(incus, "test"), def, java.util.Map.of(), MachineType.CONTAINER));
        assertEquals(0, primed.getCount());
    }

    /** A guest whose access check succeeds only if the host is reading the remote's refs meanwhile (#1934). */
    private static IncusClient guestCheckingAccess(java.util.concurrent.CountDownLatch hostReading,
                                                   java.util.concurrent.atomic.AtomicBoolean overlapped, boolean allowed) {
        var incus = guest();
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenAnswer(inv -> {
            String script = inv.getArgument(2);
            if (script.contains("ls-remote --symref")) {
                overlapped.set(hostReading.await(5, java.util.concurrent.TimeUnit.SECONDS));
                return allowed ? new IncusClient.ExecResult(0, "advertised", "") : FAIL;
            }
            return OK;
        });
        return incus;
    }

    private static RepoCloner.RepoReference plannedFullClone(ImageDef.RepoEntry repo) {
        return new RepoCloner.RepoReference("ref", "/mnt/ref", null, null,
                new dev.incusspawn.git.GitPreparation.Request(repo.getUrl(), null, null), null);
    }

    /** Counts down when {@code refs} is closed, on whichever thread closes it. {@code verify(refs, timeout(..))}
     *  cannot wait for that (#1976): with Mockito 5.21 it missed a close of this final-class (inline) mock that
     *  another thread made while the verification was already polling, though the call was recorded.
     *  The same late call to an interface mock was seen. */
    private static java.util.concurrent.CountDownLatch closing(dev.incusspawn.git.GitPreparation.RemoteRefs refs)
            throws Exception {
        var closed = new java.util.concurrent.CountDownLatch(1);
        doAnswer(inv -> { closed.countDown(); return null; }).when(refs).close();
        return closed;
    }

    @Test
    void theHostReadsRemoteRefsWhileTheGuestChecksAccess() throws Exception {
        var hostReading = new java.util.concurrent.CountDownLatch(1);
        var overlapped = new java.util.concurrent.atomic.AtomicBoolean();
        var incus = guestCheckingAccess(hostReading, overlapped, true);
        var preparation = mock(dev.incusspawn.git.GitPreparation.class);
        var refs = mock(dev.incusspawn.git.GitPreparation.RemoteRefs.class);
        when(preparation.readRemote(anyString(), any(), any())).thenAnswer(inv -> { hostReading.countDown(); return refs; });
        var snapshot = reference("ref", "/mnt/ref", "/owned/snapshot", null).prepared();
        when(snapshot.matchesAdvertisement("advertised")).thenReturn(true);
        when(snapshot.repository()).thenReturn(Path.of("/owned/snapshot"));
        when(preparation.prepare(any(), eq(refs), any())).thenReturn(snapshot);
        when(preparation.withTags(any(), eq(snapshot), any(), any())).thenReturn(snapshot);
        var repo = repo("https://example.invalid/repo", "~/repo", null);
        var states = new java.util.concurrent.atomic.AtomicReferenceArray<dev.incusspawn.command.BuildProgress.StepProgress>(1);

        new RepoCloner(incus, preparation).prepareOne(Container.forBuildSteps(incus, "test"), repo, plannedFullClone(repo),
                states, 0, new java.util.concurrent.atomic.AtomicBoolean());

        assertTrue(overlapped.get(), "the host's ls-remote waited for the guest's access check");
        verify(preparation).prepare(argThat(r -> r.url().equals(repo.getUrl())), eq(refs), any());
        assertEquals("via prepared Git packs", states.get(0).note(), states.get(0).toString());
    }

    @Test
    void aDeniedGuestDiscardsTheHostsRemoteRefs() throws Exception {
        var hostReading = new java.util.concurrent.CountDownLatch(1);
        var overlapped = new java.util.concurrent.atomic.AtomicBoolean();
        var incus = guestCheckingAccess(hostReading, overlapped, false);
        var preparation = mock(dev.incusspawn.git.GitPreparation.class);
        var refs = mock(dev.incusspawn.git.GitPreparation.RemoteRefs.class);
        var closed = closing(refs);
        when(preparation.readRemote(anyString(), any(), any())).thenAnswer(inv -> { hostReading.countDown(); return refs; });
        var repo = repo("https://example.invalid/repo", "~/repo", null);
        var states = new java.util.concurrent.atomic.AtomicReferenceArray<dev.incusspawn.command.BuildProgress.StepProgress>(1);

        new RepoCloner(incus, preparation).prepareOne(Container.forBuildSteps(incus, "test"), repo, plannedFullClone(repo),
                states, 0, new java.util.concurrent.atomic.AtomicBoolean());

        assertTrue(overlapped.get(), "the host's ls-remote waited for the guest's access check");
        assertTrue(closed.await(5, java.util.concurrent.TimeUnit.SECONDS), "the host's remote refs were never released");
        verify(preparation, never()).prepare(any(), any());
        verify(preparation, never()).prepare(any(), any(), any());
        assertEquals("template account could not access the repository", states.get(0).note(), states.get(0).toString());
    }

    @Test
    void aDeniedGuestReleasesTheRemoteRefsOfAReadItCut() throws Exception {
        var hostReading = new java.util.concurrent.CountDownLatch(1);
        var overlapped = new java.util.concurrent.atomic.AtomicBoolean();
        var incus = guestCheckingAccess(hostReading, overlapped, false);
        var preparation = mock(dev.incusspawn.git.GitPreparation.class);
        var refs = mock(dev.incusspawn.git.GitPreparation.RemoteRefs.class);
        var closed = closing(refs);
        var returned = new java.util.concurrent.CountDownLatch(1);
        var tester = Thread.currentThread();
        // Still reading when the guest is denied, and done only once the test waits for the close (or after
        // a second, as verify(refs, timeout(..)) polls without parking): the late close that verify missed.
        when(preparation.readRemote(anyString(), any(), any())).thenAnswer(inv -> {
            hostReading.countDown();
            try {
                new java.util.concurrent.CountDownLatch(1).await();
            } catch (InterruptedException discarded) {
                returned.await();
                dev.incusspawn.util.Eventually.holdsWithin(java.time.Duration.ofSeconds(1),
                        () -> tester.getState() == Thread.State.TIMED_WAITING);
                Thread.currentThread().interrupt();
            }
            return refs;
        });
        var repo = repo("https://example.invalid/repo", "~/repo", null);
        var states = new java.util.concurrent.atomic.AtomicReferenceArray<dev.incusspawn.command.BuildProgress.StepProgress>(1);

        // A discard that waited for the read instead of cutting it would never return.
        try {
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(15), () -> new RepoCloner(incus, preparation)
                    .prepareOne(Container.forBuildSteps(incus, "test"), repo, plannedFullClone(repo),
                            states, 0, new java.util.concurrent.atomic.AtomicBoolean()));
        } finally {
            returned.countDown();
        }

        assertTrue(overlapped.get(), "the host's ls-remote waited for the guest's access check");
        assertTrue(closed.await(5, java.util.concurrent.TimeUnit.SECONDS), "the cut read's remote refs were never released");
        verify(preparation, never()).prepare(any(), any());
        verify(preparation, never()).prepare(any(), any(), any());
        assertEquals("template account could not access the repository", states.get(0).note(), states.get(0).toString());
    }

    @Test
    void localUrlsNeverPlanAHostReference() {
        var cmd = new RepoCloner(mock(IncusClient.class));
        var config = new dev.incusspawn.config.SpawnConfig();
        for (var url : List.of("/home/user/private", "file:///home/user/private", "../private", "ext::cat /private")) {
            var ref = cmd.planReference(url, config);
            assertNotNull(ref);
            assertFalse(ref.hasDevice());
            assertNull(ref.request());
        }
    }

    @Test
    void anAmbiguousHostCheckoutStillPreparesFromTheRemote(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        var url = "https://github.com/Sanne/isx-apt-releases.git";
        for (var copy : List.of("a/isx-apt-releases", "b/isx-apt-releases")) {
            var checkout = java.nio.file.Files.createDirectories(dir.resolve(copy));
            dev.incusspawn.git.GitTestUtils.runGit(checkout, "init");
            dev.incusspawn.git.GitTestUtils.runGit(checkout, "remote", "add", "origin", url);
        }
        var config = new dev.incusspawn.config.SpawnConfig();
        config.setHostPath(dir.toString());

        var planned = new RepoCloner(mock(IncusClient.class)).planReference(url, config);

        assertNotNull(planned, "an ambiguous checkout must not drop Git preparation");
        assertTrue(planned.hasDevice());
        assertNotNull(planned.request());
        assertNull(planned.request().checkout());
        assertTrue(planned.skipReason().contains("repo-paths"), planned.skipReason());
    }

    @Test
    void aRepoPreparedWithoutItsHostCheckoutSaysWhyWithTheRepo() {
        var incus = guest();
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenReturn(OK);
        var cmd = cloner(incus);
        var repo = repo("https://example.invalid/releases.git", "~/releases", null);
        doReturn(new RepoCloner.RepoReference("ref", "/mnt/ref", null, "host checkout not used: two of them",
                new dev.incusspawn.git.GitPreparation.Request(repo.getUrl(), null, null), null))
                .when(cmd).planReference(eq(repo.getUrl()), any());
        var def = trusted("tpl-test");
        def.setRepos(List.of(repo));

        String out = shown(() -> cmd.cloneRepos(Container.forBuildSteps(incus, "test"), def, Map.of(), MachineType.CONTAINER));

        assertTrue(out.contains("via prepared Git packs; host checkout not used"), out);
        assertTrue(out.contains("releases: host checkout not used: two of them"), out);
    }

    @Test
    void noPrimeRunsWhileAHostReferenceIsMounted() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        var mounted = new java.util.concurrent.atomic.AtomicInteger();
        var primesTooEarly = new java.util.concurrent.atomic.AtomicInteger();
        var primes = new java.util.concurrent.atomic.AtomicInteger();
        var detached = new java.util.concurrent.atomic.AtomicInteger();
        var networkCloners = java.util.concurrent.ConcurrentHashMap.<Thread>newKeySet();
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenAnswer(inv -> {
            String cmdLine = inv.getArgument(2);
            if (cmdLine.contains("echo primed")) {
                primes.incrementAndGet();
                if (detached.get() < 6) primesTooEarly.incrementAndGet();
            }
            if (cmdLine.contains(" clone ") && !cmdLine.contains("--no-local")) networkCloners.add(Thread.currentThread());
            return OK;
        });
        doAnswer(inv -> {
            // The last reference stays mounted until every network clone is done and its prime waits, or wrongly
            // ran. Not an earlier one: a detach holds the lock the next attach needs, which holds the one slot.
            if (detached.get() == 5) dev.incusspawn.util.Eventually.await("the network clones' primes to wait for the references", () -> primes.get() > 0
                    || networkCloners.size() == 6 && networkCloners.stream().allMatch(t ->
                            dev.incusspawn.util.ThreadStack.isIn(t, RepoCloner.class, "awaitUninterruptibly")));
            mounted.decrementAndGet();
            detached.incrementAndGet();
            return null;
        }).when(incus).deviceRemove(eq("test"), anyString());

        // More referenced repos than any worker limit, each with a prime: the waiting primes must
        // not starve the clones that detach the references.
        var repos = new java.util.ArrayList<ImageDef.RepoEntry>();
        for (int i = 0; i < 12; i++) {
            var repo = new ImageDef.RepoEntry();
            repo.setUrl("https://github.com/owner/repo" + i + ".git");
            repo.setPath("~/repo" + i);
            repo.setPrime(List.of("echo primed"));
            repo.setDepth(1);
            repos.add(repo);
        }
        var imageDef = trusted("tpl-test");
        imageDef.setRepos(repos);

        var cmd = cloner(incus);
        doReturn(1).when(cmd).repoConcurrency(anyInt()); // one slot: 6 references > 1 worker
        for (int i = 0; i < 12; i++) {
            if (i % 2 == 1) continue; // half via host reference, half from the network
            var url = repos.get(i).getUrl();
            doReturn(new RepoCloner.RepoReference("ref-" + url.hashCode(), "/mnt/ref/" + url.hashCode(), "/host/repo", null))
                    .when(cmd).planReference(eq(url), any());
        }
        doAnswer(inv -> { mounted.incrementAndGet(); return null; })
                .when(incus).deviceAdd(eq("test"), anyString(), eq("disk"), any(HostShare.class), any(String[].class));

        assertTimeoutPreemptively(java.time.Duration.ofSeconds(30),
                () -> cmd.cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER));
        assertEquals(12, primes.get());
        assertEquals(0, primesTooEarly.get(), "a prime ran before every reference was detached");
        assertEquals(0, mounted.get());
    }

    @Test
    void failedDetachFailsTheBuildInsteadOfPriming() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenReturn(OK);
        doThrow(new IncusException("busy")).when(incus).deviceRemove(eq("test"), anyString());
        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/owner/repo.git");
        repo.setPath("~/repo");
        repo.setPrime(List.of("echo primed"));
        var imageDef = trusted("tpl-test");
        imageDef.setRepos(List.of(repo));

        var cmd = cloner(incus);
        doReturn(plannedReference("ref-repo", "/mnt/ref/repo", "/host/repo", null))
                .when(cmd).planReference(eq(repo.getUrl()), any());

        assertThrows(RuntimeException.class, () -> cmd.cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER));
        verify(incus, never()).execInContainer(eq("test"), eq("agentuser"), contains("echo primed"));
    }

    @Test
    void failedDetachDoesNotStrandAnAttachWaitingForASlot() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenReturn(OK);
        var stillPlugged = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(inv -> {
            if (stillPlugged.get()) throw new IncusClient.NoHotplugSlotException("No available PCI hotplug slots");
            return null;
        }).when(incus).deviceAdd(eq("test"), anyString(), eq("disk"), any(HostShare.class), any(String[].class));
        doAnswer(inv -> { stillPlugged.set(true); throw new IncusException("busy"); })
                .when(incus).deviceRemove("test", "ref-0");
        var repos = new java.util.ArrayList<ImageDef.RepoEntry>();
        var cmd = cloner(incus);
        for (int i = 0; i < 2; i++) {
            var repo = new ImageDef.RepoEntry();
            repo.setUrl("https://github.com/owner/repo" + i + ".git");
            repo.setPath("~/repo" + i);
            repos.add(repo);
            doReturn(plannedReference("ref-" + i, "/mnt/ref/" + i, "/host/repo" + i, null))
                    .when(cmd).planReference(eq(repo.getUrl()), any());
        }
        var imageDef = trusted("tpl-test");
        imageDef.setRepos(repos);
        doReturn(1).when(cmd).repoConcurrency(anyInt()); // repo0 detaches (and fails) before repo1 attaches

        // The device that would not detach still holds its slot: repo1 runs out, and must give up, not wait.
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(30),
                () -> assertThrows(RuntimeException.class, () -> cmd.cloneRepos(container, imageDef, java.util.Map.of(), MachineType.VM)));
    }

    /**
     * Off a terminal a failed prime is a warning saying so, as it ends, and its log one warning,
     * which the TUI's log and a recorder keep, where it was raw stderr between two rules (#1703).
     */
    @Test
    void aFailedPrimesLogIsOneWarning() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        when(incus.execInContainer(eq("test"), anyString(), anyString()))
                .thenReturn(OK)  // clone
                .thenReturn(new IncusClient.ExecResult(1, "building\nboom", ""));
        var imageDef = new ImageDef();
        imageDef.setName("tpl-app");
        imageDef.setRepos(List.of(repo("https://github.com/owner/app.git", "~/app", "exit 1")));

        var recorded = RecordingOutput.during(() -> assertThrows(IncusException.class,
                () -> cloner(incus).cloneRepos(container, imageDef, java.util.Map.of(), MachineType.CONTAINER)));

        assertTrue(recorded.events(RecordingOutput.Kind.STEP).stream()
                .noneMatch(e -> e.msg().startsWith("Preparing app failed")), "a failure is no progress line");
        assertTrue(recorded.events(RecordingOutput.Kind.WARN).stream()
                .anyMatch(e -> e.msg().equals("Preparing app failed: prime `exit 1` failed: boom")), recorded.events().toString());
        assertEquals(List.of(List.of("$ exit 1", "building", "boom")), recorded.events(RecordingOutput.Kind.WARN)
                .stream().filter(e -> e.msg().equals("prime output: app")).map(RecordingOutput.Event::details).toList());
    }

    /**
     * A progress bar's {@code \r} frames are one line in a failed prime's warning, its last frame,
     * so they cannot push why it failed out of the lines shown; a long command shows its start.
     */
    @Test
    void aFailedPrimesWarningShowsTheLastFrameAndTheCommandsStart() {
        var incus = guest();
        var container = Container.forBuildSteps(incus, "test");
        var bar = new StringBuilder();
        for (int i = 0; i <= 100; i++) bar.append("\rReceiving objects: ").append(i).append('%');
        when(incus.execInContainer(eq("test"), anyString(), anyString()))
                .thenReturn(OK)  // clone
                .thenReturn(new IncusClient.ExecResult(1, bar + "\nboom", ""));
        var command = new StringBuilder("true");
        for (int i = 1; i <= 15; i++) command.append("\necho ").append(i);
        var imageDef = new ImageDef();
        imageDef.setName("tpl-app");
        imageDef.setRepos(List.of(repo("https://github.com/owner/app.git", "~/app", command.toString())));

        var recorded = RecordingOutput.during(() -> assertThrows(IncusException.class,
                () -> cloner(incus).cloneRepos(container, imageDef, Map.of(), MachineType.CONTAINER)));

        var details = recorded.events(RecordingOutput.Kind.WARN).stream()
                .filter(e -> e.msg().equals("prime output: app")).map(RecordingOutput.Event::details)
                .findFirst().orElseThrow(() -> new AssertionError(recorded.events().toString()));
        var expected = new ArrayList<>(List.of("$ true"));
        for (int i = 1; i <= 9; i++) expected.add("> echo " + i);
        expected.add("(6 more lines of the command not shown)");
        expected.add("Receiving objects: 100%");
        expected.add("boom");
        assertEquals(expected, details);
    }

    /** What {@code work} reported, every kind of message, one per line. */
    static String shown(RecordingOutput.Work work) {
        return String.join("\n", RecordingOutput.during(work).lines());
    }

    /** Only an unshifted disk into a container passes Incus's staging directory, which the podman tool's mask hides (#3010). */
    @Test
    void onlyAnUnshiftedContainerDiskUncoversTheStagingDirectory() {
        assertTrue(RepoCloner.passesStagingDirectory(MachineType.CONTAINER, List.of("source=/a", "readonly=true")));
        assertFalse(RepoCloner.passesStagingDirectory(MachineType.CONTAINER, List.of("source=/a", "shift=true")));
        assertFalse(RepoCloner.passesStagingDirectory(MachineType.VM, List.of("source=/a")));
    }

    /** The build lifts the mask by its source name, so the podman tool must mount it under that name. */
    @Test
    void thePodmanToolMountsItsMaskUnderTheNameTheBuildLifts() throws Exception {
        try (var in = RepoCloner.class.getResourceAsStream("/tools/podman.yaml")) {
            var podman = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(podman.contains("'ExecStart=/usr/bin/" + RepoCloner.COVER_STAGING_DIRECTORY + "'"), podman);
        }
    }

    private static final IncusClient.ExecResult UNCOVERED = new IncusClient.ExecResult(0, "uncovered\n", "");

    /** A Mac's build: references go in unshifted, through the staging directory the podman mask hides (#3010). */
    private static RepoCloner.DeviceMounts macBuild(IncusClient incus) {
        var cloner = new RepoCloner(incus) {
            @Override void addShift(List<String> args, MachineType machineType) { }
        };
        return cloner.new DeviceMounts(Container.forBuildSteps(incus, "build"), new RepoCloner.RepoReference[] {reference(0), reference(1)},
                MachineType.CONTAINER, 2, false);
    }

    /** The planner skips a project's repos; if one came through, its mount is refused rather than made (#3811). */
    @Test
    void aProjectsRepoNeverMountsAHostCheckout() {
        var incus = guest();
        var refs = new RepoCloner.RepoReference[] {reference(0)};
        var mounts = new RepoCloner(incus).new DeviceMounts(Container.forBuildSteps(incus, "build"), refs, MachineType.VM, 1, true);

        assertFalse(mounts.attach(0, refs[0]).hasDevice());

        verify(incus, never()).deviceAdd(any(), any(), any(), any(HostShare.class), any(String[].class));
    }

    private static RepoCloner.RepoReference reference(int idx) {
        return new RepoCloner.RepoReference("ref-" + idx, "/home/agentuser/.isx-ref" + idx, "/host/repo" + idx, null);
    }

    private static IncusClient.ExecResult sh(IncusClient incus, String script) {
        return incus.shellExec(eq("build"), eq("sh"), eq("-c"), eq(script));
    }

    /** The mask goes back after each attach; when it cannot, the build says so and the disk stays recorded, so it is detached. */
    @Test
    void aMaskThatCannotGoBackLeavesTheReferenceRecorded() {
        var incus = guest();
        when(sh(incus, RepoCloner.UNCOVER_STAGING_DIRECTORY)).thenReturn(UNCOVERED);
        when(sh(incus, RepoCloner.COVER_STAGING_DIRECTORY)).thenReturn(new IncusClient.ExecResult(32, "", "mount: busy"));
        var mounts = macBuild(incus);
        var output = RecordingOutput.during(() -> assertTrue(mounts.attach(0, reference(0)).hasDevice()));
        assertTrue(output.warnings().stream().anyMatch(w -> w.contains("exit 32: mount: busy")), output.warnings().toString());
        assertTrue(mounts.detach(0));
        verify(incus).deviceRemove("build", "ref-0");
    }

    /** Only a build found without the mask stops lifting it: one failed unmount does not send later references to the network. */
    @Test
    void onlyAnAbsentMaskStopsTheLift() {
        var incus = guest();
        when(sh(incus, RepoCloner.UNCOVER_STAGING_DIRECTORY)).thenReturn(new IncusClient.ExecResult(32, "", "umount: busy"))
                .thenReturn(UNCOVERED);
        when(sh(incus, RepoCloner.COVER_STAGING_DIRECTORY)).thenReturn(new IncusClient.ExecResult(0, "", ""));
        var mounts = macBuild(incus);
        RecordingOutput.during(() -> { mounts.attach(0, reference(0)); mounts.attach(1, reference(1)); });
        verify(incus, times(2)).shellExec(eq("build"), eq("sh"), eq("-c"), eq(RepoCloner.UNCOVER_STAGING_DIRECTORY));
        verify(incus, times(1)).shellExec(eq("build"), eq("sh"), eq("-c"), eq(RepoCloner.COVER_STAGING_DIRECTORY));

        var absent = mock(IncusClient.class);
        when(sh(absent, RepoCloner.UNCOVER_STAGING_DIRECTORY)).thenReturn(new IncusClient.ExecResult(0, "absent\n", ""));
        var unmasked = macBuild(absent);
        RecordingOutput.during(() -> { unmasked.attach(0, reference(0)); unmasked.attach(1, reference(1)); });
        verify(absent, times(1)).shellExec(eq("build"), eq("sh"), eq("-c"), eq(RepoCloner.UNCOVER_STAGING_DIRECTORY));
    }

    /** #3521: a clone or a prime that failed by itself is one a change to the template may fix; an exec that failed is not. */
    @Test
    void aFailedCloneOrPrimeIsATemplateCommand() {
        assertTrue(preparing(new IncusClient.ExecResult(128, "", "fatal: Remote branch v9 not found"), OK).templateCommandFailed());
        assertTrue(preparing(OK, new IncusClient.ExecResult(1, "", "BUILD FAILURE")).templateCommandFailed());
        assertFalse(preparing(OK, null).templateCommandFailed());
        // The report keeps a log's last lines alone: the fault may be named before them
        var longTrace = "curl: (6) Could not resolve host: repo.example.com\n" + "\tat a.B.c(B.java:1)\n".repeat(150);
        assertFalse(preparing(OK, new IncusClient.ExecResult(1, "", longTrace)).templateCommandFailed());
    }

    /** The failure of preparing one repository whose clone and prime give these; null is an exec that fails. */
    private IncusException preparing(IncusClient.ExecResult clone, IncusClient.ExecResult prime) {
        var incus = guest();
        when(incus.execInContainer(eq("test"), anyString(), anyString())).thenAnswer(inv -> {
            String script = inv.getArgument(2);
            if (script.contains("git clone")) return clone;
            if (!script.contains("./fetch-deps")) return OK;
            if (prime == null) throw new IncusException("exec failed");
            return prime;
        });
        var def = new ImageDef();
        def.setName("tpl-test");
        def.setRepos(List.of(repo("https://example.invalid/app.git", "~/app", "./fetch-deps")));
        var thrown = new IncusException[1];
        shown(() -> thrown[0] = assertThrows(IncusException.class,
                () -> cloner(incus).cloneRepos(Container.forBuildSteps(incus, "test"), def, java.util.Map.of(), MachineType.CONTAINER)));
        return thrown[0];
    }
}
