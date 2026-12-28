package dev.incusspawn.lifecycle;

import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.incus.ResourceLimits;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What a branch gets for the settings its request leaves open (#869): the same in
 * {@code isx branch} and the TUI's branch dialog, both taken from the template definition.
 */
@ExtendWith({TempHome.class, LinuxBranching.class})
class BranchDefaultsTest {

    private Supplier<Map<String, String>> environment;
    private Predicate<String> hostPathExists;

    /** A Wayland session, its socket there: the one hooks configureGui reads too, so both agree. */
    @BeforeEach
    void inAWaylandSession() {
        environment = BranchFlow.environment;
        hostPathExists = BranchFlow.hostPathExists;
        BranchFlow.environment = () -> Map.of("XDG_RUNTIME_DIR", "/run/user/1000", "WAYLAND_DISPLAY", "wayland-0");
        BranchFlow.hostPathExists = path -> true;
    }

    @AfterEach
    void restoreSession() {
        BranchFlow.environment = environment;
        BranchFlow.hostPathExists = hostPathExists;
    }

    private static Map<String, ImageDef> template(String type, boolean gui) {
        var def = new ImageDef();
        def.setName("tpl-dev");
        def.setType(type);
        def.setGui(gui);
        return Map.of("tpl-dev", def);
    }

    @Test
    void aBranchLeftToItsDefaultsKeepsKvmTheDefinitionAsksFor() {
        // A template built with type: kvm before the build stamped its instance mode
        var daemon = new FakeIncusDaemon()
                .container("tpl-dev", Map.of(Metadata.KVM_ENABLED, "true"))
                .device("tpl-dev", "kvm", Map.of("type", "unix-char", "source", "/dev/kvm"));
        var request = new BranchFlow.Request("tpl-dev", "dev-1", false, null, NetworkMode.AIRGAP,
                null, null, null, null, List.of(), false, Map.of());
        var defs = template("kvm", false);
        BranchFlow.create(daemon.client(), BranchFlow.preflight(daemon.client(), request, defs));

        assertTrue(daemon.instance("dev-1").path("devices").has("kvm"),
                "the definition says type: kvm, as the TUI's dialog would have ticked it");
    }

    @Test
    void theDefinitionDecidesGuiAndKvm() {
        var daemon = new FakeIncusDaemon().container("tpl-dev", Map.of());
        var incus = daemon.client();

        var plain = BranchFlow.defaultsFor("tpl-dev", incus.instanceMetadata("tpl-dev"), template("container", false));
        assertFalse(plain.gui());
        assertFalse(plain.kvm());

        var both = BranchFlow.defaultsFor("tpl-dev", incus.instanceMetadata("tpl-dev"), template("kvm", true));
        assertTrue(both.gui());
        assertTrue(both.kvm());
    }

    @Test
    void withoutADefinitionTheSourceDecides() {
        // A branch of a branch: no definition carries the instance's name
        var daemon = new FakeIncusDaemon().container("dev-1", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE,
                Metadata.GUI_ENABLED, "true", Metadata.INSTANCE_MODE, "kvm", Metadata.KVM_ENABLED, "true"));
        var defaults = BranchFlow.defaultsFor("dev-1", daemon.client().instanceMetadata("dev-1"), template("container", false));
        assertTrue(defaults.gui());
        assertTrue(defaults.kvm());
    }

    @Test
    void aBranchMadeWithoutKvmDoesNotHandItBackToItsOwnBranches() {
        // #1034: dev-1 was branched with --no-kvm from a type: kvm template, so it inherited the
        // template's instance-mode stamp but not kvm-enabled
        var daemon = new FakeIncusDaemon().container("dev-1",
                Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.INSTANCE_MODE, "kvm"));
        var defaults = BranchFlow.defaultsFor("dev-1", daemon.client().instanceMetadata("dev-1"), template("kvm", false));
        assertFalse(defaults.kvm(), "the instance's own kvm-enabled stamp decides, not the template's type");
    }

    @Test
    void aBuiltTemplateWithoutItsDefinitionFallsBackToItsInstanceMode() {
        var daemon = new FakeIncusDaemon().container("tpl-old",
                Map.of(Metadata.TYPE, Metadata.TYPE_BASE, Metadata.INSTANCE_MODE, "kvm"));
        assertTrue(BranchFlow.defaultsFor("tpl-old", daemon.client().instanceMetadata("tpl-old"), Map.of()).kvm());
    }

    @Test
    void anIsxProjectTemplateDoesNotTurnKvmOn() {
        // isx project create copies a template, its instance-mode included, and runs the project's code
        // in the copy. One made before untrusted-lineage was stamped says so by its type alone, and a
        // branch of it by the project stamp it inherits
        assertKvmOffWithNote(new FakeIncusDaemon().container("proj-x", Map.of(Metadata.TYPE, Metadata.TYPE_PROJECT,
                Metadata.INSTANCE_MODE, "kvm", Metadata.UNTRUSTED_LINEAGE, Metadata.TYPE_PROJECT)), "proj-x", Map.of());
        assertKvmOffWithNote(new FakeIncusDaemon().container("proj-x", Map.of(Metadata.TYPE, Metadata.TYPE_PROJECT,
                Metadata.INSTANCE_MODE, "kvm")), "proj-x", Map.of());
        assertKvmOffWithNote(new FakeIncusDaemon().container("dev-1", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE,
                Metadata.KVM_ENABLED, "true", Metadata.PROJECT, "proj-x")), "dev-1", Map.of());
    }

    @Test
    void resourceLimitsFollowTheMachineType() {
        var daemon = new FakeIncusDaemon()
                .container("ct", Map.of())
                .instance("vm", "virtual-machine", "Stopped", Map.of());
        var incus = daemon.client();

        var container = BranchFlow.defaultsFor("ct", incus.instanceMetadata("ct"), Map.of());
        assertNull(container.cpu(), "a container gets no CPU limit");
        assertEquals(ResourceLimits.adaptiveMemoryLimit(BranchFlow.macOS.getAsBoolean()), container.memory());

        var vm = BranchFlow.defaultsFor("vm", incus.instanceMetadata("vm"), Map.of());
        assertEquals(ResourceLimits.defaultVmCpus(), vm.cpu());
        assertEquals(ResourceLimits.defaultVmMemoryLimit(), vm.memory());
        assertEquals(ResourceLimits.defaultDiskLimit(), vm.disk());
    }

    @Test
    void outsideAWaylandSessionGuiIsNotTheDefaultAndSaysWhy() {
        // Both front ends ask defaultsFor, so the dialog does not tick what isx branch would skip
        BranchFlow.environment = Map::of;
        var daemon = new FakeIncusDaemon().container("tpl-dev", Map.of());
        var defaults = BranchFlow.defaultsFor("tpl-dev", daemon.client().instanceMetadata("tpl-dev"),
                template("container", true));
        assertFalse(defaults.gui());
        assertNotNull(defaults.guiNote());
        assertNull(BranchFlow.defaultsFor("tpl-dev", daemon.client().instanceMetadata("tpl-dev"),
                template("container", false)).guiNote(), "nothing to explain when no GUI was asked for");
    }

    @Test
    void aProjectLocalDefinitionDoesNotTurnGuiOn() {
        // GUI hands over the host's GPU and XDG_RUNTIME_DIR: a cloned repository's gui: true
        // still needs --gui
        var daemon = new FakeIncusDaemon().container("tpl-dev", Map.of());
        var defs = template("container", true);
        defs.get("tpl-dev").setProjectRoot(java.nio.file.Path.of("/home/user/cloned"));
        var defaults = BranchFlow.defaultsFor("tpl-dev", daemon.client().instanceMetadata("tpl-dev"), defs);
        assertFalse(defaults.gui());
        assertNotNull(defaults.guiNote());
    }

    @Test
    void aProjectLocalAncestorDoesNotTurnGuiOn() {
        var parent = new ImageDef();
        parent.setName("tpl-proj");
        parent.setType("container");
        parent.setProjectRoot(java.nio.file.Path.of("/home/user/cloned"));

        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-proj");
        child.setType("container");
        child.setGui(true);

        var defs = Map.of("tpl-proj", parent, "tpl-child", child);
        var daemon = new FakeIncusDaemon().container("tpl-child", Map.of());
        var defaults = BranchFlow.defaultsFor("tpl-child", daemon.client().instanceMetadata("tpl-child"), defs);
        assertFalse(defaults.gui());
        assertNotNull(defaults.guiNote());
    }

    @Test
    void anUntrustedLineageDoesNotTurnGuiOn() {
        var defs = template("container", true);
        var tainted = new FakeIncusDaemon().container("tpl-dev",
                Map.of(Metadata.UNTRUSTED_LINEAGE, "built from a failed build"));
        var taintedDefaults = BranchFlow.defaultsFor("tpl-dev", tainted.client().instanceMetadata("tpl-dev"), defs);
        assertFalse(taintedDefaults.gui());
        assertNotNull(taintedDefaults.guiNote());

        var failedBuild = new FakeIncusDaemon().container("tpl-dev",
                Map.of(Metadata.TYPE, Metadata.TYPE_FAILED_BUILD, Metadata.GUI_ENABLED, "true"));
        var failedDefaults = BranchFlow.defaultsFor("tpl-dev", failedBuild.client().instanceMetadata("tpl-dev"), defs);
        assertFalse(failedDefaults.gui());
        assertNotNull(failedDefaults.guiNote());
    }

    @Test
    void aProjectLocalDefinitionDoesNotTurnKvmOn() {
        // KVM hands over /dev/vhost-vsock, whose addresses are the whole host's (#3859): a cloned
        // repository's type: kvm still needs --kvm, and its branch gets neither node
        var defs = template("kvm", false);
        defs.get("tpl-dev").setProjectRoot(java.nio.file.Path.of("/home/user/cloned"));

        var daemon = new FakeIncusDaemon().container("tpl-dev", Map.of());
        var out = dev.incusspawn.util.RecordingOutput.during(() -> branch(daemon, null, defs));
        var devices = daemon.instance("dev-1").path("devices");
        assertFalse(devices.has("kvm"), devices.toString());
        assertFalse(devices.has("vhost-vsock"), devices.toString());
        assertTrue(out.events().stream().anyMatch(e -> e.msg() != null && e.msg().contains("--kvm")),
                "the branch says how to turn it on: " + out.events());

        var chosen = new FakeIncusDaemon().container("tpl-dev", Map.of());
        branch(chosen, true, defs);
        assertTrue(chosen.instance("dev-1").path("devices").has("kvm"), "a person's --kvm still decides");
        assertTrue(chosen.instance("dev-1").path("devices").has("vhost-vsock"));
    }

    private static void branch(FakeIncusDaemon daemon, Boolean kvm, Map<String, ImageDef> defs) {
        var request = new BranchFlow.Request("tpl-dev", "dev-1", false, kvm, NetworkMode.AIRGAP,
                null, null, null, null, List.of(), false, Map.of());
        BranchFlow.create(daemon.client(), BranchFlow.preflight(daemon.client(), request, defs));
    }

    @Test
    void aProjectLocalAncestorDoesNotTurnKvmOn() {
        var parent = new ImageDef();
        parent.setName("tpl-proj");
        parent.setProjectRoot(java.nio.file.Path.of("/home/user/cloned"));
        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-proj");
        child.setType("kvm");

        var daemon = new FakeIncusDaemon().container("tpl-child", Map.of());
        assertKvmOffWithNote(daemon, "tpl-child", Map.of("tpl-proj", parent, "tpl-child", child));
    }

    @Test
    void aSourceBuiltFromAProjectLocalDefinitionDoesNotTurnKvmOn() {
        // Branched with --kvm, then branched again from outside the project: only the stamps say so
        var def = template("kvm", false).get("tpl-dev");
        var source = new dev.incusspawn.config.BuildSource(Map.of("tpl-dev", def), Map.of(), Map.of(), Map.of());
        source.setProjectRoots(Map.of("tpl-dev", "/home/user/cloned"));
        var daemon = new FakeIncusDaemon().container("dev-1", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE,
                Metadata.KVM_ENABLED, "true", Metadata.BUILD_SOURCE, source.toJson()));
        assertKvmOffWithNote(daemon, "dev-1", Map.of());
    }

    @Test
    void anUntrustedLineageDoesNotTurnKvmOn() {
        assertKvmOffWithNote(new FakeIncusDaemon().container("tpl-dev",
                Map.of(Metadata.UNTRUSTED_LINEAGE, "built from a failed build")), "tpl-dev", template("kvm", false));
        assertKvmOffWithNote(new FakeIncusDaemon().container("dev-1", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE,
                Metadata.KVM_ENABLED, "true", Metadata.PARENT, "tpl-dev-failed-build")), "dev-1", Map.of());
    }

    @Test
    void anUnreadableBuildStampTurnsNoPassthroughOn() {
        // It cannot show that no project took part, as BuildSource.usedProjectLocal(String) says
        var daemon = new FakeIncusDaemon().container("dev-1", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE,
                Metadata.KVM_ENABLED, "true", Metadata.GUI_ENABLED, "true", Metadata.BUILD_SOURCE, "{not json"));
        assertKvmOffWithNote(daemon, "dev-1", Map.of());
        assertFalse(BranchFlow.defaultsFor("dev-1", daemon.client().instanceMetadata("dev-1"), Map.of()).gui());
    }

    private static void assertKvmOffWithNote(FakeIncusDaemon daemon, String source, Map<String, ImageDef> defs) {
        var defaults = BranchFlow.defaultsFor(source, daemon.client().instanceMetadata(source), defs);
        assertFalse(defaults.kvm());
        assertNotNull(defaults.kvmNote());
        assertTrue(defaults.kvmNote().contains("--kvm"), defaults.kvmNote());
    }

    @Test
    void anAgentsBranchNeverGetsGui() {
        // isx mcp's request: GPU and the host's Wayland socket are never an agent's by default,
        // even from a gui: true template in a Wayland session
        var daemon = new FakeIncusDaemon().container("tpl-dev", Map.of(Metadata.GUI_ENABLED, "true"));
        var defaults = BranchFlow.defaultsFor("tpl-dev", daemon.client().instanceMetadata("tpl-dev"),
                template("container", true));
        assertTrue(defaults.gui(), "the template asks for GUI");
        assertFalse(BranchFlow.gui(BranchFlow.Request.defaults("tpl-dev", "agent-1"), defaults));
    }

    @Test
    void aVmDoesNotDefaultToGui() {
        // GUI passthrough hands over a GPU device, which a VM cannot start with
        var daemon = new FakeIncusDaemon().instance("tpl-dev", "virtual-machine", "Stopped",
                Map.of(Metadata.GUI_ENABLED, "true"));
        var defaults = BranchFlow.defaultsFor("tpl-dev", daemon.client().instanceMetadata("tpl-dev"),
                template("vm", true));
        assertFalse(defaults.gui());
    }

    @Test
    void creatingABranchDoesNotReadItsSourceAgain() {
        var daemon = new FakeIncusDaemon().container("tpl-dev", Map.of());
        var request = new BranchFlow.Request("tpl-dev", "dev-1", null, null, NetworkMode.AIRGAP,
                null, null, null, null, List.of(), false, Map.of());
        var preflight = BranchFlow.preflight(daemon.client(), request, template("container", false));
        int before = daemon.requests().size();
        BranchFlow.create(daemon.client(), preflight);

        var sourceReads = daemon.requests().subList(before, daemon.requests().size()).stream()
                .filter("GET /1.0/instances/tpl-dev"::equals).count();
        assertEquals(0, sourceReads, "preflight read it: the copy plan and the defaults come from that read\n"
                + String.join("\n", daemon.requests()));
    }

    // What the template's tools are expected to need, stamped by its build (#2355)

    private static final long GIB = 1024L * 1024 * 1024;

    private static String needOf(long bytes) {
        return new dev.incusspawn.tool.MemoryNeed(0, List.of(
                new dev.incusspawn.tool.MemoryNeed.Part("idea-backend", bytes, 0))).stamp();
    }

    @Test
    void aVmIsGivenWhatItsToolsNeed() {
        var stamp = needOf(40 * GIB);
        var daemon = new FakeIncusDaemon().instance("tpl-dev", "virtual-machine", "Stopped",
                Map.of(Metadata.MEMORY_NEED, stamp));
        var defaults = BranchFlow.defaultsFor("tpl-dev", daemon.client().instanceMetadata("tpl-dev"),
                template("vm", false));
        assertNotNull(defaults.memoryNeed());
        assertEquals(ResourceLimits.defaultVmMemoryLimit(40 * GIB), defaults.memory());
        assertNotEquals(ResourceLimits.defaultVmMemoryLimit(), defaults.memory(),
                "the default is a quarter of the host, the raise up to 60% of it");
    }

    @Test
    void aProjectLocalTemplateDoesNotRaiseAVmsMemory() {
        // A cloned repository's definition must not claim most of the host's RAM by itself
        var daemon = new FakeIncusDaemon().instance("tpl-dev", "virtual-machine", "Stopped",
                Map.of(Metadata.MEMORY_NEED, needOf(40 * GIB)));
        var defs = template("vm", false);
        defs.get("tpl-dev").setProjectRoot(java.nio.file.Path.of("/home/user/cloned"));
        var defaults = BranchFlow.defaultsFor("tpl-dev", daemon.client().instanceMetadata("tpl-dev"), defs);
        assertEquals(ResourceLimits.defaultVmMemoryLimit(), defaults.memory());
        assertNotNull(defaults.memoryNeed(), "it is still warned about");
    }

    @Test
    void aContainersLimitIsNotRaised() {
        var daemon = new FakeIncusDaemon().container("tpl-dev", Map.of(Metadata.MEMORY_NEED, needOf(40 * GIB)));
        var defaults = BranchFlow.defaultsFor("tpl-dev", daemon.client().instanceMetadata("tpl-dev"),
                template("container", false));
        assertEquals(ResourceLimits.adaptiveMemoryLimit(BranchFlow.macOS.getAsBoolean()), defaults.memory());
    }

    @Test
    void aBranchGivenLessMemoryThanItsToolsNeedIsToldWhatToPass() {
        // The key and the stamp as literals, so this test also runs, and fails, without the change
        var daemon = new FakeIncusDaemon().container("tpl-dev", Map.of("user.incus-spawn.memory-need",
                "{\"baseline\":0,\"tools\":[{\"name\":\"idea-backend\",\"resident\":6442450944,\"peak\":0}]}"));
        var request = new BranchFlow.Request("tpl-dev", "dev-1", false, null, NetworkMode.AIRGAP,
                null, null, "2GiB", null, List.of(), false, Map.of());
        var defs = template("container", false);
        var out = dev.incusspawn.util.RecordingOutput.during(() ->
                BranchFlow.create(daemon.client(), BranchFlow.preflight(daemon.client(), request, defs)));

        var warning = out.events().stream().filter(e -> e.msg() != null && e.msg().contains("of memory")).findFirst()
                .orElseThrow(() -> new AssertionError(out.events().toString()));
        assertTrue(warning.msg().startsWith("This branch of 'tpl-dev' gets 2GiB of memory"), warning.msg());
        var details = String.join("\n", warning.details());
        assertTrue(details.contains("idea-backend 6 GiB"), details);
        assertTrue(details.contains("--memory 6GiB"), details);
    }

    @Test
    void enoughMemorySaysNothingOfIt() {
        var daemon = new FakeIncusDaemon().container("tpl-dev", Map.of(Metadata.MEMORY_NEED, needOf(GIB)));
        var request = new BranchFlow.Request("tpl-dev", "dev-1", false, null, NetworkMode.AIRGAP,
                null, null, "8GiB", null, List.of(), false, Map.of());
        var defs = template("container", false);
        var out = dev.incusspawn.util.RecordingOutput.during(() ->
                BranchFlow.create(daemon.client(), BranchFlow.preflight(daemon.client(), request, defs)));
        assertTrue(out.events().stream().noneMatch(e -> e.msg() != null && e.msg().contains("of memory")),
                out.events().toString());
    }

    /** The memory warning of a branch on a 32 GiB Mac whose VM has 10 GiB, for tools that need {@code need}, or null. */
    private static dev.incusspawn.util.RecordingOutput.Event memoryWarningOnAMac(String requested, long need) {
        var vmMemory = BranchFlow.macVmMemory;
        var macMemory = BranchFlow.macMemory;
        BranchFlow.macVmMemory = () -> 10 * GIB;
        BranchFlow.macMemory = () -> 32 * GIB;
        try {
            var daemon = new FakeIncusDaemon().container("tpl-dev", Map.of(Metadata.MEMORY_NEED, needOf(need)));
            var request = new BranchFlow.Request("tpl-dev", "dev-1", false, null, NetworkMode.AIRGAP,
                    null, null, requested, null, List.of(), false, Map.of());
            var out = dev.incusspawn.util.RecordingOutput.during(() -> BranchFlow.create(daemon.client(),
                    BranchFlow.preflight(daemon.client(), request, template("container", false))));
            assertEquals(requested == null ? "80%" : requested,
                    daemon.instance("dev-1").path("config").path("limits.memory").asText());
            return out.events().stream().filter(e -> e.msg() != null && e.msg().contains("of memory")).findFirst().orElse(null);
        } finally {
            BranchFlow.macVmMemory = vmMemory;
            BranchFlow.macMemory = macMemory;
        }
    }

    private static String details(dev.incusspawn.util.RecordingOutput.Event warning) {
        return String.join("\n", warning.details());
    }

    @Test
    @ExtendWith(MacOsBranching.class)
    void onAMacTheDefaultCeilingIsReadAgainstTheVm() {
        // Incus makes 7.8 GiB of 80% of 10 GiB: it counts a KiB as 1000 bytes
        assertNull(memoryWarningOnAMac(null, 7 * GIB));
        var warning = memoryWarningOnAMac(null, 8 * GIB);
        assertTrue(warning.msg().startsWith("This branch of 'tpl-dev' gets 80% (7.8 GiB) of memory"), warning.msg());
        assertTrue(details(warning).contains("at most 80% of the memory of the VM that runs the instances"), details(warning));
    }

    @Test
    @ExtendWith(MacOsBranching.class)
    void onAMacAPercentageAPersonGivesIsReadAgainstTheVm() {
        assertNull(memoryWarningOnAMac("50%", 4 * GIB));
        var warning = memoryWarningOnAMac("50%", 5 * GIB);
        assertTrue(warning.msg().startsWith("This branch of 'tpl-dev' gets 50% (4.9 GiB) of memory"), warning.msg());
    }

    @Test
    @ExtendWith(MacOsBranching.class)
    void onAMacWhoseVmIsTooSmallTheWarningAsksForALargerVmNotALargerLimit() {
        // 9.5 GiB would be --memory 10GiB, all of the VM's RAM: a ceiling that never binds
        for (var need : new long[] {12 * GIB, 9 * GIB + GIB / 2}) {
            for (var requested : new String[] {null, "50%", "4GiB"}) {
                var details = details(memoryWarningOnAMac(requested, need));
                assertTrue(details.contains("has 10 GiB") && details.contains("vm.memory"), details);
                assertFalse(details.contains("--memory"), details);
            }
        }
        var fits = details(memoryWarningOnAMac(null, 9 * GIB));
        assertTrue(fits.contains("--memory 9GiB") && !fits.contains("vm.memory"), fits);
    }

    @Test
    @ExtendWith(MacOsBranching.class)
    void onAMacALimitAboveTheVmIsWarnedAboutAsWhatTheVmHas() {
        var warning = memoryWarningOnAMac("16GiB", 12 * GIB);
        assertTrue(warning.msg().startsWith("This branch of 'tpl-dev' gets at most 10 GiB of memory"), warning.msg());
    }

    @Test
    @ExtendWith(MacOsBranching.class)
    void aMacTooSmallForTheToolsIsNotToldToEnlargeItsVm() {
        var details = details(memoryWarningOnAMac(null, 40 * GIB));
        assertTrue(details.contains("This Mac has 32 GiB"), details);
        assertFalse(details.contains("vm.memory") || details.contains("--memory"), details);
    }
}
