package dev.incusspawn.workshop;

import dev.incusspawn.FileTrees;
import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.config.TemplateReach;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import dev.incusspawn.workshop.WorkshopManifest.Operation;
import dev.incusspawn.workshop.WorkshopManifest.StagedEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(IsolatedHome.class)
class OverlayValidatorTest {

    private static final Instant NOW = Instant.parse("2026-12-18T12:00:00Z");

    @Test
    void creatingNewParentAndReparentingChildValidatesCleanly() throws IOException {
        var userImages = ImageDef.userImagesDir();
        Files.createDirectories(userImages);
        var childFile = userImages.resolve("tpl-app.yaml");
        Files.writeString(childFile, "name: tpl-app\nparent: tpl-minimal\ndescription: App\n");

        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var tools = ToolDefLoader.withoutProjectTools(List.of()).withoutReportingWarnings();

        var newParent = stagedCreate("tpl-shared", userImages.resolve("tpl-shared.yaml"), """
                name: tpl-shared
                parent: tpl-minimal
                description: Shared base
                packages: [jq]
                """);
        var reparentedChild = stagedEdit("tpl-app", childFile, """
                name: tpl-app
                parent: tpl-shared
                description: App using shared base
                """);

        // Deliberately pass child before parent to prove overlay validation is order-independent.
        var result = OverlayValidator.validate(List.of(reparentedChild, newParent), live, config, tools, ToolDefLoader.CDI_TOOLS);
        assertFalse(result.hasErrors(), () -> "unexpected errors: " + result.allErrors());
        assertTrue(result.overlaidDefs().containsKey("tpl-shared"));
        assertEquals("tpl-shared", result.overlaidDefs().get("tpl-app").getParent());
    }

    @Test
    void catchesSelfCycleMultiFileCycleBrokenParentAndOrphanedChildren() throws IOException {
        var userImages = ImageDef.userImagesDir();
        Files.createDirectories(userImages);
        var parentFile = userImages.resolve("tpl-old-parent.yaml");
        var childFile = userImages.resolve("tpl-live-child.yaml");
        Files.writeString(parentFile, "name: tpl-old-parent\nparent: tpl-minimal\n");
        Files.writeString(childFile, "name: tpl-live-child\nparent: tpl-old-parent\n");

        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var tools = ToolDefLoader.withoutProjectTools(List.of()).withoutReportingWarnings();

        // 1. Self-cycle
        var selfCycle = stagedCreate("tpl-self", userImages.resolve("tpl-self.yaml"),
                "name: tpl-self\nparent: tpl-self\n");
        var selfResult = OverlayValidator.validate(List.of(selfCycle), live, config, tools, ToolDefLoader.CDI_TOOLS);
        assertTrue(selfResult.hasErrors());
        assertTrue(selfResult.allErrors().stream().anyMatch(f -> f.message().contains("cycle")));

        // 2. Two-node cycle across two staged creates
        var cycA = stagedCreate("tpl-cyc-a", userImages.resolve("tpl-cyc-a.yaml"),
                "name: tpl-cyc-a\nparent: tpl-cyc-b\n");
        var cycB = stagedCreate("tpl-cyc-b", userImages.resolve("tpl-cyc-b.yaml"),
                "name: tpl-cyc-b\nparent: tpl-cyc-a\n");
        var cycResult = OverlayValidator.validate(List.of(cycA, cycB), live, config, tools, ToolDefLoader.CDI_TOOLS);
        assertTrue(cycResult.hasErrors());
        assertTrue(cycResult.forEntry("template:tpl-cyc-a").orElseThrow().hasErrors());
        assertTrue(cycResult.forEntry("template:tpl-cyc-b").orElseThrow().hasErrors());

        // 3. Broken/dangling parent
        var brokenParent = stagedCreate("tpl-dangling", userImages.resolve("tpl-dangling.yaml"),
                "name: tpl-dangling\nparent: tpl-does-not-exist\n");
        var brokenResult = OverlayValidator.validate(List.of(brokenParent), live, config, tools, ToolDefLoader.CDI_TOOLS);
        assertTrue(brokenResult.hasErrors());
        assertTrue(brokenResult.allErrors().stream()
                .anyMatch(f -> "parent".equals(f.field()) && f.message().contains("tpl-does-not-exist")));

        // 4. Orphaned live child when deleting its parent
        var deleteParent = stagedDelete("tpl-old-parent", parentFile);
        var orphanResult = OverlayValidator.validate(List.of(deleteParent), live, config, tools, ToolDefLoader.CDI_TOOLS);
        assertTrue(orphanResult.hasErrors());
        assertTrue(orphanResult.allErrors().stream()
                .anyMatch(f -> f.message().contains("tpl-live-child") && f.message().contains("parent")));

        // 5. Deleting parent AND reparenting child together succeeds
        var reparentLive = stagedEdit("tpl-live-child", childFile,
                "name: tpl-live-child\nparent: tpl-minimal\n");
        var fixedResult = OverlayValidator.validate(List.of(deleteParent, reparentLive), live, config, tools, ToolDefLoader.CDI_TOOLS);
        assertFalse(fixedResult.hasErrors(), () -> "unexpected errors: " + fixedResult.allErrors());

        // 6. Editing a live parent to inherit from its live child closes a cycle and is caught
        var closeCycle = stagedEdit("tpl-old-parent", parentFile,
                "name: tpl-old-parent\nparent: tpl-live-child\n");
        var closedResult = OverlayValidator.validate(List.of(closeCycle), live, config, tools, ToolDefLoader.CDI_TOOLS);
        assertTrue(closedResult.hasErrors());
        assertTrue(closedResult.allErrors().stream().anyMatch(f -> f.message().contains("cycle")));

        // 7. Mismatched YAML name vs staged name is caught as an error
        var mismatched = stagedCreate("tpl-expected", userImages.resolve("tpl-expected.yaml"),
                "name: tpl-other\nparent: tpl-minimal\n");
        var mismatchResult = OverlayValidator.validate(List.of(mismatched), live, config, tools, ToolDefLoader.CDI_TOOLS);
        assertTrue(mismatchResult.hasErrors());
        assertTrue(mismatchResult.allErrors().stream()
                .anyMatch(f -> "name".equals(f.field()) && f.message().contains("does not match")));
    }

    @Test
    void deletingBuiltInOverrideRestoresBuiltInWithoutOrphaningChildren() throws IOException {
        var userImages = ImageDef.userImagesDir();
        Files.createDirectories(userImages);
        var overrideFile = userImages.resolve("java.yaml");
        var childFile = userImages.resolve("tpl-myjava.yaml");
        Files.writeString(overrideFile, "name: tpl-java\nparent: tpl-dev\ndescription: Custom Java\n");
        Files.writeString(childFile, "name: tpl-myjava\nparent: tpl-java\n");

        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var tools = ToolDefLoader.withoutProjectTools(List.of()).withoutReportingWarnings();

        var deleteOverride = stagedDelete("tpl-java", overrideFile);
        var result = OverlayValidator.validate(List.of(deleteOverride), live, config, tools, ToolDefLoader.CDI_TOOLS);
        assertFalse(result.hasErrors(), () -> "unexpected errors: " + result.allErrors());
        assertTrue(result.overlaidDefs().get("tpl-java").isBuiltIn());
    }

    @Test
    void checksUnknownToolsArchRestrictionsAndMissingAccounts(@TempDir Path searchRoot) throws IOException {
        var toolsDir = searchRoot.resolve("tools");
        Files.createDirectories(toolsDir);
        Files.writeString(toolsDir.resolve("x86-only.yaml"), """
                name: x86-only
                description: Linux x86_64 only tool
                architectures:
                  - x86_64
                run:
                  - echo ok
                """);

        var config = new SpawnConfig();
        config.setSearchPaths(List.of(searchRoot.toString()));
        var live = ImageDef.loadTrusted(config.getSearchPaths(), ignored -> {});
        var tools = ToolDefLoader.withoutProjectTools(config.getSearchPaths()).withoutReportingWarnings();

        var entry = stagedCreate("tpl-check", ImageDef.userImagesDir().resolve("tpl-check.yaml"), """
                name: tpl-check
                parent: tpl-minimal
                tools:
                  - nonexistent-tool
                  - x86-only
                  - claude
                """);
        var result = OverlayValidator.validate(List.of(entry), live, config, tools, ToolDefLoader.CDI_TOOLS);
        assertFalse(result.hasErrors(), () -> "warnings only expected: " + result.allErrors());
        var ev = result.forEntry("template:tpl-check").orElseThrow();
        assertTrue(ev.warnings().stream().anyMatch(f -> f.message().contains("nonexistent-tool")),
                () -> "expected unknown tool warning, got: " + ev.warnings());
        assertTrue(ev.warnings().stream().anyMatch(f -> f.message().contains("x86-only") && f.message().contains("aarch64")),
                () -> "expected arch warning, got: " + ev.warnings());
        assertFalse(ev.missingCredentials().isEmpty(), "expected missing claude credential");
        assertTrue(ev.warnings().stream().anyMatch(f -> f.message().contains("Missing credential")),
                () -> "expected missing credential warning, got: " + ev.warnings());
    }

    @Test
    void templateReachDeltaSpotlightsNewlyAddedHostReachAndIgnoresIndexShifts() throws IOException {
        var userImages = ImageDef.userImagesDir();
        Files.createDirectories(userImages);
        var file = userImages.resolve("tpl-work.yaml");
        Files.writeString(file, """
                name: tpl-work
                parent: tpl-minimal
                host-resources:
                  - source: ~/data
                    mode: readonly
                """);

        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var tools = ToolDefLoader.withoutProjectTools(List.of()).withoutReportingWarnings();

        // Insert a new host-resource BEFORE ~/data (shifting ~/data from index 0 to index 1) and turn on gui.
        var edited = stagedEdit("tpl-work", file, """
                name: tpl-work
                parent: tpl-minimal
                gui: true
                host-resources:
                  - source: ~/secrets-dir
                    mode: readonly
                  - source: ~/data
                    mode: readonly
                """);
        var result = OverlayValidator.validate(List.of(edited), live, config, tools, ToolDefLoader.CDI_TOOLS);
        assertFalse(result.hasErrors(), () -> "unexpected errors: " + result.allErrors());

        var delta = result.forEntry("template:tpl-work").orElseThrow().reachDelta();
        assertTrue(delta.hasNewReach());
        assertEquals(2, delta.added().size(), () -> "expected ~/secrets-dir and gui added, got: " + delta.added());
        assertTrue(delta.added().stream().anyMatch(r -> "host-resource".equals(r.kind()) && r.detail().contains("~/secrets-dir")));
        assertTrue(delta.added().stream().anyMatch(r -> "gui".equals(r.kind())));
        assertEquals(1, delta.unchanged().size(), "shifted ~/data should remain unchanged");
        assertTrue(delta.unchanged().getFirst().detail().contains("~/data"));
        assertTrue(delta.removed().isEmpty());

        // An edit that adds no new host reach has hasNewReach() == false.
        var benignEdit = stagedEdit("tpl-work", file, """
                name: tpl-work
                parent: tpl-minimal
                description: Just added a description
                host-resources:
                  - source: ~/data
                    mode: readonly
                """);
        var benignDelta = OverlayValidator.validate(List.of(benignEdit), live, config, tools, ToolDefLoader.CDI_TOOLS)
                .forEntry("template:tpl-work").orElseThrow().reachDelta();
        assertFalse(benignDelta.hasNewReach());
        assertEquals(1, benignDelta.unchanged().size());
        assertTrue(benignDelta.removed().isEmpty());
    }

    /** A search path may be the working directory's own .incus-spawn, whose templates the check words as project-local. */
    @Test
    void anEditOfASearchPathsTemplateInTheWorkingDirectorysProjectIsComparedAsTrusted() throws IOException {
        var images = ImageDef.projectImagesDir().toAbsolutePath();
        // The outermost directory this makes, or null when the project layer already exists
        Path made = null;
        for (var d = images; !Files.exists(d); d = d.getParent()) made = d;
        Files.createDirectories(images);
        var file = images.resolve("tpl-in-project.yaml");
        try {
            var yaml = "name: tpl-in-project\nparent: tpl-minimal\ngui: true\ncoordinator:\n  control-over: [tpl-java]\n";
            Files.writeString(file, yaml);
            var config = new SpawnConfig();
            config.setSearchPaths(List.of(images.getParent().toString()));
            var live = ImageDef.loadTrusted(config.getSearchPaths(), ignored -> {});

            var benign = reachDelta(stagedEdit("tpl-in-project", file, yaml + "description: v2\n"), live, config);
            assertFalse(benign.hasNewReach(), () -> "only the description changed, got: " + benign);
            assertEquals(2, benign.unchanged().size(), () -> "gui and the coordinator, got: " + benign);

            var wider = reachDelta(stagedEdit("tpl-in-project", file,
                    yaml.replace("[tpl-java]", "[tpl-java, tpl-minimal]")), live, config);
            assertEquals(List.of("coordinator.control-over"), wider.added().stream().map(TemplateReach::field).toList());
            assertTrue(wider.added().getFirst().detail().contains("tpl-java, tpl-minimal"), () -> wider.added().toString());
        } finally {
            Files.deleteIfExists(file);
            if (made != null) FileTrees.deleteQuietly(made);
        }
    }

    private static OverlayValidator.ReachDelta reachDelta(StagedEntry entry, Map<String, ImageDef> live, SpawnConfig config) {
        var tools = ToolDefLoader.withoutProjectTools(config.getSearchPaths()).withoutReportingWarnings();
        return OverlayValidator.validate(List.of(entry), live, config, tools, ToolDefLoader.CDI_TOOLS)
                .forEntry(entry.id()).orElseThrow().reachDelta();
    }

    /** A child's {@code type} may come from its parent, so the review compares what its branches get, not its own line. */
    @Test
    void kvmIsComparedWithTheTypeAParentGives() throws IOException {
        var userImages = ImageDef.userImagesDir();
        Files.createDirectories(userImages);
        Files.writeString(userImages.resolve("tpl-k.yaml"), "name: tpl-k\nparent: tpl-minimal\ntype: kvm\n");
        var inheriting = "name: tpl-child\nparent: tpl-k\n";
        var declaring = inheriting + "type: kvm\n";
        var plain = "name: tpl-child\nparent: tpl-minimal\n";
        var container = inheriting + "type: container\n";

        assertKvm("unchanged", inheriting, inheriting + "description: v2\n");
        assertKvm("unchanged", declaring, inheriting);
        assertKvm("unchanged", inheriting, declaring);
        assertKvm("added", container, inheriting);
        assertKvm("added", plain, inheriting);
        assertKvm("removed", inheriting, plain);
        assertKvm("removed", declaring, container);
    }

    /** Loading filled the middle template's type in from the parent the same batch edits. */
    @Test
    void aTypeFilledInFromAnEditedParentIsNotReadAsTheChilds() throws IOException {
        var userImages = ImageDef.userImagesDir();
        Files.createDirectories(userImages);
        var top = userImages.resolve("tpl-top.yaml");
        Files.writeString(top, "name: tpl-top\nparent: tpl-minimal\ntype: kvm\n");
        Files.writeString(userImages.resolve("tpl-mid.yaml"), "name: tpl-mid\nparent: tpl-top\n");
        var leaf = userImages.resolve("tpl-leaf.yaml");
        Files.writeString(leaf, "name: tpl-leaf\nparent: tpl-mid\n");
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var tools = ToolDefLoader.withoutProjectTools(List.of()).withoutReportingWarnings();

        var edits = List.of(stagedEdit("tpl-top", top, "name: tpl-top\nparent: tpl-minimal\ntype: container\n"),
                stagedEdit("tpl-leaf", leaf, "name: tpl-leaf\nparent: tpl-mid\ndescription: v2\n"));
        var delta = OverlayValidator.validate(edits, live, new SpawnConfig(), tools, ToolDefLoader.CDI_TOOLS)
                .forEntry("template:tpl-leaf").orElseThrow().reachDelta();
        assertEquals(List.of("kvm"), delta.removed().stream().map(TemplateReach::kind).toList(), delta::toString);
    }

    private static void assertKvm(String expected, String before, String after) throws IOException {
        var file = ImageDef.userImagesDir().resolve("tpl-child.yaml");
        Files.writeString(file, before);
        var delta = reachDelta(stagedEdit("tpl-child", file, after),
                ImageDef.loadTrusted(List.of(), ignored -> {}), new SpawnConfig());
        var lists = Map.of("added", delta.added(), "removed", delta.removed(), "unchanged", delta.unchanged());
        lists.forEach((name, reach) -> assertEquals(name.equals(expected) ? List.of("kvm") : List.of(),
                reach.stream().map(TemplateReach::kind).toList(),
                () -> name + ", from:\n" + before + "to:\n" + after));
    }

    @Test
    void deletingAShadowingFileExposesTheNextLowerLayer(@TempDir Path tmp) throws IOException {
        var userImages = ImageDef.userImagesDir();
        Files.createDirectories(userImages);
        var userFile = userImages.resolve("tpl-foo.yaml");
        Files.writeString(userFile, "name: tpl-foo\nparent: tpl-minimal\ndescription: user layer\n");
        Files.writeString(userImages.resolve("tpl-bar.yaml"), "name: tpl-bar\nparent: tpl-foo\n");
        var searchImages = tmp.resolve("checkout/images");
        Files.createDirectories(searchImages);
        var shadowing = searchImages.resolve("tpl-foo.yaml");
        Files.writeString(shadowing, "name: tpl-foo\nparent: tpl-minimal\ndescription: search path layer\n");

        var config = new SpawnConfig();
        config.setSearchPaths(List.of(tmp.resolve("checkout").toString()));
        var live = ImageDef.loadTrusted(config.getSearchPaths(), ignored -> {});
        assertEquals(shadowing.toString(), live.get("tpl-foo").getSource());
        var tools = ToolDefLoader.withoutProjectTools(config.getSearchPaths()).withoutReportingWarnings();

        var result = OverlayValidator.validate(List.of(stagedDelete("tpl-foo", shadowing)), live, config, tools,
                ToolDefLoader.CDI_TOOLS);
        assertFalse(result.hasErrors(), () -> "unexpected errors: " + result.allErrors());
        assertEquals(userFile.toString(), result.overlaidDefs().get("tpl-foo").getSource());
    }

    @Test
    void aCreateEditOrDeleteTheHostOvertookSinceStagingIsAnError(@TempDir Path tmp) throws IOException {
        var userImages = ImageDef.userImagesDir();
        Files.createDirectories(userImages);
        var editedFile = userImages.resolve("tpl-y.yaml");
        Files.writeString(editedFile, "name: tpl-y\nparent: tpl-minimal\n");
        var create = stagedCreate("tpl-x", userImages.resolve("tpl-x.yaml"), "name: tpl-x\nparent: tpl-minimal\n");
        var edit = stagedEdit("tpl-y", editedFile, "name: tpl-y\nparent: tpl-minimal\ndescription: v2\n");
        var deletedFile = userImages.resolve("tpl-z.yaml");
        Files.writeString(deletedFile, "name: tpl-z\nparent: tpl-minimal\n");
        var delete = stagedDelete("tpl-z", deletedFile);

        var config = new SpawnConfig();
        config.setSearchPaths(List.of(tmp.resolve("checkout").toString()));
        var tools = ToolDefLoader.withoutProjectTools(config.getSearchPaths()).withoutReportingWarnings();
        var before = ImageDef.loadTrusted(config.getSearchPaths(), ignored -> {});
        assertFalse(OverlayValidator.validate(List.of(create, edit, delete), before, config, tools, ToolDefLoader.CDI_TOOLS)
                .hasErrors());

        // A git pull then brings tpl-x and a shadowing tpl-y into a searchPaths checkout.
        var searchImages = tmp.resolve("checkout/images");
        Files.createDirectories(searchImages);
        Files.writeString(searchImages.resolve("tpl-x.yaml"), "name: tpl-x\nparent: tpl-minimal\n");
        Files.writeString(searchImages.resolve("tpl-y.yaml"), "name: tpl-y\nparent: tpl-minimal\n");
        Files.writeString(searchImages.resolve("tpl-z.yaml"), "name: tpl-z\nparent: tpl-minimal\n");
        var after = ImageDef.loadTrusted(config.getSearchPaths(), ignored -> {});

        var result = OverlayValidator.validate(List.of(create, edit, delete), after, config, tools,
                ToolDefLoader.CDI_TOOLS);
        assertTrue(result.forEntry("template:tpl-x").orElseThrow().hasErrors());
        assertTrue(result.forEntry("template:tpl-y").orElseThrow().hasErrors());
        // Deleting the user file now would leave the searchPaths tpl-z in effect, not remove it.
        assertTrue(result.forEntry("template:tpl-z").orElseThrow().hasErrors());
    }

    private static StagedEntry toolEntry(Operation op, String name, Path target, String yaml) {
        return new StagedEntry(StagedEntry.idFor(DefinitionKind.TOOL, name), op, DefinitionKind.TOOL, name, target,
                false, op == Operation.CREATE ? null : "c".repeat(64), yaml, op.wireName() + " " + name, NOW);
    }

    /** #3341: staged tools and the staged templates that name them are checked as one change. */
    @Test
    void aStagedToolIsKnownToTheStagedTemplatesThatNameIt() throws IOException {
        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var tools = ToolDefLoader.withoutProjectTools(List.of()).withoutReportingWarnings();
        var tool = toolEntry(Operation.CREATE, "my-cli", ToolDefLoader.userToolsDir().resolve("my-cli.yaml"), """
                name: my-cli
                downloads:
                  - url: https://example.com/my-cli.tar.gz
                    extract: /opt/my-cli
                """);
        var template = stagedCreate("tpl-cli", ImageDef.userImagesDir().resolve("tpl-cli.yaml"),
                "name: tpl-cli\nparent: tpl-minimal\ntools: [my-cli]\n");

        var alone = OverlayValidator.validate(List.of(template), live, config, tools, ToolDefLoader.CDI_TOOLS);
        assertTrue(alone.forEntry("template:tpl-cli").orElseThrow().warnings().stream()
                .anyMatch(f -> f.message().contains("my-cli")), "without the staged tool it is unknown");

        var both = OverlayValidator.validate(List.of(template, tool), live, config, tools, ToolDefLoader.CDI_TOOLS);
        assertFalse(both.hasErrors(), () -> both.allErrors().toString());
        assertFalse(both.forEntry("template:tpl-cli").orElseThrow().warnings().stream()
                .anyMatch(f -> f.message().contains("my-cli")), () -> both.entries().toString());
        var checked = both.forEntry("tool:my-cli").orElseThrow();
        assertTrue(checked.warnings().stream().anyMatch(f -> "downloads[0]".equals(f.field())
                && f.message().contains("has no sha256")), () -> checked.warnings().toString());
        assertTrue(checked.reach().stream().anyMatch(r -> r.kind().equals("download")));
    }

    /** #3341: a staged tool gets every finding isx tools validate gives its file, errors and warnings alike. */
    @Test
    void aStagedToolHasTheFindingsOfIsxToolsValidate() throws IOException {
        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var tools = ToolDefLoader.withoutProjectTools(List.of()).withoutReportingWarnings();
        var yaml = """
                name: odd-tool
                requires: [no-such-dependency]
                files:
                  - path: /etc/odd
                    content: x
                    mode: "4755"
                """;
        var expected = new java.util.ArrayList<dev.incusspawn.command.ToolsCommand.Validate.Finding>();
        dev.incusspawn.command.ToolsCommand.Validate.checkText(yaml, "odd-tool.yaml", tools, expected);
        assertFalse(expected.isEmpty());
        var result = OverlayValidator.validate(List.of(toolEntry(Operation.CREATE, "odd-tool",
                ToolDefLoader.userToolsDir().resolve("odd-tool.yaml"), yaml)), live, config, tools, ToolDefLoader.CDI_TOOLS);
        var checked = result.forEntry("tool:odd-tool").orElseThrow();
        for (var f : expected) {
            var findings = f.error() ? checked.errors() : checked.warnings();
            assertTrue(findings.stream().anyMatch(g -> g.message().equals(dev.incusspawn.util.OutputFormat.oneLine(f.message()))),
                    () -> f + " missing from " + checked.findings());
        }
    }

    /** #3341: deleting a tool a template still installs leaves that template naming nothing. */
    @Test
    void deletingAToolATemplateInstallsIsNamed() throws IOException {
        var toolsDir = ToolDefLoader.userToolsDir();
        Files.createDirectories(toolsDir);
        var file = toolsDir.resolve("mine.yaml");
        Files.writeString(file, "name: mine\npackages: [jq]\n");
        var userImages = ImageDef.userImagesDir();
        Files.createDirectories(userImages);
        Files.writeString(userImages.resolve("tpl-mine.yaml"), "name: tpl-mine\nparent: tpl-minimal\ntools: [mine]\n");
        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});
        var tools = ToolDefLoader.withoutProjectTools(List.of()).withoutReportingWarnings();
        var result = OverlayValidator.validate(List.of(toolEntry(Operation.DELETE, "mine", file, null)),
                live, config, tools, ToolDefLoader.CDI_TOOLS);
        assertFalse(result.hasErrors(), () -> result.allErrors().toString());
        assertTrue(result.forEntry("tool:mine").orElseThrow().warnings().stream()
                .anyMatch(f -> f.message().contains("tpl-mine")), () -> result.entries().toString());
    }

    private static StagedEntry stagedCreate(String name, Path target, String yaml) {
        return new StagedEntry(StagedEntry.idFor(DefinitionKind.TEMPLATE, name), Operation.CREATE,
                DefinitionKind.TEMPLATE, name, target, false, null, yaml, "create " + name, NOW);
    }

    private static StagedEntry stagedEdit(String name, Path target, String yaml) {
        return new StagedEntry(StagedEntry.idFor(DefinitionKind.TEMPLATE, name), Operation.EDIT,
                DefinitionKind.TEMPLATE, name, target, false, "a".repeat(64), yaml, "edit " + name, NOW);
    }

    private static StagedEntry stagedDelete(String name, Path target) {
        return new StagedEntry(StagedEntry.idFor(DefinitionKind.TEMPLATE, name), Operation.DELETE,
                DefinitionKind.TEMPLATE, name, target, false, "b".repeat(64), null, "delete " + name, NOW);
    }
}
