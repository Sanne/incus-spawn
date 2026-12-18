package dev.incusspawn.workshop;

import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.workshop.StagingApplier.ApplyResult;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import dev.incusspawn.workshop.WorkshopManifest.ReadTier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(IsolatedHome.class)
class StagingApplierTest {

    @Test
    void appliesParentsBeforeChildrenAndDeletesChildrenBeforeParents(@TempDir Path stagingRoot) throws IOException {
        var userImages = ImageDef.userImagesDir();
        Files.createDirectories(userImages);
        var oldParentFile = userImages.resolve("tpl-old-parent.yaml");
        var oldChildFile = userImages.resolve("tpl-old-child.yaml");
        Files.writeString(oldParentFile, "name: tpl-old-parent\nparent: tpl-minimal\n");
        Files.writeString(oldChildFile, "name: tpl-old-child\nparent: tpl-old-parent\n");

        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var policy = DestinationPolicy.of(config);
        var tools = ToolDefLoader.withoutProjectTools(List.of()).withoutReportingWarnings();
        var store = new StagingStore(stagingRoot);
        store.createSession("topo", ReadTier.FULL, null, null, null);

        // Stage child before parent before grandparent, and parent delete before child delete.
        store.stageCreate("topo", DefinitionKind.TEMPLATE, "tpl-grandchild",
                policy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-grandchild", null, live),
                "name: tpl-grandchild\nparent: tpl-parent\n", "grandchild");
        store.stageCreate("topo", DefinitionKind.TEMPLATE, "tpl-parent",
                policy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-parent", null, live),
                "name: tpl-parent\nparent: tpl-grandparent\n", "parent");
        store.stageCreate("topo", DefinitionKind.TEMPLATE, "tpl-grandparent",
                policy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-grandparent", null, live),
                "name: tpl-grandparent\nparent: tpl-minimal\n", "grandparent");
        store.stageDelete("topo", DefinitionKind.TEMPLATE, "tpl-old-parent",
                policy.resolveDelete(DefinitionKind.TEMPLATE, "tpl-old-parent", live), "delete parent");
        store.stageDelete("topo", DefinitionKind.TEMPLATE, "tpl-old-child",
                policy.resolveDelete(DefinitionKind.TEMPLATE, "tpl-old-child", live), "delete child");

        var manifest = store.loadRequired("topo");
        var outcome = StagingApplier.applyAll(manifest, policy, live, config, tools, ToolDefLoader.CDI_TOOLS);
        var applied = assertInstanceOf(ApplyResult.Applied.class, outcome);

        var namesInOrder = applied.changes().stream().map(c -> c.entry().name()).toList();
        assertEquals(List.of("tpl-grandparent", "tpl-parent", "tpl-grandchild", "tpl-old-child", "tpl-old-parent"),
                namesInOrder);

        assertTrue(Files.isRegularFile(userImages.resolve("tpl-grandparent.yaml")));
        assertTrue(Files.isRegularFile(userImages.resolve("tpl-parent.yaml")));
        assertTrue(Files.isRegularFile(userImages.resolve("tpl-grandchild.yaml")));
        assertFalse(Files.exists(oldChildFile));
        assertFalse(Files.exists(oldParentFile));
    }

    @Test
    void detectsConcurrentHostModificationBeforeWritingAnything(@TempDir Path tmp) throws IOException {
        var searchRoot = tmp.resolve("templates");
        var searchImages = searchRoot.resolve("images");
        Files.createDirectories(searchImages);
        var existingFile = searchImages.resolve("tpl-app.yaml");
        var originalYaml = "name: tpl-app\nparent: tpl-minimal\ndescription: v1\n";
        Files.writeString(existingFile, originalYaml);

        var config = new SpawnConfig();
        config.setSearchPaths(List.of(searchRoot.toString()));
        var live = ImageDef.loadTrusted(config.getSearchPaths(), ignored -> {});
        var policy = DestinationPolicy.of(config);
        var tools = ToolDefLoader.withoutProjectTools(config.getSearchPaths()).withoutReportingWarnings();
        var store = new StagingStore(tmp.resolve("staging"));
        store.createSession("conflict", ReadTier.FULL, null, null, null);

        // Stage both a clean create and an edit of existingFile.
        store.stageCreate("conflict", DefinitionKind.TEMPLATE, "tpl-clean",
                policy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-clean", null, live),
                "name: tpl-clean\nparent: tpl-minimal\n", "new clean template");
        store.stageEdit("conflict", DefinitionKind.TEMPLATE, "tpl-app",
                policy.resolveEdit(DefinitionKind.TEMPLATE, "tpl-app", live),
                "name: tpl-app\nparent: tpl-minimal\ndescription: staged v2\n", "edit app");

        // Concurrent host modification on existingFile after staging!
        var concurrentYaml = "name: tpl-app\nparent: tpl-minimal\ndescription: host concurrent edit\n";
        Files.writeString(existingFile, concurrentYaml);

        var outcome = StagingApplier.applyAll(store.loadRequired("conflict"), policy, live, config, tools, ToolDefLoader.CDI_TOOLS);
        var conflict = assertInstanceOf(ApplyResult.Conflict.class, outcome);
        assertEquals(1, conflict.conflicts().size());
        assertEquals("tpl-app", conflict.conflicts().getFirst().entry().name());

        // Nothing in the batch was touched on disk (not even the unrelated clean create).
        assertEquals(concurrentYaml, Files.readString(existingFile));
        assertFalse(Files.exists(ImageDef.userImagesDir().resolve("tpl-clean.yaml")));
    }

    @Test
    void detectsConcurrentHostModificationOnDeleteAndConcurrentCreationOnCreate(@TempDir Path tmp) throws IOException {
        var userImages = ImageDef.userImagesDir();
        Files.createDirectories(userImages);
        var toDelete = userImages.resolve("tpl-bye.yaml");
        Files.writeString(toDelete, "name: tpl-bye\nparent: tpl-minimal\n");

        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var policy = DestinationPolicy.of(config);
        var tools = ToolDefLoader.withoutProjectTools(List.of()).withoutReportingWarnings();
        var store = new StagingStore(tmp.resolve("staging"));
        store.createSession("c2", ReadTier.FULL, null, null, null);

        store.stageDelete("c2", DefinitionKind.TEMPLATE, "tpl-bye",
                policy.resolveDelete(DefinitionKind.TEMPLATE, "tpl-bye", live), "remove");
        store.stageCreate("c2", DefinitionKind.TEMPLATE, "tpl-race",
                policy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-race", null, live),
                "name: tpl-race\nparent: tpl-minimal\n", "create");

        // Modify toDelete and create tpl-race.yaml concurrently on host.
        Files.writeString(toDelete, "name: tpl-bye\nparent: tpl-minimal\ndescription: changed\n");
        var raceFile = userImages.resolve("tpl-race.yaml");
        Files.writeString(raceFile, "name: tpl-race\nparent: tpl-minimal\ndescription: host made it\n");

        var outcome = StagingApplier.applyAll(store.loadRequired("c2"), policy, live, config, tools, ToolDefLoader.CDI_TOOLS);
        var conflict = assertInstanceOf(ApplyResult.Conflict.class, outcome);
        assertEquals(2, conflict.conflicts().size());
        assertTrue(Files.exists(toDelete));
        assertTrue(Files.readString(raceFile).contains("host made it"));
    }

    @Test
    void partialSubsetApplyReValidatesOverlayBeforeTouchingDisk(@TempDir Path tmp) throws IOException {
        var userImages = ImageDef.userImagesDir();
        Files.createDirectories(userImages);
        var appFile = userImages.resolve("tpl-app.yaml");
        var originalApp = "name: tpl-app\nparent: tpl-minimal\ndescription: original\n";
        Files.writeString(appFile, originalApp);

        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var policy = DestinationPolicy.of(config);
        var tools = ToolDefLoader.withoutProjectTools(List.of()).withoutReportingWarnings();
        var store = new StagingStore(tmp.resolve("staging"));
        store.createSession("subset", ReadTier.FULL, null, null, null);

        store.stageCreate("subset", DefinitionKind.TEMPLATE, "tpl-shared",
                policy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-shared", null, live),
                "name: tpl-shared\nparent: tpl-minimal\n", "new shared parent");
        store.stageEdit("subset", DefinitionKind.TEMPLATE, "tpl-app",
                policy.resolveEdit(DefinitionKind.TEMPLATE, "tpl-app", live),
                "name: tpl-app\nparent: tpl-shared\ndescription: reparented\n", "reparent app");

        // Picking ONLY the reparented child without its new parent fails subset overlay validation!
        var badSubset = StagingApplier.applyAndCommit(store, "subset", List.of("template:tpl-app"),
                policy, live, config, tools, ToolDefLoader.CDI_TOOLS);
        var failed = assertInstanceOf(ApplyResult.ValidationFailed.class, badSubset);
        assertTrue(failed.validation().allErrors().stream()
                .anyMatch(f -> "parent".equals(f.field()) && f.message().contains("tpl-shared")));
        assertEquals(originalApp, Files.readString(appFile));
        assertEquals(2, store.loadRequired("subset").stagedEntries().size());

        // Picking ONLY the new parent is valid standalone: applies tpl-shared and leaves tpl-app staged.
        var okSubset = StagingApplier.applyAndCommit(store, "subset", List.of("template:tpl-shared"),
                policy, live, config, tools, ToolDefLoader.CDI_TOOLS);
        var applied = assertInstanceOf(ApplyResult.Applied.class, okSubset);
        assertEquals(1, applied.changes().size());
        assertTrue(Files.isRegularFile(userImages.resolve("tpl-shared.yaml")));
        assertEquals(originalApp, Files.readString(appFile));

        var remaining = store.loadRequired("subset").stagedEntries();
        assertEquals(1, remaining.size());
        assertEquals("template:tpl-app", remaining.getFirst().id());
    }

    @Test
    void partialSubsetDeleteWithoutReparentedChildIsRefusedAndFullBatchAppliesEditBeforeDelete(@TempDir Path tmp) throws IOException {
        var userImages = ImageDef.userImagesDir();
        Files.createDirectories(userImages);
        var oldParentFile = userImages.resolve("tpl-old.yaml");
        var childFile = userImages.resolve("tpl-child.yaml");
        Files.writeString(oldParentFile, "name: tpl-old\nparent: tpl-minimal\n");
        Files.writeString(childFile, "name: tpl-child\nparent: tpl-old\n");

        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var policy = DestinationPolicy.of(config);
        var tools = ToolDefLoader.withoutProjectTools(List.of()).withoutReportingWarnings();
        var store = new StagingStore(tmp.resolve("staging"));
        store.createSession("reparent-del", ReadTier.FULL, null, null, null);

        store.stageDelete("reparent-del", DefinitionKind.TEMPLATE, "tpl-old",
                policy.resolveDelete(DefinitionKind.TEMPLATE, "tpl-old", live), "remove old parent");
        store.stageEdit("reparent-del", DefinitionKind.TEMPLATE, "tpl-child",
                policy.resolveEdit(DefinitionKind.TEMPLATE, "tpl-child", live),
                "name: tpl-child\nparent: tpl-minimal\n", "reparent off old");

        // Subset with only the delete orphans tpl-child and is refused before touching disk.
        var badSubset = StagingApplier.applySubset(store.loadRequired("reparent-del"),
                List.of("template:tpl-old"), policy, live, config, tools, ToolDefLoader.CDI_TOOLS);
        assertInstanceOf(ApplyResult.ValidationFailed.class, badSubset);
        assertTrue(Files.exists(oldParentFile));

        // Full batch edits tpl-child first, then deletes tpl-old.
        var full = StagingApplier.applyAll(store.loadRequired("reparent-del"),
                policy, live, config, tools, ToolDefLoader.CDI_TOOLS);
        var applied = assertInstanceOf(ApplyResult.Applied.class, full);
        assertEquals(List.of("tpl-child", "tpl-old"),
                applied.changes().stream().map(c -> c.entry().name()).toList());
        assertFalse(Files.exists(oldParentFile));
        assertTrue(Files.readString(childFile).contains("parent: tpl-minimal"));
    }

    @Test
    void builtInOverrideEditAppliesToUserImagesDirAndDetectsConcurrentOverride(@TempDir Path tmp) throws IOException {
        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var policy = DestinationPolicy.of(config);
        var tools = ToolDefLoader.withoutProjectTools(List.of()).withoutReportingWarnings();
        var store = new StagingStore(tmp.resolve("staging"));
        store.createSession("override", ReadTier.BUILTIN, null, null, null);

        store.stageEdit("override", DefinitionKind.TEMPLATE, "tpl-java",
                policy.resolveEdit(DefinitionKind.TEMPLATE, "tpl-java", live),
                "name: tpl-java\nparent: tpl-dev\ndescription: Custom Java\n", "override built-in");

        var outcome = StagingApplier.applyAll(store.loadRequired("override"), policy, live, config, tools, ToolDefLoader.CDI_TOOLS);
        var applied = assertInstanceOf(ApplyResult.Applied.class, outcome);
        assertEquals(1, applied.changes().size());
        var written = ImageDef.userImagesDir().resolve("java.yaml");
        assertTrue(Files.isRegularFile(written));
        assertTrue(Files.readString(written).contains("Custom Java"));

        // Re-applying the same override now detects that java.yaml already exists on the host.
        var second = StagingApplier.applyAll(store.loadRequired("override"), policy, live, config, tools, ToolDefLoader.CDI_TOOLS);
        assertInstanceOf(ApplyResult.Conflict.class, second);
    }
}
