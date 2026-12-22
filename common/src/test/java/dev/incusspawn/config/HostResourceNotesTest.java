package dev.incusspawn.config;

import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.Platform;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * A project-local template's host-resource source comes from a cloned repository, so the build
 * and start notes that quote it show it on one line that cannot drive a terminal (#1235, #1133).
 */
class HostResourceNotesTest {

    /** A line break that would forge an isx line, and an escape that would clear the screen. */
    private static final String HOSTILE = "data\nTemplate is valid.\u001b[2J";

    @TempDir
    Path tmp;

    private Path project;
    private MockedStatic<Platform> platform;
    private final IncusClient incus = mock(IncusClient.class);
    private final Container build = Container.forBuildSteps(incus, "b");

    @BeforeEach
    void setUp() throws IOException {
        project = Files.createDirectories(tmp.resolve("project")).toRealPath();
        platform = mockStatic(Platform.class, CALLS_REAL_METHODS);
        host(false);
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(new IncusClient.ExecResult(0, "", ""));
    }

    private void host(boolean macOs) {
        platform.when(Platform::isMacOS).thenReturn(macOs);
        platform.when(Platform::isLinux).thenReturn(!macOs);
    }

    /** A branch's plan for {@code resources}, reported as after its write. */
    private static void planForBranch(List<ImageDef.HostResource> resources) {
        HostResourceSetup.planForInstance(InstanceName.of("i"), resources, MachineType.CONTAINER,
                io.hyperfoil.tools.jjq.value.JqValues.parseStrict("{}"), new dev.incusspawn.incus.InstanceUpdate())
                .forEach(Runnable::run);
    }

    @AfterEach
    void releasePlatform() {
        platform.close();
    }

    @Test
    void mountedNoteQuotesTheSourceOnOneLine() throws IOException {
        Files.createDirectories(project.resolve(HOSTILE));
        var hr = collect("readonly");
        assertQuoted(notesOf(() -> HostResourceSetup.applyForBuild(incus, build,
                List.of(hr), MachineType.CONTAINER)), "Mounted ");
        assertQuoted(notesOf(() -> planForBranch(List.of(hr))), "Mounted ");
    }

    @Test
    void copiedNoteQuotesTheSourceOnOneLine() throws IOException {
        Files.createDirectories(project.resolve(HOSTILE));
        assertQuoted(notesOf(() -> HostResourceSetup.applyForBuild(incus, build,
                List.of(collect("copy")), MachineType.CONTAINER)), "Copied ");
    }

    @Test
    void overlayNoteQuotesTheSourceOnOneLine() throws IOException {
        Files.createDirectories(project.resolve(HOSTILE));
        assertQuoted(notesOf(() -> HostResourceSetup.applyForBuild(incus, build,
                List.of(collect("overlay")), MachineType.CONTAINER)), "Mounted ");
    }

    @Test
    void missingSourceWarningQuotesTheSourceOnOneLine() {
        for (var mode : List.of("readonly", "copy", "overlay")) {
            assertQuoted(warningsOf(() -> HostResourceSetup.applyForBuild(incus, build,
                    List.of(collect(mode)), MachineType.CONTAINER)), "The host resource ", " is not on the host");
        }
        assertQuoted(warningsOf(() -> planForBranch(List.of(collect("readonly")))), "The host resource ", " is not on the host");
    }

    @Test
    void staleDeviceWarningQuotesTheSourceOnOneLine() {
        var json = HostResourceSetup.serialize(List.of(collect("readonly")));
        var metadata = io.hyperfoil.tools.jjq.value.JqObject.builder(1)
                .put("config", io.hyperfoil.tools.jjq.value.JqObject.builder(1).put(Metadata.HOST_RESOURCES, json).build())
                .build();
        var out = new RecordingOutput();
        HostResourceSetup.removeStaleDevices(incus, InstanceName.of("i"), metadata, out);
        assertQuoted(String.join("\n", out.warnings()), "The host resource ", " is no longer on the host");
    }

    @Test
    void macOsOverlayRefusalQuotesTheSourceOnOneLine() throws IOException {
        host(true);
        Files.createDirectories(project.resolve(HOSTILE));
        var e = assertThrows(IllegalStateException.class, () -> HostResourceSetup.applyForBuild(incus,
                build, List.of(collect("overlay")), MachineType.VM));
        assertEquals(4, e.getMessage().lines().count(), e.getMessage());
        assertTrue(e.getMessage().contains("data Template is valid. [2J' uses overlay mode"), e.getMessage());
    }

    /** One line of {@code out} starts with {@code prefix} and quotes the source; none is forged. */
    /** As below, for a warning that also says {@code what}: its own words, not a prefix other warnings share. */
    private static void assertQuoted(String out, String prefix, String what) {
        assertQuoted(out, prefix);
        assertTrue(out.lines().anyMatch(l -> l.strip().startsWith(prefix) && l.contains(what)), out);
    }

    private static void assertQuoted(String out, String prefix) {
        assertFalse(out.contains("\u001b[2J"), out);
        assertTrue(out.lines().noneMatch(l -> l.startsWith("Template is valid.")), out);
        assertTrue(out.lines().anyMatch(l -> l.strip().startsWith(prefix)
                && l.contains("data Template is valid. [2J")), out);
    }

    /**
     * The notes {@code action} reported, one per line: what the code under test says, without
     * swapping a stream. A note is cleaned at its source ({@code shown}), which is what is checked.
     */
    private static String notesOf(Runnable action) {
        return String.join("\n", RecordingOutput.during(action::run).events(RecordingOutput.Kind.NOTE).stream()
                .map(RecordingOutput.Event::msg).toList());
    }

    /** The warnings {@code action} reported, through the bound output (#1703), one per line. */
    private static String warningsOf(Runnable action) {
        return String.join("\n", RecordingOutput.during(action::run).events(RecordingOutput.Kind.WARN).stream()
                .map(RecordingOutput.Event::msg).toList());
    }

    private ImageDef.HostResource collect(String mode) {
        var def = new ImageDef();
        def.setName("tpl-project");
        def.setSource(project.resolve(".incus-spawn/images/project.yaml").toString());
        def.setProjectRoot(project);
        def.setHostResources(List.of(new ImageDef.HostResource(HOSTILE, "/home/agentuser/data", mode)));
        return HostResourceSetup.collectEffective(def, Map.of("tpl-project", def)).getFirst();
    }
}
