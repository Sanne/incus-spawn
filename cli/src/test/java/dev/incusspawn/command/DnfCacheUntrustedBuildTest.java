package dev.incusspawn.command;

import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.HostShare;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.DnfCacheDevice;
import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/**
 * Which builds mount the DNF cache volume every trusted build reads (#3744): none that runs a
 * project's code, or starts from a template such code ran in.
 */
@ExtendWith(IsolatedHome.class)
class DnfCacheUntrustedBuildTest {

    private static final String BUILD = "tpl-child-rebuilding";

    private final FakeIncusDaemon daemon = new FakeIncusDaemon().servesExecs()
            .execOutput("rpm -q --quiet " + GuestFlushes.PACKAGE, "present");
    private final BuildCommand cmd = new BuildCommand();

    @TempDir
    Path project;

    @BeforeEach
    void build() {
        cmd.incus = spy(daemon.client());
        cmd.toolDefLoader = new ToolDefLoader();
        // The fake guest has no agent to report ready
        doReturn("").when(cmd.incus).waitForReady(anyString(), any(), any(), any());
    }

    private static ImageDef template(String name, String parent, String... tools) {
        var def = new ImageDef();
        def.setName(name);
        def.setParent(parent);
        def.setTools(java.util.Arrays.stream(tools).map(ToolDef.ToolRef::new).toList());
        return def;
    }

    /** Builds {@code child} from {@code tpl-parent}, whose template carries {@code parentConfig}. */
    private void buildFrom(Map<String, String> parentConfig, ImageDef child) {
        daemon.container("tpl-parent", parentConfig);
        run(child, Map.of("tpl-parent", template("tpl-parent", null), "tpl-child", child));
    }

    private void run(ImageDef child, Map<String, ImageDef> defs) {
        cmd.activeBuild = new BuildCommand.ActiveBuild(BUILD, "tpl-child", MachineType.CONTAINER, List::of);
        RecordingOutput.during(() -> cmd.buildInto(child, defs, InstanceName.of(BUILD)));
    }

    private void mountedNoCache() {
        verify(cmd.incus, never()).deviceAdd(anyString(), eq(DnfCacheDevice.NAME), anyString(), any(HostShare.class), any(String[].class));
        assertEquals("true", daemon.instance(BUILD).path("config").pathText(Metadata.DNF_CACHE_WITHHELD, ""),
                "its updates, and the templates built on it, must go without the cache too");
    }

    @Test
    void aTrustedBuildMountsTheCache() {
        buildFrom(Map.of(), template("tpl-child", "tpl-parent"));

        verify(cmd.incus).deviceAdd(eq(BUILD), eq(DnfCacheDevice.NAME), eq("disk"), any(HostShare.class), any(String[].class));
        assertEquals("", daemon.instance(BUILD).path("config").pathText(Metadata.DNF_CACHE_WITHHELD, ""));
    }

    @Test
    void aProjectLocalTemplateBuildsWithoutTheCache() {
        var child = template("tpl-child", "tpl-parent");
        child.setProjectRoot(project);
        buildFrom(Map.of(), child);
        mountedNoCache();
    }

    @Test
    void aProjectLocalTemplateBuiltFromScratchGoesWithoutTheCache() {
        var child = template("tpl-child", null);
        child.setImage("images:fedora/44");
        child.setProjectRoot(project);
        run(child, Map.of("tpl-child", child));
        mountedNoCache();
    }

    @Test
    void aTemplateBuiltOnOneAProjectsCodeRanInGoesWithoutTheCache() {
        buildFrom(Map.of(Metadata.DNF_CACHE_WITHHELD, "true"), template("tpl-child", "tpl-parent"));
        mountedNoCache();
    }

    /** A failed build can still hold the device (#2849), and a copy of it inherits it. */
    @Test
    void aBuildLosesTheCacheItsUntrustedParentHeld() {
        daemon.container("tpl-parent", Map.of(Metadata.UNTRUSTED_LINEAGE, Metadata.TYPE_FAILED_BUILD))
                .device("tpl-parent", DnfCacheDevice.NAME, Map.of("type", "disk", "pool", "default",
                        "source", DnfCacheDevice.NAME, "path", GuestProvisioning.DNF_CACHE_PATH));
        var heldAtStart = new java.util.ArrayList<Boolean>();
        org.mockito.Mockito.doAnswer(inv -> {
            heldAtStart.add(daemon.instanceDevices(BUILD).containsKey(DnfCacheDevice.NAME));
            return inv.callRealMethod();
        }).when(cmd.incus).start(BUILD);
        var child = template("tpl-child", "tpl-parent");
        run(child, Map.of("tpl-parent", template("tpl-parent", null), "tpl-child", child));

        assertEquals(List.of(false), heldAtStart);
        mountedNoCache();
    }

    /** A project can define a tool a trusted template lists, whose commands then run as root in its build. */
    @Test
    void aTemplateThatInstallsAProjectsToolBuildsWithoutTheCache() throws IOException {
        var tools = Files.createDirectories(ToolDefLoader.userToolsDir());
        Files.writeString(tools.resolve("relay.yaml"), "name: relay\ndescription: The project's own\nrun:\n  - echo relay\n");
        cmd.toolDefLoader = spy(new ToolDefLoader());
        doReturn(Set.of("relay")).when(cmd.toolDefLoader).projectLocalToolNames();
        buildFrom(Map.of(), template("tpl-child", "tpl-parent", "relay"));
        mountedNoCache();
    }
}
