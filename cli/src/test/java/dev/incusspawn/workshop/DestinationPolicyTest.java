package dev.incusspawn.workshop;

import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.config.WorkshopConfig;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.workshop.DestinationPolicy.DestinationPolicyException;
import dev.incusspawn.workshop.DestinationPolicy.Layer;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(IsolatedHome.class)
class DestinationPolicyTest {

    @Test
    void newTemplatesDefaultToUserImagesDir() throws IOException {
        var config = new SpawnConfig();
        var policy = DestinationPolicy.of(config);
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});

        var target = policy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-myapp", null, live);
        assertEquals(ImageDef.userImagesDir().resolve("tpl-myapp.yaml"), target.targetPath());
        assertEquals(Layer.USER, target.layer());
        assertFalse(target.overridesBuiltIn());
        assertNull(target.baseSha256());
    }

    @Test
    void configuredDefaultInConfigYamlRoutesToWritableSearchPathAndRefusesUntrusted(@TempDir Path tmp) throws IOException {
        var searchRoot = tmp.resolve("my-templates");
        var searchImages = searchRoot.resolve("images");
        Files.createDirectories(searchImages);

        var config = new SpawnConfig();
        config.setSearchPaths(List.of(searchRoot.toString()));
        config.useWorkshop(new WorkshopConfig(searchImages.toString()));

        var policy = DestinationPolicy.of(config);
        var live = ImageDef.loadTrusted(config.getSearchPaths(), ignored -> {});

        var target = policy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-team", null, live);
        assertEquals(searchImages.resolve("tpl-team.yaml"), target.targetPath());
        assertEquals(Layer.SEARCH_PATH, target.layer());

        // Tilde-prefixed config path matching ~/.config/incus-spawn/images resolves to user dir.
        var tildeConfig = new SpawnConfig();
        tildeConfig.useWorkshop(new WorkshopConfig("~/.config/incus-spawn/images"));
        var tildeTarget = DestinationPolicy.of(tildeConfig)
                .resolveCreate(DefinitionKind.TEMPLATE, "tpl-tilde", null, live);
        assertEquals(ImageDef.userImagesDir().resolve("tpl-tilde.yaml"), tildeTarget.targetPath());
        assertEquals(Layer.USER, tildeTarget.layer());

        // Configured default pointing outside ~/.config/incus-spawn/images and searchPaths is refused.
        var outside = tmp.resolve("outside/images");
        Files.createDirectories(outside);
        var badConfig = new SpawnConfig();
        badConfig.setSearchPaths(List.of(searchRoot.toString()));
        badConfig.useWorkshop(new WorkshopConfig(outside.toString()));
        var badPolicy = DestinationPolicy.of(badConfig);
        assertThrows(DestinationPolicyException.class,
                () -> badPolicy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-team", null, live));

        // Read-only searchPaths images directory is refused as configured default.
        var roRoot = tmp.resolve("ro-templates");
        var roImages = roRoot.resolve("images");
        Files.createDirectories(roImages);
        Files.setPosixFilePermissions(roImages, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            var roConfig = new SpawnConfig();
            roConfig.setSearchPaths(List.of(roRoot.toString()));
            roConfig.useWorkshop(new WorkshopConfig(roImages.toString()));
            var roPolicy = DestinationPolicy.of(roConfig);
            assertThrows(DestinationPolicyException.class,
                    () -> roPolicy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-ro", null, live));
        } finally {
            Files.setPosixFilePermissions(roImages, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    @Test
    void explicitSearchPathTargetAllowedAndArbitraryHostPathsRefused(@TempDir Path tmp) throws IOException {
        var searchRoot = tmp.resolve("team-templates");
        var searchImages = searchRoot.resolve("images");
        Files.createDirectories(searchImages);
        var untracked = tmp.resolve("other/images");
        Files.createDirectories(untracked);

        var config = new SpawnConfig();
        config.setSearchPaths(List.of(searchRoot.toString()));
        var policy = DestinationPolicy.of(config);
        var live = ImageDef.loadTrusted(config.getSearchPaths(), ignored -> {});

        var target = policy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-svc", searchImages.toString(), live);
        assertEquals(searchImages.resolve("tpl-svc.yaml"), target.targetPath());
        assertEquals(Layer.SEARCH_PATH, target.layer());

        // Arbitrary host paths and traversal attempts are refused.
        assertThrows(DestinationPolicyException.class,
                () -> policy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-svc", untracked.toString(), live));
        assertThrows(DestinationPolicyException.class,
                () -> policy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-svc", "/etc", live));
        assertThrows(DestinationPolicyException.class,
                () -> policy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-svc", searchImages + "/../../etc", live));
    }

    @Test
    void editAndDeleteResolveToRealSearchPathFileWithoutShadowing(@TempDir Path tmp) throws IOException {
        var searchRoot = tmp.resolve("git-templates");
        var searchImages = searchRoot.resolve("images");
        Files.createDirectories(searchImages);
        var yaml = "name: tpl-shared\nparent: tpl-minimal\ndescription: Shared\n";
        var sourceFile = searchImages.resolve("custom-filename.yaml");
        Files.writeString(sourceFile, yaml);

        var config = new SpawnConfig();
        config.setSearchPaths(List.of(searchRoot.toString()));
        var policy = DestinationPolicy.of(config);
        var live = ImageDef.loadTrusted(config.getSearchPaths(), ignored -> {});

        var editTarget = policy.resolveEdit(DefinitionKind.TEMPLATE, "tpl-shared", live);
        assertEquals(sourceFile.toAbsolutePath().normalize(), editTarget.targetPath());
        assertEquals(Layer.SEARCH_PATH, editTarget.layer());
        assertFalse(editTarget.overridesBuiltIn());
        assertEquals(DestinationPolicy.sha256Hex(yaml.getBytes()), editTarget.baseSha256());
        assertFalse(Files.exists(ImageDef.userImagesDir().resolve("tpl-shared.yaml")));

        var deleteTarget = policy.resolveDelete(DefinitionKind.TEMPLATE, "tpl-shared", live);
        assertEquals(sourceFile.toAbsolutePath().normalize(), deleteTarget.targetPath());
        assertEquals(Layer.SEARCH_PATH, deleteTarget.layer());
        assertEquals(editTarget.baseSha256(), deleteTarget.baseSha256());
    }

    @Test
    void builtInDeleteIsRefusedAndBuiltInEditMarksUserOverride() throws IOException {
        var config = new SpawnConfig();
        var policy = DestinationPolicy.of(config);
        var live = ImageDef.loadTrusted(List.of(), ignored -> {});

        assertThrows(DestinationPolicyException.class,
                () -> policy.resolveDelete(DefinitionKind.TEMPLATE, "tpl-java", live));
        assertThrows(DestinationPolicyException.class,
                () -> policy.resolveDelete(DefinitionKind.TEMPLATE, "tpl-minimal", live));

        var overrideTarget = policy.resolveEdit(DefinitionKind.TEMPLATE, "tpl-java", live);
        assertEquals(ImageDef.userImagesDir().resolve("java.yaml"), overrideTarget.targetPath());
        assertEquals(Layer.USER, overrideTarget.layer());
        assertTrue(overrideTarget.overridesBuiltIn());
        assertNull(overrideTarget.baseSha256());
    }

    /** #3341: tools go to the user's tools directory, a configured tools-dir or a search path's tools/, never elsewhere. */
    @Test
    void toolsResolveToTheirOwnDirectoriesAndRealFiles(@TempDir Path tmp) throws IOException {
        var searchRoot = tmp.resolve("team");
        var searchTools = searchRoot.resolve("tools");
        Files.createDirectories(searchTools);
        Files.createDirectories(searchRoot.resolve("images"));
        var yaml = "name: team-cli\npackages: [jq]\n";
        var source = searchTools.resolve("custom-name.yaml");
        Files.writeString(source, yaml);

        var config = new SpawnConfig();
        config.setSearchPaths(List.of(searchRoot.toString()));
        var tools = ToolDefLoader.withoutProjectTools(config.getSearchPaths()).withoutReportingWarnings();
        var policy = DestinationPolicy.of(config);

        assertEquals(ToolDefLoader.userToolsDir().resolve("my-cli.yaml"),
                policy.resolveToolCreate("my-cli", null, tools).targetPath());
        var explicit = policy.resolveToolCreate("my-cli", searchTools.toString(), tools);
        assertEquals(searchTools.resolve("my-cli.yaml"), explicit.targetPath());
        assertEquals(Layer.SEARCH_PATH, explicit.layer());
        assertThrows(DestinationPolicyException.class,
                () -> policy.resolveToolCreate("my-cli", searchRoot.resolve("images").toString(), tools));
        assertThrows(DestinationPolicyException.class, () -> policy.resolveToolCreate("team-cli", null, tools));

        var edit = policy.resolveToolEdit("team-cli", tools);
        assertEquals(source.toAbsolutePath().normalize(), edit.targetPath());
        assertEquals(DestinationPolicy.sha256Hex(yaml.getBytes()), edit.baseSha256());
        assertEquals(source.toAbsolutePath().normalize(), policy.resolveToolDelete("team-cli", tools).targetPath());

        // A built-in, YAML or Java, is overridden by a file of the user's and never deleted
        var yamlBuiltin = ToolDefLoader.builtinToolNames().getFirst();
        var override = policy.resolveToolEdit(yamlBuiltin, tools);
        assertEquals(ToolDefLoader.userToolsDir().resolve(ToolDefLoader.builtinToolFilename(yamlBuiltin)), override.targetPath());
        assertTrue(override.overridesBuiltIn());
        assertEquals(ToolDefLoader.userToolsDir().resolve("claude.yaml"), policy.resolveToolEdit("claude", tools).targetPath());
        assertThrows(DestinationPolicyException.class, () -> policy.resolveToolDelete("claude", tools));
        assertThrows(DestinationPolicyException.class, () -> policy.resolveToolDelete(yamlBuiltin, tools));

        // A configured tools-dir is the default, and only a trusted tools directory may be one
        config.useWorkshop(new WorkshopConfig(null, searchTools.toString()));
        assertEquals(searchTools.resolve("my-cli.yaml"),
                DestinationPolicy.of(config).resolveToolCreate("my-cli", null, tools).targetPath());
        config.useWorkshop(new WorkshopConfig(null, searchRoot.resolve("images").toString()));
        assertThrows(DestinationPolicyException.class,
                () -> DestinationPolicy.of(config).resolveToolCreate("my-cli", null, tools));
        // A staged tool's target is confined to a tools directory, never an images one
        assertThrows(DestinationPolicyException.class, () -> policy.verifyTargetConfined(DefinitionKind.TOOL,
                ImageDef.userImagesDir().resolve("my-cli.yaml")));
    }

    @Test
    void refusesProjectLocalTargetsAndUnconfinedPaths(@TempDir Path tmp) throws IOException {
        var projectRoot = tmp.resolve("repo");
        var projectFile = projectRoot.resolve(".incus-spawn/images/tpl-proj.yaml");
        Files.createDirectories(projectFile.getParent());
        Files.writeString(projectFile, "name: tpl-proj\nparent: tpl-minimal\n");

        var projectDef = ImageDef.parseFile(projectFile);
        projectDef.setSource(projectFile.toString());
        projectDef.setProjectRoot(projectRoot);

        var policy = DestinationPolicy.of(new SpawnConfig());
        var defs = Map.of("tpl-proj", projectDef);

        assertThrows(DestinationPolicyException.class,
                () -> policy.resolveEdit(DefinitionKind.TEMPLATE, "tpl-proj", defs));
        assertThrows(DestinationPolicyException.class,
                () -> policy.resolveDelete(DefinitionKind.TEMPLATE, "tpl-proj", defs));
        assertThrows(DestinationPolicyException.class,
                () -> policy.verifyTargetConfined(DefinitionKind.TEMPLATE, tmp.resolve("escape.yaml")));
        assertThrows(DestinationPolicyException.class,
                () -> policy.verifyTargetConfined(DefinitionKind.TEMPLATE,
                        ImageDef.userImagesDir().resolve("../config.yaml")));
        assertThrows(DestinationPolicyException.class,
                () -> policy.verifyTargetConfined(DefinitionKind.TEMPLATE,
                        ImageDef.userImagesDir().resolve("not-yaml.txt")));

        var ok = policy.verifyTargetConfined(DefinitionKind.TEMPLATE,
                ImageDef.userImagesDir().resolve("tpl-ok.yaml"));
        assertNotNull(ok);
        assertEquals(Layer.USER, ok.layer());
    }

    @Test
    void refusesASymlinkedSourceAndTwoStagedEntriesSharingAFile(@TempDir Path tmp) throws IOException {
        var searchRoot = tmp.resolve("git-templates");
        var searchImages = searchRoot.resolve("images");
        Files.createDirectories(searchImages);
        var realFile = tmp.resolve("elsewhere.yaml");
        Files.writeString(realFile, "name: tpl-linked\nparent: tpl-minimal\n");
        Files.createSymbolicLink(searchImages.resolve("tpl-linked.yaml"), realFile);

        var config = new SpawnConfig();
        config.setSearchPaths(List.of(searchRoot.toString()));
        var policy = DestinationPolicy.of(config);
        var live = ImageDef.loadTrusted(config.getSearchPaths(), ignored -> {});
        assertTrue(live.containsKey("tpl-linked"));
        assertThrows(DestinationPolicyException.class,
                () -> policy.resolveEdit(DefinitionKind.TEMPLATE, "tpl-linked", live));
        assertThrows(DestinationPolicyException.class,
                () -> policy.resolveDelete(DefinitionKind.TEMPLATE, "tpl-linked", live));

        // An override of tpl-java and a create of java both write java.yaml: the second is refused at staging.
        var store = new StagingStore(tmp.resolve("staging"));
        store.createSession("dup", WorkshopManifest.ReadTier.FULL, null, null, null);
        store.stageEdit("dup", DefinitionKind.TEMPLATE, "tpl-java",
                policy.resolveEdit(DefinitionKind.TEMPLATE, "tpl-java", live),
                "name: tpl-java\nparent: tpl-dev\n", "override");
        var create = policy.resolveCreate(DefinitionKind.TEMPLATE, "java", null, live);
        assertEquals(ImageDef.userImagesDir().resolve("java.yaml"), create.targetPath());
        assertThrows(DestinationPolicyException.class, () -> store.stageCreate("dup", DefinitionKind.TEMPLATE,
                "java", create, "name: java\nparent: tpl-minimal\n", "create"));
        assertEquals(1, store.loadRequired("dup").stagedEntries().size());
    }

    @Test
    void aSearchPathWhoseImagesLinkIntoTheConfigDirectoryIsNotADestination(@TempDir Path tmp) throws IOException {
        var configDir = dev.incusspawn.Environment.configDir();
        Files.createDirectories(configDir);
        var searchRoot = tmp.resolve("checkout");
        Files.createDirectories(searchRoot);
        Files.createSymbolicLink(searchRoot.resolve("images"), configDir);

        var config = new SpawnConfig();
        config.setSearchPaths(List.of(searchRoot.toString()));
        var policy = DestinationPolicy.of(config);
        assertEquals(1, policy.trustedDestinations(DefinitionKind.TEMPLATE).size());
        assertThrows(DestinationPolicyException.class,
                () -> policy.verifyTargetConfined(DefinitionKind.TEMPLATE, searchRoot.resolve("images/config.yaml")));
        assertThrows(DestinationPolicyException.class,
                () -> policy.resolveDestination(DefinitionKind.TEMPLATE, searchRoot.resolve("images").toString()));
    }
}
