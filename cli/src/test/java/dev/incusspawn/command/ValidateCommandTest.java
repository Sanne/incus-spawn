package dev.incusspawn.command;

import dev.incusspawn.util.RecordingOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

// Isolated: the config check loads the tools of ~/.config/incus-spawn/tools
@ExtendWith(IsolatedHome.class)
class ValidateCommandTest {

    @TempDir Path dir;

    record Run(int exit, JqValue json) {
        List<String> findings() {
            return json.path("findings").asList().stream()
                    .map(f -> f.pathText("severity", "") + " " + f.pathText("message", "")).toList();
        }
    }

    private static Run run(String target, String kind, String stdin) throws Exception {
        var cmd = new ValidateCommand();
        cmd.target = target;
        cmd.kind = kind;
        cmd.format = "json";
        if (stdin != null) cmd.stdin = () -> new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8));
        var exit = new int[1];
        var out = RecordingOutput.during(() -> exit[0] = cmd.doExecute().getResultValue());
        return new Run(exit[0], JqValues.parseStrict(String.join("\n", out.resultLines())));
    }

    private Path file(String name, String yaml) throws Exception {
        return Files.writeString(dir.resolve(name), yaml);
    }

    @Test
    void aBadMcpYamlIsAnErrorWithTheLoadersWords() throws Exception {
        var run = run(file("mcp.yaml", "templates: [a]\nbogus: 1\n").toString(), null, null);
        assertEquals(1, run.exit());
        assertEquals("mcp", run.json().pathText("kind", null));
        assertTrue(run.findings().getFirst().contains("unknown key bogus"), run.findings().toString());
    }

    @Test
    void aGoodMcpYamlIsValid() throws Exception {
        var run = run(file("mcp.yaml", "templates: [a]\n").toString(), null, null);
        assertEquals(0, run.exit());
        assertEquals(List.of(), run.findings());
    }

    @Test
    void theTextReadOnceIsWhatIsChecked() throws Exception {
        // A pipe (<(cat mcp.yaml)) or stdin holds nothing once read: the check must use the text already read
        var run = run("-", null, "# yaml-language-server: $schema=https://isx.run/schema/mcp.json\nbogus: 1\n");
        assertEquals(1, run.exit());
        assertTrue(run.findings().getFirst().contains("unknown key bogus"), run.findings().toString());
    }

    /** {@code isx validate} gives the answer of the two commands it hands these files to (#3832). */
    @Test
    void aFileTheBuildRefusesForItsNameIsAnError() throws Exception {
        for (var kind : List.of("images", "tools")) {
            var layer = Files.createDirectories(dev.incusspawn.Environment.configDir().resolve(kind));
            var yaml = "name: mine\n" + (kind.equals("images") ? "parent: tpl-minimal\n" : "");
            Files.writeString(layer.resolve("copy.yaml"), yaml);
            var file = Files.writeString(layer.resolve("mine.yaml"), yaml);
            assertEquals(1, run(file.toString(), kind.equals("images") ? "template" : "tool", null).exit(), kind);
        }
    }

    @Test
    void aToolFromStdinIsChecked() throws Exception {
        var run = run("-", "tool", "name: mine\ndownloads:\n  - extract: /opt\n");
        assertEquals(1, run.exit());
        assertEquals(List.of("error download entry in 'mine' is missing a 'url'"), run.findings());
    }

    @Test
    void aConfigYamlThatDoesNotParseIsAnError() throws Exception {
        var run = run(file("config.yaml", "host-routes: [\n").toString(), null, null);
        assertEquals(1, run.exit());
    }

    @Test
    void aConfigYamlWithAnIgnoredGitIdentityIsAWarning() throws Exception {
        var run = run(file("config.yaml", "git-identity:\n  name: x\n").toString(), null, null);
        assertEquals(0, run.exit());
        assertTrue(run.findings().getFirst().startsWith("warning"), run.findings().toString());
    }

    @Test
    void aConfigYamlWithAMistypedHostWriteTuningIsAWarning() throws Exception {
        var run = run(file("config.yaml", "host-write-tuning:\n  ofer: false\n").toString(), null, null);
        assertEquals(0, run.exit());
        assertTrue(run.findings().getFirst().startsWith("warning"), run.findings().toString());
        assertTrue(run.findings().getFirst().contains("host-write-tuning"), run.findings().toString());
    }

    @Test
    void aConfigYamlWithAVmMemoryWithoutItsUnitIsAWarning() throws Exception {
        var run = run(file("config.yaml", "vm:\n  memory: 8192\n").toString(), null, null);
        assertEquals(0, run.exit());
        assertTrue(run.findings().getFirst().startsWith("warning"), run.findings().toString());
        assertTrue(run.findings().getFirst().contains("vm.memory: 8192"), run.findings().toString());
    }

    @Test
    void aConfigYamlWithAMistypedWorkshopIsAWarning() throws Exception {
        var run = run(file("config.yaml", "workshop:\n  template-dir: x\n").toString(), null, null);
        assertEquals(0, run.exit());
        assertTrue(run.findings().getFirst().startsWith("warning"), run.findings().toString());
        assertTrue(run.findings().getFirst().contains("workshop"), run.findings().toString());
    }

    @Test
    void aConfigYamlWithAMistypedRexIsAWarning() throws Exception {
        var run = run(file("config.yaml", "rex:\n  tailscale: maybe\n").toString(), null, null);
        assertEquals(0, run.exit());
        assertTrue(run.findings().getFirst().startsWith("warning"), run.findings().toString());
        assertTrue(run.findings().getFirst().contains("rex.tailscale"), run.findings().toString());
    }

    @Test
    void aRepositoryOnADomainTheProxyAlreadyInterceptsIsAWarning() throws Exception {
        var run = run(file("config.yaml", """
                maven-repositories:
                  - url: https://chatgpt.com/maven/
                    access: public
                    confirm: sidecar
                    replaces-releases: false
                """).toString(), null, null);
        assertEquals(0, run.exit());
        assertEquals(1, run.findings().size(), run.findings().toString());
        assertTrue(run.findings().getFirst().contains("chatgpt.com"), run.findings().toString());
    }

    /** A top-level key a letter or two off one isx or a tool reads names it; any other may be a tool isx does not have (#2463). */
    @Test
    void aMistypedTopLevelKeyNamesTheKeyItProbablyMeant() throws Exception {
        var run = run(file("config.yaml", """
                maven-repositorie: []
                atlasian:
                  token: x
                acme:
                  token: y
                github-enterprise:
                  token: z
                maven: {}
                box: {}
                """).toString(), null, null);
        assertEquals(0, run.exit());
        assertEquals(List.of(
                "warning config.yaml has 'maven-repositorie', which isx does not read; did you mean 'maven-repositories'?",
                "warning config.yaml has 'atlasian', which isx does not read; did you mean 'atlassian'?"),
                run.findings());
    }

    @Test
    void aMissingFileIsAnError() throws Exception {
        var cmd = new ValidateCommand();
        cmd.target = dir.resolve("absent.yaml").toString();
        var exit = new int[1];
        var out = RecordingOutput.during(() -> exit[0] = cmd.doExecute().getResultValue());
        assertEquals(1, exit[0]);
        assertTrue(out.events(RecordingOutput.Kind.ERROR).getFirst().msg().startsWith("No file named"));
    }

    @Test
    void aMirrorOfARepositoryIsxDoesNotCacheIsAWarning() throws Exception {
        // The proxy's second pass, against the repositories it caches, not only the entry's own shape
        var run = run(file("config.yaml", """
                maven-mirrors:
                  - repository: https://nexus.example.com/repo/
                    mirror: https://m.example.com/repo/
                """).toString(), null, null);
        assertEquals(0, run.exit());
        assertEquals(1, run.findings().size(), run.findings().toString());
        assertTrue(run.findings().getFirst().contains("isx caches no repository at"), run.findings().toString());
    }

    @Test
    void aPrivateRepositoryNoToolInjectsForIsAWarning() throws Exception {
        var run = run(file("config.yaml", """
                maven-repositories:
                  - url: https://nexus.example.com/repo/
                    access: private
                    credentials: nobody
                    confirm: etag-sha1
                    replaces-releases: false
                """).toString(), null, null);
        assertEquals(0, run.exit());
        assertEquals(1, run.findings().size(), run.findings().toString());
        assertTrue(run.findings().getFirst().contains("no tool injects a nobody credential"), run.findings().toString());
    }

    @Test
    void aMirrorOfABuiltInRepositoryIsValid() throws Exception {
        var run = run(file("config.yaml", """
                maven-mirrors:
                  - repository: https://repo1.maven.org/maven2/
                    mirror: https://m.example.com/maven2/
                """).toString(), null, null);
        assertEquals(0, run.exit());
        assertEquals(List.of(), run.findings());
    }

    @Test
    void aDraftMcpYamlIsNotSaidToStopIsxMcp() throws Exception {
        // Only the file isx mcp reads makes it refuse anything
        var run = run(file("mcp.yaml", "bogus: 1\n").toString(), null, null);
        assertEquals(1, run.exit());
        assertFalse(run.findings().getFirst().contains("isx mcp refuses"), run.findings().toString());
    }

    @Test
    void theKindComesFromTheSchemaLineThenTheName() {
        assertEquals(ValidateCommand.Kind.TOOL, ValidateCommand.detect(Path.of("x.yaml"),
                "# yaml-language-server: $schema=https://isx.run/schema/tool.json\nname: x\n"));
        assertEquals(ValidateCommand.Kind.MCP, ValidateCommand.detect(Path.of("x.yaml"),
                "# yaml-language-server: $schema=mcp.json\n"));
        assertEquals(ValidateCommand.Kind.CONFIG, ValidateCommand.detect(Path.of("/a/config.yaml"), "a: 1\n"));
        assertThrows(IllegalArgumentException.class, () -> ValidateCommand.detect(Path.of("x.yaml"), "a: 1\n"));
    }
}
