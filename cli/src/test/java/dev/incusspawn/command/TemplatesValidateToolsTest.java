package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.FileTrees;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.util.RecordingOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code isx templates validate} resolves a template's tools as {@code isx build} does (#2291):
 * a template whose tool isx does not know, or whose tool file did not load or has errors of its
 * own, is not valid, since the build would set it up without the tool or refuse it.
 */
@ExtendWith(IsolatedHome.class)
class TemplatesValidateToolsTest {

    @TempDir Path dir;

    /** What a run printed and how it ended, with its JSON findings as {@code severity field message}. */
    record Run(int exit, List<String> findings) {}

    private Run validate(String yaml) throws Exception {
        var file = Files.writeString(dir.resolve("x.yaml"), yaml);
        return validateTarget(file.toString());
    }

    private static Run validateTarget(String target) throws Exception {
        var cmd = new TemplatesCommand.Validate();
        cmd.target = target;
        cmd.format = "json";
        var exit = new int[1];
        var out = RecordingOutput.during(() -> exit[0] = cmd.doExecute().getResultValue());
        JqValue json = JqValues.parseStrict(String.join("\n", out.resultLines()));
        var findings = json.path("findings").asList().stream()
                .map(f -> f.pathText("severity", "") + " " + f.pathText("field", "") + " " + f.pathText("message", ""))
                .toList();
        return new Run(exit[0], findings);
    }

    private static void tool(String file, String yaml) throws Exception {
        var tools = Files.createDirectories(Environment.configDir().resolve("tools"));
        Files.writeString(tools.resolve(file), yaml);
    }

    private static String template(String... tools) {
        return "name: tpl-x\nparent: tpl-minimal\ntools:\n" + String.join("", List.of(tools).stream()
                .map(t -> "  - " + t + "\n").toList());
    }

    @Test
    void aProjectFileLinkingOutsideTheProjectIsRefusedUnread() throws Exception {
        var outside = Files.writeString(dir.resolve("secret.yaml"), "name: tpl-x\nparent: tpl-minimal\nprivate-key: x\n");
        var images = Files.createDirectories(dir.resolve("project/.incus-spawn/images"));
        var link = Files.createSymbolicLink(images.resolve("x.yaml"), outside);
        var cmd = new TemplatesCommand.Validate();
        cmd.target = link.toString();
        var exit = new int[1];
        var out = RecordingOutput.during(() -> exit[0] = cmd.doExecute().getResultValue());
        assertEquals(1, exit[0]);
        assertEquals(List.of("Could not read '" + link + "': symlink points outside project directory"),
                out.events(RecordingOutput.Kind.ERROR).stream().map(RecordingOutput.Event::msg).toList());
    }

    @Test
    void aTemplateOfASearchPathInsideAProjectIsCheckedAsItLoads() throws Exception {
        // The loader trusts a search path, so its link may leave the project
        var outside = Files.writeString(dir.resolve("shared.yaml"), "name: tpl-x\nparent: tpl-minimal\n");
        var searchPath = dir.resolve("project/.incus-spawn");
        Files.createSymbolicLink(Files.createDirectories(searchPath.resolve("images")).resolve("x.yaml"), outside);
        Files.writeString(Files.createDirectories(Environment.configDir()).resolve("config.yaml"),
                "searchPaths:\n  - " + searchPath + "\n");
        assertEquals(new Run(0, List.of()), validateTarget("tpl-x"));
    }

    @Test
    void theWorkingDirectorysOwnProjectIsConfinedWhenItIsASearchPathToo() throws Exception {
        // The search path loads the file, and the project's layer refuses it, so the build does too
        var outside = Files.writeString(dir.resolve("shared.yaml"), "name: tpl-own-project\nparent: tpl-minimal\n");
        var images = ImageDef.projectImagesDir().toAbsolutePath();
        // The outermost directory this makes, or null when the project layer already exists
        Path made = null;
        for (var d = images; !Files.exists(d); d = d.getParent()) made = d;
        var link = images.resolve("own-project-test.yaml");
        try {
            Files.createDirectories(images);
            Files.createSymbolicLink(link, outside);
            var alias = Files.createSymbolicLink(dir.resolve("alias"), images.getParent());
            for (var searchPath : List.of(images.getParent(), alias)) {
                Files.writeString(Files.createDirectories(Environment.configDir()).resolve("config.yaml"),
                        "searchPaths:\n  - " + searchPath + "\n");
                var cmd = new TemplatesCommand.Validate();
                cmd.target = "tpl-own-project";
                var exit = new int[1];
                var out = RecordingOutput.during(() -> exit[0] = cmd.doExecute().getResultValue());
                assertEquals(1, exit[0], searchPath + ": " + out.events());
                assertEquals(List.of("Could not read 'tpl-own-project': symlink points outside project directory"),
                        out.events(RecordingOutput.Kind.ERROR).stream().map(RecordingOutput.Event::msg).toList());
            }
        } finally {
            Files.deleteIfExists(link);
            if (made != null) FileTrees.deleteQuietly(made);
        }
    }

    private static Path stored(String file, String yaml) throws Exception {
        return Files.writeString(Files.createDirectories(ImageDef.userImagesDir()).resolve(file), yaml);
    }

    /** The build refuses two files of one name in a directory, so neither is valid (#3832). */
    @Test
    void aNameAnotherFileOfTheDirectoryDeclaresIsAnError() throws Exception {
        var one = stored("x.yaml", template());
        var copy = stored("x-copy.yaml", template());
        // As a dotfiles checkout is: the file a person names is the one the directory links to
        var linked = Files.createSymbolicLink(dir.resolve("linked.yaml"), one);
        for (var target : List.of(one.toString(), copy.toString(), linked.toString(), "tpl-x")) {
            var run = validateTarget(target);
            assertEquals(1, run.exit(), target);
            assertEquals(1, run.findings().size(), run.findings().toString());
            for (var file : List.of(one, copy)) {
                assertTrue(run.findings().getFirst().contains(file.toString()), run.findings().toString());
            }
        }
        // A file no layer reads may take the name
        assertEquals(new Run(0, List.of()), validate(template()));
    }

    /** Only the load sees a cycle: each file is a good template on its own (#3832). */
    @Test
    void aParentCycleIsAnError() throws Exception {
        var a = stored("a.yaml", "name: tpl-a\nparent: tpl-b\n");
        stored("b.yaml", "name: tpl-b\nparent: tpl-a\n");
        var run = validateTarget(a.toString());
        assertEquals(1, run.exit(), run.findings().toString());
        assertTrue(run.findings().stream().anyMatch(f -> f.startsWith("error ") && f.contains("tpl-a") && f.contains("b.yaml")),
                run.findings().toString());
    }

    /** A cycle is a fault apart from the text's own, so both are reported (#3832). */
    @Test
    void aParentCycleIsReportedBesideAnErrorOfTheText() throws Exception {
        var a = stored("a.yaml", "name: tpl-a\nparent: tpl-b\nhost-resources:\n  - path: /x\n");
        stored("b.yaml", "name: tpl-b\nparent: tpl-a\n");
        var errors = validateTarget(a.toString()).findings().stream().filter(f -> f.startsWith("error ")).toList();
        assertEquals(2, errors.size(), errors.toString());
        assertTrue(errors.stream().anyMatch(f -> f.contains("no 'source'")), errors.toString());
        assertTrue(errors.stream().anyMatch(f -> f.contains("parent cycle")), errors.toString());
    }

    /** A fault the check reports is not a warning of the load too; another file's still is (#3832). */
    @Test
    void theLoadWarnsOnlyOfOtherFiles() throws Exception {
        var x = stored("x.yaml", template());
        stored("x-copy.yaml", template());
        var a = stored("a.yaml", "name: tpl-a\nparent: tpl-b\n");
        stored("b.yaml", "name: tpl-b\nparent: tpl-a\n");
        var conflict = "Name conflict";
        var cycle = "parent cycle";
        for (var target : List.of(x, a)) {
            var cmd = new TemplatesCommand.Validate();
            cmd.target = target.toString();
            var out = RecordingOutput.during(() -> cmd.doExecute());
            var warned = out.events(RecordingOutput.Kind.WARN_ASIDE).stream().map(RecordingOutput.Event::msg).toList();
            assertEquals(target == a, warned.stream().anyMatch(w -> w.contains(conflict)), warned.toString());
            assertEquals(target == x, warned.stream().anyMatch(w -> w.contains(cycle)), warned.toString());
            assertEquals(1, out.events(RecordingOutput.Kind.ERROR).size(), out.events().toString());
        }
    }

    /** What the check of the text already reports is not said again in the loader's words (#3832). */
    @Test
    void aFileTheLoaderRefusesForItsTextIsReportedOnce() throws Exception {
        var run = validateTarget(stored("x.yaml", "name: tpl-x\nparent: tpl-minimal\npackages: [\n").toString());
        assertEquals(1, run.exit());
        assertEquals(1, run.findings().size(), run.findings().toString());
    }

    @Test
    void anUnknownToolIsAWarningOnItsEntry() throws Exception {
        // Not an error: a template may be saved before its tools are defined; the build refuses it
        var run = validate(template("sshd", "gradlex"));
        assertEquals(0, run.exit());
        assertEquals(List.of("warning tools[1] tool 'gradlex' is not a tool isx knows, so isx build refuses this template"
                + " until it is defined; 'isx tools list' lists the tools"), run.findings());
    }

    @Test
    void anUnknownToolARequiresEntryNamesIsAWarningNamingTheToolThatRequiresIt() throws Exception {
        tool("mine.yaml", "name: mine\nrequires:\n  - nonesuch\n");
        var run = validate(template("mine"));
        assertEquals(0, run.exit());
        assertEquals(List.of("warning tools[0] tool 'nonesuch', which 'mine' requires, is not a tool isx knows,"
                + " so isx build refuses this template until it is defined; 'isx tools list' lists the tools"), run.findings());
    }

    @Test
    void aToolFileThatDoesNotParseIsAnErrorOnTheEntryNamingIt() throws Exception {
        tool("gradlex.yaml", "name: gradlex\ndownloads: [\n");
        var run = validate(template("gradlex"));
        assertEquals(1, run.exit());
        // The file's error alone: the tool is unknown only because it did not load
        assertEquals(1, run.findings().size(), run.findings().toString());
        assertTrue(run.findings().getFirst().startsWith("error tools[0] gradlex.yaml"), run.findings().toString());
        assertTrue(run.findings().getFirst().endsWith("isx build refuses until it is fixed"), run.findings().toString());
    }

    @Test
    void aBrokenToolFileThatShadowsABuiltInIsAnError() throws Exception {
        // The loader skips it, so the template resolves the built-in, and the build refuses
        tool("sshd.yaml", "name: sshd\ndownloads: [\n");
        var run = validate(template("sshd"));
        assertEquals(1, run.exit());
        assertEquals(1, run.findings().size(), run.findings().toString());
        assertTrue(run.findings().getFirst().startsWith("error tools[0] sshd.yaml"), run.findings().toString());
    }

    @Test
    void aBrokenToolFileTheTemplateDoesNotUseIsAWarning() throws Exception {
        tool("other.yaml", "name: other\ndownloads: [\n");
        var run = validate(template("sshd"));
        assertEquals(0, run.exit());
        assertEquals(1, run.findings().size(), run.findings().toString());
        assertTrue(run.findings().getFirst().startsWith("warning tools other.yaml"), run.findings().toString());
    }

    @Test
    void aToolFilesOwnErrorsAreErrorsOnTheEntry() throws Exception {
        tool("mine.yaml", "name: mine\ndownloads:\n  - extract: /opt\n");
        var run = validate(template("mine"));
        assertEquals(1, run.exit());
        assertEquals(List.of("error tools[0] mine.yaml: download entry in 'mine' is missing a 'url'"), run.findings());
    }

    @Test
    void aToolBehindAFeatureNotEnabledIsAWarning() throws Exception {
        tool("gated.yaml", "name: gated\nfeature: experiments\n");
        var run = validate(template("gated"));
        assertEquals(0, run.exit());
        assertEquals(1, run.findings().size(), run.findings().toString());
        assertTrue(run.findings().getFirst().startsWith("warning tools[0] Tool 'gated' in template 'tpl-x' requires feature 'experiments'"),
                run.findings().toString());
    }

    @Test
    void aToolWithNoDistributionForAnArchitectureIsAWarningWhateverTheHost() throws Exception {
        // isx build refuses it only on the other architecture (#2357), so the check says so on any host (#2368)
        tool("corestory.yaml", "name: corestory\narchitectures: [x86_64]\n");
        var run = validate(template("corestory"));
        assertEquals(0, run.exit());
        assertEquals(List.of("warning tools[0] tool 'corestory' supports only x86_64,"
                + " so isx build refuses this template on aarch64"), run.findings());
    }

    @Test
    void aRequiredToolWhoseDownloadsAreAllForOneArchitectureIsAWarningNamingTheEntryThatNeedsIt() throws Exception {
        tool("corestory.yaml", "name: corestory\ndownloads:\n  - url: https://example.com/c.tar.gz\n"
                + "    arch: aarch64\n    extract: /opt\n");
        tool("mine.yaml", "name: mine\nrequires:\n  - corestory\n");
        var run = validate(template("mine"));
        assertEquals(0, run.exit());
        assertEquals(List.of("warning tools[0] tool 'corestory', which 'mine' needs, has downloads only for aarch64,"
                + " so isx build refuses this template on x86_64"), run.findings());
    }

    @Test
    void parametersTheToolRefusesAreAnError() throws Exception {
        var run = validate(template("sshd:\n      nonesuch: 1"));
        assertEquals(1, run.exit());
        assertTrue(run.findings().getFirst().startsWith("error tools[0] Tool 'sshd' does not accept parameters"),
                run.findings().toString());
    }

    @Test
    void everyBuiltInTemplateValidatesWithNoError() throws Exception {
        for (var def : ImageDef.loadAll().values()) {
            if (!def.isBuiltIn()) continue;
            var run = validateTarget(def.getName());
            assertEquals(0, run.exit(), def.getName() + ": " + run.findings());
            assertTrue(run.findings().stream().noneMatch(f -> f.startsWith("error")), def.getName() + ": " + run.findings());
        }
    }
}
