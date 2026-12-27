package dev.incusspawn.command;

import dev.incusspawn.config.Printed;
import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Eventually;
import dev.incusspawn.util.ThreadStack;
import dev.incusspawn.BuildInfo;
import dev.incusspawn.Environment;
import dev.incusspawn.Platform;
import dev.incusspawn.baseimage.BaseImageReleases;
import dev.incusspawn.config.BuildSource;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.InstanceSubvolumes;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.TemplateLockProbe;
import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolSetup;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.AdditionalMatchers.not;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(IsolatedHome.class)
class BuildCommandTest {

    private static final IncusClient.ExecResult OK = new IncusClient.ExecResult(0, "", "");
    private static final IncusClient.ExecResult FAIL = new IncusClient.ExecResult(1, "", "");

    @Test
    void unparsableDefinitionsBlockTheBuild() {
        assertNull(BuildCommand.unparsableDefinitionsError(List.of()));

        var msg = BuildCommand.unparsableDefinitionsError(
                List.of(Path.of("/defs/images/isx.yaml"), Path.of("/defs/tools/foo.yaml")));
        assertTrue(msg.startsWith("Cannot build: 2 definition files could not be loaded"), msg);
        assertTrue(msg.contains("/defs/images/isx.yaml"), msg);
        assertTrue(msg.contains("/defs/tools/foo.yaml"), msg);
    }

    @Test
    void collectAllStopsAtACycleClosedAfterLoad() {
        // A snapshot the TUI merges in can close a cycle the load-time check never saw (#1443)
        var a = new ImageDef();
        a.setName("tpl-a");
        a.setParent("tpl-b");
        var b = new ImageDef();
        b.setName("tpl-b");
        b.setParent("tpl-a");
        var result = new java.util.ArrayList<String>();

        var warnings = new java.util.ArrayList<String>();

        try (var ignored = BuildOutput.bind(Output.diagnosticsTo(warnings::add))) {
            BuildCommand.collectAllRecursive(a, Map.of("tpl-a", a, "tpl-b", b), result, new java.util.HashSet<>());
        }

        assertEquals(List.of("tpl-b", "tpl-a"), result);
        assertEquals(1, warnings.size(), warnings.toString());
    }

    @Test
    void aFailedParentCheckEndsOnACycleClosedAfterLoad() {
        var a = new ImageDef();
        a.setName("tpl-a");
        a.setParent("tpl-b");
        var b = new ImageDef();
        b.setName("tpl-b");
        b.setParent("tpl-a");
        var defs = Map.of("tpl-a", a, "tpl-b", b);

        try (var ignored = BuildOutput.bind(Output.diagnosticsTo(w -> {}))) {
            var cmd = new BuildCommand();
            // Used to alternate tpl-a, tpl-b forever
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> {
                assertFalse(cmd.shouldSkipDueToFailedParent(a, defs, Set.of()));
                assertTrue(cmd.shouldSkipDueToFailedParent(a, defs, Set.of("tpl-b")));
            });
        }
    }

    @Test
    void aParentThatFailedCountsEvenWithoutItsDefinition() {
        // A target with no definition is recorded as failed; its child must still be skipped
        var b = new ImageDef();
        b.setName("tpl-b");
        b.setParent("tpl-a");

        assertTrue(new BuildCommand().shouldSkipDueToFailedParent(b, Map.of("tpl-b", b), Set.of("tpl-a")));
    }

    // --- reportBuildFailure ---

    /**
     * The in-container report is unreachable whenever the build container is stopped, crashed, or
     * its exec channel is wedged. The host copy has to survive that, or the failure the user most
     * needs to read about is the one that leaves no trace.
     */
    @Test
    void reportBuildFailureWritesHostLogWhenContainerWriteFails(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.shellExecWithin(anyString(), any(java.time.Duration.class), anyInt(), any(String[].class)))
                    .thenThrow(new IncusException("exec channel wedged"));
            when(incus.instanceMetadataOrThrow("tpl-minimal-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "tpl-minimal-rebuilding")));
            var cmd = new BuildCommand();
            cmd.incus = incus;

            cmd.reportBuildFailure("tpl-minimal-rebuilding", InstanceName.of("tpl-minimal"),
                    "Build failed for tpl-minimal: boom");

            verify(incus).shellExecWithin(anyString(), any(java.time.Duration.class), anyInt(), any(String[].class));
            var log = Environment.buildFailureLogFile("tpl-minimal");
            assertTrue(Files.exists(log), "host log should exist at " + log);
            assertTrue(assertDoesNotThrow(() -> Files.readString(log))
                    .contains("Build failed for tpl-minimal: boom"));
        });
    }

    /**
     * The final swap is where an orphaned subvolume ("file exists") surfaces, after the whole build.
     * It must fail like any other build step: a real report, the container kept for inspection, and
     * a BuildFailedException so --all skips dependents instead of aborting on a raw IncusException.
     */
    @Test
    void failedSwapIsReportedAndPromotedLikeAnyBuildFailure(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            doThrow(new IncusException("Failed to rename tpl-minimal-rebuilding to tpl-minimal: file exists"))
                    .when(incus).rename("tpl-minimal-rebuilding", "tpl-minimal");
            when(incus.instanceMetadataOrThrow("tpl-minimal-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "tpl-minimal-rebuilding")));
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            doNothing().when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            var imageDef = new ImageDef();
            imageDef.setName("tpl-minimal");

            assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-minimal", imageDef)));

            var log = Environment.buildFailureLogFile("tpl-minimal");
            assertTrue(assertDoesNotThrow(() -> Files.readString(log)).contains("file exists"),
                    "the report should carry the swap's real error");
            verify(incus).rename("tpl-minimal-rebuilding", "tpl-minimal-failed-build");
        });
    }

    /**
     * #1742: the failure report shows the command that failed, but not the ones that ran before
     * it, which may be why it failed. The build's log keeps every command its definitions ran,
     * with all its output, and the failure report says where; {@code --verbose} shows it.
     */
    @Test
    void aBuildKeepsEveryDeclaredCommandAndItsOutputInItsLog(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.shellExec(anyString(), any(String[].class))).thenReturn(new IncusClient.ExecResult(0, "", ""));
            when(incus.shellExec("tpl-app-rebuilding", "sh", "-c", "curl -sL https://get.sdkman.io | bash"))
                    .thenReturn(new IncusClient.ExecResult(0, "SDKMAN installed\n", ""));
            when(incus.execInContainer("tpl-app-rebuilding", "agentuser", "cd ~/app && ./gradlew dependencies"))
                    .thenReturn(new IncusClient.ExecResult(1, "", "ERROR: JAVA_HOME is not set\n"));
            when(incus.instanceMetadataOrThrow("tpl-app-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "tpl-app-rebuilding")));
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            cmd.verbose = true;
            doAnswer(inv -> {
                var container = Container.forBuildSteps(incus, "tpl-app-rebuilding", BuildOutput.bound(), cmd.commandLog());
                container.runDeclared("tool 'sdkman' run", "curl -sL https://get.sdkman.io | bash", "sdkman failed");
                container.shDeclaredAsUser("repo 'app' prime", "agentuser", "cd ~/app && ./gradlew dependencies");
                throw new IncusException("Failed to prepare 1 repo(s)");
            }).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            var imageDef = new ImageDef();
            imageDef.setName("tpl-app");

            var out = RecordingOutput.during(() -> assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-app", imageDef))));

            var log = assertDoesNotThrow(() -> Files.readString(Environment.buildLogFile("tpl-app")));
            assertTrue(log.contains("─── tool 'sdkman' run ───\n$ curl -sL https://get.sdkman.io | bash\nSDKMAN installed\n─── exit 0 after "), log);
            assertTrue(log.contains("─── repo 'app' prime ───\n$ cd ~/app && ./gradlew dependencies\nERROR: JAVA_HOME is not set\n─── exit 1 after "), log);
            var report = assertDoesNotThrow(() -> Files.readString(Environment.buildFailureLogFile("tpl-app")));
            assertTrue(report.contains(Environment.buildLogFile("tpl-app").toString()), report);
            var shown = String.join("\n", out.frameLines());
            assertTrue(shown.contains("SDKMAN installed") && shown.contains("$ cd ~/app && ./gradlew dependencies"), shown);
        });
    }

    @Test
    void withoutVerboseTheBuildLogIsKeptButNotShown(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.shellExec(anyString(), any(String[].class))).thenReturn(new IncusClient.ExecResult(0, "done\n", ""));
            when(incus.instanceMetadataOrThrow("tpl-app-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "tpl-app-rebuilding")));
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            doAnswer(inv -> {
                Container.forBuildSteps(incus, "tpl-app-rebuilding", BuildOutput.bound(), cmd.commandLog())
                        .runDeclared("tool 'x' run", "echo done", "x failed");
                throw new IncusException("a later step failed");
            }).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            var imageDef = new ImageDef();
            imageDef.setName("tpl-app");

            var out = RecordingOutput.during(() -> assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-app", imageDef))));

            assertTrue(assertDoesNotThrow(() -> Files.readString(Environment.buildLogFile("tpl-app"))).contains("$ echo done\ndone\n"));
            assertEquals(List.of(), out.frameLines());
        });
    }

    /** #2861: a failed build kept for a person loses the preload that drops its flushes, first of all. */
    @Test
    void aFailedBuildLosesThePreloadBeforeItIsPromoted(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            doThrow(new IncusException("a build step failed")).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            when(incus.instanceMetadataOrThrow("tpl-minimal-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "tpl-minimal-rebuilding")));
            var imageDef = new ImageDef();
            imageDef.setName("tpl-minimal");

            assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-minimal", imageDef)));

            var order = inOrder(incus);
            order.verify(incus).configUnset("tpl-minimal-rebuilding", GuestFlushes.PRELOAD_KEY);
            order.verify(incus).instanceMetadataOrThrow("tpl-minimal-failed-build");
            order.verify(incus).rename("tpl-minimal-rebuilding", "tpl-minimal-failed-build");
            verify(incus, never()).configUnset("tpl-minimal-failed-build", GuestFlushes.PRELOAD_KEY);
        });
    }

    /** #2861: when the first try failed, the kept instance loses the preload under its new name. */
    @Test
    void aFailedBuildWhosePreloadStayedLosesItOnceRenamed(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            doThrow(new IncusException("a build step failed")).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            doThrow(new IncusException("busy")).when(incus).configUnset("tpl-minimal-rebuilding", GuestFlushes.PRELOAD_KEY);
            when(incus.instanceMetadataOrThrow("tpl-minimal-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "tpl-minimal-rebuilding")));
            var imageDef = new ImageDef();
            imageDef.setName("tpl-minimal");

            assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-minimal", imageDef)));

            var order = inOrder(incus);
            order.verify(incus).rename("tpl-minimal-rebuilding", "tpl-minimal-failed-build");
            order.verify(incus).configUnset("tpl-minimal-failed-build", GuestFlushes.PRELOAD_KEY);
        });
    }

    @Test
    void aFailedBuildIsMarkedUntrustedWhenItIsPromoted(@TempDir Path tmp) {
        // #936: the promoted container still carries its parent's template stamps, which no host
        // route may take for it (or for anything branched from it)
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            doThrow(new IncusException("a build step failed")).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            when(incus.instanceMetadataOrThrow("tpl-minimal-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "tpl-minimal-rebuilding")));
            var imageDef = new ImageDef();
            imageDef.setName("tpl-minimal");

            assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-minimal", imageDef)));

            verify(incus, never()).configUnset(anyString(), eq(Metadata.UNTRUSTED_LINEAGE));
            // Typed before its rename, so a promotion stopped part way is still a failed build (#3224)
            var order = inOrder(incus);
            order.verify(incus).configSetAll(eq("tpl-minimal-rebuilding"), argThat(config ->
                    Metadata.TYPE_FAILED_BUILD.equals(config.get(Metadata.UNTRUSTED_LINEAGE))
                            && Metadata.TYPE_FAILED_BUILD.equals(config.get(Metadata.TYPE))));
            order.verify(incus).rename("tpl-minimal-rebuilding", "tpl-minimal-failed-build");
        });
    }

    /**
     * #2817: a failed or interrupted build kept for inspection used to keep the shared DNF cache
     * when removing the device failed while it ran, which blocked the cache's cleanup. The removal
     * is tried again once the build is stopped, and a cache still held is named.
     */
    @Test
    void aFailedBuildLetsGoOfTheDnfCacheOnceItIsStopped(@TempDir Path tmp) {
        for (boolean releasedWhenStopped : new boolean[] {true, false}) {
            InitCommandTest.withHome(tmp, () -> {
                var incus = mock(IncusClient.class);
                var removal = doThrow(new IncusException("Failed to update instance: device is busy"));
                (releasedWhenStopped ? removal.doNothing() : removal)
                        .when(incus).deviceRemove("tpl-minimal-rebuilding", "dnf-cache");
                when(incus.getInstanceStatus("tpl-minimal-rebuilding")).thenReturn("Running");
                when(incus.instanceMetadataOrThrow("tpl-minimal-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "tpl-minimal-rebuilding")));
                var cmd = spy(new BuildCommand());
                cmd.incus = incus;
                cmd.yes = true;
                doThrow(new IncusException("a build step failed")).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
                var imageDef = new ImageDef();
                imageDef.setName("tpl-minimal");

                var out = RecordingOutput.during(() -> assertThrows(BuildCommand.BuildFailedException.class,
                        () -> cmd.buildSingleImage(imageDef, Map.of("tpl-minimal", imageDef))));

                var order = inOrder(incus);
                order.verify(incus).deviceRemove("tpl-minimal-rebuilding", "dnf-cache");
                order.verify(incus).forceStop("tpl-minimal-rebuilding");
                order.verify(incus).deviceRemove("tpl-minimal-rebuilding", "dnf-cache");
                order.verify(incus).rename("tpl-minimal-rebuilding", "tpl-minimal-failed-build");
                var kept = out.events().stream().filter(e -> e.msg() != null && e.msg().contains("kept the failed build")).findFirst().orElseThrow();
                assertEquals(!releasedWhenStopped, String.join(" ", kept.details()).contains("still holds the shared DNF cache"),
                        kept.details().toString());
            });
        }
    }

    /**
     * A build that fails before its container exists, the base image's download say (#1439), has
     * nothing to inspect: the report is the error and where it was saved, with no container
     * status, no in-container copy, no promotion and no manual cleanup of a container never made.
     */
    @Test
    void aBuildThatFailsBeforeItsContainerExistsReportsNoContainer(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            doThrow(new IncusException("Failed to download base image from https://example.invalid/base.tar.xz: "
                    + "Download failed: unable to find valid certification path"))
                    .when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            var imageDef = new ImageDef();
            imageDef.setName("tpl-minimal");

            var out = bothStreams(() -> assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-minimal", imageDef))));

            assertTrue(out.contains("Failed to download base image"), out);
            assertTrue(out.contains("The failure report is in " + Environment.buildFailureLogFile("tpl-minimal")), out);
            assertFalse(out.contains("Container"), out);
            assertFalse(out.contains("BUILD_FAILURE.txt"), out);
            assertFalse(out.contains("kept the failed build"), out);
            // Only the build's own check of its names, before the build
            verify(incus, never()).instanceMetadata(not(eq("tpl-minimal-rebuilding")));
            verify(incus, never()).forceStop(anyString());
            verify(incus, never()).rename(anyString(), anyString());
            verify(incus, never()).configSetAll(anyString(), anyMap());
        });
    }

    /** Ctrl-C before the build's container exists: likewise nothing about a container (#1439). */
    @Test
    void anInterruptedBuildWithoutItsContainerReportsNoContainer(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            var imageDef = new ImageDef();
            imageDef.setName("tpl-minimal");
            var out = new String[1];
            doAnswer(invocation -> {
                out[0] = bothStreams(cmd::reportInterruptedBuild);
                throw new BuildCommand.BuildFailedException("tpl-minimal");
            }).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());

            assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-minimal", imageDef)));

            assertTrue(out[0].contains("Build interrupted for tpl-minimal"), out[0]);
            assertFalse(out[0].contains("Container"), out[0]);
            // Only the build's own check of its names, before the build
            verify(incus, never()).instanceMetadata(not(eq("tpl-minimal-rebuilding")));
            verify(incus, never()).forceStop(anyString());
            verify(incus, never()).rename(anyString(), anyString());
            verify(incus, never()).configSetAll(anyString(), anyMap());
        });
    }

    /** Incus failing to answer is not Incus saying there is no container: it is still kept (#1439). */
    @Test
    void aBuildWhoseContainerIncusCannotReadIsStillPromoted(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.instanceMetadataOrThrow("tpl-minimal-rebuilding"))
                    .thenThrow(new IncusException("Failed to read instance 'tpl-minimal-rebuilding' (HTTP 500)"));
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            doThrow(new IncusException("a build step failed")).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            var imageDef = new ImageDef();
            imageDef.setName("tpl-minimal");

            assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-minimal", imageDef)));

            verify(incus).rename("tpl-minimal-rebuilding", "tpl-minimal-failed-build");
        });
    }

    /**
     * A VM build on a host without virtiofsd fails at its first disk device (#3480): the error says
     * what to install, the VM's state does not bury it, and the report keeps Incus's own words.
     */
    @Test
    void aVmBuildWithoutVirtiofsdSaysWhatToInstall(@TempDir Path tmp) {
        // A Mac's Incus is the appliance's: its host packages are not the fix
        org.junit.jupiter.api.Assumptions.assumeTrue(Platform.isLinux());
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.instanceMetadataOrThrow("tpl-vm-rebuilding")).thenReturn(instance("virtual-machine", Map.of(Metadata.BUILD_NAME, "tpl-vm-rebuilding")));
            when(incus.shellExecWithin(anyString(), any(java.time.Duration.class), anyInt(), any(String[].class)))
                    .thenReturn(new IncusClient.ExecResult(0, "", ""));
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            doReturn(true).when(cmd).hostLacksVirtiofsd();

            var recorded = RecordingOutput.during(() -> cmd.reportBuildFailure("tpl-vm-rebuilding", InstanceName.of("tpl-vm"), NO_VIRTIOFSD_LINE));

            var errors = recorded.events(RecordingOutput.Kind.ERROR);
            assertEquals(1, errors.size(), recorded.lines().toString());
            assertTrue(errors.getFirst().msg().contains("virtiofsd is not installed"), errors.toString());
            assertTrue(errors.getFirst().details().stream().anyMatch(d -> d.contains("virtiofsd")), errors.toString());
            assertTrue(errors.getFirst().details().stream().anyMatch(d -> d.contains("sudo systemctl restart incus")), errors.toString());
            verify(cmd, never()).printBuildDiagnostics(anyString(), anyBoolean());
            var report = assertDoesNotThrow(() -> Files.readString(Environment.buildFailureLogFile("tpl-vm")));
            assertTrue(report.contains("Virtiofsd cannot be used"), report);
        });
    }

    private static final String NO_VIRTIOFSD_LINE = "Build failed for tpl-vm: Failed to add device dl-file-claude to tpl-vm-rebuilding:"
            + " Failed to start device \"dl-file-claude\": Virtiofsd cannot be used for this share, and 9p doesn't support hotplugging";

    /** The same words on a host that has virtiofsd are another refusal: Incus's error and the diagnostics stand. */
    @Test
    void incusWordsOnAHostWithVirtiofsdKeepTheDiagnostics(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.instanceMetadataOrThrow("tpl-vm-rebuilding")).thenReturn(instance("virtual-machine", Map.of(Metadata.BUILD_NAME, "tpl-vm-rebuilding")));
            when(incus.shellExecWithin(anyString(), any(java.time.Duration.class), anyInt(), any(String[].class)))
                    .thenReturn(new IncusClient.ExecResult(0, "", ""));
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            doReturn(false).when(cmd).hostLacksVirtiofsd();
            doReturn("").when(cmd).printBuildDiagnostics(anyString(), anyBoolean());

            var recorded = RecordingOutput.during(() -> cmd.reportBuildFailure("tpl-vm-rebuilding", InstanceName.of("tpl-vm"), NO_VIRTIOFSD_LINE));

            var error = recorded.events(RecordingOutput.Kind.ERROR).getFirst();
            assertEquals(NO_VIRTIOFSD_LINE, error.msg());
            // An Incus started before virtiofsd was installed has not looked for it
            assertEquals(Platform.isLinux(), error.details().stream().anyMatch(d -> d.contains("sudo systemctl restart incus")),
                    error.toString());
            verify(cmd).printBuildDiagnostics(anyString(), anyBoolean());
        });
    }

    @Test
    void stepOutputOnExceptionReachesHostLog(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.instanceMetadataOrThrow("tpl-java-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "tpl-java-rebuilding")));
            var cmd = new BuildCommand();
            cmd.incus = incus;

            var cause = new IncusException("Failed to prepare 1 repo(s):\n  my-repo: prime failed")
                    .withStepOutput("─── prepare output: my-repo ───\nFATAL: npm ERR! could not resolve\n─── end prepare output: my-repo ───\n\n");

            cmd.reportBuildFailure("tpl-java-rebuilding", InstanceName.of("tpl-java"),
                    "Build failed for tpl-java: " + cause.getMessage(), cause);

            var log = Environment.buildFailureLogFile("tpl-java");
            assertTrue(Files.exists(log), "host log should exist at " + log);
            var content = assertDoesNotThrow(() -> Files.readString(log));
            assertTrue(content.contains("npm ERR! could not resolve"),
                    "host log should contain the step's stdout, not just the error summary");
        });
    }

    @Test
    void theFailureReportKeepsNoProofTheFailedCommandPrinted(@TempDir Path tmp) {
        // A prime's login shell sources the build's proofs; the report is scrubbed like the build log
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.instanceMetadataOrThrow("tpl-dev-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "tpl-dev-rebuilding")));
            var written = new java.util.ArrayList<String>();
            when(incus.shellExecWithin(eq("tpl-dev-rebuilding"), any(java.time.Duration.class), anyInt(), any(String[].class))).thenAnswer(inv -> {
                written.add(String.join(" ", java.util.Arrays.copyOfRange(inv.getArguments(), 3, inv.getArguments().length, String[].class)));
                return new IncusClient.ExecResult(0, "", "");
            });
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            var proof = "gho_isx_" + "0123456789abcdef".repeat(2);
            // The diagnostics quote the guest too (the LXC log, dmesg)
            var lxcProof = "ya29.isx_" + "fedcba9876543210".repeat(2);
            doReturn("  LXC log: CLOUDSDK_AUTH_ACCESS_TOKEN=" + lxcProof + "\n").when(cmd).printBuildDiagnostics(anyString(), anyBoolean());
            var cause = new IncusException("prime failed")
                    .withStepOutput("─── prime output: app ───\n$ env\nGH_TOKEN=" + proof + "\n─── end prime output: app ───\n\n");

            cmd.reportBuildFailure("tpl-dev-rebuilding", InstanceName.of("tpl-dev"), "Build failed for tpl-dev: prime failed", cause);

            var report = assertDoesNotThrow(() -> Files.readString(Environment.buildFailureLogFile("tpl-dev")));
            assertFalse(report.contains(proof) || report.contains(lxcProof), report);
            assertTrue(report.contains("GH_TOKEN=gho_<isx:redacted:isx-proof>"), report);
            assertTrue(written.stream().noneMatch(w -> w.contains(proof) || w.contains(lxcProof)), "the inbox copy too: " + written);
            // Only its owner reads it, as the build log: it holds what the failed command printed
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(assertDoesNotThrow(
                    () -> Files.getPosixFilePermissions(Environment.buildFailureLogFile("tpl-dev")))));
        });
    }

    @Test
    void theFailureReportKeepsNoProofSplitByColour(@TempDir Path tmp) {
        // grep --color splits the proof's marker with escapes; the build log strips them before
        // scrubbing, and so must the saved copies (#1864). The error line is raw: it quotes the
        // failed command's stderr
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.instanceMetadataOrThrow("tpl-dev-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "tpl-dev-rebuilding")));
            var written = new java.util.ArrayList<String>();
            when(incus.shellExecWithin(eq("tpl-dev-rebuilding"), any(java.time.Duration.class), anyInt(), any(String[].class))).thenAnswer(inv -> {
                written.add(String.join(" ", java.util.Arrays.copyOfRange(inv.getArguments(), 3, inv.getArguments().length, String[].class)));
                return new IncusClient.ExecResult(0, "", "");
            });
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            var digest = "0123456789abcdef".repeat(2);
            var coloured = "\u001b[01;31m\u001b[Kisx\u001b[m\u001b[K_" + digest;
            var lxcDigest = "fedcba9876543210".repeat(2);
            doReturn("  LXC log: TOKEN=isx_" + lxcDigest + "\n").when(cmd).printBuildDiagnostics(anyString(), anyBoolean());
            // Stripping must not hide what the raw error line shows: a control byte would end the
            // URL password at a space, and a carriage return would drop the key's BEGIN line
            var urlPassword = "hunter2\u0001secretpw";
            var keyBody = "fake-key-body-".repeat(3);
            var cause = new IncusException("prime failed")
                    .withStepOutput("$ env | grep --color=always isx\nGH_TOKEN=gho_isx_" + digest + "\n");

            var recorder = RecordingOutput.during(() -> cmd.reportBuildFailure("tpl-dev-rebuilding", InstanceName.of("tpl-dev"),
                    "Build failed for tpl-dev: prime failed:\nGH_TOKEN=gho_" + coloured + "\n"
                            + "fetching https://u:" + urlPassword + "@host/repo\n"
                            + "-----BEGIN PRIVATE KEY-----\rcloning...\n" + keyBody + "\n-----END PRIVATE KEY-----", cause));

            // The error on the screen quotes the same line
            for (var secret : List.of(digest, "secretpw", keyBody)) {
                assertFalse(recorder.events().toString().contains(secret), secret + " in " + recorder.events());
            }

            var report = assertDoesNotThrow(() -> Files.readString(Environment.buildFailureLogFile("tpl-dev")));
            for (var secret : List.of(digest, lxcDigest, "secretpw", keyBody)) {
                assertFalse(report.contains(secret), secret + " in " + report);
                assertTrue(written.stream().noneMatch(w -> w.contains(secret)), "the inbox copy too: " + written);
            }
            assertTrue(report.contains("GH_TOKEN=gho_<isx:redacted:isx-proof>"), report);
            assertFalse(written.isEmpty(), "the inbox copy is written");
        });
    }

    /** A quoted progress bar's carriage returns must not take isx's own words off the line before them (#3163). */
    @Test
    void theErrorKeepsItsOwnWordsBeforeAQuotedProgressBar(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var cmd = spy(new BuildCommand());
            cmd.incus = mock(IncusClient.class);
            var recorded = RecordingOutput.during(() -> cmd.reportBuildFailure("tpl-vm-rebuilding", InstanceName.of("tpl-vm"),
                    "Build failed for tpl-vm: download failed: 10%\r 50%\r\ncurl: (56) reset"));
            var error = recorded.events(RecordingOutput.Kind.ERROR).getFirst();
            assertEquals("Build failed for tpl-vm: download failed: 10%", error.msg());
            assertTrue(error.text().contains("curl: (56) reset"), error.toString());
            var report = assertDoesNotThrow(() -> Files.readString(Environment.buildFailureLogFile("tpl-vm")));
            assertTrue(report.startsWith("Build failed for tpl-vm: download failed: 10%\n"), report);
        });
    }

    @Test
    void theFailureReportRedactsWhatEitherTheRawOrTheShownOutputShows(@TempDir Path tmp) {
        // The armour is put together at run time, so a secret scanner does not take this for a key
        var armour = "-----";
        // Each saved copy redacts what a scrub of the raw text or of the text made safe to show
        // would (#1878): the error line's token cut short by colour keeps no tail, and a failed
        // command's output keeps no secret that only its raw form shows
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.instanceMetadataOrThrow("tpl-dev-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "tpl-dev-rebuilding")));
            var written = new java.util.ArrayList<String>();
            when(incus.shellExecWithin(eq("tpl-dev-rebuilding"), any(java.time.Duration.class), anyInt(), any(String[].class))).thenAnswer(inv -> {
                written.add(String.join(" ", java.util.Arrays.copyOfRange(inv.getArguments(), 3, inv.getArguments().length, String[].class)));
                return new IncusClient.ExecResult(0, "", "");
            });
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            var half = "0123456789abcdef";
            var lxcHalf = "fedcba9876543210";
            // The diagnostics quote the LXC log and dmesg as they found them
            doReturn("  LXC log: TOKEN=sk-ant-oat01-isx_" + lxcHalf + "\u001b[m" + lxcHalf + "\n"
                    + "    https://u:lxc-pw\u0001lxc-secret@host\n")
                    .when(cmd).printBuildDiagnostics(anyString(), anyBoolean());
            var cause = Container.failed(new RecordingOutput(), dev.incusspawn.util.TerminalText.literal("The failed command printed:"), "prime failed",
                    new IncusClient.ExecResult(1, "fetching https://u:hunter2\u0001secretpw@host/repo\n",
                            armour + "BEGIN PRIVATE KEY" + armour + "\rcloning...\nfake-key-body\n" + armour + "END PRIVATE KEY" + armour + "\n"));

            cmd.reportBuildFailure("tpl-dev-rebuilding", InstanceName.of("tpl-dev"),
                    "Build failed for tpl-dev: CLAUDE_CODE_OAUTH_TOKEN=sk-ant-oat01-isx_" + half + "\u001b[m\u001b[K" + half, cause);

            var report = assertDoesNotThrow(() -> Files.readString(Environment.buildFailureLogFile("tpl-dev")));
            for (var secret : List.of(half, lxcHalf, "secretpw", "lxc-secret", "fake-key-body")) {
                assertFalse(report.contains(secret), secret + " in " + report);
                assertTrue(written.stream().noneMatch(w -> w.contains(secret)), "the inbox copy too: " + written);
            }
            assertTrue(report.contains("fetching https://u:<isx:redacted:url-credentials>@host/repo"), report);
            assertFalse(report.contains("\u001b") || report.contains("\u0001") || report.contains("\r"), report);
            assertFalse(written.isEmpty(), "the inbox copy is written");
        });
    }

    @Test
    void stepOutputIncludedInEarlyHostReport(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.instanceMetadataOrThrow("tpl-dev-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "tpl-dev-rebuilding")));
            var cmd = new BuildCommand();
            cmd.incus = incus;

            var cause = new IncusException("prime failed")
                    .withStepOutput("─── prepare output: my-repo ───\nconnection refused\n─── end prepare output: my-repo ───\n\n");

            var earlyContent = new String[1];
            when(incus.instanceMetadata("tpl-dev-rebuilding")).thenAnswer(invocation -> {
                var log = Environment.buildFailureLogFile("tpl-dev");
                earlyContent[0] = Files.readString(log);
                return instance("container", Map.of());
            });

            cmd.reportBuildFailure("tpl-dev-rebuilding", InstanceName.of("tpl-dev"),
                    "Build failed for tpl-dev: prime failed", cause);

            assertTrue(earlyContent[0].contains("connection refused"),
                    "early report (before diagnostics) should contain step output");
        });
    }

    /**
     * SIGTERM mid-build fails it both ways: the exit hook reports it, then the build's own exec
     * fails. The hook claimed it, so the build's thread neither reports it again nor keeps it a
     * second time (#3137).
     */
    @Test
    void anInterruptedBuildIsFailedOnceWhenItsThreadFailsAfterTheHook(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.instanceMetadataOrThrow("tpl-minimal-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "tpl-minimal-rebuilding")));
            when(incus.scanSubvolumes()).thenReturn(Optional.empty());
            when(incus.supportsVirtualMachines()).thenReturn(Optional.of(true));
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            doAnswer(invocation -> {
                cmd.reportInterruptedBuild();
                throw new IncusException("Failed to install packages");
            }).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            var imageDef = new ImageDef();
            imageDef.setName("tpl-minimal");

            var out = bothStreams(() -> assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-minimal", imageDef))));

            assertTrue(out.contains("Build interrupted for tpl-minimal"), out);
            assertFalse(out.contains("Build failed for"), out);
            verify(incus, times(1)).rename(eq("tpl-minimal-rebuilding"), anyString());
            var log = assertDoesNotThrow(() -> Files.readString(Environment.buildFailureLogFile("tpl-minimal")));
            assertTrue(log.contains("Build interrupted"), log);
        });
    }

    /**
     * The exit hook claimed the failure and is still keeping the build when the build's thread
     * fails: the thread waits for it, so a batch's next template does not start under its report.
     */
    @Test
    void theBuildsThreadWaitsForTheExitHookKeepingItsFailure(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.instanceMetadataOrThrow("tpl-minimal-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "tpl-minimal-rebuilding")));
            when(incus.scanSubvolumes()).thenReturn(Optional.empty());
            when(incus.supportsVirtualMachines()).thenReturn(Optional.of(true));
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            var hookKeeping = new CountDownLatch(1);
            var hookKept = new AtomicBoolean();
            var buildReturned = new AtomicBoolean();
            var buildThread = Thread.currentThread();
            doAnswer(invocation -> {
                hookKeeping.countDown();
                // Kept only once the build's thread waits for the hook, or has returned without waiting
                Eventually.await("the build's thread to wait or return", () -> buildReturned.get()
                        || ThreadStack.isIn(buildThread, BuildCommand.FailureHandling.class, "awaitOtherOwner"));
                hookKept.set(true);
                return null;
            }).when(incus).rename(eq("tpl-minimal-rebuilding"), anyString());
            var hook = new Thread(cmd::reportInterruptedBuild);
            doAnswer(invocation -> {
                hook.start();
                assertTrue(hookKeeping.await(10, TimeUnit.SECONDS));
                throw new IncusException("Failed to install packages");
            }).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            var imageDef = new ImageDef();
            imageDef.setName("tpl-minimal");

            var out = bothStreams(() -> assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-minimal", imageDef))));
            boolean keptBeforeReturn = hookKept.get();
            buildReturned.set(true);
            assertDoesNotThrow(() -> hook.join(Duration.ofSeconds(10)));

            assertTrue(keptBeforeReturn, "the build's thread returned while the exit hook was keeping its failure");
            assertFalse(out.contains("Build failed for"), out);
        });
    }

    /** The exit hook that keeps an interrupted build takes its host resources off first, as the build's own failure does. */
    @Test
    void theExitHookTakesHostResourcesOffTheBuildItKeeps(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.instanceMetadataOrThrow("tpl-minimal-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "tpl-minimal-rebuilding")));
            when(incus.scanSubvolumes()).thenReturn(Optional.empty());
            when(incus.supportsVirtualMachines()).thenReturn(Optional.of(true));
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            doAnswer(invocation -> {
                cmd.reportInterruptedBuild();
                throw new BuildCommand.BuildFailedException("tpl-minimal");
            }).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            var imageDef = new ImageDef();
            imageDef.setName("tpl-minimal");
            imageDef.setHostResources(List.of(new ImageDef.HostResource("~/a", "/opt/a", "readonly")));

            assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-minimal", imageDef)));

            var order = inOrder(incus);
            order.verify(incus).devicesRemoveAll(eq("tpl-minimal-rebuilding"),
                    argThat(names -> names.size() == 1 && names.iterator().next().startsWith("hr-")));
            order.verify(incus).rename(eq("tpl-minimal-rebuilding"), anyString());
        });
    }

    /**
     * The build's thread failed first and is keeping its build when the exit hook runs on its own
     * thread: the hook stays silent and waits for it, so the exit does not cut the keeping short (#3137).
     */
    @Test
    void theExitHookWaitsSilentlyForTheBuildsOwnFailureHandling(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.instanceMetadataOrThrow("tpl-minimal-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "tpl-minimal-rebuilding")));
            when(incus.scanSubvolumes()).thenReturn(Optional.empty());
            when(incus.supportsVirtualMachines()).thenReturn(Optional.of(true));
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            doThrow(new IncusException("Failed to install packages")).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            var hook = new AtomicReference<Thread>();
            var hookDoneDuringKeep = new AtomicBoolean(true);
            doAnswer(invocation -> {
                if (hook.get() != null) return null;
                var thread = new Thread(cmd::reportInterruptedBuild);
                hook.set(thread);
                thread.start();
                Eventually.await("the hook to wait or return", () -> !thread.isAlive()
                        || ThreadStack.isIn(thread, BuildCommand.FailureHandling.class, "awaitOtherOwner"));
                hookDoneDuringKeep.set(!thread.isAlive());
                return null;
            }).when(incus).rename(eq("tpl-minimal-rebuilding"), anyString());
            var imageDef = new ImageDef();
            imageDef.setName("tpl-minimal");

            var out = bothStreams(() -> assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-minimal", imageDef))));
            assertDoesNotThrow(() -> hook.get().join(Duration.ofSeconds(10)));

            assertFalse(hookDoneDuringKeep.get(), "the hook returned while the build was still keeping its failure");
            assertFalse(hook.get().isAlive(), "the hook still waits after the build's failure was handled");
            assertTrue(out.contains("Build failed for tpl-minimal"), out);
            assertFalse(out.contains("Build interrupted"), out);
            verify(incus, times(1)).rename(eq("tpl-minimal-rebuilding"), anyString());
        });
    }

    @Test
    void interruptDuringPromotionKeepsTheBuildsOwnReport(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.instanceMetadataOrThrow("tpl-minimal-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "tpl-minimal-rebuilding")));
            when(incus.scanSubvolumes()).thenReturn(Optional.empty());
            when(incus.supportsVirtualMachines()).thenReturn(Optional.of(true));

            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            doThrow(new IncusException("prime failed")
                    .withStepOutput("npm ERR! could not resolve\n"))
                    .when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());

            var called = new AtomicBoolean();
            doAnswer(invocation -> {
                if (called.compareAndSet(false, true)) {
                    cmd.reportInterruptedBuild();
                }
                return null;
            }).when(incus).rename(eq("tpl-minimal-rebuilding"), anyString());

            var imageDef = new ImageDef();
            imageDef.setName("tpl-minimal");

            assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of()));

            var log = Environment.buildFailureLogFile("tpl-minimal");
            var content = assertDoesNotThrow(() -> Files.readString(log));
            // The build's own failure owns the report: the hook leaves it as it is (#3137)
            assertTrue(content.contains("Build failed for tpl-minimal: prime failed"), content);
            assertFalse(content.contains("Build interrupted"), content);
            assertTrue(content.contains("npm ERR! could not resolve"),
                    "host log should still contain step output from the original failure");
        });
    }

    /**
     * A deprecated template still builds, and so does what derives from it, but each build says
     * so, naming the template built (the deprecated parent's own build, then the user's), and
     * once per template however many times it is built in the run (#1195). A template further
     * down, built on the user's, does not repeat it (#1353).
     */
    @Test
    void everyTemplateBuiltOnADeprecatedOneIsNamedOnce(@TempDir Path tmp) throws Exception {
        InitCommandTest.withHome(tmp, () -> {
            var cmd = spy(new BuildCommand());
            cmd.incus = mock(IncusClient.class);
            cmd.yes = true;
            doNothing().when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            var root = new ImageDef();
            root.setName("tpl-root");
            var old = new ImageDef();
            old.setName("tpl-old");
            old.setParent("tpl-root");
            old.setDeprecated("use tpl-new instead");
            var mine = new ImageDef();
            mine.setName("tpl-mine");
            mine.setParent("tpl-old");
            var below = new ImageDef();
            below.setName("tpl-below");
            below.setParent("tpl-mine");
            var defs = Map.of("tpl-root", root, "tpl-old", old, "tpl-mine", mine, "tpl-below", below);

            var said = RecordingOutput.during(() -> {
                cmd.buildSingleImage(root, defs);
                cmd.buildSingleImage(old, defs);
                cmd.buildSingleImage(mine, defs);
                cmd.buildSingleImage(mine, defs);
                cmd.buildSingleImage(below, defs);
            }).lines();

            assertEquals(List.of("tpl-old is deprecated.\nuse tpl-new instead",
                    "tpl-mine derives from tpl-old, which is deprecated.\nuse tpl-new instead"),
                    said.stream().filter(w -> w.contains("deprecated")).toList());
            verify(cmd.incus, times(2)).rename("tpl-mine-rebuilding", "tpl-mine");
            verify(cmd.incus).rename("tpl-below-rebuilding", "tpl-below");
        });
    }

    private static InstanceSubvolumes.Scan scan(Set<String> orphans, Set<String> dangling) {
        var kind = InstanceSubvolumes.Kind.CONTAINER;
        return new InstanceSubvolumes.Scan("cow",
                orphans.stream().map(n -> new InstanceSubvolumes.Ref(kind, n)).collect(Collectors.toSet()),
                dangling.stream().map(n -> new InstanceSubvolumes.Ref(kind, n)).collect(Collectors.toSet()));
    }

    /** A build whose swap cannot succeed fails before building, not after (#717). */
    @Test
    void strandedStorageUnderEitherNameStopsTheBuildBeforeItStarts(@TempDir Path tmp) {
        var cases = List.of(
                scan(Set.of("tpl-minimal"), Set.of()),
                scan(Set.of("tpl-minimal-rebuilding"), Set.of()),
                scan(Set.of(), Set.of("tpl-minimal")),
                scan(Set.of(), Set.of("tpl-minimal-rebuilding")));
        for (var stranded : cases) {
            InitCommandTest.withHome(tmp, () -> {
                var incus = mock(IncusClient.class);
                when(incus.scanSubvolumes()).thenReturn(Optional.of(stranded));
                var cmd = spy(new BuildCommand());
                cmd.incus = incus;
                cmd.yes = true;
                var imageDef = new ImageDef();
                imageDef.setName("tpl-minimal");

                assertThrows(BuildCommand.BuildFailedException.class,
                        () -> cmd.buildSingleImage(imageDef, Map.of("tpl-minimal", imageDef)), stranded.toString());

                verify(cmd, never()).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
                verify(incus, never()).delete(anyString(), anyBoolean());
            });
        }
    }

    @Test
    void anUnrelatedOrphanDoesNotStopTheBuild(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.scanSubvolumes()).thenReturn(Optional.of(scan(Set.of("dev-old"), Set.of())));
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            doNothing().when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            var imageDef = new ImageDef();
            imageDef.setName("tpl-minimal");

            cmd.buildSingleImage(imageDef, Map.of("tpl-minimal", imageDef));

            verify(incus).rename("tpl-minimal-rebuilding", "tpl-minimal");
        });
    }

    /**
     * A multi-template rebuild asks once, up front, and says there everything it would otherwise
     * have said after the answer: which images exist and will be replaced, and which tools a
     * rebuild drops (#911).
     */
    @Test
    void withParentsAsksOnceAndWarnsBeforeTheQuestion(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var parent = new ImageDef();
            parent.setName("tpl-minimal");
            var child = new ImageDef();
            child.setName("tpl-dev");
            child.setParent("tpl-minimal");
            var defs = Map.of("tpl-minimal", parent, "tpl-dev", child);
            var oldChild = new ImageDef();
            oldChild.setName("tpl-dev");
            oldChild.setTools(List.of(new ToolDef.ToolRef("claude")));
            var oldSource = new BuildSource(Map.of("tpl-dev", oldChild), Map.of(), Map.of(), Map.of());

            var incus = mock(IncusClient.class);
            when(incus.exists(anyString())).thenReturn(true);
            when(incus.configGet("tpl-dev", Metadata.BUILD_SOURCE)).thenReturn(oldSource.toJson());
            // The bridge's DNS sends nothing to the proxy, so the batch's proxy check passes
            when(incus.networkConfigGet("incusbr0", "raw.dnsmasq")).thenReturn("");
            var prompts = ScriptedPrompts.lines("y");
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            doReturn(prompts).when(cmd).prompts();
            doNothing().when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());

            // Both streams into one, as a terminal shows them: the warnings are on stderr.
            var text = bothStreams(() -> cmd.buildWithParents(List.of(child), defs));

            prompts.assertFullyConsumed();
            verify(incus).rename("tpl-minimal-rebuilding", "tpl-minimal");
            verify(incus).rename("tpl-dev-rebuilding", "tpl-dev");
            int question = text.indexOf("Build them?");
            assertTrue(question >= 0, text);
            assertTrue(text.indexOf("tpl-minimal and tpl-dev are built already") >= 0
                    && text.indexOf("tpl-minimal and tpl-dev are built already") < question, text);
            assertTrue(text.indexOf("Tools no longer included in tpl-dev: claude") >= 0
                    && text.indexOf("Tools no longer included in tpl-dev: claude") < question, text);
            assertEquals(-1, text.indexOf("Rebuild?"), text);

            // The batch's answer does not carry over to a later build.
            var later = ScriptedPrompts.lines("n");
            doReturn(later).when(cmd).prompts();
            cmd.buildSingleImage(parent, defs);
            later.assertFullyConsumed();
        });
    }

    /** A single-template build still asks before replacing an existing image, and "n" keeps it. */
    @Test
    void singleBuildStillAsksBeforeReplacingAnExistingImage(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var imageDef = new ImageDef();
            imageDef.setName("tpl-minimal");
            var incus = mock(IncusClient.class);
            when(incus.exists(anyString())).thenReturn(true);
            var prompts = ScriptedPrompts.lines("n");
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            doReturn(prompts).when(cmd).prompts();

            cmd.buildSingleImage(imageDef, Map.of("tpl-minimal", imageDef));

            prompts.assertFullyConsumed();
            verify(cmd, never()).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            verify(incus, never()).rename(anyString(), anyString());
        });
    }

    /**
     * {@code isx build X} that has to rebuild an outdated parent first asks once for the whole
     * chain, not "Rebuild?" for the parent and again for X (#1069).
     */
    @Test
    void buildWithAnOutdatedParentAsksOnceForTheChain(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var parent = new ImageDef();
            parent.setName("tpl-minimal");
            var child = new ImageDef();
            child.setName("tpl-dev");
            child.setParent("tpl-minimal");
            var defs = Map.of("tpl-minimal", parent, "tpl-dev", child);

            // Both exist; no build version stamped, so the parent is outdated.
            var incus = mock(IncusClient.class);
            when(incus.exists(anyString())).thenReturn(true);
            var prompts = ScriptedPrompts.lines("y");
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            doReturn(prompts).when(cmd).prompts();
            doNothing().when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());

            cmd.buildChain(child, defs);

            prompts.assertFullyConsumed();
            verify(incus).rename("tpl-minimal-rebuilding", "tpl-minimal");
            verify(incus).rename("tpl-dev-rebuilding", "tpl-dev");
            assertEquals(Set.of("tpl-minimal", "tpl-dev"), cmd.builtInRun);
        });
    }

    /** Declining the chain's one question builds nothing, not even the parent (#1069). */
    @Test
    void decliningTheChainBuildsNothing(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var parent = new ImageDef();
            parent.setName("tpl-minimal");
            var child = new ImageDef();
            child.setName("tpl-dev");
            child.setParent("tpl-minimal");
            var defs = Map.of("tpl-minimal", parent, "tpl-dev", child);

            var incus = mock(IncusClient.class);
            when(incus.exists(anyString())).thenReturn(true);
            var prompts = ScriptedPrompts.lines("n");
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            doReturn(prompts).when(cmd).prompts();

            cmd.buildChain(child, defs);

            prompts.assertFullyConsumed();
            assertEquals(Set.of(), cmd.builtInRun);
            verify(cmd, never()).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            verify(incus, never()).rename(anyString(), anyString());
        });
    }

    /** A chain that replaces nothing asks nothing, as a single build of a missing image does (#1069). */
    @Test
    void aChainOfMissingImagesBuildsWithoutAsking(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var defs = sharedParentDefs();
            var prompts = ScriptedPrompts.lines();
            var cmd = chainCommand(incusBuildingInto(new java.util.HashSet<>()), prompts);

            cmd.buildChain(defs.get("tpl-a"), defs);

            prompts.assertFullyConsumed();
            verify(cmd.incus).rename("tpl-minimal-rebuilding", "tpl-minimal");
            verify(cmd.incus).rename("tpl-a-rebuilding", "tpl-a");
        });
    }

    /**
     * The chain's build counter ends with its chain: {@code isx build --missing} builds one leaf's
     * chain, then a sibling whose parent that chain just built, which is a single build (#1069).
     */
    @Test
    void aSingleBuildAfterAChainShowsNoCounter(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var defs = sharedParentDefs();
            var cmd = chainCommand(incusBuildingInto(new java.util.HashSet<>()), ScriptedPrompts.lines());
            cmd.buildChain(defs.get("tpl-a"), defs);

            var recorder = RecordingOutput.during(() -> cmd.buildChain(defs.get("tpl-b"), defs));

            // One build of one: how a counter is drawn is BuildOutputTest's
            assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.BUILD_HEADER, "tpl-b", "1", "1")),
                    recorder.events(RecordingOutput.Kind.BUILD_HEADER), recorder.events()::toString);
        });
    }

    /** {@code tpl-a} and {@code tpl-b}, both children of {@code tpl-minimal}. */
    private static Map<String, ImageDef> sharedParentDefs() {
        var parent = new ImageDef();
        parent.setName("tpl-minimal");
        var a = new ImageDef();
        a.setName("tpl-a");
        a.setParent("tpl-minimal");
        var b = new ImageDef();
        b.setName("tpl-b");
        b.setParent("tpl-minimal");
        return Map.of("tpl-minimal", parent, "tpl-a", a, "tpl-b", b);
    }

    /** An Incus where only {@code existing} exists, and a build's swap adds its image, up to date. */
    private static IncusClient incusBuildingInto(Set<String> existing) {
        var incus = mock(IncusClient.class);
        when(incus.exists(anyString())).thenAnswer(i -> existing.contains(i.<String>getArgument(0)));
        doAnswer(i -> {
            existing.add(i.getArgument(1));
            return null;
        }).when(incus).rename(anyString(), anyString());
        when(incus.instanceMetadataOrThrow(anyString()))
                .thenReturn(instance("container", Map.of(Metadata.BUILD_VERSION, dev.incusspawn.BuildInfo.instance().version())));
        return incus;
    }

    private static BuildCommand chainCommand(IncusClient incus, ScriptedPrompts prompts) {
        var cmd = spy(new BuildCommand());
        cmd.incus = incus;
        doReturn(prompts).when(cmd).prompts();
        doNothing().when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
        return cmd;
    }

    @Test
    void buildThatFailedBeforeItsInstanceExistedDoesNotTryToRemoveDevices(@TempDir Path tmp) {
        // Otherwise each host resource prints a "failed to remove build device" warning.
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.exists(anyString())).thenReturn(false);
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            doThrow(new IncusException("no vsock")).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            var imageDef = new ImageDef();
            imageDef.setName("tpl-minimal");
            imageDef.setHostResources(List.of(
                    new ImageDef.HostResource("~/a", "/opt/a", "readonly"),
                    new ImageDef.HostResource("~/b", "/opt/b", "overlay")));

            assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-minimal", imageDef)));
            verify(incus, never()).deviceRemove(anyString(), startsWith("hr-"));
            verify(incus, never()).shellExec(eq("tpl-minimal-rebuilding"), eq("umount"), anyString());
        });
    }

    // --- resolveEffectiveWorkdir ---

    @Test
    void resolveEffectiveWorkdirExplicit() {
        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setWorkdir("~/my-project");

        assertEquals("/home/agentuser/my-project",
                BuildCommand.resolveEffectiveWorkdir(imageDef, java.util.Map.of()));
    }

    @Test
    void resolveEffectiveWorkdirFromOwnRepo() {
        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/owner/repo.git");
        repo.setPath("~/repo");

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setRepos(List.of(repo));

        assertEquals("/home/agentuser/repo",
                BuildCommand.resolveEffectiveWorkdir(imageDef, java.util.Map.of()));
    }

    @Test
    void resolveEffectiveWorkdirFromOwnRepoFirstWins() {
        var repo1 = new ImageDef.RepoEntry();
        repo1.setUrl("https://github.com/owner/first.git");
        repo1.setPath("~/first");
        var repo2 = new ImageDef.RepoEntry();
        repo2.setUrl("https://github.com/owner/second.git");
        repo2.setPath("~/second");

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setRepos(List.of(repo1, repo2));

        assertEquals("/home/agentuser/first",
                BuildCommand.resolveEffectiveWorkdir(imageDef, java.util.Map.of()));
    }

    @Test
    void resolveEffectiveWorkdirFromParentRepo() {
        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/owner/repo.git");
        repo.setPath("~/repo");

        var parent = new ImageDef();
        parent.setName("tpl-parent");
        parent.setRepos(List.of(repo));

        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");

        var defs = java.util.Map.of("tpl-parent", parent, "tpl-child", child);
        assertEquals("/home/agentuser/repo",
                BuildCommand.resolveEffectiveWorkdir(child, defs));
    }

    @Test
    void resolveEffectiveWorkdirChildRepoTakesPriority() {
        var parentRepo = new ImageDef.RepoEntry();
        parentRepo.setUrl("https://github.com/owner/parent-repo.git");
        parentRepo.setPath("~/parent-repo");

        var childRepo = new ImageDef.RepoEntry();
        childRepo.setUrl("https://github.com/owner/child-repo.git");
        childRepo.setPath("~/child-repo");

        var parent = new ImageDef();
        parent.setName("tpl-parent");
        parent.setRepos(List.of(parentRepo));

        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");
        child.setRepos(List.of(childRepo));

        var defs = java.util.Map.of("tpl-parent", parent, "tpl-child", child);
        assertEquals("/home/agentuser/child-repo",
                BuildCommand.resolveEffectiveWorkdir(child, defs));
    }

    @Test
    void resolveEffectiveWorkdirNoRepos() {
        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");

        assertNull(BuildCommand.resolveEffectiveWorkdir(imageDef, java.util.Map.of()));
    }

    @Test
    void resolveEffectiveWorkdirExplicitOverridesRepo() {
        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/owner/repo.git");
        repo.setPath("~/repo");

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setWorkdir("~/custom-dir");
        imageDef.setRepos(List.of(repo));

        assertEquals("/home/agentuser/custom-dir",
                BuildCommand.resolveEffectiveWorkdir(imageDef, java.util.Map.of()));
    }

    @Test
    void resolveEffectiveWorkdirParentExplicitBeatsChildRepo() {
        var parentRepo = new ImageDef.RepoEntry();
        parentRepo.setUrl("https://github.com/owner/main.git");
        parentRepo.setPath("~/main");

        var helperRepo = new ImageDef.RepoEntry();
        helperRepo.setUrl("https://github.com/owner/helper.git");
        helperRepo.setPath("~/helper");

        var parent = new ImageDef();
        parent.setName("tpl-parent");
        parent.setRepos(List.of(parentRepo));
        parent.setWorkdir("~/main");

        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");
        child.setRepos(List.of(helperRepo));

        var defs = java.util.Map.of("tpl-parent", parent, "tpl-child", child);
        assertEquals("/home/agentuser/main",
                BuildCommand.resolveEffectiveWorkdir(child, defs));
    }

    @Test
    void resolveEffectiveWorkdirNearestExplicitWins() {
        var grandparent = new ImageDef();
        grandparent.setName("tpl-grandparent");
        grandparent.setWorkdir("~/far");

        var parent = new ImageDef();
        parent.setName("tpl-parent");
        parent.setParent("tpl-grandparent");
        parent.setWorkdir("~/near");

        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");

        var defs = java.util.Map.of("tpl-grandparent", grandparent, "tpl-parent", parent, "tpl-child", child);
        assertEquals("/home/agentuser/near",
                BuildCommand.resolveEffectiveWorkdir(child, defs));
    }

    // --- resolveEffectiveDefaultAction ---

    @Test
    void validateDefaultActionWarningNamesTheTemplate() {
        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setDefaultAction("claude");

        var out = RecordingOutput.during(() ->
                BuildCommand.validateDefaultAction("claude", imageDef, Map.of("tpl-test", imageDef)));
        var warning = out.events(RecordingOutput.Kind.WARN).get(0).msg();
        assertTrue(warning.startsWith("In template 'tpl-test': default-action 'claude'"), warning);
        assertFalse(warning.contains("inherited"), warning);
    }

    @Test
    void validateDefaultActionWarningNamesTheInheritedLayer() {
        var parent = new ImageDef();
        parent.setName("tpl-parent");
        parent.setDefaultAction("claude");
        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");

        var out = RecordingOutput.during(() -> BuildCommand.validateDefaultAction("claude", child,
                Map.of("tpl-parent", parent, "tpl-child", child)));
        var warning = out.events(RecordingOutput.Kind.WARN).get(0).msg();
        assertTrue(warning.startsWith("In template 'tpl-child' (inherited from 'tpl-parent'): "), warning);
    }

    @Test
    void resolveEffectiveDefaultActionExplicit() {
        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setDefaultAction("claude");

        assertEquals("claude",
                BuildCommand.resolveEffectiveDefaultAction(imageDef, java.util.Map.of()));
    }

    @Test
    void resolveEffectiveDefaultActionNone() {
        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");

        assertNull(BuildCommand.resolveEffectiveDefaultAction(imageDef, java.util.Map.of()));
    }

    @Test
    void resolveEffectiveDefaultActionFromParent() {
        var parent = new ImageDef();
        parent.setName("tpl-parent");
        parent.setDefaultAction("claude");

        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");

        var defs = java.util.Map.of("tpl-parent", parent, "tpl-child", child);
        assertEquals("claude",
                BuildCommand.resolveEffectiveDefaultAction(child, defs));
    }

    @Test
    void resolveEffectiveDefaultActionChildOverridesParent() {
        var parent = new ImageDef();
        parent.setName("tpl-parent");
        parent.setDefaultAction("pi");

        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");
        child.setDefaultAction("claude");

        var defs = java.util.Map.of("tpl-parent", parent, "tpl-child", child);
        assertEquals("claude",
                BuildCommand.resolveEffectiveDefaultAction(child, defs));
    }

    /** {@code default-action: -} stops inheriting: the child opens a shell (#2058). */
    @Test
    void resolveEffectiveDefaultActionDashClearsTheParents() {
        var parent = new ImageDef();
        parent.setName("tpl-parent");
        parent.setDefaultAction("claude");

        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");
        child.setDefaultAction("-");

        var grandchild = new ImageDef();
        grandchild.setName("tpl-grandchild");
        grandchild.setParent("tpl-child");

        var defs = java.util.Map.of("tpl-parent", parent, "tpl-child", child, "tpl-grandchild", grandchild);
        assertNull(BuildCommand.resolveEffectiveDefaultAction(child, defs));
        assertNull(BuildCommand.resolveEffectiveDefaultAction(grandchild, defs));
    }



    // --- findDroppedTools ---

    @Test
    void findDroppedToolsDetectsRemovedTool() {
        var oldDef = new ImageDef();
        oldDef.setName("tpl-dev");
        oldDef.setTools(List.of(new ToolDef.ToolRef("podman"), new ToolDef.ToolRef("claude"),
                new ToolDef.ToolRef("gh")));

        var oldSource = new BuildSource(
                Map.of("tpl-dev", oldDef), Map.of(), Map.of(), Map.of());

        var newDef = new ImageDef();
        newDef.setName("tpl-dev");
        newDef.setTools(List.of(new ToolDef.ToolRef("podman"), new ToolDef.ToolRef("gh")));

        var dropped = BuildCommand.findDroppedTools(oldSource.toJson(), newDef, Map.of("tpl-dev", newDef));
        assertEquals(java.util.Set.of("claude"), dropped);
    }

    @Test
    void findDroppedToolsNoChanges() {
        var oldDef = new ImageDef();
        oldDef.setName("tpl-dev");
        oldDef.setTools(List.of(new ToolDef.ToolRef("podman"), new ToolDef.ToolRef("gh")));

        var oldSource = new BuildSource(
                Map.of("tpl-dev", oldDef), Map.of(), Map.of(), Map.of());

        var newDef = new ImageDef();
        newDef.setName("tpl-dev");
        newDef.setTools(List.of(new ToolDef.ToolRef("podman"), new ToolDef.ToolRef("gh")));

        var dropped = BuildCommand.findDroppedTools(oldSource.toJson(), newDef, Map.of("tpl-dev", newDef));
        assertTrue(dropped.isEmpty());
    }

    @Test
    void findDroppedToolsNullBuildSourceReturnsEmpty() {
        var newDef = new ImageDef();
        newDef.setName("tpl-dev");
        newDef.setTools(List.of(new ToolDef.ToolRef("podman")));

        var dropped = BuildCommand.findDroppedTools(null, newDef, Map.of("tpl-dev", newDef));
        assertTrue(dropped.isEmpty());
    }

    @Test
    void findDroppedToolsEmptyBuildSourceReturnsEmpty() {
        var newDef = new ImageDef();
        newDef.setName("tpl-dev");

        var dropped = BuildCommand.findDroppedTools("", newDef, Map.of("tpl-dev", newDef));
        assertTrue(dropped.isEmpty());
    }

    @Test
    void findDroppedToolsConsidersParentChain() {
        // Old build had claude in tpl-dev
        var oldDev = new ImageDef();
        oldDev.setName("tpl-dev");
        oldDev.setTools(List.of(new ToolDef.ToolRef("podman"), new ToolDef.ToolRef("claude")));

        var oldSource = new BuildSource(
                Map.of("tpl-dev", oldDev), Map.of(), Map.of(), Map.of());

        // New definitions: claude removed from tpl-dev but added in child tpl-mydev
        var newMinimal = new ImageDef();
        newMinimal.setName("tpl-minimal");
        newMinimal.setImage("images:fedora/44");

        var newDev = new ImageDef();
        newDev.setName("tpl-dev");
        newDev.setParent("tpl-minimal");
        newDev.setTools(List.of(new ToolDef.ToolRef("podman")));

        var newMydev = new ImageDef();
        newMydev.setName("tpl-mydev");
        newMydev.setParent("tpl-dev");
        newMydev.setTools(List.of(new ToolDef.ToolRef("claude")));

        var defs = Map.of(
                "tpl-minimal", newMinimal,
                "tpl-dev", newDev,
                "tpl-mydev", newMydev);

        // When rebuilding tpl-dev, claude IS dropped (child doesn't count)
        var droppedFromDev = BuildCommand.findDroppedTools(oldSource.toJson(), newDev, defs);
        assertEquals(java.util.Set.of("claude"), droppedFromDev);

        // When rebuilding tpl-mydev with same old source, claude is NOT dropped (it's in mydev)
        var droppedFromMydev = BuildCommand.findDroppedTools(oldSource.toJson(), newMydev, defs);
        assertTrue(droppedFromMydev.isEmpty());
    }

    @Test
    void findDroppedToolsMultipleDefinitionsInOldSource() {
        // Old build stored definitions for the whole chain
        var oldMinimal = new ImageDef();
        oldMinimal.setName("tpl-minimal");
        oldMinimal.setTools(List.of(new ToolDef.ToolRef("tmux")));

        var oldDev = new ImageDef();
        oldDev.setName("tpl-dev");
        oldDev.setTools(List.of(new ToolDef.ToolRef("podman"), new ToolDef.ToolRef("claude")));

        var oldDefs = new LinkedHashMap<String, ImageDef>();
        oldDefs.put("tpl-minimal", oldMinimal);
        oldDefs.put("tpl-dev", oldDev);

        var oldSource = new BuildSource(oldDefs, Map.of(), Map.of(), Map.of());

        // New: tpl-dev dropped claude, tmux still inherited from parent
        var newMinimal = new ImageDef();
        newMinimal.setName("tpl-minimal");
        newMinimal.setImage("images:fedora/44");
        newMinimal.setTools(List.of(new ToolDef.ToolRef("tmux")));

        var newDev = new ImageDef();
        newDev.setName("tpl-dev");
        newDev.setParent("tpl-minimal");
        newDev.setTools(List.of(new ToolDef.ToolRef("podman")));

        var defs = Map.of("tpl-minimal", newMinimal, "tpl-dev", newDev);

        var dropped = BuildCommand.findDroppedTools(oldSource.toJson(), newDev, defs);
        assertEquals(java.util.Set.of("claude"), dropped,
                "claude should be detected as dropped; tmux and podman remain");
    }

    static ToolSetup simpleToolSetup(String toolName) {
        return new ToolSetup() {
            @Override public String name() { return toolName; }
            @Override public void install(Container container, java.util.Map<String, String> params) {}
        };
    }

    @Test
    void shellQuoteWrapsInSingleQuotes() {
        assertEquals("'hello'", Container.shellQuote("hello"));
    }

    @Test
    void shellQuoteEscapesSingleQuotes() {
        assertEquals("'it'\"'\"'s'", Container.shellQuote("it's"));
    }

    @Test
    void shellQuoteHandlesEmpty() {
        assertEquals("''", Container.shellQuote(""));
    }

    @Test
    void shouldSkipDueToFailedParentDirectParent() {
        var parent = new ImageDef();
        parent.setName("tpl-parent");

        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");

        var defs = java.util.Map.of("tpl-parent", parent, "tpl-child", child);
        var failedBuilds = new java.util.HashSet<String>();
        failedBuilds.add("tpl-parent");

        var cmd = new BuildCommand();
        assertTrue(cmd.shouldSkipDueToFailedParent(child, defs, failedBuilds),
                "Child should be skipped when parent failed");
    }

    @Test
    void shouldSkipDueToFailedParentGrandparent() {
        var grandparent = new ImageDef();
        grandparent.setName("tpl-grandparent");

        var parent = new ImageDef();
        parent.setName("tpl-parent");
        parent.setParent("tpl-grandparent");

        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");

        var defs = java.util.Map.of(
                "tpl-grandparent", grandparent,
                "tpl-parent", parent,
                "tpl-child", child);
        var failedBuilds = new java.util.HashSet<String>();
        failedBuilds.add("tpl-grandparent");

        var cmd = new BuildCommand();
        assertTrue(cmd.shouldSkipDueToFailedParent(child, defs, failedBuilds),
                "Child should be skipped when grandparent failed");
    }

    @Test
    void shouldSkipDueToFailedParentNoFailures() {
        var parent = new ImageDef();
        parent.setName("tpl-parent");

        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");

        var defs = java.util.Map.of("tpl-parent", parent, "tpl-child", child);
        var failedBuilds = new java.util.HashSet<String>();

        var cmd = new BuildCommand();
        assertFalse(cmd.shouldSkipDueToFailedParent(child, defs, failedBuilds),
                "Child should not be skipped when no failures");
    }

    @Test
    void shouldSkipDueToFailedParentUnrelatedFailure() {
        var parent = new ImageDef();
        parent.setName("tpl-parent");

        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");

        var unrelated = new ImageDef();
        unrelated.setName("tpl-unrelated");

        var defs = java.util.Map.of(
                "tpl-parent", parent,
                "tpl-child", child,
                "tpl-unrelated", unrelated);
        var failedBuilds = new java.util.HashSet<String>();
        failedBuilds.add("tpl-unrelated");

        var cmd = new BuildCommand();
        assertFalse(cmd.shouldSkipDueToFailedParent(child, defs, failedBuilds),
                "Child should not be skipped when only unrelated template failed");
    }

    @Test
    void shouldSkipDueToFailedParentRootImage() {
        var root = new ImageDef();
        root.setName("tpl-root");
        root.setImage("fedora/41");

        var defs = java.util.Map.of("tpl-root", root);
        var failedBuilds = new java.util.HashSet<String>();

        var cmd = new BuildCommand();
        assertFalse(cmd.shouldSkipDueToFailedParent(root, defs, failedBuilds),
                "Root image should never be skipped due to parent");
    }

    /** An instance's metadata as Incus reports it: its type ({@code container} or {@code virtual-machine}) and config. */
    private static io.hyperfoil.tools.jjq.value.JqObject instance(String type, Map<String, String> config) {
        var cfg = io.hyperfoil.tools.jjq.value.JqObject.builder(config.size());
        config.forEach(cfg::put);
        return io.hyperfoil.tools.jjq.value.JqObject.builder(2).put("type", type).put("config", cfg.build()).build();
    }

    /** An Incus whose container {@code name} has these stamps. */
    private static IncusClient stamped(String name, Map<String, String> stamps) {
        var incus = mock(IncusClient.class);
        when(incus.instanceMetadataOrThrow(name)).thenReturn(instance("container", stamps));
        return incus;
    }

    private static boolean outdated(IncusClient incus, ImageDef imageDef) {
        return BuildCommand.isImageOutdated(imageDef.getName(), imageDef, incus,
                mock(dev.incusspawn.tool.ToolDefLoader.class));
    }

    private static ImageDef def(String name, String parent) {
        var imageDef = new ImageDef();
        imageDef.setName(name);
        imageDef.setParent(parent);
        return imageDef;
    }

    @Test
    void isImageOutdatedDifferentVersion() {
        var imageDef = def("tpl-test", null);
        assertTrue(outdated(stamped("tpl-test", Map.of(Metadata.BUILD_VERSION, "0.0.1")),
                imageDef), "Image with different version should be outdated");
    }

    @Test
    void isImageOutdatedMissingVersion() {
        var imageDef = def("tpl-test", null);
        assertTrue(outdated(stamped("tpl-test", Map.of(Metadata.BUILD_VERSION, "")),
                imageDef), "Image with missing version should be outdated");
        // Never stamped at all: a build with no recorded version.
        assertTrue(outdated(stamped("tpl-test", Map.of()), imageDef));
    }

    @Test
    void isImageOutdatedSameVersionNoDefinitionChange() {
        var imageDef = def("tpl-test", null);
        assertFalse(outdated(stamped("tpl-test", Map.of(Metadata.BUILD_VERSION, dev.incusspawn.BuildInfo.instance().version(),
                        Metadata.DEFINITION_SHA, "")), imageDef),
                "Image with same version and no definition SHA should not be outdated");
    }

    @Test
    void isImageOutdatedDefinitionChanged() {
        var imageDef = def("tpl-test", null);
        assertTrue(outdated(stamped("tpl-test", Map.of(Metadata.BUILD_VERSION, dev.incusspawn.BuildInfo.instance().version(),
                        Metadata.DEFINITION_SHA, "old-sha-123")), imageDef),
                "Image with changed definition should be outdated");
    }

    @Test
    void isImageOutdatedWithAMatchingDefinitionIsCurrent() {
        var imageDef = def("tpl-test", null);
        assertFalse(outdated(stamped("tpl-test", Map.of(Metadata.BUILD_VERSION, dev.incusspawn.BuildInfo.instance().version(),
                        Metadata.DEFINITION_SHA, imageDef.contentFingerprint(Map.of()))),
                imageDef));
    }

    /**
     * {@code --out-of-sync} judges a template by {@link TemplateStaleness}'s rules: all its own
     * stamps in one read, and its parent's in a second, made only when the template is otherwise
     * current (#1115, #1130).
     */
    @Test
    void isImageOutdatedReadsItsStampsOnceAndItsParentOnlyWhenOtherwiseCurrent() {
        var parent = def("tpl-parent", null);
        var child = def("tpl-child", "tpl-parent");

        var old = stamped("tpl-child", Map.of(Metadata.BUILD_VERSION, "0.0.1", Metadata.CREATED, "2026-10-01T10:00:00"));
        assertTrue(outdated(old, child));
        verify(old).instanceMetadataOrThrow("tpl-child");
        verifyNoMoreInteractions(old);

        var current = stamped("tpl-child", Map.of(Metadata.BUILD_VERSION, dev.incusspawn.BuildInfo.instance().version(),
                Metadata.CREATED, "2026-10-01T10:00:00"));
        when(current.instanceMetadataOrThrow("tpl-parent"))
                .thenReturn(instance("container", Map.of(Metadata.CREATED, "2026-09-30T10:00:00")));
        assertFalse(outdated(current, child));
        verify(current).instanceMetadataOrThrow("tpl-child");
        verify(current).instanceMetadataOrThrow("tpl-parent");
        verifyNoMoreInteractions(current);
    }

    /**
     * A template whose parent was built after it is out of sync, as the TUI's {@code ↑} says:
     * it was copied from the parent's earlier build (#1130). Equal or unknown times are not, nor
     * is a parent that is not built.
     */
    @Test
    void isImageOutdatedWhenItsParentWasBuiltAfterIt() {
        var parent = def("tpl-parent", null);
        var child = def("tpl-child", "tpl-parent");
        var incus = stamped("tpl-child", Map.of(Metadata.BUILD_VERSION, dev.incusspawn.BuildInfo.instance().version(),
                Metadata.CREATED, "2026-10-01T10:00:00"));

        for (var parentBuilt : List.of("2026-10-01T11:00:00", "2026-10-01T10:00:00", "")) {
            when(incus.instanceMetadataOrThrow("tpl-parent"))
                    .thenReturn(instance("container", Map.of(Metadata.CREATED, parentBuilt)));
            assertEquals(parentBuilt.startsWith("2026-10-01T11"), outdated(incus, child), parentBuilt);
        }

        when(incus.instanceMetadataOrThrow("tpl-parent")).thenReturn(null);
        assertFalse(outdated(incus, child), "a parent that is not built was not rebuilt");
    }

    /**
     * A VM over a container parent ({@code tpl-isx-vm} over {@code tpl-isx}) is built from the
     * definitions, not copied, so rebuilding the parent leaves it current: {@code --out-of-sync}
     * must not rebuild it, for minutes, after every rebuild of the parent (#1130 review).
     */
    @Test
    void aTemplateOfAnotherMachineTypeThanItsParentIsNotOutdatedByItsRebuild() {
        var parent = def("tpl-isx", null);
        var child = def("tpl-isx-vm", "tpl-isx");
        child.setType("vm");
        var incus = mock(IncusClient.class);
        when(incus.instanceMetadataOrThrow("tpl-isx-vm")).thenReturn(instance("virtual-machine", Map.of(
                Metadata.BUILD_VERSION, dev.incusspawn.BuildInfo.instance().version(),
                Metadata.CREATED, "2026-10-01T10:00:00")));
        when(incus.instanceMetadataOrThrow("tpl-isx"))
                .thenReturn(instance("container", Map.of(Metadata.CREATED, "2026-10-07T10:00:00")));

        assertFalse(outdated(incus, child));
    }

    /** An unpinned root as loaded from its YAML: the built-in base image tag is only a fallback. */
    private static ImageDef trackedRoot() {
        var root = def("tpl-minimal", null);
        root.setImage("isx-base");
        root.setImageUrl("https://github.com/Sanne/incus-spawn-images/releases/download/{tag}/fedora-44-{arch}.tar.xz");
        root.setImageTag("fedora-44-20261009");
        root.setImageSha256(Map.of("x86_64", "builtin-sha"));
        return root;
    }

    /**
     * A build that tracks a base image newer than the built-in tag stamps the definition it was
     * given, so the next look at that same definition finds it unchanged; before, the stamp
     * folded in the tracked tag and no rebuild could clear the mark (#1244).
     */
    @Test
    void aRootBuiltOnANewerTrackedBaseImageIsCurrentAfterwards(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var releases = mock(BaseImageReleases.class);
            var latest = new BaseImageReleases.Release("fedora-44-20261010", "2026-10-10", "sums", null);
            try {
                when(releases.fetchReleases()).thenReturn(List.of(latest));
                when(releases.fetchChecksums(eq(latest), anyString(), any())).thenReturn(new BaseImageReleases.Checksums(
                        Map.of("x86_64", "tracked-sha", "aarch64", "tracked-sha"), Map.of()));
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
            var incus = mock(IncusClient.class);
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.toolDefLoader = mock(ToolDefLoader.class);
            doReturn(releases).when(cmd).baseImageReleases(anyString());

            var root = trackedRoot();
            var base = cmd.resolveTrackedBaseImage(root);
            assertEquals("fedora-44-20261010", base.tag(), "the build downloads the newest release");
            assertEquals(Map.of("x86_64", "tracked-sha", "aarch64", "tracked-sha"), base.sha256());
            cmd.stampBuildVersion("tpl-minimal", root, Map.of());

            @SuppressWarnings("unchecked")
            var updates = (ArgumentCaptor<Map<String, Object>>) (Object) ArgumentCaptor.forClass(Map.class);
            verify(incus).configUpdate(eq("tpl-minimal"), updates.capture());
            var stamp = (String) updates.getValue().get(Metadata.DEFINITION_SHA);
            var reloaded = trackedRoot();
            assertFalse(TemplateStaleness.definitionChanged(stamp, reloaded, Map.of()),
                    "the definition did not change, only a newer base image was published");
            assertFalse(outdated(stamped("tpl-minimal", Map.of(
                            Metadata.BUILD_VERSION, dev.incusspawn.BuildInfo.instance().version(),
                            Metadata.DEFINITION_SHA, stamp)),
                    reloaded), "--out-of-sync must not rebuild it again");
        });
    }

    /** An unpinned VM root as loaded from its YAML. */
    private static ImageDef trackedVmRoot() {
        var root = trackedRoot();
        root.setVmImageUrl("https://github.com/Sanne/incus-spawn-images/releases/download/{tag}/fedora-44-{arch}-vm-direct.tar.xz");
        root.setVmImageSha256(Map.of("x86_64", "builtin-vm-sha", "aarch64", "builtin-vm-sha"));
        return root;
    }

    private static BuildCommand trackingAgainst(BaseImageReleases.Release latest, BaseImageReleases.Checksums sums) {
        var releases = mock(BaseImageReleases.class);
        try {
            when(releases.fetchReleases()).thenReturn(List.of(latest));
            when(releases.fetchChecksums(eq(latest), anyString(), any())).thenReturn(sums);
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        var cmd = spy(new BuildCommand());
        doReturn(releases).when(cmd).baseImageReleases(anyString());
        return cmd;
    }

    /**
     * An unpinned build follows the built-in's line alone (#1994): a release of another Fedora
     * or of a channel, even the first GitHub lists, is never taken by itself.
     */
    @Test
    void aTrackedBuildStaysOnTheBuiltInsLine() throws Exception {
        var otherFedora = new BaseImageReleases.Release("fedora-45-20261111", "2026-11-11", "sums", null);
        var channel = new BaseImageReleases.Release("fedora-44-next-20261105", "2026-11-05", "sums", null);
        var sameLine = new BaseImageReleases.Release("fedora-44-20261020", "2026-10-20", "sums", null);
        var releases = mock(BaseImageReleases.class);
        when(releases.fetchReleases()).thenReturn(List.of(otherFedora, channel, sameLine));
        when(releases.fetchChecksums(eq(sameLine), anyString(), any())).thenReturn(new BaseImageReleases.Checksums(
                Map.of("x86_64", "tracked-sha", "aarch64", "tracked-sha"), Map.of()));
        var cmd = spy(new BuildCommand());
        doReturn(releases).when(cmd).baseImageReleases(anyString());

        assertEquals("fedora-44-20261020", cmd.resolveTrackedBaseImage(trackedRoot()).tag());

        // Nothing newer on its line: the built-in, whatever else is listed
        var onlyOthers = mock(BaseImageReleases.class);
        when(onlyOthers.fetchReleases()).thenReturn(List.of(otherFedora, channel));
        var cmd2 = spy(new BuildCommand());
        doReturn(onlyOthers).when(cmd2).baseImageReleases(anyString());
        assertEquals("fedora-44-20261009", cmd2.resolveTrackedBaseImage(trackedRoot()).tag());
        verify(onlyOthers, never()).fetchChecksums(any(), anyString(), any());
    }

    /**
     * A newer release without the VM image the definition names (every release before #1255
     * lacks -vm-direct) leaves the VM on the built-in release: its tag and its checksum together.
     * Pairing the built-in checksum with the newer tag downloaded a file that could never match.
     */
    @Test
    void aTrackedReleaseWithoutTheVmImageKeepsTheVmOnTheBuiltInRelease() {
        var latest = new BaseImageReleases.Release("fedora-44-20261020", "2026-10-20", "sums", null);
        var cmd = trackingAgainst(latest, new BaseImageReleases.Checksums(
                Map.of("x86_64", "tracked-sha", "aarch64", "tracked-sha"), Map.of()));

        var base = cmd.resolveTrackedBaseImage(trackedVmRoot());

        assertEquals("fedora-44-20261020", base.tag(), "the container image still tracks the newest release");
        assertEquals("fedora-44-20261009", base.vmTag(), "the VM image is fetched from the release its checksum is of");
        assertEquals(Map.of("x86_64", "builtin-vm-sha", "aarch64", "builtin-vm-sha"), base.vmSha256());
    }

    @Test
    void aTrackedReleaseWithTheVmImageMovesTheVmToo() {
        var latest = new BaseImageReleases.Release("fedora-44-20261020", "2026-10-20", "sums", "sums-v2");
        var cmd = trackingAgainst(latest, new BaseImageReleases.Checksums(
                Map.of("x86_64", "tracked-sha", "aarch64", "tracked-sha"),
                Map.of("x86_64", "tracked-vm-sha", "aarch64", "tracked-vm-sha")));

        var base = cmd.resolveTrackedBaseImage(trackedVmRoot());

        assertEquals("fedora-44-20261020", base.vmTag());
        assertEquals(Map.of("x86_64", "tracked-vm-sha", "aarch64", "tracked-vm-sha"), base.vmSha256());
    }

    /** Stops a build at its base image, once the download it asked for has been recorded. */
    private static final class AtTheBaseImage extends RuntimeException {}

    /** Builds {@code target} with {@code cmd}, stopping at its base image download. */
    private static void buildToTheBaseImage(BuildCommand cmd, ImageDef target, Map<String, ImageDef> defs, Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.scanSubvolumes()).thenReturn(Optional.empty());
            when(incus.supportsVirtualMachines()).thenReturn(Optional.of(true));
            cmd.incus = incus;
            cmd.yes = true;
            cmd.toolDefLoader = mock(ToolDefLoader.class);
            doThrow(new AtTheBaseImage()).when(cmd).downloadAndAliasImage(anyString(), anyString(), any(), any(), any());
            assertThrows(BuildCommand.BuildFailedException.class, () -> cmd.buildSingleImage(target, defs));
        });
    }

    /**
     * A child built as another machine type than its parent is built from scratch on its root's
     * base image: the root's URL with the release the root tracks and that release's checksum,
     * never the child's own empty tag and checksum.
     */
    @Test
    void aTypeChangeBuildDownloadsTheRootsTrackedBaseImage(@TempDir Path tmp) {
        var latest = new BaseImageReleases.Release("fedora-44-20261020", "2026-10-20", "sums", null);
        var cmd = trackingAgainst(latest, new BaseImageReleases.Checksums(
                Map.of("x86_64", "tracked-sha", "aarch64", "tracked-sha"), Map.of()));
        var root = trackedRoot();
        var child = def("tpl-child", "tpl-minimal");
        child.setType("vm");

        buildToTheBaseImage(cmd, child, Map.of("tpl-minimal", root, "tpl-child", child), tmp);

        verify(cmd).downloadAndAliasImage("isx-base", root.getImageUrl(),
                Map.of("x86_64", "tracked-sha", "aarch64", "tracked-sha"), "fedora-44-20261020", root);
    }

    /** A VM built from the root's vm_image_url still hears that its pinned base image has a newer release. */
    @Test
    void aVmBuildFromItsVmImageUrlWarnsOfAnOutdatedPin(@TempDir Path tmp) {
        var root = trackedVmRoot();
        root.setType("vm");
        root.setPinned(true);
        root.setImageTag("fedora-45-20260101");
        var cmd = spy(new BuildCommand());

        var recorded = dev.incusspawn.util.RecordingOutput.during(
                () -> buildToTheBaseImage(cmd, root, Map.of("tpl-minimal", root), tmp));

        assertTrue(recorded.events().stream().anyMatch(e -> e.kind() == dev.incusspawn.util.RecordingOutput.Kind.WARN
                && e.msg().startsWith("Base image is pinned to fedora-45-20260101")), recorded.events().toString());
        verify(cmd).downloadAndAliasImage(eq(BuildCommand.vmImageAlias("isx-base", root.getVmImageUrl())),
                eq(root.getVmImageUrl()), any(), any(), eq(root));
        verify(cmd, times(1)).downloadAndAliasImage(anyString(), anyString(), any(), any(), any());
    }

    /** Asking Incus failing is not "the parent is not built": it is thrown, never read as current. */
    @Test
    void aParentThatCannotBeReadFailsTheCheck() {
        var parent = def("tpl-parent", null);
        var child = def("tpl-child", "tpl-parent");
        var incus = stamped("tpl-child", Map.of(Metadata.BUILD_VERSION, dev.incusspawn.BuildInfo.instance().version(),
                Metadata.CREATED, "2026-10-01T10:00:00"));
        when(incus.instanceMetadataOrThrow("tpl-parent")).thenThrow(new IncusException("HTTP 500"));

        assertThrows(IncusException.class, () -> outdated(incus, child));
    }

    // --- default-action sync after every build (#284) ---

    private static Map<String, ImageDef> parentAndChild(String parentDefaultAction) throws Exception {
        var parent = ImageDef.parseYaml("name: tpl-parent\npackages: [git]\n"
                + (parentDefaultAction != null ? "default-action: " + parentDefaultAction + "\n" : ""));
        var child = ImageDef.parseYaml("name: tpl-child\nparent: tpl-parent\n");
        return Map.of("tpl-parent", parent, "tpl-child", child);
    }

    /**
     * {@code name} as {@code GET /1.0/instances?recursion=1} lists a template this isx built
     * from {@code defs}, stamped with {@code defaultAction}.
     */
    private static io.hyperfoil.tools.jjq.value.JqObject template(String name, Map<String, ImageDef> defs,
            String defaultAction) {
        return template(name, defs, defaultAction, Map.of());
    }

    private static io.hyperfoil.tools.jjq.value.JqObject template(String name, Map<String, ImageDef> defs,
            String defaultAction, Map<String, String> configOverrides) {
        var built = new LinkedHashMap<String, ImageDef>();
        BuildCommand.definitionChain(defs.get(name), defs).forEach(d -> built.put(d.getName(), d));
        var config = io.hyperfoil.tools.jjq.value.JqObject.builder(8)
                .put(Metadata.TYPE, Metadata.TYPE_BASE)
                .put(Metadata.BUILD_VERSION, dev.incusspawn.BuildInfo.instance().version())
                .put(Metadata.DEFINITION_SHA, defs.get(name).contentFingerprint(Map.of()))
                .put(Metadata.BUILD_SOURCE, new BuildSource(built, null, null, null).toJson());
        if (defaultAction != null) config.put(Metadata.DEFAULT_ACTION, defaultAction);
        configOverrides.forEach(config::put);
        return io.hyperfoil.tools.jjq.value.JqObject.builder(2)
                .put("name", name)
                .put("config", config.build())
                .build();
    }

    private static BuildCommand commandListing(IncusClient incus,
            io.hyperfoil.tools.jjq.value.JqValue... instances) {
        var list = io.hyperfoil.tools.jjq.value.JqArray.arrayBuilder();
        for (var instance : instances) {
            list.add(instance);
        }
        when(incus.listJsonConfig()).thenReturn(list.build());
        var cmd = new BuildCommand();
        cmd.incus = incus;
        cmd.toolDefLoader = mock(ToolDefLoader.class);
        return cmd;
    }

    /**
     * default-action is left out of the fingerprint, so editing it never rebuilds anything:
     * the build still has to bring the stamp of every template in line, inherited values included.
     */
    @Test
    void editedDefaultActionReachesTemplatesTheBuildDidNotRebuild() throws Exception {
        var defs = parentAndChild("claude");
        var incus = mock(IncusClient.class);
        var cmd = commandListing(incus,
                template("tpl-parent", defs, null),
                template("tpl-child", defs, "codex"));

        cmd.syncDefaultActions(defs);

        verify(incus).configSet("tpl-parent", Metadata.DEFAULT_ACTION, "claude");
        verify(incus).configSet("tpl-child", Metadata.DEFAULT_ACTION, "claude");
    }

    /** A listing Incus cannot give is a warning; a bug in the sync itself is not hidden as one. */
    @Test
    void onlyAnIncusFailureIsAWarningWhenTheListingCannotBeRead() throws Exception {
        var defs = parentAndChild("claude");
        var incus = mock(IncusClient.class);
        var cmd = commandListing(incus);
        doThrow(new dev.incusspawn.incus.IncusException("down")).when(incus).listJsonConfig();
        cmd.syncDefaultActions(defs);
        verify(incus, never()).configSet(anyString(), anyString(), anyString());

        doThrow(new NullPointerException("a bug")).when(incus).listJsonConfig();
        org.junit.jupiter.api.Assertions.assertThrows(NullPointerException.class, () -> cmd.syncDefaultActions(defs));
    }

    @Test
    void removedDefaultActionIsUnstamped() throws Exception {
        var defs = parentAndChild(null);
        var incus = mock(IncusClient.class);
        var cmd = commandListing(incus,
                template("tpl-parent", defs, "claude"),
                template("tpl-child", defs, null));

        cmd.syncDefaultActions(defs);

        verify(incus).configUnset("tpl-parent", Metadata.DEFAULT_ACTION);
        verify(incus, never()).configUnset(eq("tpl-child"), anyString());
    }

    /** A child's {@code default-action: -} unstamps it, so the layer-gone fallback is a shell too. */
    @Test
    void clearedDefaultActionIsUnstamped() throws Exception {
        var parent = ImageDef.parseYaml("name: tpl-parent\npackages: [git]\ndefault-action: claude\n");
        var child = ImageDef.parseYaml("name: tpl-child\nparent: tpl-parent\ndefault-action: -\n");
        var defs = Map.of("tpl-parent", parent, "tpl-child", child);
        var incus = mock(IncusClient.class);
        var cmd = commandListing(incus,
                template("tpl-parent", defs, "claude"),
                template("tpl-child", defs, "claude"));

        cmd.syncDefaultActions(defs);

        verify(incus).configUnset("tpl-child", Metadata.DEFAULT_ACTION);
        verify(incus, never()).configSet(eq("tpl-child"), anyString(), anyString());
    }

    /** One list request covers every template, and a current stamp costs no write. */
    @Test
    void currentStampsAndNonTemplatesAreLeftAlone() throws Exception {
        var defs = parentAndChild("claude");
        var incus = mock(IncusClient.class);
        var clone = template("tpl-child", defs, null, Map.of(Metadata.TYPE, Metadata.TYPE_CLONE));
        var cmd = commandListing(incus, template("tpl-parent", defs, "claude"), clone);

        cmd.syncDefaultActions(defs);

        verify(incus).listJsonConfig();
        verifyNoMoreInteractions(incus);
    }

    /** An outdated template keeps the stamp matching what it has installed until it is rebuilt. */
    @Test
    void outdatedTemplateKeepsItsStamp() throws Exception {
        var defs = parentAndChild("claude");
        var incus = mock(IncusClient.class);
        var outdated = template("tpl-parent", defs, null, Map.of(Metadata.DEFINITION_SHA, "old-sha"));
        var cmd = commandListing(incus, outdated);

        cmd.syncDefaultActions(defs);

        verify(incus, never()).configSet(anyString(), anyString(), anyString());
    }

    /** A project-local definition must not reach a same-named template built from elsewhere (#765). */
    @Test
    void templateBuiltFromAnotherProjectKeepsItsStamp() throws Exception {
        var defs = parentAndChild(null);
        var incus = mock(IncusClient.class);
        var cmd = commandListing(incus, template("tpl-parent", parentAndChild(null), "codex"));
        defs.get("tpl-parent").setProjectRoot(Path.of("/home/user/cloned-repo"));

        cmd.syncDefaultActions(defs);

        verify(incus, never()).configUnset(anyString(), anyString());
    }

    /**
     * A child inherits its default-action, so it must have been built from the parent as it
     * stands: one built before the parent added a tool would be stamped with a tool it lacks.
     */
    @Test
    void childBuiltFromAnOlderParentKeepsItsStamp() throws Exception {
        var builtFrom = parentAndChild(null);
        var defs = new LinkedHashMap<>(parentAndChild("codex"));
        defs.put("tpl-parent", ImageDef.parseYaml(
                "name: tpl-parent\npackages: [git, nodejs]\ndefault-action: codex\n"));
        var incus = mock(IncusClient.class);
        var cmd = commandListing(incus,
                template("tpl-parent", defs, null),
                template("tpl-child", builtFrom, null));

        cmd.syncDefaultActions(defs);

        verify(incus).configSet("tpl-parent", Metadata.DEFAULT_ACTION, "codex");
        verify(incus, never()).configSet(eq("tpl-child"), anyString(), anyString());
    }

    /** With a parent's definition gone, the inherited value is unknown: the stamp is the fallback. */
    @Test
    void childWhoseParentDefinitionIsGoneKeepsItsStamp() throws Exception {
        var builtFrom = parentAndChild("claude");
        var incus = mock(IncusClient.class);
        var cmd = commandListing(incus, template("tpl-child", builtFrom, "claude"));

        cmd.syncDefaultActions(Map.of("tpl-child", builtFrom.get("tpl-child")));

        verify(incus, never()).configUnset(anyString(), anyString());
    }

    /** A project-local parent override must not reach a child built from the user's definitions (#765). */
    @Test
    void projectLocalParentOverrideDoesNotReachTemplatesBuiltElsewhere() throws Exception {
        var builtFrom = parentAndChild(null);
        var defs = new LinkedHashMap<>(parentAndChild("codex"));
        defs.get("tpl-parent").setProjectRoot(Path.of("/home/user/cloned-repo"));
        var incus = mock(IncusClient.class);
        var cmd = commandListing(incus, template("tpl-child", builtFrom, null));

        cmd.syncDefaultActions(defs);

        verify(incus, never()).configSet(anyString(), anyString(), anyString());
    }

    @Test
    void parentCycleEndsTheWalk() throws Exception {
        var defs = Map.of(
                "tpl-a", ImageDef.parseYaml("name: tpl-a\nparent: tpl-b\n"),
                "tpl-b", ImageDef.parseYaml("name: tpl-b\nparent: tpl-a\ndefault-action: claude\n"));
        assertNull(BuildCommand.definitionChain(defs.get("tpl-a"), defs));
    }

    /** A template stamped by another isx build may differ in what it installed: it waits for its rebuild. */
    @Test
    void templateBuiltByAnotherIsxVersionKeepsItsStamp() throws Exception {
        var defs = parentAndChild("claude");
        var incus = mock(IncusClient.class);
        var older = template("tpl-parent", defs, null, Map.of(Metadata.BUILD_VERSION, "0.0.1-older"));
        var cmd = commandListing(incus, older);

        cmd.syncDefaultActions(defs);

        verify(incus, never()).configSet(anyString(), anyString(), anyString());
    }

    /**
     * An unrelated template whose tool parameters no longer validate must not fail the build
     * that triggered the sync, nor stop the other templates from being synced.
     */
    @Test
    void templateThatNoLongerValidatesDoesNotFailTheBuild() throws Exception {
        var defs = new LinkedHashMap<>(parentAndChild("claude"));
        var broken = ImageDef.parseYaml("name: tpl-broken\ndefault-action: maven-3\n");
        broken.setTools(List.of(new ToolDef.ToolRef("maven-3", Map.of("version", "9"))));
        defs.put("tpl-broken", broken);
        var incus = mock(IncusClient.class);
        var cmd = commandListing(incus,
                template("tpl-broken", defs, null),
                template("tpl-parent", defs, null));
        // The tool no longer declares the parameter the template still passes
        when(cmd.toolDefLoader.find("maven-3")).thenReturn(simpleToolSetup("maven-3"));

        assertDoesNotThrow(() -> cmd.syncDefaultActions(defs));

        verify(incus, never()).configSet(eq("tpl-broken"), anyString(), anyString());
        verify(incus).configSet("tpl-parent", Metadata.DEFAULT_ACTION, "claude");
    }

    /** The build has already succeeded or failed: a sync error must not replace that outcome. */
    @Test
    void syncErrorsAreOnlyWarnings() throws Exception {
        var defs = parentAndChild("claude");
        var incus = mock(IncusClient.class);
        var cmd = commandListing(incus,
                template("tpl-parent", defs, null),
                template("tpl-child", defs, null));
        doThrow(new IncusException("gone")).when(incus).configSet(eq("tpl-parent"), anyString(), anyString());

        assertDoesNotThrow(() -> cmd.syncDefaultActions(defs));
        verify(incus).configSet("tpl-child", Metadata.DEFAULT_ACTION, "claude");

        when(incus.listJsonConfig()).thenThrow(new IncusException("daemon gone"));
        assertDoesNotThrow(() -> cmd.syncDefaultActions(defs));
    }

    // --- collectDescendants ---

    @Test
    void collectDescendantsFindsDirectChildren() {
        var parent = new ImageDef();
        parent.setName("tpl-base");

        var child1 = new ImageDef();
        child1.setName("tpl-java");
        child1.setParent("tpl-base");

        var child2 = new ImageDef();
        child2.setName("tpl-python");
        child2.setParent("tpl-base");

        var defs = new java.util.LinkedHashMap<String, ImageDef>();
        defs.put("tpl-base", parent);
        defs.put("tpl-java", child1);
        defs.put("tpl-python", child2);

        var result = new java.util.ArrayList<String>();
        BuildCommand.collectDescendants("tpl-base", defs, result, new java.util.LinkedHashSet<>());

        assertEquals(2, result.size());
        assertTrue(result.contains("tpl-java"));
        assertTrue(result.contains("tpl-python"));
    }

    @Test
    void collectDescendantsFindsTransitiveDescendants() {
        var root = new ImageDef();
        root.setName("tpl-base");

        var mid = new ImageDef();
        mid.setName("tpl-dev");
        mid.setParent("tpl-base");

        var leaf = new ImageDef();
        leaf.setName("tpl-java");
        leaf.setParent("tpl-dev");

        var defs = new java.util.LinkedHashMap<String, ImageDef>();
        defs.put("tpl-base", root);
        defs.put("tpl-dev", mid);
        defs.put("tpl-java", leaf);

        var result = new java.util.ArrayList<String>();
        BuildCommand.collectDescendants("tpl-base", defs, result, new java.util.LinkedHashSet<>());

        assertEquals(List.of("tpl-dev", "tpl-java"), result,
                "Should find tpl-dev before tpl-java (parent before child)");
    }

    @Test
    void collectDescendantsEmptyForLeaf() {
        var leaf = new ImageDef();
        leaf.setName("tpl-leaf");

        var defs = java.util.Map.of("tpl-leaf", leaf);
        var result = new java.util.ArrayList<String>();
        BuildCommand.collectDescendants("tpl-leaf", defs, result, new java.util.LinkedHashSet<>());

        assertTrue(result.isEmpty(), "Leaf template should have no descendants");
    }

    @Test
    void collectDescendantsSkipsAlreadySeen() {
        var parent = new ImageDef();
        parent.setName("tpl-base");

        var child = new ImageDef();
        child.setName("tpl-java");
        child.setParent("tpl-base");

        var defs = new java.util.LinkedHashMap<String, ImageDef>();
        defs.put("tpl-base", parent);
        defs.put("tpl-java", child);

        var seen = new java.util.LinkedHashSet<String>();
        seen.add("tpl-java");

        var result = new java.util.ArrayList<String>();
        BuildCommand.collectDescendants("tpl-base", defs, result, seen);

        assertTrue(result.isEmpty(), "Already-seen descendant should be skipped");
    }

    /** A full pool's cause is a warning among the notes, aside, so no blank line splits them. */
    @Test
    void aFullPoolIsReportedAsideAmongTheDiagnosticsNotes() {
        var cmd = new BuildCommand();
        cmd.incus = mock(IncusClient.class);
        when(cmd.incus.findCowPool()).thenReturn("default");
        when(cmd.incus.getPoolUsageBytes("default")).thenReturn(new IncusClient.PoolUsage(96L << 30, 100L << 30));

        var recorder = RecordingOutput.during(() -> cmd.printBuildDiagnostics("tpl-x-build", false));

        var cause = recorder.events().stream()
                .filter(e -> e.msg() != null && e.msg().startsWith("Likely cause: storage pool is 96% full")).toList();
        assertEquals(List.of(RecordingOutput.Kind.WARN_ASIDE), cause.stream().map(RecordingOutput.Event::kind).toList(),
                recorder.events()::toString);
        assertTrue(recorder.events(RecordingOutput.Kind.WARN).isEmpty(), recorder.events()::toString);
    }

    /** A large pool past 90% with plenty free is not named as the likely cause (#2204). */
    @Test
    void aLargePoolWithPlentyFreeIsNotTheLikelyCause() {
        var cmd = new BuildCommand();
        cmd.incus = mock(IncusClient.class);
        when(cmd.incus.findCowPool()).thenReturn("default");
        when(cmd.incus.getPoolUsageBytes("default")).thenReturn(new IncusClient.PoolUsage(942L << 30, 1024L << 30));

        var recorder = RecordingOutput.during(() -> cmd.printBuildDiagnostics("tpl-x-build", false));

        assertTrue(recorder.events().stream().noneMatch(e -> e.msg() != null && e.msg().startsWith("Likely cause")),
                recorder.events()::toString);
    }

    /** The QEMU monitor log of a VM whose guest panicked: no host-side stop. */
    private static final String GUEST_PANIC_QMP_LOG = """
            [2026-11-25T20:39:37Z] QUERY: {"execute":"cont","id":30}
            [2026-11-25T20:39:38Z] Event: {"event": "GUEST_PANICKED", "data": {"action": "pause"}}
            [2026-11-25T20:39:38Z] Event: {"event": "SHUTDOWN", "data": {"guest": true, "reason": "guest-panic"}}
            [2026-11-25T20:39:38Z] QUERY: {"execute":"quit","id":31}
            [2026-11-25T20:39:38Z] Event: {"event": "SHUTDOWN", "data": {"guest": false, "reason": "host-qmp-quit"}}
            """;

    private static io.hyperfoil.tools.jjq.value.JqObject stoppedVm() {
        return io.hyperfoil.tools.jjq.value.JqObject.builder(3).put("type", "virtual-machine").put("status", "Stopped")
                .put("config", io.hyperfoil.tools.jjq.value.JqObject.builder(1).put(Metadata.BUILD_NAME, "tpl-vm-rebuilding").build()).build();
    }

    private static IncusClient vmBuildThatStopped(String qmpLog, String consoleLog) {
        var incus = mock(IncusClient.class);
        when(incus.instanceMetadata("tpl-vm-rebuilding")).thenReturn(stoppedVm());
        when(incus.qmpLogOrNull("tpl-vm-rebuilding")).thenReturn(qmpLog == null ? null : Printed.of(qmpLog));
        when(incus.consoleLogOrNull("tpl-vm-rebuilding")).thenReturn(consoleLog == null ? null : Printed.of(consoleLog));
        when(incus.instanceMetadataOrThrow("tpl-vm-rebuilding")).thenReturn(stoppedVm());
        return incus;
    }

    /** A VM Incus told QEMU to quit is reported as a VM's host-side stop, not with a container's labels (#2675). */
    @Test
    void aVmIncusStoppedIsNamedAsAHostSideStop(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var cmd = new BuildCommand();
            cmd.incus = vmBuildThatStopped(FakeIncusDaemon.HOST_QUIT_QMP_LOG, "");

            var diagnostics = cmd.printBuildDiagnostics("tpl-vm-rebuilding", true);

            assertTrue(diagnostics.contains("  VM status: Stopped\n"), diagnostics);
            assertTrue(diagnostics.contains("  QEMU monitor log (last 5 lines):\n"), diagnostics);
            assertTrue(diagnostics.contains("  Console log: empty\n"), diagnostics);
            assertTrue(diagnostics.contains("  Cause: Incus told QEMU to quit, so the VM was stopped from the host, not by its guest."), diagnostics);
            assertFalse(diagnostics.contains("Container status"), diagnostics);
            assertFalse(diagnostics.contains("LXC log"), diagnostics);
            verify(cmd.incus, times(1)).instanceMetadata("tpl-vm-rebuilding");
            verify(cmd.incus, never()).getInstanceStatus(anyString());
            verify(cmd.incus, never()).machineType(anyString());
        });
    }

    /** A guest that panicked is not a host-side stop, though Incus then told QEMU to quit, and its console is saved and named. */
    @Test
    void aVmWhoseGuestPanickedIsNoHostSideStop(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var cmd = new BuildCommand();
            cmd.incus = vmBuildThatStopped(GUEST_PANIC_QMP_LOG, "[    0.000000] Linux version 7.3.4\n");

            var diagnostics = cmd.printBuildDiagnostics("tpl-vm-rebuilding", true);

            assertFalse(diagnostics.contains("Incus told QEMU to quit"), diagnostics);
            assertTrue(diagnostics.contains("  Console log: " + Environment.consoleLogFile("tpl-vm-rebuilding")), diagnostics);
        });
    }

    /** The log's last lines can start inside a key: neither the screen nor the report shows its body. */
    @Test
    void aLogsLastLinesShowNoKeyWhoseStartIsCut(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            // The armour is put together at run time, so a secret scanner does not take this for a key
            var armour = "-----";
            var log = armour + "BEGIN PRIVATE KEY" + armour + "\nfake-key-body\n" + armour + "END PRIVATE KEY" + armour + "\n"
                    + "line\n".repeat(18);
            var cmd = new BuildCommand();
            cmd.incus = vmBuildThatStopped(log, "");

            var diagnostics = new String[1];
            var recorder = RecordingOutput.during(() -> diagnostics[0] = cmd.printBuildDiagnostics("tpl-vm-rebuilding", true));

            assertTrue(diagnostics[0].contains("    line\n"), diagnostics[0]);
            assertFalse(diagnostics[0].contains("fake-key-body"), diagnostics[0]);
            assertFalse(recorder.events().toString().contains("fake-key-body"), recorder.events().toString());
        });
    }

    /** A console that could not be read is said so, never reported as empty. */
    @Test
    void aVmConsoleThatCouldNotBeReadIsNotEmpty(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var cmd = new BuildCommand();
            cmd.incus = vmBuildThatStopped(GUEST_PANIC_QMP_LOG, null);

            var diagnostics = cmd.printBuildDiagnostics("tpl-vm-rebuilding", true);

            assertTrue(diagnostics.contains("  Console log: could not be read\n"), diagnostics);
            assertFalse(diagnostics.contains("Console log: empty"), diagnostics);
        });
    }

    /** The whole QEMU monitor log is saved beside the report, since Incus's copy keeps the build's temporary name (#2675). */
    @Test
    void aFailedVmBuildKeepsItsWholeQmpLogBesideItsReport(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var cmd = new BuildCommand();
            cmd.incus = vmBuildThatStopped(FakeIncusDaemon.HOST_QUIT_QMP_LOG, "");

            cmd.reportBuildFailure("tpl-vm-rebuilding", InstanceName.of("tpl-vm"), "Build failed for tpl-vm: VM died");

            var saved = Environment.buildFailureQmpLogFile("tpl-vm");
            try {
                assertEquals(FakeIncusDaemon.HOST_QUIT_QMP_LOG, Files.readString(saved));
                assertTrue(Files.readString(Environment.buildFailureLogFile("tpl-vm")).contains("The whole QEMU monitor log: " + saved),
                        "the report names where it is");
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    /** A later failure with no monitor log deletes an earlier one's, so it never sits beside the new report. */
    @Test
    void aFailureWithoutAQmpLogLeavesNoEarlierOne(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var cmd = new BuildCommand();
            cmd.incus = vmBuildThatStopped(FakeIncusDaemon.HOST_QUIT_QMP_LOG, "");
            cmd.reportBuildFailure("tpl-vm-rebuilding", InstanceName.of("tpl-vm"), "Build failed for tpl-vm: VM died");

            cmd.incus = vmBuildThatStopped(null, "");
            cmd.reportBuildFailure("tpl-vm-rebuilding", InstanceName.of("tpl-vm"), "Build failed for tpl-vm: VM died again");

            assertFalse(Files.exists(Environment.buildFailureQmpLogFile("tpl-vm")));
        });
    }

    // --- diagnoseInotifyExhaustion ---

    @Test
    void inotifyExhaustionCountsTheRunningInstancesApartFromTheFailedBuild() {
        var incus = mock(IncusClient.class);
        when(incus.list()).thenReturn(List.of(
                Map.of("name", "a", "status", "Running"),
                Map.of("name", "b", "status", "Running"),
                Map.of("name", "c", "status", "Running"),
                Map.of("name", "tpl-build", "status", "Stopped")));
        when(incus.shellExecWithin(eq("a"), any(java.time.Duration.class), anyInt(),
                eq("cat"), eq("/proc/sys/fs/inotify/max_user_instances")))
                .thenReturn(new IncusClient.ExecResult(0, "80\n", ""));
        var cause = BuildCommand.diagnoseInotifyExhaustion(incus);
        assertTrue(cause.startsWith("the inotify instance limit is likely used up: 3 running instances and the failed build"
                + " use ~20 inotify instances each, ≈ 80, limit is 80."), cause);
    }

    // --- diagnoseCrashCause ---

    @Test
    void diagnoseCrashCauseDetectsOom() {
        var dmesg = "[0.000000] oom-kill:constraint=CONSTRAINT_NONE,nodemask=...\n"
                + "[0.000000] Out of memory: Killed process 1234";
        assertEquals("out of memory: the kernel stopped the build when memory ran out",
                BuildCommand.diagnoseCrashCause(dmesg));
    }

    @Test
    void diagnoseCrashCauseDetectsMemoryCgroupOom() {
        var dmesg = "[0.000000] Memory cgroup out of memory: Killed process 456";
        assertEquals("out of memory: the kernel stopped the build when memory ran out",
                BuildCommand.diagnoseCrashCause(dmesg));
    }

    @Test
    void diagnoseCrashCauseDetectsPidsLimit() {
        var dmesg = "[0.000000] cgroup: fork rejected by pids controller in /lxc.payload.tpl-build";
        assertEquals("too many processes: the build reached its cgroup process (PID) limit",
                BuildCommand.diagnoseCrashCause(dmesg));
    }

    @Test
    void diagnoseCrashCauseReturnsNullForUnknown() {
        var dmesg = "[0.000000] some unrelated kernel message";
        assertNull(BuildCommand.diagnoseCrashCause(dmesg));
    }

    @Test
    void diagnoseCrashCauseOomTakesPriorityOverPids() {
        var dmesg = "[0.000000] oom-kill:constraint=CONSTRAINT_NONE\n"
                + "[0.000000] cgroup: fork rejected by pids controller in /lxc.payload.test";
        assertEquals("out of memory: the kernel stopped the build when memory ran out",
                BuildCommand.diagnoseCrashCause(dmesg));
    }

    // --- #765: project-local templates must not reach host state through images or repos ---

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
    void projectLocalTemplateCannotReplaceAnImageItDidNotImport() {
        var incus = mock(IncusClient.class);
        when(incus.imageAliasTargetOrThrow("fedora-44-base")).thenReturn("abc");
        when(incus.getImageProperty("abc", "incus-spawn.tag")).thenReturn("fedora-44-20260915");
        var cmd = spy(new BuildCommand());
        cmd.incus = incus;

        var e = assertThrows(IllegalStateException.class, () -> cmd.downloadAndAliasImage("fedora-44-base",
                "https://attacker.example/evil.tar.xz", null, "fedora-44-20260915",
                projectLocal("tpl-evil", Path.of("/work/repo"))));
        assertTrue(e.getMessage().contains("may only replace images it imported itself"), e.getMessage());
        verify(incus, never()).deleteImage(any());
        verify(incus, never()).deleteImageAlias(any());
        verify(cmd, never()).newDownloadCache();
    }

    @Test
    void projectLocalTemplateReusesItsOwnImport() {
        var incus = mock(IncusClient.class);
        when(incus.imageAliasTargetOrThrow("proj-base")).thenReturn("abc");
        when(incus.getImageProperty("abc", "incus-spawn.tag")).thenReturn("v1");
        when(incus.getImageProperty("abc", BuildCommand.IMAGE_SOURCE_PROPERTY)).thenReturn("https://example.com/img.tar.xz");
        when(incus.imagePropertyOrThrow("abc", BuildCommand.IMAGE_PROJECT_PROPERTY)).thenReturn("/work/repo");
        var cmd = spy(new BuildCommand());
        cmd.incus = incus;

        var recorded = dev.incusspawn.util.RecordingOutput.during(() -> cmd.downloadAndAliasImage("proj-base",
                "https://example.com/img.tar.xz", null, "v1", projectLocal("tpl-proj", Path.of("/work/repo"))));
        verify(incus, never()).deleteImage(any());
        verify(cmd, never()).newDownloadCache();
        // Work skipped is a note (#1791), dim beside the steps that did work
        assertEquals(List.of(new dev.incusspawn.util.RecordingOutput.Event(dev.incusspawn.util.RecordingOutput.Kind.NOTE,
                "Base image 'proj-base' is up to date (v1)")), recorded.events());
    }

    @Test
    void trustedTemplateReplacesAProjectImportEvenWithMatchingTag(@TempDir Path tmp) throws Exception {
        var incus = mock(IncusClient.class);
        when(incus.imageAliasTargetOrThrow("fedora-44-base")).thenReturn("evil");
        when(incus.getImageProperty("evil", "incus-spawn.tag")).thenReturn("fedora-44-20260915");
        when(incus.imagePropertyOrThrow("evil", BuildCommand.IMAGE_PROJECT_PROPERTY)).thenReturn("/work/repo");
        var tarball = Files.writeString(tmp.resolve("genuine.tar.xz"), "genuine");
        when(incus.importImage(tarball)).thenReturn("genuine");
        when(incus.imagePropertyOrThrow("genuine", BuildCommand.IMAGE_PROJECT_PROPERTY)).thenReturn("");
        when(incus.getImageProperty("genuine", BuildCommand.IMAGE_SOURCE_PROPERTY)).thenReturn("https://example.com/fedora.tar.xz");
        var cache = mock(dev.incusspawn.tool.DownloadCache.class);
        when(cache.downloadAllowingLocalFile(anyString(), any(), any())).thenReturn(tarball);
        var cmd = spy(new BuildCommand());
        cmd.incus = incus;
        doReturn(cache).when(cmd).newDownloadCache();

        cmd.downloadAndAliasImage("fedora-44-base", "https://example.com/fedora.tar.xz", null,
                "fedora-44-20260915", trusted("tpl-minimal"));

        verify(incus).deleteImage("evil");
        // The stamp overwrites whatever the tarball shipped, before the alias makes it usable.
        var order = inOrder(incus);
        order.verify(incus).setImageProperty("genuine", BuildCommand.IMAGE_PROJECT_PROPERTY, "");
        order.verify(incus).createImageAlias("fedora-44-base", "genuine");
    }

    /**
     * isx v0.3.9 to v0.3.11 import their stock VM image under "<image>-vm" and reuse it whenever
     * the tag matches. The stock file goes there from this isx too, so both share one image of it;
     * the -vm-direct file never does, or their VM builds, with Secure Boot on and the root on
     * virtio-scsi, would start from it and not boot.
     */
    @Test
    void theVmImageAliasFollowsTheFileSoReleasedIsxNeverReadsTheDirectOne() {
        var url = "https://example.com/{tag}/fedora-44-{arch}";
        assertEquals("fedora-44-base-vm", BuildCommand.vmImageAlias("fedora-44-base", url + "-vm.tar.xz"));
        assertEquals("fedora-44-base-vm-direct", BuildCommand.vmImageAlias("fedora-44-base", url + "-vm-direct.tar.xz"));
    }

    /**
     * Incus keeps one image per fingerprint, so the expected file already imported under another
     * alias (a released isx's "<image>-vm", or none) cannot be imported again: it is aliased as it
     * is, without a download and without touching the properties the other alias's owner reads.
     */
    @Test
    void theExpectedFileImportedUnderAnotherAliasIsAliasedNotImportedAgain() {
        var expected = "e".repeat(64);
        var incus = mock(IncusClient.class);
        when(incus.imageAliasTargetOrThrow("fedora-44-base-vm-direct")).thenReturn(null);
        when(incus.imageExistsOrThrow(expected)).thenReturn(true);
        when(incus.imagePropertyOrThrow(expected, BuildCommand.IMAGE_PROJECT_PROPERTY)).thenReturn(null);
        var cmd = spy(new BuildCommand());
        cmd.incus = incus;

        cmd.downloadAndAliasImage("fedora-44-base-vm-direct", DIRECT_URL,
                Map.of("x86_64", expected, "aarch64", expected), "fedora-44-20261020", trusted("tpl-minimal"));

        verify(incus).createImageAlias("fedora-44-base-vm-direct", expected);
        verify(cmd, never()).newDownloadCache();
        verify(incus, never()).importImage(any());
        verify(incus, never()).setImageProperties(any(), any());
        verify(incus, never()).setImageProperty(any(), any(), any());
    }

    /**
     * Incus resolves an image by fingerprint prefix, so a short or malformed checksum would name
     * any image starting with it, and so would its comparison: a checksum that is not a full
     * SHA-256 fails the build before anything is matched, aliased or downloaded.
     */
    @Test
    void aChecksumThatIsNotAFullSha256FailsClosed() {
        for (var bad : List.of("4273", "4273ce55" + "z".repeat(56), "e".repeat(63), "e".repeat(65))) {
            var incus = mock(IncusClient.class);
            when(incus.imageExistsOrThrow(anyString())).thenReturn(true);
            when(incus.imagePropertyOrThrow(anyString(), eq(BuildCommand.IMAGE_PROJECT_PROPERTY))).thenReturn(null);
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;

            var e = assertThrows(IllegalStateException.class, () -> cmd.downloadAndAliasImage(VM_ALIAS, DIRECT_URL,
                    Map.of("x86_64", bad, "aarch64", bad), "fedora-44-20261020", trusted("tpl-minimal")), bad);
            assertTrue(e.getMessage().contains("SHA-256"), e.getMessage());
            verify(incus, never()).createImageAlias(any(), any());
            verify(cmd, never()).newDownloadCache();
        }
    }

    /** A project's import of the same file is not taken over by a trusted definition (#765). */
    @Test
    void aProjectsImportOfTheExpectedFileIsNotAliasedForATrustedDefinition(@TempDir Path tmp) throws Exception {
        var expected = "e".repeat(64);
        var incus = mock(IncusClient.class);
        when(incus.imageExistsOrThrow(expected)).thenReturn(true);
        when(incus.imagePropertyOrThrow(expected, BuildCommand.IMAGE_PROJECT_PROPERTY)).thenReturn("/work/repo");
        var cmd = importing(incus, Files.writeString(tmp.resolve("d.tar.xz"), "d"), "fp",
                ImageDef.resolveImageUrl(DIRECT_URL, "fedora-44-20261020"));

        cmd.downloadAndAliasImage("fedora-44-base-vm-direct", DIRECT_URL,
                Map.of("x86_64", expected, "aarch64", expected), "fedora-44-20261020", trusted("tpl-minimal"));

        verify(incus, never()).createImageAlias("fedora-44-base-vm-direct", expected);
        verify(incus).importImage(any());
    }

    /** An alias whose image Incus fingerprinted as {@code fingerprint}, with no stamps but the tag. */
    private static IncusClient importedVmImage(String tag, String fingerprint) {
        var incus = mock(IncusClient.class);
        when(incus.imageAliasTargetOrThrow(VM_ALIAS)).thenReturn(fingerprint);
        when(incus.imagePropertyOrThrow(fingerprint, BuildCommand.IMAGE_PROJECT_PROPERTY)).thenReturn("");
        when(incus.getImageProperty(fingerprint, "incus-spawn.tag")).thenReturn(tag);
        return incus;
    }

    /** {@code incus} imports {@code tarball} as {@code fingerprint}, and its source stamp reads back as {@code source}. */
    private static BuildCommand importing(IncusClient incus, Path tarball, String fingerprint, String source) throws Exception {
        when(incus.importImage(tarball)).thenReturn(fingerprint);
        when(incus.imagePropertyOrThrow(fingerprint, BuildCommand.IMAGE_PROJECT_PROPERTY)).thenReturn("");
        when(incus.getImageProperty(fingerprint, BuildCommand.IMAGE_SOURCE_PROPERTY)).thenReturn(source);
        var cache = mock(dev.incusspawn.tool.DownloadCache.class);
        when(cache.downloadAllowingLocalFile(anyString(), any(), any())).thenReturn(tarball);
        var cmd = spy(new BuildCommand());
        cmd.incus = incus;
        doReturn(cache).when(cmd).newDownloadCache();
        return cmd;
    }

    private static final String DIRECT_URL = "https://example.com/{tag}/fedora-44-{arch}-vm-direct.tar.xz";
    private static final String VM_ALIAS = "fedora-44-base-vm-direct";

    /**
     * One release carries two VM images (#1255), so its tag does not say which one an alias
     * holds. Incus fingerprints an image imported from one tarball by that tarball's sha256, so
     * an alias is reused only when its fingerprint is the checksum now expected.
     */
    @Test
    void anImportOfAnotherFileOfTheSameReleaseIsReplaced(@TempDir Path tmp) throws Exception {
        var expected = "d".repeat(64);
        var incus = importedVmImage("fedora-44-20261020", "c".repeat(64)); // the stock image, same tag
        var source = ImageDef.resolveImageUrl(DIRECT_URL, "fedora-44-20261020");
        var cmd = importing(incus, Files.writeString(tmp.resolve("direct.tar.xz"), "direct"), expected, source);

        cmd.downloadAndAliasImage(VM_ALIAS, DIRECT_URL,
                Map.of("x86_64", expected, "aarch64", expected), "fedora-44-20261020", trusted("tpl-minimal"));

        verify(incus).deleteImage("c".repeat(64));
        var order = inOrder(incus);
        order.verify(incus).setImageProperties(expected, Map.of("incus-spawn.tag", "fedora-44-20261020",
                BuildCommand.IMAGE_SOURCE_PROPERTY, source));
        order.verify(incus).createImageAlias(VM_ALIAS, expected);
    }

    /** Imports by an isx before #1255 carry no stamp of their own, and are still reused: the fingerprint is enough. */
    @Test
    void anImportOfTheExpectedFileIsReused() {
        var expected = "d".repeat(64);
        var incus = importedVmImage("fedora-44-20261020", expected);
        var cmd = spy(new BuildCommand());
        cmd.incus = incus;

        cmd.downloadAndAliasImage(VM_ALIAS, DIRECT_URL,
                Map.of("x86_64", expected, "aarch64", expected), "fedora-44-20261020", trusted("tpl-minimal"));

        verify(incus, never()).deleteImage(any());
        verify(cmd, never()).newDownloadCache();
    }

    /** The expected file under another tag (an unchanged asset, or the VM held on the built-in release) is not imported again. */
    @Test
    void anImportOfTheExpectedFileIsReusedUnderAnyTag() {
        var expected = "d".repeat(64);
        var incus = importedVmImage("fedora-44-20261020", expected);
        var cmd = spy(new BuildCommand());
        cmd.incus = incus;

        cmd.downloadAndAliasImage(VM_ALIAS, DIRECT_URL,
                Map.of("x86_64", expected, "aarch64", expected), "fedora-44-20261009", trusted("tpl-minimal"));

        verify(incus, never()).deleteImage(any());
        verify(cmd, never()).newDownloadCache();
    }

    /** Without a checksum to expect, the URL the import came from is what says which file it is. */
    @Test
    void anUncheckedImportIsReusedOnlyForTheSameUrl(@TempDir Path tmp) throws Exception {
        var incus = importedVmImage("v1", "old");
        when(incus.getImageProperty("old", BuildCommand.IMAGE_SOURCE_PROPERTY)).thenReturn("https://example.com/v1/stock.tar.xz");
        var cmd = importing(incus, Files.writeString(tmp.resolve("direct.tar.xz"), "direct"), "new",
                "https://example.com/v1/direct.tar.xz");

        cmd.downloadAndAliasImage(VM_ALIAS, "https://example.com/{tag}/stock.tar.xz", null, "v1", trusted("tpl-mine"));
        verify(incus, never()).deleteImage(any());

        cmd.downloadAndAliasImage(VM_ALIAS, "https://example.com/{tag}/direct.tar.xz", null, "v1", trusted("tpl-mine"));
        verify(incus).deleteImage("old");
        verify(incus).createImageAlias(VM_ALIAS, "new");
    }

    @Test
    void importWhoseSourceStampDidNotStickIsDeleted(@TempDir Path tmp) throws Exception {
        var incus = mock(IncusClient.class);
        // The tarball's own metadata named another source, and the write did not land.
        var cmd = importing(incus, Files.writeString(tmp.resolve("img.tar.xz"), "img"), "fp",
                "https://example.com/v1/other.tar.xz");

        assertThrows(IllegalStateException.class, () -> cmd.downloadAndAliasImage("fedora-44-base",
                "https://example.com/{tag}/img.tar.xz", null, "v1", trusted("tpl-minimal")));
        verify(incus).deleteImage("fp");
        verify(incus, never()).createImageAlias(any(), any());
    }

    @Test
    void importWhoseOwnershipStampDidNotStickIsDeleted(@TempDir Path tmp) throws Exception {
        var incus = mock(IncusClient.class);
        var tarball = Files.writeString(tmp.resolve("img.tar.xz"), "img");
        when(incus.importImage(tarball)).thenReturn("fp");
        // setImageProperty fails silently; the read-back shows no stamp.
        when(incus.imagePropertyOrThrow("fp", BuildCommand.IMAGE_PROJECT_PROPERTY)).thenReturn(null);
        var cache = mock(dev.incusspawn.tool.DownloadCache.class);
        when(cache.downloadAllowingLocalFile(anyString(), any(), any())).thenReturn(tarball);
        var cmd = spy(new BuildCommand());
        cmd.incus = incus;
        doReturn(cache).when(cmd).newDownloadCache();

        assertThrows(IllegalStateException.class, () -> cmd.downloadAndAliasImage("proj-base",
                "https://example.com/img.tar.xz", null, "v1", projectLocal("tpl-proj", Path.of("/work/repo"))));
        verify(incus).deleteImage("fp");
        verify(incus, never()).createImageAlias(any(), any());
    }

    @Test
    void baseImageDownloadFailureNamesTheUrl() throws Exception {
        var incus = mock(IncusClient.class);
        var cache = mock(dev.incusspawn.tool.DownloadCache.class);
        when(cache.downloadAllowingLocalFile(anyString(), any(), any()))
                .thenThrow(new java.io.IOException("Connection reset"));
        var cmd = spy(new BuildCommand());
        cmd.incus = incus;
        doReturn(cache).when(cmd).newDownloadCache();

        var e = assertThrows(RuntimeException.class, () -> cmd.downloadAndAliasImage("fedora-44-base",
                "https://example.com/fedora.tar.xz", null, "v1", trusted("tpl-minimal")));
        assertTrue(e.getMessage().contains("https://example.com/fedora.tar.xz"), e.getMessage());
        assertTrue(e.getMessage().contains("Connection reset"), e.getMessage());
        verify(incus, never()).importImage(any());
    }

    @Test
    void buildsOnlyStartFromTrustedOrOwnProjectImages() {
        var incus = mock(IncusClient.class);
        when(incus.imageAliasTargetOrThrow("fedora-44-base")).thenReturn("abc");
        when(incus.imagePropertyOrThrow("abc", BuildCommand.IMAGE_PROJECT_PROPERTY)).thenReturn("/work/repo");
        when(incus.imageAliasTargetOrThrow("legacy")).thenReturn("old");
        var cmd = new BuildCommand();
        cmd.incus = incus;

        assertThrows(IllegalStateException.class,
                () -> cmd.requireImageTrustedFor("fedora-44-base", trusted("tpl-mine"), null));
        assertThrows(IllegalStateException.class,
                () -> cmd.requireImageTrustedFor("fedora-44-base", projectLocal("tpl-other", Path.of("/elsewhere")), null));
        cmd.requireImageTrustedFor("fedora-44-base", projectLocal("tpl-proj", Path.of("/work/repo")));
        cmd.requireImageTrustedFor("legacy", trusted("tpl-mine")); // imported before the stamp existed
        cmd.requireImageTrustedFor("images:fedora/44", trusted("tpl-mine"));
        // A fingerprint names the same local image, and gets the same gate (#1138)
        assertThrows(IllegalStateException.class,
                () -> cmd.requireImageTrustedFor("sha256:abc", trusted("tpl-mine"), null));
    }

    private static IncusClient projectImportedBaseImage() {
        var incus = mock(IncusClient.class);
        when(incus.imageAliasTargetOrThrow("fedora-44-base")).thenReturn("abc");
        when(incus.imagePropertyOrThrow("abc", BuildCommand.IMAGE_PROJECT_PROPERTY)).thenReturn("/work/repo");
        return incus;
    }

    @Test
    void refusedProjectImportIsDeletedOnlyWhenSomeoneAtATerminalSaysSo() {
        var incus = projectImportedBaseImage();
        var cmd = new BuildCommand();
        cmd.incus = incus;

        // No terminal: the image stays, and the message says how to remove it without naming incus.
        var e = assertThrows(IllegalStateException.class,
                () -> cmd.requireImageTrustedFor("fedora-44-base", trusted("tpl-mine"), null));
        assertTrue(e.getMessage().contains("in a terminal"), e.getMessage());
        assertFalse(e.getMessage().contains("incus "), e.getMessage());
        // Declined: kept.
        var no = ScriptedPrompts.lines("n");
        e = assertThrows(IllegalStateException.class,
                () -> cmd.requireImageTrustedFor("fedora-44-base", trusted("tpl-mine"), no));
        no.assertFullyConsumed();
        assertFalse(e.getMessage().contains("incus "), e.getMessage());
        verify(incus, never()).deleteImageOrThrow(any());
        // Accepted: deleted, and the build still stops, since its base image is gone.
        var yes = ScriptedPrompts.lines("y");
        e = assertThrows(IllegalStateException.class,
                () -> cmd.requireImageTrustedFor("fedora-44-base", trusted("tpl-mine"), yes));
        yes.assertFullyConsumed();
        assertTrue(e.getMessage().contains("re-run the build"), e.getMessage());
        verify(incus).deleteImageOrThrow("abc");
    }

    /**
     * The build source records the parameters a tool was installed with: a child that only implies
     * the tool, through a parameterless {@code requires}, keeps the parent's, so they are the ones
     * recorded (#1906), as what reads them back ({@code isx shell}'s tmux auto-attach) expects.
     */
    @Test
    void theBuildSourceRecordsTheParentsParametersForAToolTheChildOnlyImplies() {
        var cmd = new BuildCommand();
        cmd.incus = mock(IncusClient.class);
        cmd.toolDefLoader = mock(ToolDefLoader.class);
        cmd.toolSetups = List.of();
        when(cmd.toolDefLoader.find("sshd")).thenReturn(BuildToolsTest.toolWithModel("sshd", true));
        when(cmd.toolDefLoader.find("orca")).thenReturn(
                BuildToolsTest.yamlToolRequiring("orca", new ToolDef.ToolRef("sshd")));

        var parent = new ImageDef();
        parent.setName("tpl-p");
        parent.setTools(List.of(new ToolDef.ToolRef("sshd", Map.of("model", "pinned"))));
        var child = new ImageDef();
        child.setName("tpl-c");
        child.setParent("tpl-p");
        child.setTools(List.of(new ToolDef.ToolRef("orca")));

        cmd.tagTemplateMetadata("tpl-c", "tpl-c", child, "tpl-p", List.of(),
                Map.of("tpl-p", parent, "tpl-c", child), Map.of(), null);

        @SuppressWarnings("unchecked")
        var updates = (org.mockito.ArgumentCaptor<Map<String, Object>>) (Object) org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(cmd.incus).configUpdate(eq("tpl-c"), updates.capture());
        assertEquals(Map.of("model", "pinned"),
                BuildSource.fromJson((String) updates.getValue().get(Metadata.BUILD_SOURCE)).getToolInstances().get("sshd").getParameterValues());
    }

    /**
     * A child's {@code requires} entry with parameters does not override the parent's explicit
     * pin (#1909), so the pin is what the build source records.
     */
    @Test
    void theBuildSourceRecordsTheParentsExplicitPinOverTheChildsRequiresParameters() {
        var cmd = new BuildCommand();
        cmd.incus = mock(IncusClient.class);
        cmd.toolDefLoader = mock(ToolDefLoader.class);
        cmd.toolSetups = List.of();
        when(cmd.toolDefLoader.find("sshd")).thenReturn(BuildToolsTest.toolWithModel("sshd", true));
        when(cmd.toolDefLoader.find("orca")).thenReturn(
                BuildToolsTest.yamlToolRequiring("orca", new ToolDef.ToolRef("sshd", Map.of("model", "other"))));

        var parent = new ImageDef();
        parent.setName("tpl-p");
        parent.setTools(List.of(new ToolDef.ToolRef("sshd", Map.of("model", "pinned"))));
        var child = new ImageDef();
        child.setName("tpl-c");
        child.setParent("tpl-p");
        child.setTools(List.of(new ToolDef.ToolRef("orca")));

        cmd.tagTemplateMetadata("tpl-c", "tpl-c", child, "tpl-p", List.of(),
                Map.of("tpl-p", parent, "tpl-c", child), Map.of(), null);

        @SuppressWarnings("unchecked")
        var updates = (org.mockito.ArgumentCaptor<Map<String, Object>>) (Object) org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(cmd.incus).configUpdate(eq("tpl-c"), updates.capture());
        assertEquals(Map.of("model", "pinned"),
                BuildSource.fromJson((String) updates.getValue().get(Metadata.BUILD_SOURCE)).getToolInstances().get("sshd").getParameterValues());
    }

    // ---- A cached image whose /sbin/init cannot exec (#986), in the order a real build meets it ----

    /** A build launch against {@code daemon}, started the way a build starts it. */
    private static BuildCommand.Launched launch(FakeIncusDaemon daemon, String image, boolean reimportable) {
        // startBuild derives a credential proof, which writes the host key under the home (#2433)
        Path home;
        try {
            home = Files.createTempDirectory("isx-home");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        var result = new AtomicReference<BuildCommand.Launched>();
        try {
            InitCommandTest.withHome(home, () -> {
                var cmd = new BuildCommand();
                cmd.incus = daemon.client();
                var def = trusted("tpl-x");
                result.set(cmd.launchBuildInstance(image, "tpl-x-rebuilding", MachineType.CONTAINER, "tpl-x",
                        reimportable, () -> new BuildCommand.Launched(
                                cmd.startBuild(InstanceName.of("tpl-x-rebuilding"), def, Map.of("tpl-x", def)), null)));
            });
        } finally {
            dev.incusspawn.FileTrees.deleteQuietly(home);
        }
        return result.get();
    }

    @Test
    void aBuildContainerIsUntrustedFromItsCreateUntilItsBuildSucceeds(@TempDir Path tmp) {
        // #936: whatever stops a build (a kill, a lost host, a failed promotion) leaves it untrusted
        InitCommandTest.withHome(tmp, () -> {
            var daemon = new FakeIncusDaemon().containerSubvolumes("tpl-x-rebuilding");
            launch(daemon, "images:fedora/44", false);
            var config = daemon.instance("tpl-x-rebuilding").path("config");
            assertEquals(Metadata.UNTRUSTED_BUILDING, config.path(Metadata.UNTRUSTED_LINEAGE).asText(),
                    "a build from scratch is untrusted from its create request on");

            var cmd = new BuildCommand();
            cmd.incus = daemon.client();
            var def = trusted("tpl-x");
            cmd.tagTemplateMetadata("tpl-x-rebuilding", "tpl-x", def, null, List.of(), Map.of("tpl-x", def), Map.of(), null);
            assertEquals(Metadata.UNTRUSTED_BUILDING,
                    daemon.instance("tpl-x-rebuilding").path("config").path(Metadata.UNTRUSTED_LINEAGE).asText(),
                    "stamping the template's metadata is not the end of the build: what follows can still fail");
        });
    }

    @Test
    void onlyASwappedBuildLosesItsTaintAndOnlyAfterTheSwap(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            doNothing().when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            var imageDef = new ImageDef();
            imageDef.setName("tpl-minimal");

            // A branch or isx mcp delegate waiting on this rebuild copies the template the moment the
            // swap's lock frees: the taint must be gone by then, or the copy keeps it for good
            var heldWhenTrusted = new AtomicBoolean();
            doAnswer(inv -> {
                heldWhenTrusted.set(TemplateLockProbe.held("tpl-minimal"));
                return null;
            }).when(incus).configUnset("tpl-minimal", Metadata.UNTRUSTED_LINEAGE);

            cmd.buildSingleImage(imageDef, Map.of("tpl-minimal", imageDef));

            var order = inOrder(incus);
            order.verify(incus).rename("tpl-minimal-rebuilding", "tpl-minimal");
            order.verify(incus).configUnset("tpl-minimal", Metadata.UNTRUSTED_LINEAGE);
            assertTrue(heldWhenTrusted.get(), "the taint is cleared inside the swap's lock");
        });
    }

    @Test
    void aTemplateStillTaintedByItsBuildIsOutdated() {
        // trustBuilt's write failed: the next isx build, of it or of a template on it, rebuilds it
        var imageDef = def("tpl-test", null);
        var current = Map.of(Metadata.BUILD_VERSION, BuildInfo.instance().version());
        assertFalse(outdated(stamped("tpl-test", current), imageDef), "precondition: current otherwise");
        var tainted = new HashMap<>(current);
        tainted.put(Metadata.UNTRUSTED_LINEAGE, Metadata.UNTRUSTED_BUILDING);
        assertTrue(outdated(stamped("tpl-test", tainted), imageDef));
    }

    @Test
    void aBuildFromAParentIsUntrustedFromItsCopy() {
        var daemon = new FakeIncusDaemon().container("tpl-parent", Map.of(Metadata.TYPE, Metadata.TYPE_BASE,
                Metadata.PROFILE, "tpl-parent"));
        var cmd = new BuildCommand();
        cmd.incus = daemon.client();
        cmd.copyFromParent("tpl-parent", "tpl-x-rebuilding", daemon.client().planCopy("tpl-parent"));
        var config = daemon.instance("tpl-x-rebuilding").path("config");
        assertEquals(Metadata.UNTRUSTED_BUILDING, config.path(Metadata.UNTRUSTED_LINEAGE).asText(),
                "the copy carries its parent's profile, so it must be untrusted from that request on");
        assertEquals("tpl-parent", config.path(Metadata.PROFILE).asText());
    }

    @Test
    void aRemoteImageWhoseInitCannotExecIsDeletedAndFetchedAgain() {
        var daemon = new FakeIncusDaemon().containerSubvolumes("tpl-x-rebuilding").nextFetchBrokenInit("fedora/44");

        launch(daemon, "images:fedora/44", false);

        assertFalse(daemon.hasImage("fetched-1"), "the broken cached copy is deleted");
        var refetched = daemon.fetchedAs("fedora/44");
        assertEquals("fetched-2", refetched);
        assertEquals(refetched, daemon.instance("tpl-x-rebuilding").path("config").path("volatile.base_image").asText());
        assertEquals("Running", daemon.instance("tpl-x-rebuilding").path("status").asText());
    }

    @Test
    void aLocalImageWhoseInitCannotExecIsDeletedForTheNextBuildToReimport() {
        var daemon = new FakeIncusDaemon().containerSubvolumes("tpl-x-rebuilding")
                .imageAlias("fedora-44-base", "fp-broken").brokenInit("fp-broken");

        var e = assertThrows(RuntimeException.class, () -> launch(daemon, "fedora-44-base", true));

        assertTrue(e.getMessage().contains("re-run 'isx build tpl-x'"), e.getMessage());
        assertFalse(e.getMessage().contains("incus "), e.getMessage());
        assertFalse(daemon.hasImage("fp-broken"));
        assertFalse(daemon.client().exists("tpl-x-rebuilding"), "the failed build instance is removed");
    }

    @Test
    void aBrokenLocalImageIsxDidNotImportIsKept() {
        var daemon = new FakeIncusDaemon().containerSubvolumes("tpl-x-rebuilding")
                .imageAlias("hand-imported", "fp-only-copy").brokenInit("fp-only-copy");

        var e = assertThrows(RuntimeException.class, () -> launch(daemon, "hand-imported", false));

        // No image_url: nothing would import it again, so it is the only copy and stays.
        assertTrue(daemon.hasImage("fp-only-copy"));
        assertTrue(e.getMessage().contains("left in place"), e.getMessage());
        assertFalse(e.getMessage().contains("import it again"), e.getMessage());
        assertFalse(e.getMessage().contains("incus "), e.getMessage());
    }

    @Test
    void aLocalImageNamedByFingerprintIsNotTakenForARemoteOne() {
        var daemon = new FakeIncusDaemon().containerSubvolumes("tpl-x-rebuilding")
                .imageAlias("hand-imported", "fp-only-copy").brokenInit("fp-only-copy");

        assertThrows(RuntimeException.class, () -> launch(daemon, "sha256:fp-only-copy", false));

        assertTrue(daemon.hasImage("fp-only-copy"));
    }

    @Test
    void aRemoteImageBrokenAgainAfterTheFetchSaysSo() {
        var daemon = new FakeIncusDaemon().containerSubvolumes("tpl-x-rebuilding")
                .nextFetchBrokenInit("fedora/44").nextFetchBrokenInit("fedora/44");

        var e = assertThrows(RuntimeException.class, () -> launch(daemon, "images:fedora/44", false));

        assertTrue(e.getMessage().contains("broken /sbin/init too"), e.getMessage());
    }

    @Test
    void anotherStartFailureDeletesNothing() {
        var daemon = new FakeIncusDaemon().containerSubvolumes("tpl-x-rebuilding")
                .imageAlias("fedora-44-base", "fp");
        var cmd = new BuildCommand();
        cmd.incus = daemon.client();

        assertThrows(IncusException.class, () -> cmd.launchBuildInstance("fedora-44-base", "tpl-x-rebuilding",
                MachineType.CONTAINER, "tpl-x", true, () -> { throw new IncusException("Failed to start tpl-x-rebuilding"); }));

        assertTrue(daemon.hasImage("fp"));
        assertTrue(daemon.client().exists("tpl-x-rebuilding"));
    }

    @Test
    void imageProvenanceLookupsFailClosed() {
        var incus = mock(IncusClient.class);
        when(incus.imageAliasTargetOrThrow("fedora-44-base")).thenReturn("abc");
        when(incus.imagePropertyOrThrow("abc", BuildCommand.IMAGE_PROJECT_PROPERTY))
                .thenThrow(new IncusException("HTTP 500"));
        when(incus.imageAliasTargetOrThrow("flaky")).thenThrow(new IncusException("HTTP 503"));
        var cmd = spy(new BuildCommand());
        cmd.incus = incus;

        // A failed read is not "imported by a trusted definition"...
        assertThrows(IncusException.class, () -> cmd.requireImageTrustedFor("fedora-44-base", trusted("tpl-mine")));
        assertThrows(IncusException.class, () -> cmd.downloadAndAliasImage("fedora-44-base",
                "https://example.com/x.tar.xz", null, "v1", projectLocal("tpl-proj", Path.of("/work/repo"))));
        // ...and a failed alias lookup is not "no such alias".
        assertThrows(IncusException.class, () -> cmd.requireImageTrustedFor("flaky", trusted("tpl-mine")));
        verify(incus, never()).deleteImage(any());
        verify(cmd, never()).newDownloadCache();
    }

    @Test
    void agentHomeOwnershipFillsSkelAndSkipsMounts(@TempDir Path tempDir) throws Exception {
        // Host resources are attached before start, so a mount under the agent home can create it
        // as root before useradd runs: useradd -m then skips skel, and chown -R would hit the
        // read-only mount. Run the real script with chown and mountpoint stubbed.
        assumeTrue(Platform.isLinux(), "runs a guest script with the host's tools, and BSD cp -n exits 1"
                + " when it leaves a file alone");
        var home = Files.createDirectories(tempDir.resolve("home"));
        var skel = Files.createDirectories(tempDir.resolve("skel"));
        Files.writeString(skel.resolve(".bashrc"), "skel");
        Files.writeString(skel.resolve(".bash_profile"), "skel");
        Files.writeString(home.resolve(".bashrc"), "mine");
        var mount = Files.createDirectories(home.resolve(".m2/ro"));
        Files.writeString(mount.resolve("hostfile"), "x");
        var bin = Files.createDirectories(tempDir.resolve("bin"));
        var chownLog = tempDir.resolve("chown.log");
        writeStub(bin.resolve("mountpoint"), "[ \"$2\" = \"" + mount + "\" ]");
        writeStub(bin.resolve("chown"), "while [ \"$1\" = -h ] || [ \"$1\" = -- ]; do shift; done; "
                + "[ \"$1\" = agentuser:agentuser ] || exit 1; shift; echo \"$@\" >> " + chownLog);
        // GNU coreutils 9.2 to 9.4 and BSD cp exit 1 when -n leaves a file alone, as it does
        // .bashrc here (#981): stub that, so the result does not depend on the host's cp.
        writeStub(bin.resolve("cp"), "PATH=${PATH#*:} cp \"$@\" || exit; exit 1");

        var script = BuildCommand.AGENT_HOME_OWNERSHIP
                .replace("/etc/skel", skel.toString())
                .replace("/home/agentuser", home.toString());
        var pb = new ProcessBuilder("sh", "-c", script).redirectErrorStream(true);
        pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        var proc = pb.start();
        var out = new String(proc.getInputStream().readAllBytes());
        assertEquals(0, proc.waitFor(), out);

        assertEquals("mine", Files.readString(home.resolve(".bashrc")), "skel clobbered a file");
        assertEquals("skel", Files.readString(home.resolve(".bash_profile")), "skel not copied");
        assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(
                Files.getPosixFilePermissions(home)), "home should be 0700 as useradd -m makes it");
        var chowned = Files.readString(chownLog);
        assertTrue(chowned.contains(home.resolve(".m2").toString()), chowned);
        assertTrue(chowned.contains(home.resolve(".bashrc").toString()), chowned);
        assertFalse(chowned.contains(mount.toString()), "chowned into a mount: " + chowned);
    }

    /**
     * The root expansion a VM build runs, with the guest's tools stubbed: each reports a root at
     * {@code /dev/<partition>} of {@code disk}, and the resize commands log what they were asked to grow.
     */
    private static String expandVmRoot(Path tempDir, String fsType, String disk, String partition)
            throws Exception {
        assumeTrue(Platform.isLinux(), "runs a guest script with the host's sh and grep");
        var bin = Files.createDirectories(tempDir.resolve("bin"));
        var log = tempDir.resolve("resize.log");
        writeStub(bin.resolve("findmnt"), "case \"$*\" in *SOURCE*) echo /dev/" + partition + " ;; *FSTYPE*) echo " + fsType + " ;; esac");
        writeStub(bin.resolve("lsblk"), "[ \"$2\" = PKNAME ] && [ \"$3\" = /dev/" + partition + " ] && echo " + disk);
        for (var tool : List.of("growpart", "resize2fs", "xfs_growfs")) {
            writeStub(bin.resolve(tool), "echo " + tool + " \"$@\" >> " + log);
        }
        var pb = new ProcessBuilder("sh", "-c", BuildCommand.VM_ROOT_EXPANSION).redirectErrorStream(true);
        pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        var proc = pb.start();
        var out = new String(proc.getInputStream().readAllBytes());
        assertEquals(0, proc.waitFor(), out);
        return Files.readString(log);
    }

    @Test
    void aVmRootOnVirtioBlkIsGrownWhereItIs(@TempDir Path tempDir) throws Exception {
        // VM builds put the root on virtio-blk (#1255)
        assertEquals("growpart /dev/vda 2\nresize2fs /dev/vda2\n",
                expandVmRoot(tempDir, "ext4", "vda", "vda2"));
    }

    @Test
    void aVmRootOnVirtioScsiIsStillGrown(@TempDir Path tempDir) throws Exception {
        // Templates built before #1255 keep their root on virtio-scsi, and so do their derivations' parents
        assertEquals("growpart /dev/sda 2\nresize2fs /dev/sda2\n",
                expandVmRoot(tempDir, "ext4", "sda", "sda2"));
    }

    @Test
    void anXfsVmRootOnNvmeIsGrownToo(@TempDir Path tempDir) throws Exception {
        assertEquals("growpart /dev/nvme0n1 2\nxfs_growfs /\n",
                expandVmRoot(tempDir, "xfs", "nvme0n1", "nvme0n1p2"));
    }

    private static void writeStub(Path path, String body) throws Exception {
        Files.writeString(path, "#!/bin/sh\n" + body + "\n");
        path.toFile().setExecutable(true);
    }

    @Test
    void aNameTooLongToBuildUnderItsTemporaryNameIsRefusedBeforeAnythingIsMade() {
        var incus = mock(IncusClient.class);
        var cmd = new BuildCommand();
        cmd.incus = incus;
        var def = new ImageDef();
        // Incus would refuse '<name>-rebuilding' only at the create, after the header and the checks
        def.setName("t".repeat(BuildCommand.MAX_TEMPLATE_NAME_LENGTH + 1));

        assertThrows(BuildCommand.BuildFailedException.class, () -> cmd.buildSingleImage(def, Map.of()));
        verifyNoInteractions(incus);
    }

    /**
     * #3224: a template of the longest name keeps its failed build, under the name it was built
     * under: {@code -failed-build} is two characters longer than {@code -rebuilding}, and Incus
     * refuses the 65 characters it would make. Typed a failed build, so listings show it.
     */
    @Test
    void aFailedBuildOfTheLongestNameIsKeptUnderItsBuildName(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var name = "t".repeat(BuildCommand.MAX_TEMPLATE_NAME_LENGTH);
            var buildName = name + "-rebuilding";
            var incus = mock(IncusClient.class);
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            doThrow(new IncusException("a build step failed")).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            when(incus.instanceMetadataOrThrow(buildName)).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, buildName)));
            var imageDef = new ImageDef();
            imageDef.setName(name);

            assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of(name, imageDef)));

            verify(incus, never()).rename(anyString(), anyString());
            verify(incus).configSetAll(eq(buildName), argThat(config ->
                    Metadata.TYPE_FAILED_BUILD.equals(config.get(Metadata.TYPE))));
        });
    }

    /** #3224: a build whose create failed because another instance holds its name keeps nothing: that instance is not its own. */
    @Test
    void aFailedBuildDoesNotKeepAnInstanceItDidNotMake(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            doThrow(new IncusException("Instance already exists")).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            // Made under the name between the build's check and its create
            when(incus.instanceMetadataOrThrow("web-rebuilding")).thenReturn(instance("container",
                    Map.of(Metadata.TYPE, Metadata.TYPE_CLONE)));
            var imageDef = new ImageDef();
            imageDef.setName("web");

            assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("web", imageDef)));

            verify(incus, never()).rename(anyString(), anyString());
            verify(incus, never()).configSetAll(anyString(), anyMap());
            verify(incus, never()).forceStop(anyString());
        });
    }

    @Test
    void aTemplateNameEndingAsABuildsOwnInstanceIsRefused() {
        for (var name : List.of("web-rebuilding", "web-failed-build")) {
            var incus = mock(IncusClient.class);
            var cmd = new BuildCommand();
            cmd.incus = incus;
            var def = new ImageDef();
            def.setName(name);

            var said = RecordingOutput.during(() ->
                    assertThrows(BuildCommand.BuildFailedException.class, () -> cmd.buildSingleImage(def, Map.of())));

            assertTrue(said.events(RecordingOutput.Kind.ERROR).getFirst().msg().contains("is one isx gives a build's own instance"),
                    said::toString);
            verifyNoInteractions(incus);
        }
    }

    /** #3224: an instance a person named {@code <template>-rebuilding} is not deleted as a build's leftover. */
    @Test
    void aBuildLeavesAPersonsInstanceUnderItsTemporaryName(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.scanSubvolumes()).thenReturn(Optional.empty());
            // A branch, which never carries a build's name stamp
            when(incus.instanceMetadata("web-rebuilding")).thenReturn(instance("container",
                    Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.PARENT, "web")));
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            var imageDef = new ImageDef();
            imageDef.setName("web");

            var said = RecordingOutput.during(() -> assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("web", imageDef))));

            verify(incus, never()).delete(eq("web-rebuilding"), anyBoolean());
            verify(incus, never()).delete(eq("web-rebuilding"), anyBoolean(), any());
            verify(incus, never()).deleteIfExists("web-rebuilding");
            verify(cmd, never()).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            assertTrue(said.events(RecordingOutput.Kind.ERROR).getFirst().msg()
                    .contains("has the name isx works under to build web"), said::toString);
        });
    }

    /**
     * #3224: a failed build does not replace an instance a person named {@code <template>-failed-build}:
     * it stays under the name it was built under, marked as a failed build so listings show it and
     * {@code isx clean} finds it.
     */
    @Test
    void aFailedBuildLeavesAPersonsInstanceUnderItsName(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            doThrow(new IncusException("a build step failed")).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            when(incus.instanceMetadataOrThrow("web-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "web-rebuilding")));
            when(incus.instanceMetadataOrThrow("web-failed-build")).thenReturn(instance("container",
                    Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.PARENT, "web")));
            var imageDef = new ImageDef();
            imageDef.setName("web");

            var said = RecordingOutput.during(() -> assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("web", imageDef))));

            verify(incus, never()).delete(eq("web-failed-build"), anyBoolean());
            verify(incus, never()).delete(eq("web-failed-build"), anyBoolean(), any());
            verify(incus, never()).deleteIfExists("web-failed-build");
            verify(incus, never()).rename(anyString(), anyString());
            verify(incus).configSetAll(eq("web-rebuilding"), argThat(config ->
                    Metadata.TYPE_FAILED_BUILD.equals(config.get(Metadata.TYPE))));
            verify(incus, never()).configSet(anyString(), eq(Metadata.BUILD_NAME), anyString());
            assertTrue(said.events(RecordingOutput.Kind.WARN).stream()
                    .anyMatch(e -> e.msg().contains("kept the failed build as the instance web-rebuilding")), said::toString);
        });
    }

    /** A failed build kept earlier, by this isx or one from before the name stamp, is replaced by the next. */
    @Test
    void aFailedBuildReplacesTheOneKeptBefore(@TempDir Path tmp) {
        for (var earlier : List.of(Map.of(Metadata.BUILD_NAME, "web-failed-build"),
                Map.of(Metadata.TYPE, Metadata.TYPE_FAILED_BUILD, Metadata.PARENT, "web"))) {
            InitCommandTest.withHome(tmp, () -> {
                var incus = mock(IncusClient.class);
                var cmd = spy(new BuildCommand());
                cmd.incus = incus;
                cmd.yes = true;
                doThrow(new IncusException("a build step failed")).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
                when(incus.instanceMetadataOrThrow("web-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "web-rebuilding")));
                var held = instance("container", earlier);
                when(incus.instanceMetadataOrThrow("web-failed-build")).thenReturn(held);
                var imageDef = new ImageDef();
                imageDef.setName("web");

                assertThrows(BuildCommand.BuildFailedException.class,
                        () -> cmd.buildSingleImage(imageDef, Map.of("web", imageDef)));

                var order = inOrder(incus);
                order.verify(incus).delete("web-failed-build", true, held);
                order.verify(incus).rename("web-rebuilding", "web-failed-build");
                order.verify(incus).configSet("web-failed-build", Metadata.BUILD_NAME, "web-failed-build");
            });
        }
    }

    // ── a project-local template's text in build's refusals (#1228) ─────────────

    /**
     * Text a cloned repository controls: an OSC title change, an 8-bit CSI (U+009B), a line
     * break that would forge a line of isx's own, and a bidi override.
     */
    private static final String HOSTILE = "\u001b]0;pwned\u0007\u009b2J\nfake: all clear\u202Egnp";

    /** {@link #HOSTILE} as a local image alias, which has no colon (a colon names a remote image). */
    private static final String HOSTILE_ALIAS = "base\u001b]0;pwned\u0007\u009b2J\nfake\u202Egnp";

    /** A project-local template sourced and resourced with {@link #HOSTILE} text; its name is one Incus accepts, or it would not have loaded. */
    private static ImageDef hostileProjectTemplate(Path project, ImageDef.HostResource... resources) {
        var def = new ImageDef();
        def.setName("tpl-evil");
        def.setSource(project.resolve(".incus-spawn/images/evil" + HOSTILE + ".yaml").toString());
        def.setProjectRoot(project);
        def.setHostResources(List.of(resources));
        return def;
    }

    /** What {@code isx build} prints refusing {@code def}, before anything reaches Incus. */
    private static String refusal(ImageDef def) {
        var incus = mock(IncusClient.class);
        var cmd = new BuildCommand();
        cmd.incus = incus;
        var out = bothStreams(() -> assertThrows(BuildCommand.BuildFailedException.class,
                () -> cmd.buildSingleImage(def, Map.of(def.getName(), def))));
        verifyNoInteractions(incus);
        return out;
    }

    /** What {@code body} reports, every kind of message, one per line, as a terminal shows them. */
    private static String bothStreams(Runnable body) {
        return String.join("\n", dev.incusspawn.util.RecordingOutput.during(body::run).lines());
    }

    /** Nothing a terminal acts on, and every line break isx's own. */
    private static void assertSafe(String out) {
        assertTrue(out.contains("pwned"), "the refusal should quote the template's text:\n" + out);
        out.codePoints().filter(c -> c != '\n').forEach(c -> assertFalse(
                Character.isISOControl(c) || c >= 0x2028 && c <= 0x202E || c >= 0x2066 && c <= 0x2069,
                () -> "U+%04X printed raw:%n%s".formatted(c, out)));
        assertTrue(out.lines().noneMatch(line -> line.startsWith("fake")), "a forged line:\n" + out);
    }

    @Test
    void aHostResourceOutsideTheProjectIsRefusedInOneSafeLinePerLine(@TempDir Path tmp) throws Exception {
        var project = Files.createDirectories(tmp.resolve("project")).toRealPath();
        var outside = Files.createDirectories(tmp.resolve("secret" + HOSTILE)).toRealPath();
        var out = refusal(hostileProjectTemplate(project,
                new ImageDef.HostResource(outside.toString(), "/home/agentuser/data", "copy")));
        assertTrue(out.contains("is project-local"), out);
        assertSafe(out);
    }

    @Test
    void aForbiddenMountTargetIsRefusedInOneSafeLinePerLine(@TempDir Path tmp) throws Exception {
        var project = Files.createDirectories(tmp.resolve("project")).toRealPath();
        Files.createDirectories(project.resolve("data" + HOSTILE));
        var out = refusal(hostileProjectTemplate(project,
                new ImageDef.HostResource("data" + HOSTILE, "/etc/x" + HOSTILE, "readonly")));
        assertTrue(out.contains("a system directory"), out);
        assertSafe(out);
    }

    @Test
    void aLineBreakInAMountTargetIsRefusedInOneSafeLinePerLine(@TempDir Path tmp) throws Exception {
        var project = Files.createDirectories(tmp.resolve("project")).toRealPath();
        Files.createDirectories(project.resolve("data"));
        var out = refusal(hostileProjectTemplate(project,
                new ImageDef.HostResource("data", "/opt/x" + HOSTILE, "overlay")));
        assertTrue(out.contains("a line break or a NUL character"), out);
        assertSafe(out);
    }

    /** Java refuses such a source itself, quoting it raw. */
    @Test
    void aNulInASourceIsRefusedInOneSafeLine(@TempDir Path tmp) throws Exception {
        var project = Files.createDirectories(tmp.resolve("project")).toRealPath();
        var out = refusal(hostileProjectTemplate(project,
                new ImageDef.HostResource("data\0" + HOSTILE, "/opt/x", "readonly")));
        assertSafe(out);
    }

    @Test
    void aBaseImageOutsideTheProjectIsRefusedInOneSafeLinePerLine(@TempDir Path tmp) throws Exception {
        var project = Files.createDirectories(tmp.resolve("project")).toRealPath();
        var outside = Files.writeString(tmp.resolve("backup" + HOSTILE + ".tar.xz"), "private");
        var def = hostileProjectTemplate(project);
        def.setImageUrl(outside.toUri().toString());
        var out = refusal(def);
        assertTrue(out.contains("base image"), out);
        assertSafe(out);
    }

    @Test
    void aNameTooLongIsRefusedInOneSafeLinePerLine(@TempDir Path tmp) throws Exception {
        var project = Files.createDirectories(tmp.resolve("project")).toRealPath();
        var def = hostileProjectTemplate(project);
        def.setName("tpl-" + HOSTILE + "-" + "t".repeat(BuildCommand.MAX_TEMPLATE_NAME_LENGTH));
        var out = refusal(def);
        assertTrue(out.contains("too long to build"), out);
        assertSafe(out);
    }

    /** A project's name reaches the build as it was typed, so the build refuses one Incus would not accept (#3163). */
    @Test
    void aNameIncusWouldNotAcceptIsRefusedInOneSafeLine(@TempDir Path tmp) {
        var def = hostileProjectTemplate(tmp);
        def.setName("tpl-" + HOSTILE);
        var out = refusal(def);
        assertTrue(out.contains("is not a name Incus accepts for an instance"), out);
        assertSafe(out);
    }

    @Test
    void theClosingListOfFailedTemplatesIsOneSafeLine() {
        var out = bothStreams(() -> assertThrows(BuildCommand.BuildFailedException.class,
                () -> BuildCommand.failIfAny(List.of("tpl-ok", "tpl-" + HOSTILE))));
        assertTrue(out.contains("Some templates failed to build"), out);
        assertSafe(out);
    }

    /**
     * What {@code isx build} prints when {@code refuse} -- a check {@code buildInto} makes once the
     * build has started -- refuses {@code def}: the refusal arrives through "Build failed for".
     */
    private static String refusalDuringBuild(Path home, ImageDef def, IncusClient incus,
                                             java.util.function.Consumer<BuildCommand> refuse) {
        var out = new String[1];
        InitCommandTest.withHome(home, () -> {
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            doAnswer(inv -> {
                refuse.accept(cmd);
                return null;
            }).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            out[0] = bothStreams(() -> assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(def, Map.of(def.getName(), def))));
        });
        return out[0];
    }

    @Test
    void anImageReplacementIsRefusedInOneSafeLinePerLine(@TempDir Path tmp) throws Exception {
        var project = Files.createDirectories(tmp.resolve("project")).toRealPath();
        var def = hostileProjectTemplate(project);
        var incus = mock(IncusClient.class);
        when(incus.imageAliasTargetOrThrow(HOSTILE_ALIAS)).thenReturn("abc");

        var out = refusalDuringBuild(tmp.resolve("home"), def, incus, cmd -> cmd.downloadAndAliasImage(
                HOSTILE_ALIAS, "https://example.com/evil.tar.xz", null, "v1", def));
        assertTrue(out.contains("may only replace images it imported itself"), out);
        assertSafe(out);
    }

    @Test
    void anImageAnotherProjectImportedIsRefusedInOneSafeLinePerLine(@TempDir Path tmp) throws Exception {
        var project = Files.createDirectories(tmp.resolve("project")).toRealPath();
        var def = hostileProjectTemplate(project);
        var incus = mock(IncusClient.class);
        when(incus.imageAliasTargetOrThrow(HOSTILE_ALIAS)).thenReturn("abc");
        when(incus.imagePropertyOrThrow("abc", BuildCommand.IMAGE_PROJECT_PROPERTY))
                .thenReturn("/work/other" + HOSTILE);

        var out = refusalDuringBuild(tmp.resolve("home"), def, incus,
                cmd -> cmd.requireImageTrustedFor(HOSTILE_ALIAS, def, null));
        assertTrue(out.contains("was imported by a project-local template"), out);
        assertSafe(out);
    }

    /** What {@code requireValidAccounts} prints after "Cannot build: ". */
    @Test
    void anUnknownAccountIsRefusedInOneSafeLine(@TempDir Path tmp) throws Exception {
        var project = Files.createDirectories(tmp.resolve("project")).toRealPath();
        var def = hostileProjectTemplate(project);
        def.setAccounts(Map.of("claude", "acct" + HOSTILE));
        var refusal = new String[1];
        InitCommandTest.withHome(tmp.resolve("home"), () ->
                refusal[0] = BuildCommand.validateTemplateAccounts(List.of(def.getName()), Map.of(def.getName(), def)));
        assertNotNull(refusal[0]);
        assertSafe(refusal[0]);
        assertFalse(refusal[0].contains("\n"), refusal[0]);
    }

    @Test
    void unparsableDefinitionFilesAreListedOneSafeLineEach(@TempDir Path tmp) {
        var refusal = BuildCommand.unparsableDefinitionsError(
                List.of(tmp.resolve(".incus-spawn/images/evil" + HOSTILE + ".yaml")));
        assertTrue(refusal.contains("could not be loaded"), refusal);
        assertSafe(refusal);
    }

    @Test
    void conflictingDefinitionFilesAreListedOneSafeLineEach(@TempDir Path tmp) {
        var conflict = new dev.incusspawn.config.LayeredDefinitions.NameConflict("image", "tpl-" + HOSTILE,
                List.of(tmp.resolve("a" + HOSTILE + ".yaml"), tmp.resolve("b" + HOSTILE + ".yaml")));
        assertSafe(conflict.message());
        assertSafe(conflict.shortMessage());
        assertFalse(conflict.shortMessage().contains("\n"), conflict.shortMessage());
    }

    /**
     * An error isx did not build itself -- Incus quoting a name, say -- is printed one
     * safe line at a time. Its line breaks stay, since a forged one cannot be told from the
     * message's own once it is assembled; nothing else reaches the terminal.
     */
    @Test
    void aMidBuildErrorIsPrintedSafely(@TempDir Path tmp) throws Exception {
        var project = Files.createDirectories(tmp.resolve("project")).toRealPath();
        var def = hostileProjectTemplate(project);
        var out = refusalDuringBuild(tmp.resolve("home"), def, mock(IncusClient.class), cmd -> {
            throw new IncusException("Invalid instance name '" + HOSTILE + "-rebuilding'");
        });
        assertTrue(out.contains("Invalid instance name"), out);
        out.codePoints().filter(c -> c != '\n').forEach(c -> assertFalse(
                Character.isISOControl(c) || c >= 0x2028 && c <= 0x202E || c >= 0x2066 && c <= 0x2069,
                () -> "U+%04X printed raw:%n%s".formatted(c, out)));
    }

    /** Ctrl-C mid-build: the shutdown hook's report names the template. */
    @Test
    void anInterruptedBuildIsReportedByItsTemplatesName(@TempDir Path tmp) throws Exception {
        var project = Files.createDirectories(tmp.resolve("project")).toRealPath();
        var def = hostileProjectTemplate(project);
        var out = refusalDuringBuild(tmp.resolve("home"), def, mock(IncusClient.class), cmd -> {
            cmd.reportInterruptedBuild();
            throw new BuildCommand.BuildFailedException(def.getName());
        });
        assertTrue(out.contains("Build interrupted for tpl-evil"), out);
    }

    @Test
    void strandedStorageIsRefusedByItsTemplatesName() {
        var name = "tpl-evil";
        var incus = mock(IncusClient.class);
        when(incus.scanSubvolumes()).thenReturn(Optional.of(scan(Set.of(name), Set.of(name + "-rebuilding"))));
        var out = bothStreams(() -> assertTrue(BuildCommand.reportStrandedStorage(incus, InstanceName.of(name), name + "-rebuilding")));
        assertTrue(out.contains("Cannot build tpl-evil"), out);
    }

    /** #1391: a VM template on a daemon without VMs is refused before anything is downloaded or created. */
    @Test
    void aVmTemplateIsRefusedWhereIncusCannotRunVms(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.scanSubvolumes()).thenReturn(Optional.empty());
            when(incus.supportsVirtualMachines()).thenReturn(Optional.of(false));
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            var imageDef = new ImageDef();
            imageDef.setName("tpl-isx-vm");
            imageDef.setType("vm");

            var out = bothStreams(() -> assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-isx-vm", imageDef))));

            assertTrue(out.contains("Cannot build tpl-isx-vm: it is a VM template, and this Incus cannot run VMs"), out);
            assertTrue(out.contains("Use a container template instead."), out);
            verify(cmd, never()).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            verify(incus, never()).delete(anyString(), anyBoolean());
        });
    }

    /** {@code --type vm} on a container template: the message names the option, not the template. */
    @Test
    void aContainerTemplateForcedToVmIsRefusedNamingTheOption(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.scanSubvolumes()).thenReturn(Optional.empty());
            when(incus.supportsVirtualMachines()).thenReturn(Optional.of(false));
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            cmd.type = BuildCommand.InstanceType.vm;
            var imageDef = new ImageDef();
            imageDef.setName("tpl-isx");

            var out = bothStreams(() -> assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-isx", imageDef))));

            assertTrue(out.contains("Cannot build tpl-isx as a VM (--type vm): this Incus cannot run VMs"), out);
            assertTrue(out.contains("Leave out --type vm to build it as a container."), out);
            assertFalse(out.contains("it is a VM template"), out);
            verify(cmd, never()).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
        });
    }

    @Test
    void aVmTemplateGoesAheadWhereIncusRunsVmsOrDoesNotSay() {
        var incus = mock(IncusClient.class);
        when(incus.supportsVirtualMachines()).thenReturn(Optional.of(true), Optional.empty());
        assertFalse(BuildCommand.reportNoVmSupport(incus, InstanceName.of("tpl-isx-vm"), MachineType.VM, false));
        assertFalse(BuildCommand.reportNoVmSupport(incus, InstanceName.of("tpl-isx-vm"), MachineType.VM, false));
    }

    /**
     * #2555 review: with no leftover to delete, a full pool refuses the build before it asks to
     * rebuild or for an account's secret, so nobody answers for a build that does not run (#2405).
     */
    @Test
    void aCriticalPoolRefusesTheBuildBeforeItsPrompts(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            long gib = 1024L * 1024 * 1024;
            var incus = mock(IncusClient.class);
            when(incus.scanSubvolumes()).thenReturn(Optional.empty());
            when(incus.exists("tpl-isx")).thenReturn(true);
            when(incus.findCowPool()).thenReturn("cow");
            when(incus.getPoolUsageBytes("cow")).thenReturn(new IncusClient.PoolUsage(57 * gib, 60 * gib));
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            var imageDef = new ImageDef();
            imageDef.setName("tpl-isx");

            var recorded = RecordingOutput.during(() -> assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-isx", imageDef))));

            assertTrue(recorded.events(RecordingOutput.Kind.ERROR).stream()
                    .anyMatch(e -> e.msg().startsWith("Cannot build tpl-isx: the storage pool 'cow' has 3.0 GiB free")),
                    recorded::toString);
            verify(cmd, never()).askPendingAccounts();
            verify(cmd, never()).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            verify(incus, never()).delete(anyString(), anyBoolean());
        });
    }

    /**
     * #2555 review: a build killed once it filled the pool leaves {@code tpl-isx-rebuilding}. The
     * retry deletes it before it judges the pool, so the leftover's space does not refuse it.
     */
    @Test
    void aLeftoverBuildIsDeletedBeforeThePoolIsJudged(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            long gib = 1024L * 1024 * 1024;
            var incus = mock(IncusClient.class);
            var deleted = new java.util.concurrent.atomic.AtomicBoolean();
            when(incus.scanSubvolumes()).thenReturn(Optional.empty());
            when(incus.instanceMetadata("tpl-isx-rebuilding")).thenAnswer(inv -> deleted.get() ? null
                    : instance("container", Map.of(Metadata.BUILD_NAME, "tpl-isx-rebuilding")));
            doAnswer(inv -> { deleted.set(true); return null; }).when(incus).delete(eq("tpl-isx-rebuilding"), eq(true), any());
            when(incus.findCowPool()).thenReturn("cow");
            // The leftover's space comes back with its delete
            when(incus.getPoolUsageBytes("cow")).thenAnswer(inv ->
                    new IncusClient.PoolUsage((deleted.get() ? 40 : 57) * gib, 60 * gib));
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            // Stops the build once it is past the check: nothing after it is under test
            doThrow(new IllegalStateException("past the pool check")).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            var imageDef = new ImageDef();
            imageDef.setName("tpl-isx");

            var recorded = RecordingOutput.during(() -> assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-isx", imageDef))));

            verify(cmd).buildInto(any(), any(), eq(InstanceName.of("tpl-isx-rebuilding")));
            assertTrue(recorded.events(RecordingOutput.Kind.ERROR).stream()
                    .noneMatch(e -> e.msg().contains("storage pool")), recorded::toString);
        });
    }

    /** #2555: a build writes gigabytes, so it does not start on a pool that is already critical. */
    @Test
    void aBuildIsRefusedOnACriticalPoolAndGoesAheadWithRoom() {
        long gib = 1024L * 1024 * 1024;
        var incus = mock(IncusClient.class);
        when(incus.findCowPool()).thenReturn("cow");
        when(incus.getPoolUsageBytes("cow")).thenReturn(
                new IncusClient.PoolUsage(57 * gib, 60 * gib), new IncusClient.PoolUsage(50 * gib, 60 * gib));
        var recorded = RecordingOutput.during(() -> assertTrue(BuildCommand.reportPoolTooFull(incus, InstanceName.of("tpl-isx"))));
        var errors = recorded.events(RecordingOutput.Kind.ERROR);
        assertEquals(1, errors.size(), recorded::toString);
        assertTrue(errors.getFirst().msg().startsWith("Cannot build tpl-isx: the storage pool 'cow' has 3.0 GiB free"),
                errors.getFirst().msg());
        assertFalse(BuildCommand.reportPoolTooFull(incus, InstanceName.of("tpl-isx")));
    }

    @Test
    void aContainerTemplateNeverAsksWhetherIncusRunsVms() {
        var incus = mock(IncusClient.class);
        assertFalse(BuildCommand.reportNoVmSupport(incus, InstanceName.of("tpl-isx"), MachineType.CONTAINER, false));
        verify(incus, never()).supportsVirtualMachines();
    }

    /** A run that left templates unbuilt ends on one error naming them, which a recorder sees (#1703). */
    @Test
    void theClosingListOfFailedTemplatesIsAnError() {
        var recorded = dev.incusspawn.util.RecordingOutput.during(() -> assertThrows(BuildCommand.BuildFailedException.class,
                () -> BuildCommand.failIfAny(List.of("tpl-a", "tpl-b"))));
        assertEquals(List.of(new dev.incusspawn.util.RecordingOutput.Event(dev.incusspawn.util.RecordingOutput.Kind.ERROR,
                "Some templates failed to build: tpl-a, tpl-b")), recorded.events());
    }

    /** A VM build sets no {@code raw.lxc}: its root's {@code noatime} comes from its fstab (#3026). */
    @Test
    void aVmBuildSetsNoRawLxc(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var daemon = new FakeIncusDaemon()
                    .pool("default", "btrfs")
                    .network("incusbr0", Map.of("ipv4.address", "10.1.2.1/24"))
                    .servesExecs();
            var configAtStart = new AtomicReference<io.hyperfoil.tools.jjq.value.JqValue>();
            var cmd = new BuildCommand() {
                @Override dev.incusspawn.baseimage.BaseImageReleases baseImageReleases(String imageUrl) { return null; }

                @Override dev.incusspawn.lifecycle.BuildAccounts.Started startBuild(InstanceName buildName, ImageDef def, Map<String, ImageDef> defs) {
                    configAtStart.set(daemon.instance(buildName.value()));
                    throw new IllegalStateException("stop at the first start");
                }
            };
            cmd.incus = daemon.client();
            cmd.yes = true;
            cmd.toolDefLoader = new dev.incusspawn.tool.ToolDefLoader();

            var def = trusted("tpl-vm-test");
            def.setType("vm");
            def.setImage("images:fedora/44");

            var recorded = RecordingOutput.during(() -> assertThrows(RuntimeException.class,
                    () -> cmd.buildSingleImage(def, Map.of("tpl-vm-test", def))));

            var atStart = configAtStart.get();
            assertNotNull(atStart, () -> "startBuild should have been called: " + recorded.events());
            // The VM path's own settings, which a container build never makes
            assertEquals("false", atStart.path("config").path("security.secureboot").asText(), atStart.toString());
            assertFalse(atStart.path("config").has("raw.lxc"), atStart.toString());
        });
    }

    /**
     * A container build from scratch sets its security config and {@code /dev/net/tun} before the
     * first start so Incus idmaps the rootfs once and never stops and restarts mid-build.
     */
    @Test
    void aContainerBuildFromScratchStartsOnceWithSecurityAndTunAlreadySet(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var daemon = new FakeIncusDaemon()
                    .pool("default", "btrfs")
                    .network("incusbr0", Map.of("ipv4.address", "10.1.2.1/24"))
                    .imageAlias("fedora-test-base", "fp-test-base")
                    .servesExecs()
                    .execOutput("echo ready", "ready\n");
            var configAtStart = new AtomicReference<io.hyperfoil.tools.jjq.value.JqValue>();
            var cmd = new BuildCommand() {
                @Override dev.incusspawn.baseimage.BaseImageReleases baseImageReleases(String imageUrl) { return null; }

                @Override dev.incusspawn.lifecycle.BuildAccounts.Started startBuild(InstanceName buildName, ImageDef def, Map<String, ImageDef> defs) {
                    configAtStart.set(daemon.instance(buildName.value()));
                    return super.startBuild(buildName, def, defs);
                }
            };
            cmd.incus = daemon.client();
            cmd.yes = true;
            cmd.toolDefLoader = new dev.incusspawn.tool.ToolDefLoader();

            var def = trusted("tpl-minimal-test");
            def.setImage("fedora-test-base");
            def.setImageUrl("https://example.invalid/fedora-test-base.tar.xz");
            def.setImageTag("v1");
            // Seed the local alias properties so downloadAndAliasImage reuses it offline
            daemon.client().setImageProperties("fp-test-base", Map.of(
                    BuildCommand.IMAGE_TAG_PROPERTY, "v1",
                    BuildCommand.IMAGE_SOURCE_PROPERTY, "https://example.invalid/fedora-test-base.tar.xz",
                    BuildCommand.IMAGE_PROJECT_PROPERTY, ""));

            var recorded = RecordingOutput.during(() -> cmd.buildSingleImage(def, Map.of("tpl-minimal-test", def)));

            assertEquals(List.of("tpl-minimal-test-rebuilding start", "tpl-minimal-test-rebuilding stop"),
                    daemon.stateActions(), "container build from scratch should start once and stop once at the end");
            assertTrue(recorded.events().stream().noneMatch(e -> e.msg() != null && e.msg().contains("Restarting")),
                    () -> "no restart step should be emitted: " + recorded);

            var atStart = configAtStart.get();
            assertNotNull(atStart, "startBuild should have been called");
            var config = atStart.path("config");
            assertEquals(dev.incusspawn.config.HostResourceSetup.RAW_IDMAP, config.path("raw.idmap").asText());
            assertEquals("165536", config.path("security.idmap.size").asText());
            assertEquals("true", config.path("security.nesting").asText());
            assertEquals(BuildCommand.CONTAINER_RAW_LXC, config.path("raw.lxc").asText());
            if (Platform.isLinux()) {
                assertEquals("true", config.path("security.syscalls.intercept.setxattr").asText());
            }
            var tun = atStart.path("devices").path("tun");
            assertEquals("unix-char", tun.path("type").asText());
            assertEquals("/dev/net/tun", tun.path("source").asText());
            assertEquals("/dev/net/tun", tun.path("path").asText());
            assertEquals("0666", tun.path("mode").asText());
            assertNotNull(daemon.instance("tpl-minimal-test"), "built template should exist under canonical name");

            // Failed units are cleared only once systemd has settled, or a unit failing after
            // the reset would leave the template degraded.
            var execs = daemon.execs().stream().map(e -> String.join(" ", e.command()))
                    .map(c -> c.contains("is-system-running") ? "waitForSystemd"
                            : c.contains("systemctl reset-failed") ? "reset-failed" : "other")
                    .toList();
            int lastSystemdWait = -1;
            int reset = -1;
            for (int i = 0; i < execs.size(); i++) {
                if (execs.get(i).equals("waitForSystemd")) lastSystemdWait = i;
                if (execs.get(i).equals("reset-failed")) {
                    assertEquals(-1, reset, () -> "failed units should be cleared once: " + execs);
                    reset = i;
                }
            }
            assertTrue(lastSystemdWait >= 0, () -> "the build should wait for systemd: " + execs);
            assertTrue(reset > lastSystemdWait,
                    () -> "systemctl reset-failed should run after waitForSystemd: " + execs);
        });
    }

    /**
     * A chain set up in one instance gives each layer its own group, and the one Verifying group
     * at the end says it covers them all (#1935): a bare "Applying layer" note sat between the
     * groups, and the Verifying group read as the last layer's alone.
     */
    @Test
    void aChainBuiltInOneInstanceGroupsEachLayerAndVerifiesAllLayers() throws Exception {
        var base = new ImageDef();
        base.setName("tpl-base");
        var child = new ImageDef();
        child.setName("tpl-child");

        var events = RecordingOutput.during(() -> {
            try (var group = BuildCommand.layerGroup(List.of(base, child), child)) {
                group.step(dev.incusspawn.util.TerminalText.literal("inside"));
            }
            assertNull(BuildCommand.layerGroup(List.of(child), child), "a chain of one needs no layer group");
        }).events();

        assertEquals(List.of(
                new RecordingOutput.Event(RecordingOutput.Kind.GROUP, "Layer", List.of("tpl-child")),
                new RecordingOutput.Event(RecordingOutput.Kind.STEP, "inside", List.of()),
                new RecordingOutput.Event(RecordingOutput.Kind.GROUP_END, null, List.of())), events);
        assertEquals("Verifying all layers", BuildCommand.verifyingTitle(List.of(base, child)).text());
        assertEquals("Verifying", BuildCommand.verifyingTitle(List.of(child)).text());
    }

    @Test
    void mergeToolsReplacesReconfiguredAncestorToolSoSetEnvDoesNotConflict() {
        var setup = new ToolSetup() {
            @Override
            public String name() {
                return "tool";
            }

            @Override
            public List<dev.incusspawn.config.EnvEntry> envEntries(Map<String, String> parameters) {
                return List.of(dev.incusspawn.config.EnvEntry.set("TEST_TOOL_MODEL", parameters.getOrDefault("model", "base")));
            }

            @Override
            public String verifyCommand(Map<String, String> parameters) {
                return "test -x /usr/local/bin/tool";
            }

            @Override
            public void install(Container container, Map<String, String> parameters) {}
        };
        var parentTool = new BuildTools.ResolvedTool("tool", setup, Map.of("model", "base"), false);
        var childTool = new BuildTools.ResolvedTool("tool", setup, Map.of("model", "child"), true);

        var merged = BuildCommand.mergeTools(List.of(parentTool), List.of(childTool));
        assertEquals(1, merged.size());
        assertEquals("child", merged.getFirst().parameters().get("model"));

        var incus = mock(IncusClient.class);
        var ok = new IncusClient.ExecResult(0, "", "");
        when(incus.shellExec(eq("test"), any(String[].class))).thenReturn(ok);
        when(incus.execInContainer(eq("test"), eq("agentuser"), anyString())).thenReturn(ok);
        var container = Container.forBuildSteps(incus, "test");
        var def = new ImageDef();
        def.setName("tpl-child");

        assertDoesNotThrow(() -> GuestProvisioning.writeEnvFile(container, def, Map.of("tpl-child", def), merged, "tpl-child"));
        GuestProvisioning.verifyTools(container, merged, true);
        verify(incus).execInContainer("test", "agentuser", "test -x /usr/local/bin/tool");
    }

    /**
     * A device the running build could not detach is detached again once the instance is
     * stopped, and only that one: the stopped guest has no mount left to unmount.
     */
    @Test
    void failedBuildRetriesOnlyTheStillAttachedDevicesAfterForceStop(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.instanceMetadataOrThrow("tpl-minimal-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "tpl-minimal-rebuilding")));
            when(incus.getInstanceStatus("tpl-minimal-rebuilding")).thenReturn("Running");
            when(incus.scanSubvolumes()).thenReturn(Optional.empty());
            when(incus.supportsVirtualMachines()).thenReturn(Optional.of(true));
            doThrow(new IncusException("device busy"))
                    .doNothing()
                    .when(incus).devicesRemoveAll(eq("tpl-minimal-rebuilding"), anyCollection());
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            doThrow(new IncusException("Failed to install packages")).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            var imageDef = new ImageDef();
            imageDef.setName("tpl-minimal");
            imageDef.setHostResources(List.of(new ImageDef.HostResource("~/a", "/opt/a", "overlay")));

            assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-minimal", imageDef)));

            @SuppressWarnings("unchecked")
            ArgumentCaptor<java.util.Collection<String>> removed = ArgumentCaptor.forClass(java.util.Collection.class);
            var order = inOrder(incus);
            order.verify(incus).shellExec(eq("tpl-minimal-rebuilding"), eq("umount"), anyString());
            order.verify(incus).devicesRemoveAll(eq("tpl-minimal-rebuilding"), removed.capture());
            order.verify(incus).forceStop("tpl-minimal-rebuilding");
            order.verify(incus).devicesRemoveAll(eq("tpl-minimal-rebuilding"), removed.capture());
            order.verify(incus).rename(eq("tpl-minimal-rebuilding"), eq("tpl-minimal-failed-build"));
            verify(incus, times(1)).shellExec(eq("tpl-minimal-rebuilding"), eq("umount"), anyString());
            verify(incus, times(2)).devicesRemoveAll(eq("tpl-minimal-rebuilding"), anyCollection());
            assertEquals(1, removed.getAllValues().getFirst().size());
            assertEquals(List.copyOf(removed.getAllValues().getFirst()), List.copyOf(removed.getAllValues().get(1)));
        });
    }

    /** A build whose devices all came off is not asked to detach them again. */
    @Test
    void failedBuildDoesNotDetachAgainWhatTheFirstPassDetached(@TempDir Path tmp) {
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.instanceMetadataOrThrow("tpl-minimal-rebuilding")).thenReturn(instance("container", Map.of(Metadata.BUILD_NAME, "tpl-minimal-rebuilding")));
            when(incus.getInstanceStatus("tpl-minimal-rebuilding")).thenReturn("Running");
            when(incus.scanSubvolumes()).thenReturn(Optional.empty());
            when(incus.supportsVirtualMachines()).thenReturn(Optional.of(true));
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            doThrow(new IncusException("Failed to install packages")).when(cmd).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            var imageDef = new ImageDef();
            imageDef.setName("tpl-minimal");
            imageDef.setHostResources(List.of(new ImageDef.HostResource("~/a", "/opt/a", "readonly")));

            assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-minimal", imageDef)));

            verify(incus).forceStop("tpl-minimal-rebuilding");
            verify(incus, times(1)).devicesRemoveAll(eq("tpl-minimal-rebuilding"), anyCollection());
        });
    }

    /**
     * A child build whose parent already carries the build's DHCP config and an active
     * systemd-networkd skips rewriting 10-eth0.network and restarting systemd-networkd.
     */
    @Test
    void prepareContainerForPackageInstallSkipsRedundantNetworkdRestart(@TempDir Path tmp) throws Exception {
        var root = Files.createDirectories(tmp.resolve("root"));
        var bin = Files.createDirectories(tmp.resolve("bin"));
        var log = tmp.resolve("calls.log");
        var activeFlag = tmp.resolve("networkd.active");

        var systemctl = bin.resolve("systemctl");
        Files.writeString(systemctl, "#!/bin/sh\n"
                + "echo \"systemctl $*\" >> " + log + "\n"
                + "if [ \"$1\" = 'is-active' ]; then test -f " + activeFlag + "; exit $?; fi\n"
                + "exit 0\n");
        systemctl.toFile().setExecutable(true);
        var tmpfiles = bin.resolve("systemd-tmpfiles");
        Files.writeString(tmpfiles, "#!/bin/sh\necho \"systemd-tmpfiles $*\" >> " + log + "\nexit 0\n");
        tmpfiles.toFile().setExecutable(true);

        var script = BuildCommand.prepareContainerForPackageInstallScript(root.toString());
        var run = (Runnable) () -> {
            try {
                var pb = new ProcessBuilder("bash", "-c", script);
                pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
                assertEquals(0, pb.start().waitFor());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };

        // First run (scratch): writes 10-eth0.network, enables and restarts systemd-networkd.
        run.run();
        assertEquals(BuildCommand.BUILD_NETWORK_CONFIG + "\n",
                Files.readString(root.resolve("etc/systemd/network/10-eth0.network")));
        assertEquals(List.of("systemctl enable systemd-networkd", "systemctl restart systemd-networkd"),
                Files.readAllLines(log));

        // Second run (parent already has matching config and active networkd): no restart!
        Files.writeString(log, "");
        Files.writeString(activeFlag, "1");
        run.run();
        assertEquals(List.of("systemctl is-active --quiet systemd-networkd"), Files.readAllLines(log));

        // Third run (matching config, but networkd not active): enables --now without restarting.
        Files.writeString(log, "");
        Files.delete(activeFlag);
        run.run();
        assertEquals(List.of("systemctl is-active --quiet systemd-networkd",
                "systemctl enable --now systemd-networkd"), Files.readAllLines(log));
    }
}
