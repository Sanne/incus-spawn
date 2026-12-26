package dev.incusspawn.config;

import dev.incusspawn.incus.InstanceName;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class HostResourceSetupTest {

    @Test
    void resolveContainerPathUsesExplicitPath() {
        assertEquals("/custom/path", HostResourceSetup.resolveContainerPath("~/.m2/repository", "/custom/path"));
    }

    @Test
    void resolveContainerPathExpandsTildeInExplicitPath() {
        assertEquals("/home/agentuser/.gitconfig",
                HostResourceSetup.resolveContainerPath("~/sources/templates/.gitconfig", "~/.gitconfig"));
    }

    @Test
    void resolveContainerPathDefaultsFromTilde() {
        assertEquals("/home/agentuser/.m2/repository",
                HostResourceSetup.resolveContainerPath("~/.m2/repository", null));
        assertEquals("/home/agentuser/.gitconfig",
                HostResourceSetup.resolveContainerPath("~/.gitconfig", null));
        assertEquals("/home/agentuser/some/dir",
                HostResourceSetup.resolveContainerPath("~/some/dir", null));
    }

    @Test
    void resolveContainerPathKeepsAbsolutePaths() {
        assertEquals("/opt/cache", HostResourceSetup.resolveContainerPath("/opt/cache", null));
    }

    @Test
    void resolveContainerPathRequiresPathForUrls() {
        assertThrows(IllegalArgumentException.class,
                () -> HostResourceSetup.resolveContainerPath("https://example.com/file", null));
        assertThrows(IllegalArgumentException.class,
                () -> HostResourceSetup.resolveContainerPath("http://example.com/file", null));
    }

    @Test
    void resolveContainerPathAcceptsUrlWithExplicitPath() {
        assertEquals("/home/agentuser/.gitconfig",
                HostResourceSetup.resolveContainerPath("https://example.com/gitconfig", "/home/agentuser/.gitconfig"));
    }

    @Test
    void expandHostTildeExpandsHome() {
        var home = System.getProperty("user.home");
        assertEquals(home + "/.m2/repository", HostResourceSetup.expandHostTilde("~/.m2/repository"));
        assertEquals(home + "/.gitconfig", HostResourceSetup.expandHostTilde("~/.gitconfig"));
    }

    @Test
    void expandHostTildePassesThroughAbsolutePaths() {
        assertEquals("/opt/cache", HostResourceSetup.expandHostTilde("/opt/cache"));
    }

    @Test
    void expandHostTildeHandlesBareHome() {
        var home = System.getProperty("user.home");
        assertEquals(home, HostResourceSetup.expandHostTilde("~"));
    }

    @Test
    void deviceNameIsDeterministic() {
        var name1 = HostResourceSetup.deviceName("/home/agentuser/.m2/repository");
        var name2 = HostResourceSetup.deviceName("/home/agentuser/.m2/repository");
        assertEquals(name1, name2);
        assertTrue(name1.startsWith("hr-"));
    }

    @Test
    void deviceNameIsReadable() {
        assertEquals("hr-home-agentuser--m2-repository",
                HostResourceSetup.deviceName("/home/agentuser/.m2/repository"));
        assertEquals("hr-home-agentuser--gitconfig",
                HostResourceSetup.deviceName("/home/agentuser/.gitconfig"));
    }

    @Test
    void deviceNameTruncatesLongPaths() {
        var longPath = "/home/agentuser/.local/share/containers/storage/overlay-images/very-long-path";
        var name = HostResourceSetup.deviceName(longPath);
        assertTrue(name.length() <= 64, "device name must fit 64-char limit, got: " + name.length() + " (" + name + ")");
        assertTrue(name.startsWith("hr-"));
    }

    @Test
    void overlayDeviceNameFitsIncusLimit() {
        var name = HostResourceSetup.overlayDeviceName("/home/agentuser/.m2/repository");
        assertTrue(name.length() <= 64, "overlay device name must fit Incus 64-char limit, got: " + name.length());
        assertEquals("hr-home-agentuser--m2-repository-lo", name);
    }

    @Test
    void deviceNameDiffersForDifferentPaths() {
        var name1 = HostResourceSetup.deviceName("/home/agentuser/.m2/repository");
        var name2 = HostResourceSetup.deviceName("/home/agentuser/.gitconfig");
        assertNotEquals(name1, name2);
    }

    @Test
    void collectEffectiveSingleImage() {
        var defs = new LinkedHashMap<String, ImageDef>();
        var imageDef = makeImageDef("tpl-test", null, List.of(
                new ImageDef.HostResource("~/.gitconfig", null, "readonly")));
        defs.put("tpl-test", imageDef);

        var result = HostResourceSetup.collectEffective(imageDef, defs);
        assertEquals(1, result.size());
        assertEquals("~/.gitconfig", result.get(0).getSource());
    }

    @Test
    void collectEffectiveInheritsFromParent() {
        var defs = new LinkedHashMap<String, ImageDef>();
        var parent = makeImageDef("tpl-parent", null, List.of(
                new ImageDef.HostResource("~/.gitconfig", null, "readonly")));
        var child = makeImageDef("tpl-child", "tpl-parent", List.of(
                new ImageDef.HostResource("~/.m2/repository", null, "overlay")));
        defs.put("tpl-parent", parent);
        defs.put("tpl-child", child);

        var result = HostResourceSetup.collectEffective(child, defs);
        assertEquals(2, result.size());
    }

    @Test
    void collectEffectiveChildOverridesParentByPath() {
        var defs = new LinkedHashMap<String, ImageDef>();
        var parent = makeImageDef("tpl-parent", null, List.of(
                new ImageDef.HostResource("~/.gitconfig", null, "readonly")));
        var child = makeImageDef("tpl-child", "tpl-parent", List.of(
                new ImageDef.HostResource("~/.gitconfig", null, "copy")));
        defs.put("tpl-parent", parent);
        defs.put("tpl-child", child);

        var result = HostResourceSetup.collectEffective(child, defs);
        assertEquals(1, result.size());
        assertEquals("copy", result.get(0).getMode());
    }

    @Test
    void collectEffectiveDeepChain() {
        var defs = new LinkedHashMap<String, ImageDef>();
        var root = makeImageDef("tpl-root", null, List.of(
                new ImageDef.HostResource("~/.gitconfig", null, "readonly")));
        var mid = makeImageDef("tpl-mid", "tpl-root", List.of(
                new ImageDef.HostResource("~/.m2/repository", null, "overlay")));
        var leaf = makeImageDef("tpl-leaf", "tpl-mid", List.of(
                new ImageDef.HostResource("~/.ssh/config", null, "readonly")));
        defs.put("tpl-root", root);
        defs.put("tpl-mid", mid);
        defs.put("tpl-leaf", leaf);

        var result = HostResourceSetup.collectEffective(leaf, defs);
        assertEquals(3, result.size());
    }

    @Test
    void collectEffectiveEmptyResources() {
        var defs = new LinkedHashMap<String, ImageDef>();
        var imageDef = makeImageDef("tpl-test", null, List.of());
        defs.put("tpl-test", imageDef);

        var result = HostResourceSetup.collectEffective(imageDef, defs);
        assertTrue(result.isEmpty());
    }

    @Test
    void serializeDeserializeRoundTrip() {
        var resources = List.of(
                new ImageDef.HostResource("~/.m2/repository", "/home/agentuser/.m2/repository", "overlay"),
                new ImageDef.HostResource("~/.gitconfig", null, "readonly"));

        var json = HostResourceSetup.serialize(resources);
        var deserialized = HostResourceSetup.deserialize(json);

        assertEquals(2, deserialized.size());
        assertEquals("~/.m2/repository", deserialized.get(0).getSource());
        assertEquals("overlay", deserialized.get(0).getMode());
        assertEquals("~/.gitconfig", deserialized.get(1).getSource());
        assertEquals("readonly", deserialized.get(1).getMode());
    }

    @Test
    void anUnknownKeyIsNotStoredWithTheTemplate() throws Exception {
        // Kept only to warn about at load (#1543): the template's metadata holds what isx read.
        var def = ImageDef.parseYaml("""
                name: tpl-test
                host-resources:
                  - source: ~/.gitconfig
                    target: ~/.gitconfig-isx
                """);

        var stored = JqValues.parseStrict(HostResourceSetup.serialize(def.getHostResources())).asList();
        assertEquals(Set.of("source", "path", "mode"), stored.getFirst().asMap().keySet());
    }

    @Test
    void deserializeEmptyStringReturnsEmptyList() {
        assertTrue(HostResourceSetup.deserialize("").isEmpty());
        assertTrue(HostResourceSetup.deserialize(null).isEmpty());
    }

    @Test
    void deserializeMalformedJsonReturnsEmptyList() {
        assertTrue(HostResourceSetup.deserialize("not json").isEmpty());
    }

    // --- Mount targets: devices attach before first boot, so none may shadow a system directory ---

    @Test
    void mountIntoSystemDirectoriesIsRejected() {
        for (var target : List.of("/etc/containers", "/usr/local/share", "/var/lib/rpm", "/var/lib/foo",
                "/run/x", "/tmp/x", "/boot", "/lib64/x", "/proc/x", "/", "/opt/../etc/x")) {
            for (var mode : List.of("readonly", "overlay")) {
                var hr = new ImageDef.HostResource("~/src", target, mode);
                assertThrows(HostResourceSetup.ForbiddenMountTargetException.class,
                        () -> HostResourceSetup.requireAllowedMountTarget(hr), target + " " + mode);
            }
        }
    }

    @Test
    void aLineBreakOrNulInTheTargetIsRefusedInEveryMode() {
        for (var bad : List.of("/opt/ok\n/tmp/a|/tmp/b|/tmp/c|/etc", "/opt/ok\r/bad", "/opt/ok\0bad", "/etc/ok\0bad")) {
            for (var mode : List.of("readonly", "overlay", "copy")) {
                var e = assertThrows(HostResourceSetup.ForbiddenMountTargetException.class,
                        () -> HostResourceSetup.requireAllowedMountTarget(
                                new ImageDef.HostResource("~/src", bad, mode)), mode);
                assertTrue(e.getMessage().contains("a line break or a NUL character"), e.getMessage());
            }
        }
    }

    /** With no {@code path}, the source names the target. */
    @Test
    void aLineBreakInASourceUsedAsTheTargetIsRefused() {
        assertThrows(HostResourceSetup.ForbiddenMountTargetException.class,
                () -> HostResourceSetup.requireAllowedMountTarget(
                        new ImageDef.HostResource("~/a\n/tmp/l", null, "overlay")));
    }

    /** The TUI resolves the paths of any template it shows, so resolving one must not refuse it. */
    @Test
    void aRefusedTargetStillResolvesForDisplay() {
        assertEquals("/opt/a\nb", HostResourceSetup.resolveContainerPath("~/src", "/opt/a\nb"));
    }

    @Test
    void overlayModeRejectsDelimiterCharactersInMountTarget() {
        for (var bad : List.of("/opt/a|b", "/opt/a,b", "/opt/a:b", "/opt/a\\b", "/\\.\\./\\.\\./dpkg")) {
            var overlay = new ImageDef.HostResource("~/src", bad, "overlay");
            assertThrows(HostResourceSetup.ForbiddenMountTargetException.class,
                    () -> HostResourceSetup.requireAllowedMountTarget(overlay), bad);
            // readonly and copy do not feed overlay mount options or overlay-mounts.conf.
            assertDoesNotThrow(() -> HostResourceSetup.requireAllowedMountTarget(
                    new ImageDef.HostResource("~/src", bad, "readonly")), bad);
            assertDoesNotThrow(() -> HostResourceSetup.requireAllowedMountTarget(
                    new ImageDef.HostResource("~/src", bad, "copy")), bad);
        }
    }

    /** Writing the overlay configuration strips its end, so the boot service would mount at {@code /etc}. */
    @Test
    void anOverlayTargetEndingInWhitespaceIsRefused() {
        for (var bad : List.of("/etc ", "/opt/x\t", "/opt/x/ ")) {
            var e = assertThrows(HostResourceSetup.ForbiddenMountTargetException.class,
                    () -> HostResourceSetup.requireAllowedMountTarget(
                            new ImageDef.HostResource("~/src", bad, "overlay")), bad);
            assertTrue(e.getMessage().contains("ends in whitespace"), e.getMessage());
            assertDoesNotThrow(() -> HostResourceSetup.requireAllowedMountTarget(
                    new ImageDef.HostResource("~/src", bad, "readonly")), bad);
        }
        assertDoesNotThrow(() -> HostResourceSetup.requireAllowedMountTarget(
                new ImageDef.HostResource("~/src", "/opt/a b", "overlay")));
    }

    /** {@code /../../dpkg} is the target {@code /dpkg}, but its layers would be kept in {@code /var/lib/dpkg}. */
    @Test
    void anOverlayTargetClimbingAboveTheRootIsRefused() {
        for (var bad : List.of("/../../dpkg", "/../opt/x", "/opt/../../x", "/../overlays/x")) {
            var e = assertThrows(HostResourceSetup.ForbiddenMountTargetException.class,
                    () -> HostResourceSetup.requireAllowedMountTarget(
                            new ImageDef.HostResource("~/src", bad, "overlay")), bad);
            assertTrue(e.getMessage().contains("climbs above '/'"), e.getMessage());
            // The other modes keep nothing beside their target.
            assertDoesNotThrow(() -> HostResourceSetup.requireAllowedMountTarget(
                    new ImageDef.HostResource("~/src", bad, "readonly")), bad);
        }
        for (var good : List.of("/opt/a/../x", "/opt//x/", "/opt/x..y", "~/../agentuser/x")) {
            assertDoesNotThrow(() -> HostResourceSetup.requireAllowedMountTarget(
                    new ImageDef.HostResource("~/src", good, "overlay")), good);
        }
    }

    @Test
    void collectEffectiveRejectsInjectedOverlayConfLine() {
        var injected = new ImageDef.HostResource(
                "~/src", "/opt/cache\n/tmp/l|/tmp/u|/tmp/w|/etc", "overlay");
        var def = makeImageDef("tpl-bad", null, List.of(injected));
        assertThrows(HostResourceSetup.ForbiddenMountTargetException.class,
                () -> HostResourceSetup.collectEffective(def, Map.of("tpl-bad", def)));
    }

    @Test
    void mountOutsideSystemDirectoriesAndCopyAnywhereAreAllowed() {
        for (var target : List.of("~/.m2", "/home/agentuser/x", "/opt/cache", "/srv/data",
                "/mnt/podman-host-storage", "/etcetera", "/variable")) {
            assertDoesNotThrow(() -> HostResourceSetup.requireAllowedMountTarget(
                    new ImageDef.HostResource("~/src", target, "readonly")), target);
        }
        // copy writes files rather than mounting: placing a config file under /etc is fine.
        assertDoesNotThrow(() -> HostResourceSetup.requireAllowedMountTarget(
                new ImageDef.HostResource("~/storage.conf", "/etc/containers/storage.conf", "copy")));
    }

    @Test
    void collectEffectiveRejectsASystemMountUnlessAChildOverridesItWithCopy() {
        var defs = new LinkedHashMap<String, ImageDef>();
        var parent = makeImageDef("tpl-parent", null, List.of(
                new ImageDef.HostResource("~/storage.conf", "/etc/containers/storage.conf", "readonly")));
        var child = makeImageDef("tpl-child", "tpl-parent", List.of(
                new ImageDef.HostResource("~/storage.conf", "/etc/containers/storage.conf", "copy")));
        defs.put("tpl-parent", parent);
        defs.put("tpl-child", child);

        assertThrows(HostResourceSetup.ForbiddenMountTargetException.class,
                () -> HostResourceSetup.collectEffective(parent, defs));
        assertEquals("copy", HostResourceSetup.collectEffective(child, defs).get(0).getMode());
    }

    @Test
    void branchingFromATemplateBuiltWithASystemMountFailsBeforeCopying() {
        var incus = org.mockito.Mockito.mock(dev.incusspawn.incus.IncusClient.class);
        org.mockito.Mockito.when(incus.configGet("tpl-old", dev.incusspawn.incus.Metadata.HOST_RESOURCES))
                .thenReturn(HostResourceSetup.serialize(List.of(
                        new ImageDef.HostResource("~/src", "/var/lib/foo", "readonly"))));
        org.mockito.Mockito.when(incus.configGet("tpl-ok", dev.incusspawn.incus.Metadata.HOST_RESOURCES))
                .thenReturn(HostResourceSetup.serialize(List.of(
                        new ImageDef.HostResource("~/src", "/opt/foo", "readonly"))));

        var e = assertThrows(HostResourceSetup.ForbiddenMountTargetException.class,
                () -> HostResourceSetup.requireBranchableTemplate(incus, "tpl-old"));
        assertTrue(e.getMessage().contains("isx build tpl-old"), e.getMessage());
        assertDoesNotThrow(() -> HostResourceSetup.requireBranchableTemplate(incus, "tpl-ok"));
    }

    /**
     * What a branch does with {@code resources}: plans them into one update from one read,
     * writes it and reports. Returns the instance as written.
     */
    static io.hyperfoil.tools.jjq.value.JqValue branchWith(dev.incusspawn.incus.FakeIncusDaemon daemon, String name,
                                                           List<ImageDef.HostResource> resources) {
        var incus = daemon.client();
        var read = incus.readInstance(name);
        var update = new dev.incusspawn.incus.InstanceUpdate();
        var reports = HostResourceSetup.planForInstance(InstanceName.of(name), resources,
                dev.incusspawn.incus.MachineType.CONTAINER, read.metadata(), update);
        incus.update(name, read, update);
        reports.forEach(Runnable::run);
        return daemon.instance(name);
    }

    private static List<String> writes(dev.incusspawn.incus.FakeIncusDaemon daemon) {
        return daemon.requests().stream().filter(r -> r.startsWith("PUT ") || r.startsWith("PATCH ")).toList();
    }

    @Test
    void planForInstanceRefusesASystemMountBeforePlanningAnything() {
        var update = new dev.incusspawn.incus.InstanceUpdate();
        assertThrows(HostResourceSetup.ForbiddenMountTargetException.class,
                () -> HostResourceSetup.planForInstance(InstanceName.of("b"), List.of(
                        new ImageDef.HostResource(System.getProperty("java.io.tmpdir"), "/opt/ok", "readonly"),
                        new ImageDef.HostResource("~/src", "/etc/x", "overlay")),
                        dev.incusspawn.incus.MachineType.CONTAINER, JqValues.parseStrict("{}"), update));
        assertTrue(update.isEmpty());
    }

    @Test
    void aBranchAttachesItsResourceWithoutRemovingADeviceItsReadDoesNotHold(@TempDir Path shared) {
        var hr = new ImageDef.HostResource(shared.toString(), "/home/agentuser/shared", "readonly");
        var device = HostResourceSetup.deviceName("/home/agentuser/shared");
        var daemon = new dev.incusspawn.incus.FakeIncusDaemon().container("b", Map.of());

        var after = branchWith(daemon, "b", List.of(hr));
        // A PATCH: removing a device the read does not hold would cost a whole-instance PUT
        assertEquals(List.of("PATCH /1.0/instances/b"), writes(daemon));
        assertEquals(shared.toString(), after.path("devices").path(device).path("source").asText());
        assertEquals("/home/agentuser/shared", after.path("devices").path(device).path("path").asText());
        assertEquals("true", after.path("devices").path(device).path("readonly").asText());
    }

    @Test
    void aBranchReplacesEveryHeldDeviceInOneWrite(@TempDir Path dir) throws Exception {
        var first = Files.createDirectory(dir.resolve("first"));
        var second = Files.createDirectory(dir.resolve("second"));
        var resources = List.of(
                new ImageDef.HostResource(first.toString(), "/home/agentuser/first", "readonly"),
                new ImageDef.HostResource(second.toString(), "/home/agentuser/second", "readonly"));
        var firstDevice = HostResourceSetup.deviceName("/home/agentuser/first");
        var secondDevice = HostResourceSetup.deviceName("/home/agentuser/second");
        var daemon = new dev.incusspawn.incus.FakeIncusDaemon().container("b", Map.of())
                .device("b", firstDevice, Map.of("type", "disk", "source", "/old", "path", "/old"))
                .device("b", secondDevice, Map.of("type", "disk", "source", "/old", "path", "/old"));

        var after = branchWith(daemon, "b", resources);
        // Each removal read and wrote the instance, and each attach wrote it again
        assertEquals(List.of("PUT /1.0/instances/b"), writes(daemon));
        assertEquals(first.toString(), after.path("devices").path(firstDevice).path("source").asText());
        assertEquals(second.toString(), after.path("devices").path(secondDevice).path("source").asText());
    }

    @Test
    void aBranchDropsAHeldDeviceWhoseSourceIsGone(@TempDir Path dir) {
        var gone = dir.resolve("gone").toString();
        var device = HostResourceSetup.deviceName("/home/agentuser/gone");
        var daemon = new dev.incusspawn.incus.FakeIncusDaemon().container("b", Map.of())
                .device("b", device, Map.of("type", "disk", "source", gone, "path", "/home/agentuser/gone"));

        var after = branchWith(daemon, "b", List.of(new ImageDef.HostResource(gone, "/home/agentuser/gone", "readonly")));
        assertTrue(after.path("devices").path(device).isMissingNode(), after.path("devices")::toString);
    }

    @Test
    void removeStaleDevicesRemovesOnlyADeviceItsReadHolds(@TempDir Path dir) {
        var gone = dir.resolve("gone").toString();
        var json = HostResourceSetup.serialize(List.of(
                new ImageDef.HostResource(gone, "/home/agentuser/gone", "readonly")));
        var device = HostResourceSetup.deviceName("/home/agentuser/gone");
        var config = io.hyperfoil.tools.jjq.value.JqObject.builder(1)
                .put(dev.incusspawn.incus.Metadata.HOST_RESOURCES, json).build();
        var held = io.hyperfoil.tools.jjq.value.JqObject.builder(2).put("config", config)
                .put("devices", JqValues.parseStrict(
                        "{\"" + device + "\":{\"type\":\"disk\"}}"))
                .build();
        var removed = io.hyperfoil.tools.jjq.value.JqObject.builder(1).put("config", config).build();

        var incus = org.mockito.Mockito.mock(dev.incusspawn.incus.IncusClient.class);
        var out = new dev.incusspawn.util.RecordingOutput();
        HostResourceSetup.removeStaleDevices(incus, InstanceName.of("i"), held, out);
        org.mockito.Mockito.verify(incus).devicesRemoveAll("i", List.of(device));

        // An earlier start removed it: removing it again would read and write the instance for nothing
        var again = org.mockito.Mockito.mock(dev.incusspawn.incus.IncusClient.class);
        HostResourceSetup.removeStaleDevices(again, InstanceName.of("i"), removed, out);
        org.mockito.Mockito.verifyNoInteractions(again);
        assertEquals(2, out.warnings().size(), out.warnings()::toString);
    }

    @Test
    void hostPathOfDeviceSourceUndoesTheMacOsHomeTranslation() {
        assertEquals(Path.of("/home/me/inbox"),
                HostResourceSetup.hostPathOfDeviceSource("/home/me/inbox", false, "/home/me"));
        assertEquals(Path.of("/Users/me/inbox"),
                HostResourceSetup.hostPathOfDeviceSource("/host/inbox", true, "/Users/me"));
        assertEquals(Path.of("/Users/me"), HostResourceSetup.hostPathOfDeviceSource("/host", true, "/Users/me"));
        // Outside the shared home the path lives in the appliance VM: not checkable from the host.
        assertNull(HostResourceSetup.hostPathOfDeviceSource("/srv/data", true, "/Users/me"));
        assertNull(HostResourceSetup.hostPathOfDeviceSource("/hostile", true, "/Users/me"));
    }

    private static ImageDef makeImageDef(String name, String parent, List<ImageDef.HostResource> hostResources) {
        var def = new ImageDef();
        def.setName(name);
        def.setParent(parent);
        def.setHostResources(hostResources);
        return def;
    }

    @Test
    void projectLocalFileBaseImageMustStayInsideProject(@TempDir Path tmp) throws Exception {
        var project = Files.createDirectories(tmp.resolve("project")).toRealPath();
        var inside = Files.writeString(project.resolve("fedora.tar.xz"), "image");
        var outside = Files.writeString(tmp.resolve("backup.tar.xz"), "private");

        var def = new ImageDef();
        def.setName("tpl-project");
        def.setSource(project.resolve(".incus-spawn/images/project.yaml").toString());
        def.setProjectRoot(project);
        var defs = Map.of("tpl-project", def);

        def.setImageUrl(inside.toUri().toString());
        HostResourceSetup.requireConfinedBaseImages(def, defs);

        def.setImageUrl(outside.toUri().toString());
        assertThrows(HostResourceSetup.HostPathOutsideProjectException.class,
                () -> HostResourceSetup.requireConfinedBaseImages(def, defs));

        def.setImageUrl(inside.toUri().toString());
        def.setVmImageUrl("file://" + project + "/../backup.tar.xz");
        assertThrows(HostResourceSetup.HostPathOutsideProjectException.class,
                () -> HostResourceSetup.requireConfinedBaseImages(def, defs));

        // The same URL is fine from a trusted layer: that is the local image-testing workflow.
        def.setProjectRoot(null);
        HostResourceSetup.requireConfinedBaseImages(def, defs);
    }
}
