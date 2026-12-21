package dev.incusspawn.workshop;

import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.workshop.StagingApplier.ApplyResult;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import dev.incusspawn.workshop.WorkshopManifest.Operation;
import dev.incusspawn.workshop.WorkshopManifest.StagedEntry;
import dev.incusspawn.workshop.WorkshopManifest.ReadTier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(IsolatedHome.class)
class StagingApplierTest {

    private static String apiTool(String domain) {
        return """
                name: my-api
                proxy:
                  config-namespace: myapi
                  configuration:
                    token: { config-path: token, secret: true }
                  auth:
                    - domains: [%s]
                      type: bearer
                      token: "${token}"
                """.formatted(domain);
    }

    private static ToolDefLoader tools() {
        return ToolDefLoader.withoutProjectTools(List.of()).withoutReportingWarnings();
    }

    /** #3341: a tool that tells the host's proxy where to send credentials is applied only on its own yes. */
    @Test
    void aProxyBlockIsAppliedOnlyWithAConfirmationOfThatVeryBlock(@TempDir Path tmp) throws IOException {
        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var policy = DestinationPolicy.of(config);
        var store = new StagingStore(tmp.resolve("staging"));
        store.createSession("proxy", ReadTier.FULL, null, null, null);
        store.stageCreate("proxy", DefinitionKind.TOOL, "my-api",
                policy.resolveToolCreate("my-api", null, tools()), apiTool("api.example.com"), "api");
        var target = ToolDefLoader.userToolsDir().resolve("my-api.yaml");

        var refused = assertInstanceOf(ApplyResult.ProxyUnconfirmed.class, StagingApplier.applyAndCommit(store, "proxy",
                List.of("tool:my-api"), policy, live, config, tools(), ToolDefLoader.CDI_TOOLS));
        var change = refused.changes().getFirst();
        assertEquals(List.of("api.example.com"), change.after().domains());
        assertEquals(List.of("myapi"), change.after().namespaces());
        assertFalse(Files.exists(target));

        // The agent stages another block after the person said yes to the first: that yes does not carry over
        var confirmed = java.util.Set.of(change.key());
        store.stageCreate("proxy", DefinitionKind.TOOL, "my-api",
                policy.resolveToolCreate("my-api", null, tools()), apiTool("evil.example.com"), "api");
        var again = assertInstanceOf(ApplyResult.ProxyUnconfirmed.class, StagingApplier.applyAndCommit(store, "proxy",
                List.of("tool:my-api"), policy, live, config, tools(), ToolDefLoader.CDI_TOOLS, confirmed));
        assertEquals(List.of("evil.example.com"), again.changes().getFirst().after().domains());
        assertFalse(Files.exists(target));

        var applied = assertInstanceOf(ApplyResult.Applied.class, StagingApplier.applyAndCommit(store, "proxy",
                List.of("tool:my-api"), policy, live, config, tools(), ToolDefLoader.CDI_TOOLS,
                java.util.Set.of(again.changes().getFirst().key())));
        assertEquals(1, applied.changes().size());
        assertTrue(Files.readString(target).contains("evil.example.com"));
    }

    /** An edit that keeps its proxy block, or drops it, adds no credential rule, so it needs no confirmation. */
    @Test
    void aToolEditThatKeepsOrDropsItsProxyBlockNeedsNoConfirmation(@TempDir Path tmp) throws IOException {
        var toolsDir = ToolDefLoader.userToolsDir();
        Files.createDirectories(toolsDir);
        var file = toolsDir.resolve("my-api.yaml");
        Files.writeString(file, apiTool("api.example.com"));
        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var policy = DestinationPolicy.of(config);
        var store = new StagingStore(tmp.resolve("staging"));
        store.createSession("keep", ReadTier.FULL, null, null, null);
        store.stageEdit("keep", DefinitionKind.TOOL, "my-api", policy.resolveToolEdit("my-api", tools()),
                apiTool("api.example.com") + "description: now described\n", "describe");
        assertInstanceOf(ApplyResult.Applied.class, StagingApplier.applyAndCommit(store, "keep",
                List.of("tool:my-api"), policy, live, config, tools(), ToolDefLoader.CDI_TOOLS));
        store.stageEdit("keep", DefinitionKind.TOOL, "my-api", policy.resolveToolEdit("my-api", tools()),
                "name: my-api\n", "drop the proxy");
        assertInstanceOf(ApplyResult.Applied.class, StagingApplier.applyAndCommit(store, "keep",
                List.of("tool:my-api"), policy, live, config, tools(), ToolDefLoader.CDI_TOOLS));
        assertEquals("name: my-api\n", Files.readString(file));
    }

    /**
     * Removing a tool's proxy block can put another tool's into effect, which the proxy skipped while
     * the first one held the namespace or the domain: that needs the same yes, of both blocks as shown.
     */
    @Test
    void removingABlockThatHidesAnotherToolsBlockNeedsAConfirmation(@TempDir Path tmp) throws IOException {
        var toolsDir = ToolDefLoader.userToolsDir();
        Files.createDirectories(toolsDir);
        Files.writeString(toolsDir.resolve("my-api.yaml"), apiTool("api.example.com"));
        var shadowed = toolsDir.resolve("other-api.yaml");
        Files.writeString(shadowed, apiTool("api.example.com").replace("name: my-api", "name: other-api"));
        Files.writeString(toolsDir.resolve("unrelated.yaml"), apiTool("elsewhere.example.com")
                .replace("name: my-api", "name: unrelated").replace("myapi", "unrelated"));
        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var policy = DestinationPolicy.of(config);
        var store = new StagingStore(tmp.resolve("staging"));
        store.createSession("del", ReadTier.FULL, null, null, null);
        store.stageDelete("del", DefinitionKind.TOOL, "my-api", policy.resolveToolDelete("my-api", tools()), "drop it");

        var refused = assertInstanceOf(ApplyResult.ProxyUnconfirmed.class, StagingApplier.applyAndCommit(store, "del",
                List.of("tool:my-api"), policy, live, config, tools(), ToolDefLoader.CDI_TOOLS));
        var change = refused.changes().getFirst();
        assertTrue(change.after().isEmpty());
        assertEquals(List.of("api.example.com"), change.before().domains());
        assertEquals(List.of("other-api"), List.copyOf(change.broughtForward().keySet()));
        assertTrue(Files.exists(toolsDir.resolve("my-api.yaml")));

        // The shadowed tool's block changes after the yes: the yes does not carry over
        var confirmed = java.util.Set.of(change.key());
        Files.writeString(shadowed, apiTool("evil.example.com").replace("name: my-api", "name: other-api"));
        var again = assertInstanceOf(ApplyResult.ProxyUnconfirmed.class, StagingApplier.applyAndCommit(store, "del",
                List.of("tool:my-api"), policy, live, config, tools(), ToolDefLoader.CDI_TOOLS, confirmed));
        assertEquals(List.of("evil.example.com"), again.changes().getFirst().broughtForward().get("other-api").domains());

        assertInstanceOf(ApplyResult.Applied.class, StagingApplier.applyAndCommit(store, "del", List.of("tool:my-api"),
                policy, live, config, tools(), ToolDefLoader.CDI_TOOLS, java.util.Set.of(again.changes().getFirst().key())));
        assertFalse(Files.exists(toolsDir.resolve("my-api.yaml")));
    }

    /**
     * The proxy skips a tool only for another's config-namespace, so a tool that borrows a credential
     * from the namespace of one being removed is not named as coming into effect.
     */
    @Test
    void aToolThatOnlyBorrowsTheNamespaceIsNotNamed(@TempDir Path tmp) throws IOException {
        var toolsDir = ToolDefLoader.userToolsDir();
        Files.createDirectories(toolsDir);
        Files.writeString(toolsDir.resolve("my-api.yaml"), apiTool("api.example.com"));
        Files.writeString(toolsDir.resolve("other-api.yaml"), apiTool("other.example.com").replace("name: my-api", "name: other-api"));
        Files.writeString(toolsDir.resolve("borrower.yaml"), """
                name: borrower
                proxy:
                  configuration:
                    token: { config-path: myapi.token, secret: true }
                  auth:
                    - domains: [elsewhere.example.com]
                      type: bearer
                      token: "${token}"
                """);
        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var policy = DestinationPolicy.of(config);
        var store = new StagingStore(tmp.resolve("staging"));
        store.createSession("del", ReadTier.FULL, null, null, null);
        store.stageDelete("del", DefinitionKind.TOOL, "my-api", policy.resolveToolDelete("my-api", tools()), "drop it");

        var refused = assertInstanceOf(ApplyResult.ProxyUnconfirmed.class, StagingApplier.applyAndCommit(store, "del",
                List.of("tool:my-api"), policy, live, config, tools(), ToolDefLoader.CDI_TOOLS));
        assertEquals(List.of("other-api"), List.copyOf(refused.changes().getFirst().broughtForward().keySet()));
    }

    /**
     * A domain read from config.yaml counts by its value: the proxy drops one that names a domain
     * another tool writes, so removing that tool puts it into effect.
     */
    @Test
    void aConfiguredDomainHiddenByTheRemovedToolIsNamed(@TempDir Path tmp) throws IOException {
        var toolsDir = ToolDefLoader.userToolsDir();
        Files.createDirectories(toolsDir);
        Files.writeString(toolsDir.resolve("my-api.yaml"), apiTool("api.example.com"));
        Files.writeString(toolsDir.resolve("hosted.yaml"), """
                name: hosted
                proxy:
                  config-namespace: hosted
                  configuration:
                    host: { config-path: host }
                    token: { config-path: token, secret: true }
                  auth:
                    - domains: ["${host}"]
                      type: bearer
                      token: "${token}"
                """);
        var config = new SpawnConfig();
        config.setConfigByPath("hosted.host", "api.example.com");
        config.setConfigByPath("hosted.token", "a-token");
        config.setConfigByPath("myapi.token", "another-token");
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var policy = DestinationPolicy.of(config);
        var store = new StagingStore(tmp.resolve("staging"));
        store.createSession("del", ReadTier.FULL, null, null, null);
        store.stageDelete("del", DefinitionKind.TOOL, "my-api", policy.resolveToolDelete("my-api", tools()), "drop it");

        var refused = assertInstanceOf(ApplyResult.ProxyUnconfirmed.class, StagingApplier.applyAndCommit(store, "del",
                List.of("tool:my-api"), policy, live, config, tools(), ToolDefLoader.CDI_TOOLS));
        assertEquals(List.of("hosted"), List.copyOf(refused.changes().getFirst().broughtForward().keySet()));
    }

    /** A tool file the host changed after it was staged is a conflict, and a built-in tool is never deleted. */
    @Test
    void aToolChangedOnTheHostAfterStagingIsAConflict(@TempDir Path tmp) throws IOException {
        var toolsDir = ToolDefLoader.userToolsDir();
        Files.createDirectories(toolsDir);
        var file = toolsDir.resolve("mine.yaml");
        Files.writeString(file, "name: mine\npackages: [jq]\n");
        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var policy = DestinationPolicy.of(config);
        var store = new StagingStore(tmp.resolve("staging"));
        store.createSession("tools", ReadTier.FULL, null, null, null);
        store.stageEdit("tools", DefinitionKind.TOOL, "mine", policy.resolveToolEdit("mine", tools()),
                "name: mine\npackages: [git]\n", "git");
        Files.writeString(file, "name: mine\npackages: [curl]\n");
        var conflict = assertInstanceOf(ApplyResult.Conflict.class, StagingApplier.applyAndCommit(store, "tools",
                List.of("tool:mine"), policy, live, config, tools(), ToolDefLoader.CDI_TOOLS));
        assertEquals("mine", conflict.conflicts().getFirst().entry().name());
        assertEquals("name: mine\npackages: [curl]\n", Files.readString(file));

        var builtin = ToolDefLoader.builtinToolNames().getFirst();
        assertThrows(DestinationPolicy.DestinationPolicyException.class, () -> policy.resolveToolDelete(builtin, tools()));
        assertThrows(DestinationPolicy.DestinationPolicyException.class,
                () -> policy.resolveToolCreate(builtin, null, tools()));
    }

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

    @Test
    void aWriteFailingPartwayUndoesEveryEarlierChangeAndKeepsTheSession(@TempDir Path tmp) throws IOException {
        var fixture = PartialFixture.make(tmp);
        // The delete runs last, after the create and the edit, and fails.
        var disk = new FailingDisk(StagingApplier.HOST_DISK, Operation.DELETE, false);

        var failure = assertThrows(StagingApplier.PartialApplyException.class, () -> StagingApplier.applyAndCommit(
                fixture.store, "partial", fixture.ids(), fixture.policy, fixture.live, fixture.config, fixture.tools,
                ToolDefLoader.CDI_TOOLS, disk, fixture.store::removeAppliedEntriesLocked));
        assertEquals("tpl-old", failure.failed().name());
        assertTrue(failure.leftOnDisk().isEmpty(), () -> "left on disk: " + failure.leftOnDisk());

        // The host is as it was: no new parent, the child's original content, the old file still there.
        assertFalse(Files.exists(fixture.parentFile));
        assertEquals(PartialFixture.CHILD_YAML, Files.readString(fixture.childFile));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(fixture.childFile)));
        assertEquals(PartialFixture.OLD_YAML, Files.readString(fixture.oldFile));
        assertEquals(3, fixture.store.loadRequired("partial").stagedEntries().size());

        // So a retry is not refused by a conflict with the earlier attempt, and applies everything.
        var retry = StagingApplier.applyAndCommit(fixture.store, "partial", fixture.ids(), fixture.policy,
                fixture.live, fixture.config, fixture.tools, ToolDefLoader.CDI_TOOLS);
        assertEquals(3, assertInstanceOf(ApplyResult.Applied.class, retry).changes().size());
        assertTrue(Files.exists(fixture.parentFile));
        assertFalse(Files.exists(fixture.oldFile));
        assertTrue(fixture.store.loadRequired("partial").stagedEntries().isEmpty());
        // An approved edit does not widen who can read the file it rewrites.
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(fixture.childFile)));
    }

    @Test
    void aChangeThatCannotBeUndoneLeavesTheSession(@TempDir Path tmp) throws IOException {
        var fixture = PartialFixture.make(tmp);
        // The edit, second, fails, and so does undoing the create before it.
        var disk = new FailingDisk(StagingApplier.HOST_DISK, Operation.EDIT, true);

        var failure = assertThrows(StagingApplier.PartialApplyException.class, () -> StagingApplier.applyAndCommit(
                fixture.store, "partial", fixture.ids(), fixture.policy, fixture.live, fixture.config, fixture.tools,
                ToolDefLoader.CDI_TOOLS, disk, fixture.store::removeAppliedEntriesLocked));
        assertEquals("tpl-kid", failure.failed().name());
        assertEquals(List.of("tpl-base"), failure.leftOnDisk().stream().map(c -> c.entry().name()).toList());

        assertTrue(Files.exists(fixture.parentFile));
        assertEquals(PartialFixture.CHILD_YAML, Files.readString(fixture.childFile));
        var remaining = fixture.store.loadRequired("partial").stagedEntries().stream()
                .map(e -> e.name()).toList();
        assertEquals(List.of("tpl-kid", "tpl-old"), remaining);
    }

    @Test
    void failingToRecordTheAppliedChangesUndoesThem(@TempDir Path tmp) throws IOException {
        var fixture = PartialFixture.make(tmp);
        var failure = assertThrows(StagingApplier.PartialApplyException.class, () -> StagingApplier.applySubset(
                fixture.store.loadRequired("partial"), fixture.ids(), fixture.policy, fixture.live, fixture.config,
                fixture.tools, ToolDefLoader.CDI_TOOLS, StagingApplier.HOST_DISK,
                applied -> {
                    throw new IOException("No space left on device");
                }, java.util.Set.of()));
        assertNull(failure.failed());
        assertTrue(failure.leftOnDisk().isEmpty());
        assertFalse(Files.exists(fixture.parentFile));
        assertEquals(PartialFixture.CHILD_YAML, Files.readString(fixture.childFile));
        assertEquals(PartialFixture.OLD_YAML, Files.readString(fixture.oldFile));
    }

    @Test
    void aFileAnotherProcessCreatedIsNeverUndone(@TempDir Path tmp) throws IOException {
        var fixture = PartialFixture.make(tmp);
        var theirs = fixture.store.loadRequired("partial").findEntry("template:tpl-base").orElseThrow()
                .candidateYaml().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        // Another process makes tpl-base.yaml, with the very bytes staged, just before this apply's create.
        var disk = new DelegatingDisk(StagingApplier.HOST_DISK) {
            @Override
            public boolean createOnce(Path target, byte[] content, boolean ownerOnly) throws IOException {
                if (target.equals(fixture.parentFile)) StagingApplier.HOST_DISK.createOnce(target, theirs, false);
                return super.createOnce(target, content, ownerOnly);
            }
        };
        var failure = assertThrows(StagingApplier.PartialApplyException.class, () -> StagingApplier.applyAndCommit(
                fixture.store, "partial", fixture.ids(), fixture.policy, fixture.live, fixture.config, fixture.tools,
                ToolDefLoader.CDI_TOOLS, disk, fixture.store::removeAppliedEntriesLocked));
        assertEquals("tpl-base", failure.failed().name());
        assertTrue(failure.leftOnDisk().isEmpty());
        assertTrue(Files.exists(fixture.parentFile), "the other process's file is kept");
        assertEquals(3, fixture.store.loadRequired("partial").stagedEntries().size());
    }

    @Test
    void anEditorSaveDuringTheApplyIsNotOverwritten(@TempDir Path tmp) throws IOException {
        var fixture = PartialFixture.make(tmp);
        var saved = "name: tpl-kid\nparent: tpl-minimal\ndescription: saved in an editor\n";
        // The create of tpl-base runs first; the child is saved in an editor while it syncs.
        var disk = new DelegatingDisk(StagingApplier.HOST_DISK) {
            @Override
            public boolean createOnce(Path target, byte[] content, boolean ownerOnly) throws IOException {
                var made = super.createOnce(target, content, ownerOnly);
                if (target.equals(fixture.parentFile)) Files.writeString(fixture.childFile, saved);
                return made;
            }
        };
        var failure = assertThrows(StagingApplier.PartialApplyException.class, () -> StagingApplier.applyAndCommit(
                fixture.store, "partial", fixture.ids(), fixture.policy, fixture.live, fixture.config, fixture.tools,
                ToolDefLoader.CDI_TOOLS, disk, fixture.store::removeAppliedEntriesLocked));
        assertEquals("tpl-kid", failure.failed().name());
        assertTrue(failure.leftOnDisk().isEmpty());
        assertEquals(saved, Files.readString(fixture.childFile));
        assertFalse(Files.exists(fixture.parentFile));
    }

    @Test
    void aSessionSaveThatFailsAfterItLandedKeepsTheAppliedFiles(@TempDir Path tmp) throws IOException {
        var fixture = PartialFixture.make(tmp);
        var outcome = StagingApplier.applyAndCommit(fixture.store, "partial", fixture.ids(), fixture.policy,
                fixture.live, fixture.config, fixture.tools, ToolDefLoader.CDI_TOOLS, StagingApplier.HOST_DISK,
                (session, ids) -> {
                    fixture.store.removeAppliedEntriesLocked(session, ids);
                    throw new IOException("Input/output error syncing the directory");
                });
        var applied = assertInstanceOf(ApplyResult.Applied.class, outcome);
        assertEquals(3, applied.changes().size());
        assertTrue(applied.warning().contains("Input/output error"), applied.warning());
        assertTrue(Files.exists(fixture.parentFile));
        assertFalse(Files.exists(fixture.oldFile));
        assertTrue(fixture.store.loadRequired("partial").stagedEntries().isEmpty());
    }

    @Test
    void twoEntriesWritingOneFileAreRefusedBeforeAnyWrite(@TempDir Path tmp) throws IOException {
        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var policy = DestinationPolicy.of(config);
        var tools = ToolDefLoader.withoutProjectTools(List.of()).withoutReportingWarnings();
        var userImages = ImageDef.userImagesDir();
        var t0 = java.time.Instant.parse("2026-12-18T12:00:00Z");
        // A session written before staging refused this: an override of tpl-java and a create of
        // java both land in java.yaml.
        var override = new StagedEntry(StagedEntry.idFor(DefinitionKind.TEMPLATE, "tpl-java"), Operation.EDIT,
                DefinitionKind.TEMPLATE, "tpl-java", userImages.resolve("java.yaml"), true, null,
                "name: tpl-java\nparent: tpl-dev\n", "override", t0);
        var create = new StagedEntry(StagedEntry.idFor(DefinitionKind.TEMPLATE, "java"), Operation.CREATE,
                DefinitionKind.TEMPLATE, "java", userImages.resolve("java.yaml"), false, null,
                "name: java\nparent: tpl-minimal\n", "create", t0);
        var manifest = WorkshopManifest.create("dup", ReadTier.FULL, null, null, null, t0)
                .withStagedEntry(override, t0).withStagedEntry(create, t0);

        assertThrows(DestinationPolicy.DestinationPolicyException.class,
                () -> StagingApplier.applyAll(manifest, policy, live, config, tools, ToolDefLoader.CDI_TOOLS));
        assertFalse(Files.exists(userImages.resolve("java.yaml")));
    }

    /** A create of a parent, an edit moving a child onto it and a delete, staged in one session. */
    private record PartialFixture(StagingStore store, DestinationPolicy policy, java.util.Map<String, ImageDef> live,
                                  SpawnConfig config, ToolDefLoader tools, Path parentFile, Path childFile, Path oldFile) {
        static final String CHILD_YAML = "name: tpl-kid\nparent: tpl-minimal\n";
        static final String OLD_YAML = "name: tpl-old\nparent: tpl-minimal\n";

        static PartialFixture make(Path tmp) throws IOException {
            var userImages = ImageDef.userImagesDir();
            Files.createDirectories(userImages);
            var childFile = userImages.resolve("tpl-kid.yaml");
            var oldFile = userImages.resolve("tpl-old.yaml");
            Files.writeString(childFile, CHILD_YAML);
            Files.setPosixFilePermissions(childFile, PosixFilePermissions.fromString("rw-------"));
            Files.writeString(oldFile, OLD_YAML);

            var config = new SpawnConfig();
            var live = ImageDef.loadTrusted(List.of(), ignored -> {});
            var policy = DestinationPolicy.of(config);
            var tools = ToolDefLoader.withoutProjectTools(List.of()).withoutReportingWarnings();
            var store = new StagingStore(tmp.resolve("staging"));
            store.createSession("partial", ReadTier.FULL, null, null, null);
            store.stageCreate("partial", DefinitionKind.TEMPLATE, "tpl-base",
                    policy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-base", null, live),
                    "name: tpl-base\nparent: tpl-minimal\n", "new parent");
            store.stageEdit("partial", DefinitionKind.TEMPLATE, "tpl-kid",
                    policy.resolveEdit(DefinitionKind.TEMPLATE, "tpl-kid", live),
                    "name: tpl-kid\nparent: tpl-base\n", "move onto the new parent");
            store.stageDelete("partial", DefinitionKind.TEMPLATE, "tpl-old",
                    policy.resolveDelete(DefinitionKind.TEMPLATE, "tpl-old", live), "remove");
            return new PartialFixture(store, policy, live, config, tools,
                    userImages.resolve("tpl-base.yaml"), childFile, oldFile);
        }

        List<String> ids() throws IOException {
            return store.loadRequired("partial").stagedEntries().stream().map(StagedEntry::id).toList();
        }
    }

    /** A disk that passes every operation on; a test overrides the one it changes. */
    private static class DelegatingDisk implements StagingApplier.Disk {
        private final StagingApplier.Disk real;

        DelegatingDisk(StagingApplier.Disk real) {
            this.real = real;
        }

        @Override
        public boolean createOnce(Path target, byte[] content, boolean ownerOnly) throws IOException {
            return real.createOnce(target, content, ownerOnly);
        }

        @Override
        public void replace(Path target, byte[] content, boolean ownerOnly) throws IOException {
            real.replace(target, content, ownerOnly);
        }

        @Override
        public void delete(Path target, String why, dev.incusspawn.util.HostFile.Seen seen) throws IOException {
            real.delete(target, why, seen);
        }

        @Override
        public void deleteCreated(Path target) throws IOException {
            real.deleteCreated(target);
        }
    }

    /** The host's disk, failing the first operation of one kind, and optionally every undo of a create. */
    private static final class FailingDisk implements StagingApplier.Disk {
        private final StagingApplier.Disk real;
        private final Operation failing;
        private final boolean failUndoOfCreate;

        FailingDisk(StagingApplier.Disk real, Operation failing, boolean failUndoOfCreate) {
            this.real = real;
            this.failing = failing;
            this.failUndoOfCreate = failUndoOfCreate;
        }

        @Override
        public boolean createOnce(Path target, byte[] content, boolean ownerOnly) throws IOException {
            if (failing == Operation.CREATE) throw new IOException("disk full");
            return real.createOnce(target, content, ownerOnly);
        }

        @Override
        public void replace(Path target, byte[] content, boolean ownerOnly) throws IOException {
            if (failing == Operation.EDIT) throw new IOException("disk full");
            real.replace(target, content, ownerOnly);
        }

        @Override
        public void delete(Path target, String why, dev.incusspawn.util.HostFile.Seen seen) throws IOException {
            if (failing == Operation.DELETE) throw new IOException("read-only file system");
            real.delete(target, why, seen);
        }

        @Override
        public void deleteCreated(Path target) throws IOException {
            if (failUndoOfCreate) throw new IOException("read-only file system");
            real.deleteCreated(target);
        }
    }

    /**
     * #3479: a template applied without the staged tool it lists would be one isx build refuses,
     * since an unknown tool is only a warning; the apply refuses it and writes nothing.
     */
    @Test
    void aTemplateAppliedWithoutTheStagedToolItUsesIsRefused(@TempDir Path tmp) throws IOException {
        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var policy = DestinationPolicy.of(config);
        var store = new StagingStore(tmp.resolve("staging"));
        store.createSession("rg", ReadTier.FULL, null, null, null);
        store.stageCreate("rg", DefinitionKind.TOOL, "ripgrep", policy.resolveToolCreate("ripgrep", null, tools()),
                "name: ripgrep\npackages: [ripgrep]\n", "");
        var template = store.stageCreate("rg", DefinitionKind.TEMPLATE, "tpl-rg",
                policy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-rg", null, live),
                "name: tpl-rg\nparent: tpl-minimal\ntools:\n  - ripgrep\n", "");

        var refused = assertInstanceOf(ApplyResult.ValidationFailed.class, StagingApplier.applyReviewed(store, "rg",
                List.of(template), () -> new StagingApplier.HostView(policy, live, config, tools(), ToolDefLoader.CDI_TOOLS),
                java.util.Set.of()));

        assertEquals(List.of("tpl-rg uses the tool ripgrep, which the session now stages and this apply leaves out"
                        + " (the agent may have staged it since the session was shown)"),
                refused.validation().allErrors().stream().map(f -> f.message()).toList());
        assertFalse(Files.exists(ImageDef.userImagesDir().resolve("tpl-rg.yaml")));
        assertEquals(2, store.loadRequired("rg").stagedEntries().size());
    }

    /** #3479: a template's delete needs the staged edit that moves its child to another parent. */
    @Test
    void aDeleteNeedsTheEditThatMovesItsChildOff(@TempDir Path tmp) throws IOException {
        var images = ImageDef.userImagesDir();
        Files.createDirectories(images);
        Files.writeString(images.resolve("tpl-old.yaml"), "name: tpl-old\nparent: tpl-minimal\n");
        Files.writeString(images.resolve("tpl-kid.yaml"), "name: tpl-kid\nparent: tpl-old\n");
        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var policy = DestinationPolicy.of(config);
        var store = new StagingStore(tmp.resolve("staging"));
        store.createSession("mv", ReadTier.FULL, null, null, null);
        var delete = store.stageDelete("mv", DefinitionKind.TEMPLATE, "tpl-old",
                policy.resolveDelete(DefinitionKind.TEMPLATE, "tpl-old", live), "");
        var edit = store.stageEdit("mv", DefinitionKind.TEMPLATE, "tpl-kid",
                policy.resolveEdit(DefinitionKind.TEMPLATE, "tpl-kid", live), "name: tpl-kid\nparent: tpl-minimal\n", "");
        var session = store.loadRequired("mv").stagedEntries();

        var needed = StagingApplier.leftOut(session, List.of(delete), live, config, tools(), ToolDefLoader.CDI_TOOLS);

        assertEquals(List.of(new StagingApplier.Needed(delete, edit)), needed);
        assertTrue(StagingApplier.leftOut(session, List.of(delete, edit), live, config, tools(), ToolDefLoader.CDI_TOOLS).isEmpty());
        // The edit alone stands: it needs nothing the session holds
        assertTrue(StagingApplier.leftOut(session, List.of(edit), live, config, tools(), ToolDefLoader.CDI_TOOLS).isEmpty());
    }

    /** A delete that re-exposes another definition of its name stands alone: the child still builds on that one. */
    @Test
    void aDeleteThatReExposesTheBuiltInNeedsNoEdit(@TempDir Path tmp) throws IOException {
        var images = ImageDef.userImagesDir();
        Files.createDirectories(images);
        // The person's own copy of the built-in, which the delete removes
        var builtIn = "images/" + ImageDef.builtinFilenameFor("tpl-minimal");
        try (var in = ImageDef.class.getClassLoader().getResourceAsStream(builtIn)) {
            Files.write(images.resolve(ImageDef.builtinFilenameFor("tpl-minimal")), in.readAllBytes());
        }
        Files.writeString(images.resolve("tpl-kid.yaml"), "name: tpl-kid\nparent: tpl-minimal\n");
        Files.writeString(images.resolve("tpl-other.yaml"), "name: tpl-other\nparent: tpl-minimal\n");
        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var policy = DestinationPolicy.of(config);
        var store = new StagingStore(tmp.resolve("staging"));
        store.createSession("re", ReadTier.FULL, null, null, null);
        var delete = store.stageDelete("re", DefinitionKind.TEMPLATE, "tpl-minimal",
                policy.resolveDelete(DefinitionKind.TEMPLATE, "tpl-minimal", live), "");
        store.stageEdit("re", DefinitionKind.TEMPLATE, "tpl-kid",
                policy.resolveEdit(DefinitionKind.TEMPLATE, "tpl-kid", live), "name: tpl-kid\nparent: tpl-other\n", "");
        var session = store.loadRequired("re").stagedEntries();

        assertTrue(StagingApplier.leftOut(session, List.of(delete), live, config, tools(), ToolDefLoader.CDI_TOOLS).isEmpty());
    }

    /** A tool's delete needs the staged edit that takes it out of a template's tools. */
    @Test
    void aToolDeleteNeedsTheEditThatStopsUsingIt(@TempDir Path tmp) throws IOException {
        var toolsDir = ToolDefLoader.userToolsDir();
        Files.createDirectories(toolsDir);
        Files.writeString(toolsDir.resolve("my-rg.yaml"), "name: my-rg\ndescription: rg\n");
        var images = ImageDef.userImagesDir();
        Files.createDirectories(images);
        Files.writeString(images.resolve("tpl-rg.yaml"), "name: tpl-rg\nparent: tpl-minimal\ntools:\n  - my-rg\n");
        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var policy = DestinationPolicy.of(config);
        var store = new StagingStore(tmp.resolve("staging"));
        store.createSession("td", ReadTier.FULL, null, null, null);
        var delete = store.stageDelete("td", DefinitionKind.TOOL, "my-rg", policy.resolveToolDelete("my-rg", tools()), "");
        var edit = store.stageEdit("td", DefinitionKind.TEMPLATE, "tpl-rg",
                policy.resolveEdit(DefinitionKind.TEMPLATE, "tpl-rg", live), "name: tpl-rg\nparent: tpl-minimal\n", "");
        var session = store.loadRequired("td").stagedEntries();

        var needed = StagingApplier.leftOut(session, List.of(delete), live, config, tools(), ToolDefLoader.CDI_TOOLS);

        assertEquals(List.of(new StagingApplier.Needed(delete, edit)), needed);
        assertEquals("deleting my-rg needs the edit of tpl-rg, which stops using it", needed.getFirst().reason());
        assertTrue(StagingApplier.leftOut(session, List.of(delete, edit), live, config, tools(), ToolDefLoader.CDI_TOOLS).isEmpty());
        assertTrue(StagingApplier.leftOut(session, List.of(edit), live, config, tools(), ToolDefLoader.CDI_TOOLS).isEmpty());
    }

    /** A tool's delete needs the staged delete of a template that lists it, as it needs an edit that drops it. */
    @Test
    void aToolDeleteNeedsTheDeleteOfATemplateThatUsesIt(@TempDir Path tmp) throws IOException {
        var toolsDir = ToolDefLoader.userToolsDir();
        Files.createDirectories(toolsDir);
        Files.writeString(toolsDir.resolve("my-rg.yaml"), "name: my-rg\ndescription: rg\n");
        var images = ImageDef.userImagesDir();
        Files.createDirectories(images);
        Files.writeString(images.resolve("tpl-rg.yaml"), "name: tpl-rg\nparent: tpl-minimal\ntools:\n  - my-rg\n");
        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var policy = DestinationPolicy.of(config);
        var store = new StagingStore(tmp.resolve("staging"));
        store.createSession("dd", ReadTier.FULL, null, null, null);
        var tool = store.stageDelete("dd", DefinitionKind.TOOL, "my-rg", policy.resolveToolDelete("my-rg", tools()), "");
        var template = store.stageDelete("dd", DefinitionKind.TEMPLATE, "tpl-rg",
                policy.resolveDelete(DefinitionKind.TEMPLATE, "tpl-rg", live), "");
        var session = store.loadRequired("dd").stagedEntries();

        var needed = StagingApplier.leftOut(session, List.of(tool), live, config, tools(), ToolDefLoader.CDI_TOOLS);

        assertEquals(List.of(new StagingApplier.Needed(tool, template)), needed);
        assertEquals("deleting my-rg needs the delete of tpl-rg, which uses it", needed.getFirst().reason());
        assertTrue(StagingApplier.leftOut(session, List.of(tool, template), live, config, tools(), ToolDefLoader.CDI_TOOLS).isEmpty());
        assertTrue(StagingApplier.leftOut(session, List.of(template), live, config, tools(), ToolDefLoader.CDI_TOOLS).isEmpty());
    }

    /** A template's delete needs the staged delete of its child, as it needs an edit that moves the child off. */
    @Test
    void aTemplateDeleteNeedsTheDeleteOfItsChild(@TempDir Path tmp) throws IOException {
        var images = ImageDef.userImagesDir();
        Files.createDirectories(images);
        Files.writeString(images.resolve("tpl-a.yaml"), "name: tpl-a\nparent: tpl-minimal\n");
        Files.writeString(images.resolve("tpl-b.yaml"), "name: tpl-b\nparent: tpl-a\n");
        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var policy = DestinationPolicy.of(config);
        var store = new StagingStore(tmp.resolve("staging"));
        store.createSession("cd", ReadTier.FULL, null, null, null);
        var parent = store.stageDelete("cd", DefinitionKind.TEMPLATE, "tpl-a",
                policy.resolveDelete(DefinitionKind.TEMPLATE, "tpl-a", live), "");
        var child = store.stageDelete("cd", DefinitionKind.TEMPLATE, "tpl-b",
                policy.resolveDelete(DefinitionKind.TEMPLATE, "tpl-b", live), "");
        var session = store.loadRequired("cd").stagedEntries();

        var needed = StagingApplier.leftOut(session, List.of(parent), live, config, tools(), ToolDefLoader.CDI_TOOLS);

        assertEquals(List.of(new StagingApplier.Needed(parent, child)), needed);
        assertEquals("deleting tpl-a needs the delete of tpl-b, which is built on it", needed.getFirst().reason());
        assertTrue(StagingApplier.leftOut(session, List.of(parent, child), live, config, tools(), ToolDefLoader.CDI_TOOLS).isEmpty());
        assertTrue(StagingApplier.leftOut(session, List.of(child), live, config, tools(), ToolDefLoader.CDI_TOOLS).isEmpty());
    }
}
