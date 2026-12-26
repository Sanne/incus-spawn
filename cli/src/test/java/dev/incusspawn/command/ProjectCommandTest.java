package dev.incusspawn.command;

import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.config.ProjectConfig;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.lifecycle.TemplateLockProbe;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

// The template swap takes a lock under the home directory
@ExtendWith(IsolatedHome.class)
class ProjectCommandTest {

    private static final String NAME = "proj";
    /** What a create builds under, swapped in as {@link #NAME} once it succeeds (#1212). */
    private static final String BUILD = NAME + "-rebuilding";
    private static final String PARENT = "tpl-java";
    private static final IncusClient.ExecResult OK = new IncusClient.ExecResult(0, "", "");
    private static final IncusClient.ExecResult FAILED = new IncusClient.ExecResult(1, "", "");

    /** Runs what reaches the guest the way {@code su - agentuser -c} does: one bash command line in HOME. */
    private static IncusClient incus(Path home) {
        var incus = mock(IncusClient.class);
        when(incus.execInContainer(eq(NAME), eq("agentuser"), anyString())).thenAnswer(inv -> {
            String script = inv.getArgument(2);
            var process = new ProcessBuilder("bash", "-c", script).directory(home.toFile())
                    .redirectErrorStream(true).start();
            var output = new String(process.getInputStream().readAllBytes());
            return new IncusClient.ExecResult(process.waitFor(), "", output);
        });
        return incus;
    }

    @Test
    void aMultiWordPreBuildRunsWhole(@TempDir Path home) {
        assertTrue(ProjectCommand.preBuild(incus(home), NAME, "touch built 'with space'"));

        assertTrue(Files.exists(home.resolve("built")), "the pre-build ran at all");
        assertTrue(Files.exists(home.resolve("with space")), "the pre-build ran with all its arguments");
    }

    @Test
    void aFailedPreBuildIsReportedAsFailed(@TempDir Path home) {
        assertFalse(ProjectCommand.preBuild(incus(home), NAME, "echo starting && exit 3"));
    }

    /** A parent to create from, with every command run as agentuser answered by {@code guest}. */
    private static IncusClient parentWhoseGuestAnswers(IncusClient.ExecResult guest) {
        var incus = preparedClient(false);
        doAnswer(inv -> ((String) inv.getArgument(2)).startsWith("export ANTHROPIC_API_KEY=") ? OK : guest)
                .when(incus).execInContainer(eq(BUILD), eq("agentuser"), anyString());
        return incus;
    }

    private static IncusClient preparedClient(boolean previous) {
        var daemon = new FakeIncusDaemon().container(PARENT, Map.of(Metadata.TYPE, Metadata.TYPE_BASE));
        if (previous) daemon.container(NAME, Map.of(Metadata.TYPE, Metadata.TYPE_PROJECT));
        var incus = spy(daemon.client());
        doReturn("").when(incus).waitForReady(anyString(), any(), anyString(), anyMap());
        doReturn(OK).when(incus).shellExec(anyString(), any(String[].class));
        doReturn(OK).when(incus).execInContainer(anyString(), eq("agentuser"), anyString());
        // The build's proofs are cleared within a limit (BuildAccounts.clearGuestProofs)
        doReturn(OK).when(incus).shellExecWithin(anyString(), any(java.time.Duration.class), anyInt(), any(String[].class));
        doAnswer(inv -> List.of(daemon.instance(inv.getArgument(0)).path("config").path(Metadata.STATIC_IP).asText()))
                .when(incus).ipv4Addresses(anyString());
        return incus;
    }

    private static ProjectConfig config(String preBuild, String... repos) {
        var config = new ProjectConfig();
        config.setName(NAME);
        config.setParent(PARENT);
        config.setRepos(List.of(repos));
        config.setPreBuild(preBuild);
        return config;
    }

    private static int create(IncusClient incus, ProjectConfig config) {
        var create = new ProjectCommand.Create();
        create.name = NAME;
        return create.create(incus, config);
    }

    /**
     * #2555 review: a create killed once it filled the pool leaves its build instance. The retry
     * deletes it before it judges the pool, so the leftover's space does not refuse the create,
     * while a pool still critical after the delete does.
     */
    @Test
    void aLeftoverBuildIsDeletedBeforeThePoolIsJudged() {
        long gib = 1024L * 1024 * 1024;
        for (var freedByTheDelete : List.of(true, false)) {
            var daemon = new FakeIncusDaemon().container(PARENT, Map.of(Metadata.TYPE, Metadata.TYPE_BASE))
                    .container(BUILD, Map.of(Metadata.TYPE, Metadata.TYPE_PROJECT, Metadata.BUILD_NAME, BUILD))
                    .poolSpace("default", 57 * gib, 60 * gib);
            var incus = spy(daemon.client());
            doReturn("").when(incus).waitForReady(anyString(), any(), anyString(), anyMap());
            doReturn(OK).when(incus).shellExec(anyString(), any(String[].class));
            doReturn(OK).when(incus).execInContainer(anyString(), eq("agentuser"), anyString());
            // The build's proofs are cleared within a limit (BuildAccounts.clearGuestProofs)
            doReturn(OK).when(incus).shellExecWithin(anyString(), any(java.time.Duration.class), anyInt(), any(String[].class));
            doAnswer(inv -> List.of(daemon.instance(inv.getArgument(0)).path("config").path(Metadata.STATIC_IP).asText()))
                    .when(incus).ipv4Addresses(anyString());
            var deleted = new java.util.concurrent.atomic.AtomicBoolean();
            doAnswer(inv -> {
                var existed = !deleted.get() && daemon.client().exists(BUILD);
                inv.callRealMethod();
                if (existed) {
                    deleted.set(true);
                    if (freedByTheDelete) daemon.poolSpace("default", 40 * gib, 60 * gib);
                }
                return null;
            }).when(incus).delete(eq(BUILD), eq(true), any());

            var recorded = RecordingOutput.during(() ->
                    assertEquals(freedByTheDelete ? 0 : 1, create(incus, config(null))));
            assertTrue(deleted.get(), "the leftover is deleted either way");
            var refused = recorded.events(RecordingOutput.Kind.ERROR).stream()
                    .anyMatch(e -> e.msg().startsWith("Cannot create " + NAME + ": the storage pool 'default'"));
            assertEquals(!freedByTheDelete, refused, recorded::toString);
        }
    }

    /** #3620: a create ended by a signal leaves no hidden build running with proofs of the project's accounts. */
    @Test
    void anExitRevokesAndDeletesTheBuild() {
        var hooks = new java.util.ArrayList<Thread>();
        var real = WorkingCopy.exitHooks;
        WorkingCopy.exitHooks = hooks::add;
        try {
            var incus = preparedClient(true);
            doAnswer(inv -> {
                clearInvocations(incus);
                hooks.getFirst().start();
                assertTrue(hooks.getFirst().join(java.time.Duration.ofSeconds(20)), "the hook did not end");
                var order = inOrder(incus);
                order.verify(incus).configSetAll(eq(BUILD), argThat(set -> "".equals(set.get(Metadata.INSTANCE_PROOF_SHA256))));
                order.verify(incus).forceStop(BUILD);
                order.verify(incus).delete(BUILD, true);
                throw new IncusException("exec failed");
            }).when(incus).execInContainer(eq(BUILD), eq("agentuser"), contains("git clone"));

            RecordingOutput.during(() -> assertThrows(IncusException.class,
                    () -> create(incus, config(null, "https://github.com/a/b.git"))));

            assertFalse(incus.exists(BUILD));
            assertTrue(incus.exists(NAME), "the previous template is kept");
        } finally {
            WorkingCopy.exitHooks = real;
        }
    }

    /** #3224: an instance a person named as the project's build is not deleted as what a create left. */
    @Test
    void aPersonsInstanceUnderTheBuildsNameIsLeftAlone() {
        var daemon = new FakeIncusDaemon().container(PARENT, Map.of(Metadata.TYPE, Metadata.TYPE_BASE))
                .container(BUILD, Map.of(Metadata.TYPE, Metadata.TYPE_CLONE));
        var incus = spy(daemon.client());

        var said = RecordingOutput.during(() -> assertEquals(1, create(incus, config(null))));

        assertTrue(incus.exists(BUILD));
        verify(incus, never()).copy(anyString(), eq(BUILD), anyMap());
        assertTrue(said.events(RecordingOutput.Kind.ERROR).stream()
                .anyMatch(e -> e.msg().contains("has the name isx works under to build " + NAME)), said::toString);
    }

    @Test
    void createSucceedsAndTagsTheTemplate() {
        var incus = parentWhoseGuestAnswers(OK);

        assertEquals(0, create(incus, config("mvn install", "https://example.com/repo.git")));
        // Stamped with the name it will have, not the one it is built under
        verify(incus).configSet(BUILD, Metadata.PROJECT, NAME);
        verify(incus).stop(BUILD);
        verify(incus).rename(BUILD, NAME);
        verify(incus, never()).delete(eq(NAME), anyBoolean());
    }

    @Test
    void createAndUpdateEmptyTmpBeforeTheTemplateStops() {
        var incus = parentWhoseGuestAnswers(OK);
        assertEquals(0, create(incus, config("mvn install")));
        // After the pre-build, which is what leaves files there
        var order = inOrder(incus);
        order.verify(incus).execInContainer(BUILD, "agentuser", "mvn install");
        order.verify(incus).shellExec(BUILD, "sh", "-c", GuestUpdate.EMPTY_TMP_SCRIPT);
        order.verify(incus).stop(BUILD);

        var update = new ProjectCommand.Update();
        update.name = NAME;
        assertEquals(0, update.update(incus, config("mvn install")));
        // In the copy that replaces the template (#1760), without the cache volume every build shares
        order.verify(incus).deviceRemove(BUILD, dev.incusspawn.lifecycle.DnfCacheDevice.NAME);
        order.verify(incus).execInContainer(BUILD, "agentuser", "mvn install");
        order.verify(incus).shellExec(BUILD, "sh", "-c", GuestUpdate.CLEAN_CACHES_SCRIPT);
        order.verify(incus).stop(BUILD);
        order.verify(incus).rename(BUILD, NAME);
    }

    /**
     * Create waits for the guest's address before it clones (#1734), and only for that: it runs
     * no dnf, so a network that blocks the Fedora mirror does not fail it.
     */
    @Test
    void createWaitsForAnAddressBeforeItsClones() {
        var incus = parentWhoseGuestAnswers(OK);

        assertEquals(0, create(incus, config(null, "https://example.com/repo.git")));

        var order = inOrder(incus);
        order.verify(incus).shellExec(eq(BUILD), eq("sh"), eq("-c"), contains("ip -4 -o addr show eth0"));
        order.verify(incus).execInContainer(eq(BUILD), eq("agentuser"), contains("git clone"));
        verify(incus, never()).shellExec(eq(BUILD), eq("sh"), eq("-c"), contains("mirrors.fedoraproject.org"));
    }

    @Test
    void aCreateWhoseGuestGetsNoAddressClonesNothing() {
        var incus = parentWhoseGuestAnswers(OK);
        doReturn(new IncusClient.ExecResult(3, "", "")).when(incus)
                .shellExec(eq(BUILD), eq("sh"), eq("-c"), contains("ip -4 -o addr show eth0"));

        RecordingOutput.during(() -> assertEquals(1, create(incus, config(null, "https://example.com/repo.git"))));

        verify(incus, never()).execInContainer(eq(BUILD), eq("agentuser"), contains("git clone"));
    }

    /** The parent's measured size is not the project template's: the copy does not carry it. */
    @Test
    void aProjectTemplateDoesNotKeepItsParentsReferencedSize() {
        var daemon = new FakeIncusDaemon().container(PARENT, Map.of(Metadata.TYPE, Metadata.TYPE_BASE,
                Metadata.DISK_REFERENCED, "123456789"));
        var incus = spy(daemon.client());
        doReturn("").when(incus).waitForReady(anyString(), any(), anyString(), anyMap());
        doReturn(OK).when(incus).shellExec(anyString(), any(String[].class));
        doReturn(OK).when(incus).execInContainer(anyString(), eq("agentuser"), anyString());
        doReturn(OK).when(incus).shellExecWithin(anyString(), any(java.time.Duration.class), anyInt(), any(String[].class));
        doAnswer(inv -> List.of(daemon.instance(inv.getArgument(0)).path("config").path(Metadata.STATIC_IP).asText()))
                .when(incus).ipv4Addresses(anyString());

        assertEquals(0, create(incus, config(null)));

        assertEquals("", daemon.instance(NAME).path("config").path(Metadata.DISK_REFERENCED).asText(""));
    }

    /** As update-all's, the update waits for the template's network before its first step (#1734). */
    @Test
    void updateWaitsForTheNetworkBeforeTheSystemUpdate() {
        var incus = parentWhoseGuestAnswers(OK);
        assertEquals(0, create(incus, config(null)));

        var update = new ProjectCommand.Update();
        update.name = NAME;
        assertEquals(0, update.update(incus, config(null)));

        var order = inOrder(incus);
        order.verify(incus).shellExec(eq(BUILD), eq("sh"), eq("-c"), contains("mirrors.fedoraproject.org"));
        order.verify(incus).shellExec(BUILD, GuestUpdate.systemUpdateCommand());
    }

    /** #3207: as update-all's, the system update skips the guest's flushes, given back before the swap. */
    @Test
    void updateSkipsTheGuestsFlushesInItsSystemUpdate() {
        var incus = parentWhoseGuestAnswers(OK);
        assertEquals(0, create(incus, config(null)));
        doReturn(new IncusClient.ExecResult(0, "installed\n", ""))
                .when(incus).shellExec(BUILD, "sh", "-c", GuestFlushes.INSTALL);

        var update = new ProjectCommand.Update();
        update.name = NAME;
        RecordingOutput.during(() -> assertEquals(0, update.update(incus, config(null))));

        var order = inOrder(incus);
        order.verify(incus).configSet(BUILD, GuestFlushes.PRELOAD_KEY, GuestFlushes.LIBRARY);
        order.verify(incus).shellExec(BUILD, GuestUpdate.systemUpdateCommand());
        order.verify(incus).configUnset(BUILD, GuestFlushes.PRELOAD_KEY);
        order.verify(incus).shellExec(BUILD, "sh", "-c", "rpm -e --quiet libeatmydata 2>/dev/null; mountpoint -q /var/cache/libdnf5 || rm -f /var/cache/libdnf5/*/packages/libeatmydata-*.rpm; sync -f /");
        order.verify(incus).stop(BUILD);
        assertFalse(incus.instanceMetadata(NAME).path("config").has(GuestFlushes.PRELOAD_KEY));
    }

    @Test
    void projectCreateAndUpdateAuthenticateThenRevokeWithoutLosingAccountRestrictions() {
        var incus = preparedClient(false);
        incus.configSetAll(PARENT, Map.of(Metadata.accountKey("github"), "project-bot",
                Metadata.accountIdentityKey("github"), "project-user", Metadata.MCP_CALLER, "true"));
        var seeds = new java.util.ArrayList<String>();
        doAnswer(inv -> {
            String instance = inv.getArgument(0);
            Map<String, String> env = inv.getArgument(3);
            var seed = env.get(dev.incusspawn.proxy.CredentialProof.DELIVERY_ENV);
            seeds.add(seed);
            var config = incus.instanceMetadata(instance).path("config");
            assertEquals(dev.incusspawn.proxy.ProofVerifier.stamp(seed, dev.incusspawn.proxy.ProofToken.declared()),
                    config.pathText(Metadata.INSTANCE_PROOF_SHA256, ""));
            assertFalse(config.pathText(Metadata.STATIC_IP, "").isBlank());
            assertEquals("project-bot", config.pathText(Metadata.accountKey("github"), ""));
            assertEquals("project-user", config.pathText(Metadata.accountIdentityKey("github"), ""));
            assertEquals(Metadata.TYPE_PROJECT, config.pathText(Metadata.UNTRUSTED_LINEAGE, ""));
            assertEquals("", config.pathText(Metadata.MCP_CALLER, ""));
            return null;
        }).when(incus).waitForReady(anyString(), any(), anyString(), anyMap());
        doAnswer(inv -> {
            String instance = inv.getArgument(0);
            assertFalse(seeds.isEmpty(), "proof delivery precedes authenticated steps");
            assertFalse(incus.instanceMetadata(instance).path("config").pathText(Metadata.INSTANCE_PROOF_ID, "").isBlank());
            return OK;
        }).when(incus).execInContainer(anyString(), eq("agentuser"), eq("check-private-registry"));
        assertEquals(0, create(incus, config("check-private-registry", "https://github.com/example/private.git")));
        assertRevoked(incus, NAME);
        var update = new ProjectCommand.Update();
        update.name = NAME;
        assertEquals(0, update.update(incus, config("check-private-registry")));
        assertRevoked(incus, NAME);
        assertEquals(2, seeds.size());
        assertNotEquals(seeds.get(0), seeds.get(1), "each operation gets a fresh temporary grant");
        var published = incus.instanceMetadata(NAME).path("config");
        assertEquals("project-bot", published.pathText(Metadata.accountKey("github"), ""));
        assertEquals("project-user", published.pathText(Metadata.accountIdentityKey("github"), ""));
        assertEquals(Metadata.TYPE_PROJECT, published.pathText(Metadata.UNTRUSTED_LINEAGE, ""));
    }

    private static void assertRevoked(IncusClient incus, String name) {
        var instance = incus.instanceMetadata(name);
        assertEquals("Stopped", instance.pathText("status", ""));
        for (var key : List.of(Metadata.INSTANCE_PROOF_ID, Metadata.INSTANCE_PROOF_SHA256,
                Metadata.INSTANCE_SECRET_SHA256, Metadata.INSTANCE_SECRET_BOOT, Metadata.STATIC_IP)) {
            assertEquals("", instance.path("config").pathText(key, ""), key);
        }
    }

    @Test
    void failedUpdateRevokesItsProofsAndStopsTheRetainedProject() {
        var incus = preparedClient(true);
        doReturn(FAILED).when(incus).execInContainer(BUILD, "agentuser", "make");
        var update = new ProjectCommand.Update();
        update.name = NAME;
        assertEquals(1, update.update(incus, config("make")));
        verify(incus).stop(BUILD);
        assertFalse(incus.exists(BUILD), "the failed update is discarded");
        assertRevoked(incus, NAME);
    }

    /** The update runs in a copy that replaces the template (#1760), which stays untrusted as a project template is. */
    @Test
    void anUpdateReplacesTheTemplateWithItsCopyAndKeepsItUntrusted() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(Metadata.TYPE, Metadata.TYPE_PROJECT,
                Metadata.UNTRUSTED_LINEAGE, Metadata.TYPE_PROJECT));
        var incus = spy(daemon.client());
        doReturn("").when(incus).waitForReady(anyString(), any(), anyString(), anyMap());
        doReturn(OK).when(incus).shellExec(anyString(), any(String[].class));
        doReturn(OK).when(incus).execInContainer(anyString(), eq("agentuser"), anyString());
        // The build's proofs are cleared within a limit (BuildAccounts.clearGuestProofs)
        doReturn(OK).when(incus).shellExecWithin(anyString(), any(java.time.Duration.class), anyInt(), any(String[].class));
        doAnswer(inv -> List.of(daemon.instance(inv.getArgument(0)).path("config").path(Metadata.STATIC_IP).asText()))
                .when(incus).ipv4Addresses(anyString());
        var update = new ProjectCommand.Update();
        update.name = NAME;

        assertEquals(0, update.update(incus, config(null)));

        verify(incus, never()).start(NAME);
        verify(incus).rename(BUILD, NAME);
        assertEquals(Metadata.TYPE_PROJECT, daemon.instance(NAME).path("config").pathText(Metadata.UNTRUSTED_LINEAGE, ""));
        assertFalse(incus.exists(BUILD));
    }

    /** A project template made before the lineage stamp is not trusted by its update (#936, #1760). */
    @Test
    void anUpdateOfAnUnstampedProjectTemplateLeavesItUntrusted() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(Metadata.TYPE, Metadata.TYPE_PROJECT));
        var incus = spy(daemon.client());
        doReturn("").when(incus).waitForReady(anyString(), any(), anyString(), anyMap());
        doReturn(OK).when(incus).shellExec(anyString(), any(String[].class));
        doReturn(OK).when(incus).execInContainer(anyString(), eq("agentuser"), anyString());
        // The build's proofs are cleared within a limit (BuildAccounts.clearGuestProofs)
        doReturn(OK).when(incus).shellExecWithin(anyString(), any(java.time.Duration.class), anyInt(), any(String[].class));
        doAnswer(inv -> List.of(daemon.instance(inv.getArgument(0)).path("config").path(Metadata.STATIC_IP).asText()))
                .when(incus).ipv4Addresses(anyString());
        var update = new ProjectCommand.Update();
        update.name = NAME;

        assertEquals(0, update.update(incus, config(null)));

        verify(incus, never()).configUnset(NAME, Metadata.UNTRUSTED_LINEAGE);
        assertEquals(Metadata.TYPE_PROJECT, daemon.instance(NAME).path("config").pathText(Metadata.UNTRUSTED_LINEAGE, ""));
    }

    @Test
    void aCleanupFailureStillRevokesAndStopsWithoutPublishing() {
        var incus = preparedClient(false);
        doReturn(FAILED).when(incus).shellExecWithin(eq(BUILD), any(java.time.Duration.class), anyInt(),
                eq("su"), eq("-"), eq("agentuser"), eq("-c"), contains("export ANTHROPIC_API_KEY="));
        assertThrows(IncusException.class, () -> create(incus, config(null)));
        verify(incus).stop(BUILD);
        verify(incus, never()).rename(anyString(), anyString());
        assertFalse(incus.exists(BUILD));
    }

    @Test
    void failedReadinessDuringUpdateStillRevokesAndStops() {
        var incus = preparedClient(true);
        doThrow(new IncusException("agent not ready")).when(incus).waitForReady(eq(BUILD), any(), anyString(), anyMap());
        var update = new ProjectCommand.Update();
        update.name = NAME;
        assertEquals("agent not ready", assertThrows(IncusException.class,
                () -> update.update(incus, config(null))).getMessage());
        assertRevoked(incus, NAME);
    }

    /** Created on the built-in tpl-java, deprecated by #1195: it still works, and says so. */
    @Test
    void createOnADeprecatedParentWarns() throws Exception {
        var incus = parentWhoseGuestAnswers(OK);
        var config = config(null);
        config.setParent("tpl-java");
        var out = RecordingOutput.during(() -> assertEquals(0, create(incus, config)));
        assertTrue(out.warnings().stream().anyMatch(w -> w.contains(NAME + " derives from tpl-java, which is deprecated")),
                out.warnings()::toString);
    }

    @Test
    void aFailedCloneFailsCreateAndLeavesNoTemplate() {
        var incus = parentWhoseGuestAnswers(FAILED);

        assertEquals(1, create(incus, config(null, "https://example.com/repo.git")));
        verify(incus).delete(BUILD, true);
        verify(incus, never()).configSet(BUILD, Metadata.PROJECT, NAME);
        verify(incus, never()).rename(anyString(), anyString());
    }

    @Test
    void aFailedPreBuildFailsCreateAndLeavesNoTemplate() {
        var incus = parentWhoseGuestAnswers(FAILED);

        assertEquals(1, create(incus, config("mvn install")));
        verify(incus).delete(BUILD, true);
        verify(incus, never()).configSet(BUILD, Metadata.PROJECT, NAME);
        verify(incus, never()).rename(anyString(), anyString());
    }

    @Test
    void updateRefusesAConfigFoundForAnotherProject() {
        var incus = mock(IncusClient.class);
        when(incus.exists(NAME)).thenReturn(true);
        var other = config("rm -rf ~/proj");
        other.setName("other");
        var update = new ProjectCommand.Update();
        update.name = NAME;

        assertEquals(1, update.update(incus, other));
        verify(incus, never()).start(anyString());
        verifyNoMoreInteractions(ignoreStubs(incus));
    }

    @Test
    void anExceptionDuringCreateLeavesNoTemplate() {
        var incus = parentWhoseGuestAnswers(OK);
        doThrow(new IllegalStateException("timed out")).when(incus).waitForReady(eq(BUILD), any(), anyString(), anyMap());

        assertThrows(IllegalStateException.class, () -> create(incus, config(null)));
        // This one, after it: there was no stale one before the build
        verify(incus).delete(eq(BUILD), eq(true), any());
        assertFalse(incus.exists(BUILD));
    }

    @Test
    void updateUsesAConfigNamedWithConfigWhateverItsName(@TempDir Path dir) {
        var incus = preparedClient(true);
        doReturn(FAILED).when(incus).shellExec(BUILD, "which", "npm");
        var other = config("make");
        other.setName("other");
        var update = new ProjectCommand.Update();
        update.name = NAME;
        update.configPath = dir.resolve("incus-spawn.yaml");

        assertEquals(0, update.update(incus, other));
        verify(incus).execInContainer(BUILD, "agentuser", "make");
    }

    @Test
    void aFailedStepShowsWhatItPrintedOnStdout() throws Exception {
        var out = RecordingOutput.during(() -> assertFalse(GuestUpdate.finish(
                new IncusClient.ExecResult(1, "[ERROR] COMPILATION ERROR\n", ""), "pre-build")));

        var failed = out.events(RecordingOutput.Kind.STEP_FAIL);
        assertEquals(1, failed.size(), out.events()::toString);
        assertTrue(failed.getFirst().msg().contains("[ERROR] COMPILATION ERROR"), failed.getFirst()::msg);
    }

    /**
     * A parent and a {@link #NAME} built before, with every command run as agentuser answered by
     * {@code guest} whatever the instance is called: where the create builds is what is under test.
     */
    private static IncusClient previousAndGuestAnswering(IncusClient.ExecResult guest) {
        var incus = preparedClient(true);
        doAnswer(inv -> ((String) inv.getArgument(2)).startsWith("export ANTHROPIC_API_KEY=") ? OK : guest)
                .when(incus).execInContainer(anyString(), eq("agentuser"), anyString());
        return incus;
    }

    @Test
    void aFailedReCreateKeepsThePreviousTemplate() {
        var incus = previousAndGuestAnswering(FAILED);

        assertEquals(1, create(incus, config("mvn install")));
        verify(incus, never()).delete(eq(NAME), anyBoolean());
        verify(incus, never()).deleteIfExists(NAME);
        verify(incus, never()).rename(anyString(), anyString());
        verify(incus).copy(PARENT, BUILD, ProjectCommand.projectBuild(BUILD));
        verify(incus).delete(BUILD, true);
    }

    @Test
    void anExceptionDuringAReCreateKeepsThePreviousTemplate() {
        var incus = previousAndGuestAnswering(OK);
        doThrow(new IncusException("not ready")).when(incus).waitForReady(anyString(), any(), anyString(), anyMap());

        assertThrows(IncusException.class, () -> create(incus, config(null)));
        verify(incus, never()).delete(eq(NAME), anyBoolean());
        verify(incus, never()).deleteIfExists(NAME);
    }

    @Test
    void aReCreateIsSwappedInOnlyOnceBuilt() {
        var incus = previousAndGuestAnswering(OK);

        assertEquals(0, create(incus, config("make")));

        var order = inOrder(incus);
        order.verify(incus).copy(PARENT, BUILD, ProjectCommand.projectBuild(BUILD));
        order.verify(incus).execInContainer(BUILD, "agentuser", "make");
        order.verify(incus).stop(BUILD);
        order.verify(incus).deleteIfExists(NAME);
        order.verify(incus).rename(BUILD, NAME);
    }

    @Test
    void aFailedSwapKeepsTheBuild() {
        var incus = previousAndGuestAnswering(OK);
        doThrow(new IncusException("rename failed")).when(incus).rename(BUILD, NAME);

        assertThrows(IncusException.class, () -> create(incus, config(null)));
        // Past the swap's delete, it may be the only template there is
        verify(incus, never()).deleteIfExists(BUILD);
    }

    @Test
    void theParentIsHeldFromItsLookupUntilItIsCopied() {
        var incus = previousAndGuestAnswering(OK);
        var heldAt = new LinkedHashMap<String, Boolean>();
        doAnswer(inv -> {
            heldAt.put("lookup", TemplateLockProbe.held(PARENT));
            return true;
        }).when(incus).exists(PARENT);
        doAnswer(inv -> {
            heldAt.put("copy", TemplateLockProbe.held(PARENT));
            return inv.callRealMethod();
        }).when(incus).copy(PARENT, BUILD, ProjectCommand.projectBuild(BUILD));
        doAnswer(inv -> {
            heldAt.put("start", TemplateLockProbe.held(PARENT));
            return inv.callRealMethod();
        }).when(incus).start(BUILD);

        assertEquals(0, create(incus, config(null)));
        // A rebuild of the parent waits from the lookup through the copy, and no longer
        assertEquals(Map.of("lookup", true, "copy", true, "start", false), heldAt);
        assertFalse(TemplateLockProbe.held(PARENT));
    }

    @Test
    void aNameTooLongToBuildAsideIsRefusedBeforeAnythingIsMade() {
        var incus = mock(IncusClient.class);
        var create = new ProjectCommand.Create();
        create.name = "p".repeat(BuildCommand.MAX_TEMPLATE_NAME_LENGTH + 1);

        assertEquals(1, create.create(incus, config(null)));
        verifyNoInteractions(incus);
    }

    @Test
    void aMissingParentFailsBeforeAnythingIsTouched() {
        var incus = mock(IncusClient.class);

        assertEquals(1, create(incus, config(null)));
        verify(incus).exists(PARENT);
        verifyNoMoreInteractions(incus);
    }

    @Test
    void updateAttachesSharedDnfCacheAndDetachesBeforeCleanAndSwap() {
        var incus = parentWhoseGuestAnswers(OK);
        assertEquals(0, create(incus, config(null)));

        var update = new ProjectCommand.Update();
        update.name = NAME;
        assertEquals(0, update.update(incus, config(null)));

        var order = inOrder(incus);
        order.verify(incus).deviceAdd(BUILD, dev.incusspawn.lifecycle.DnfCacheDevice.NAME, "disk",
                "pool=default", "source=" + dev.incusspawn.lifecycle.DnfCacheDevice.NAME,
                "path=" + GuestProvisioning.DNF_CACHE_PATH);
        order.verify(incus).start(BUILD);
        order.verify(incus).shellExec(BUILD, GuestUpdate.systemUpdateCommand());
        order.verify(incus).deviceRemove(BUILD, dev.incusspawn.lifecycle.DnfCacheDevice.NAME);
        order.verify(incus).shellExec(BUILD, "sh", "-c", GuestUpdate.CLEAN_CACHES_SCRIPT);
        order.verify(incus).stop(BUILD);
        assertFalse(incus.instanceMetadata(NAME).path("devices").has(dev.incusspawn.lifecycle.DnfCacheDevice.NAME));
    }

    /** An attach whose answer was lost may still have reached Incus; a running copy may also refuse the removal. */
    @Test
    void aTemplateNeverKeepsTheCacheOfALostAttachOrABusyDetach() {
        var incus = parentWhoseGuestAnswers(OK);
        assertEquals(0, create(incus, config(null)));
        doAnswer(inv -> {
            inv.callRealMethod();
            throw new IncusException("connection reset");
        }).when(incus).deviceAdd(eq(BUILD), eq(dev.incusspawn.lifecycle.DnfCacheDevice.NAME), eq("disk"), any(String[].class));
        doThrow(new IncusException("device busy")).doCallRealMethod()
                .when(incus).deviceRemove(BUILD, dev.incusspawn.lifecycle.DnfCacheDevice.NAME);

        var update = new ProjectCommand.Update();
        update.name = NAME;
        assertEquals(0, update.update(incus, config(null)));

        assertFalse(incus.instanceMetadata(NAME).path("devices").has(dev.incusspawn.lifecycle.DnfCacheDevice.NAME));

        doThrow(new IncusException("device busy"))
                .when(incus).deviceRemove(BUILD, dev.incusspawn.lifecycle.DnfCacheDevice.NAME);
        assertEquals(1, update.update(incus, config(null)), "a copy that keeps the device never replaces the template");
        assertFalse(incus.instanceMetadata(NAME).path("devices").has(dev.incusspawn.lifecycle.DnfCacheDevice.NAME));
    }
}
