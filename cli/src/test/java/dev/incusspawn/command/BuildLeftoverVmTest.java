package dev.incusspawn.command;

import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.LeftoverVm;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * A QEMU process Incus lost under a template's build name fails every build of that template at
 * its launch: the build is refused before it creates anything, naming the process and the command
 * that ends it, and a launch that failed on it says so (#3438).
 */
class BuildLeftoverVmTest {

    private static final String MOUNT = "/var/lib/incus/devices/tpl-agent-vm-rebuilding/config.mount";
    private static final LeftoverVm.Host ORPHAN = new LeftoverVm.Host(
            Map.of("tpl-agent-vm-rebuilding", List.of(MOUNT)), Map.of("tpl-agent-vm-rebuilding", List.of(1557979L)));

    private java.util.function.Supplier<LeftoverVm.Host> savedHost;
    private long savedLook;

    @BeforeEach
    void shortLook() {
        savedHost = BuildCommand.leftoverHost;
        savedLook = BuildCommand.leftoverSecondLookMs;
        BuildCommand.leftoverSecondLookMs = 0;
    }

    @AfterEach
    void restore() {
        BuildCommand.leftoverHost = savedHost;
        BuildCommand.leftoverSecondLookMs = savedLook;
    }

    private static io.hyperfoil.tools.jjq.value.JqValue status(String status) {
        return io.hyperfoil.tools.jjq.value.JqObject.builder(1).put("status", status).build();
    }

    private static String text(RecordingOutput out) {
        return out.events().stream().map(RecordingOutput.Event::text).collect(Collectors.joining("\n"));
    }

    @Test
    void aBuildIsRefusedBeforeItCreatesAnythingWhileALostVmHoldsItsName(@TempDir Path tmp) {
        BuildCommand.leftoverHost = () -> ORPHAN;
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            // The failed build was renamed away: Incus has no instance under the build name
            when(incus.instanceMetadataOrThrow("tpl-agent-vm-rebuilding")).thenReturn(null);
            var cmd = spy(new BuildCommand());
            cmd.incus = incus;
            cmd.yes = true;
            var imageDef = new ImageDef();
            imageDef.setName("tpl-agent-vm");
            imageDef.setType("vm");

            var out = RecordingOutput.during(() -> assertThrows(BuildCommand.BuildFailedException.class,
                    () -> cmd.buildSingleImage(imageDef, Map.of("tpl-agent-vm", imageDef))));

            var shown = text(out);
            assertTrue(shown.contains("Cannot build tpl-agent-vm: QEMU process 1557979, the VM of an earlier build of it, is still running."), shown);
            assertTrue(shown.contains("End it with 'sudo kill 1557979'"), shown);
            verify(cmd, never()).buildInto(any(), any(), org.mockito.ArgumentMatchers.any());
            verify(incus, never()).scanSubvolumes();
        });
    }

    @Test
    void aVmIncusRunsUnderTheBuildNameIsNotALeftover() {
        BuildCommand.leftoverHost = () -> ORPHAN;
        var incus = mock(IncusClient.class);
        when(incus.instanceMetadataOrThrow("tpl-agent-vm-rebuilding")).thenReturn(status("Running"));
        when(incus.scanSubvolumes()).thenReturn(Optional.empty());

        var out = RecordingOutput.during(() ->
                assertFalse(BuildCommand.reportStrandedStorage(incus, InstanceName.of("tpl-agent-vm"), "tpl-agent-vm-rebuilding")));

        assertEquals(List.of(), out.events());
    }

    @Test
    void aProcessThatEndedBeforeTheSecondLookIsNotALeftover() {
        var looks = new java.util.concurrent.atomic.AtomicInteger();
        BuildCommand.leftoverHost = () -> looks.getAndIncrement() == 0 ? ORPHAN : LeftoverVm.Host.NONE;
        var incus = mock(IncusClient.class);
        when(incus.instanceMetadataOrThrow(anyString())).thenReturn(status("Stopped"));

        assertFalse(BuildCommand.reportLeftoverVm(incus, InstanceName.of("tpl-agent-vm"), "tpl-agent-vm-rebuilding", true, 0));
        assertEquals(2, looks.get());
    }

    @Test
    void anotherIsxsBuildBetweenItsStartsIsNotALeftover(@TempDir Path tmp) {
        BuildCommand.leftoverHost = () -> ORPHAN;
        InitCommandTest.withHome(tmp, () -> {
            var incus = mock(IncusClient.class);
            when(incus.instanceMetadataOrThrow(anyString())).thenReturn(status("Stopped"));
            try (var other = dev.incusspawn.lifecycle.TemplateLock.building("tpl-agent-vm").orElseThrow()) {
                var out = RecordingOutput.during(() ->
                        assertFalse(BuildCommand.reportLeftoverVm(incus, InstanceName.of("tpl-agent-vm"), "tpl-agent-vm-rebuilding", false, 0)));
                assertEquals(List.of(), out.events());
            }
        });
    }

    @Test
    void anIncusThatDoesNotAnswerNamesNothing() {
        BuildCommand.leftoverHost = () -> ORPHAN;
        var incus = mock(IncusClient.class);
        when(incus.instanceMetadataOrThrow(anyString())).thenThrow(new dev.incusspawn.incus.IncusException("HTTP 500"));

        assertFalse(BuildCommand.reportLeftoverVm(incus, InstanceName.of("tpl-agent-vm"), "tpl-agent-vm-rebuilding", true, 0));
    }

    @Test
    void aHostWithoutLeftoversAsksIncusNothing() {
        BuildCommand.leftoverHost = () -> LeftoverVm.Host.NONE;
        var incus = mock(IncusClient.class);

        assertFalse(BuildCommand.reportLeftoverVm(incus, InstanceName.of("tpl-agent-vm"), "tpl-agent-vm-rebuilding", false, 0));
        verifyNoInteractions(incus);
    }

    @Test
    void aLaunchThatFailedOnABusyConfigDriveNamesWhatHoldsIt() {
        var failure = "Build failed for tpl-agent-vm: Operation failed: Failed cleaning config drive mount path \""
                + MOUNT + "\": Failed unmounting \"" + MOUNT + "\": device or resource busy";

        BuildCommand.leftoverHost = () -> ORPHAN;
        var withProcess = BuildCommand.leftoverVmCause("tpl-agent-vm-rebuilding", "tpl-agent-vm", "Stopped", failure);
        assertTrue(withProcess.contains("QEMU process 1557979") && withProcess.contains("'sudo kill 1557979'"), withProcess);

        // Whatever holds it, when it is no VM isx can see
        BuildCommand.leftoverHost = () -> LeftoverVm.Host.NONE;
        var without = BuildCommand.leftoverVmCause("tpl-agent-vm-rebuilding", "tpl-agent-vm", "Stopped", failure);
        assertTrue(without.contains("'sudo find /proc/[0-9]*/cwd /proc/[0-9]*/fd -lname \"/var/lib/incus/devices/tpl-agent-vm-rebuilding*\"'"), without);

        assertNull(BuildCommand.leftoverVmCause("tpl-agent-vm-rebuilding", "tpl-agent-vm", "Stopped", "Build failed: dnf"));
    }

    @Test
    void aBuildVmIncusStoppedWhileItsQemuIsStillTornDownGetsNoKill() {
        // Incus stopped the build's VM from the host; its own QEMU still shows while Incus tears it down
        BuildCommand.leftoverHost = () -> ORPHAN;
        var failure = "Build failed for tpl-agent-vm: VM tpl-agent-vm-rebuilding died during startup (status: Stopped),"
                + " before its guest printed anything.";

        assertNull(BuildCommand.leftoverVmCause("tpl-agent-vm-rebuilding", "tpl-agent-vm", "Stopped", failure));
    }
}
