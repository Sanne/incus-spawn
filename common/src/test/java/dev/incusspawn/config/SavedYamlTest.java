package dev.incusspawn.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The files are as an isx with jjq 0.2.4 wrote them, byte for byte; jjq 0.3.1 alone refuses or misreads them (#3242). */
class SavedYamlTest {

    private static final String CONFIG = """
            # yaml-language-server: $schema=https://isx.run/schema/config.json
            claude:
              accounts:
                work:
                  type: api-key
                  apiKey: k
                  note: say "a: b"
              default: work
            github: {}
            bob:
              licenseConsent: false
            openai: {}
            features: []
            searchPaths:
              - /src/it's [x: y]
            host-paths: []
            repo-paths: {}
            incus-bridge-gateway: ""
            git-identity:
              name: Ann "QA: Lead" Smith
              email: ann@example.com
            acme:
              say "k: v": 1
              list:
                - echo "a: b"
                - cmd: echo 'c: d' it
                  plain: x
            """;

    @Test
    void aConfigFileSavedByAnOlderIsxIsReadAsItWas(@TempDir Path dir) throws Exception {
        var file = Files.writeString(dir.resolve("config.yaml"), CONFIG);
        for (var config : List.of(Jjq.spawnConfig(CONFIG), Jjq.spawnConfig(file))) {
            assertEquals("work", config.getClaude().accountName());
            assertEquals("Ann \"QA: Lead\" Smith", config.tree().path("git-identity").path("name").asText());
            assertEquals("say \"a: b\"", config.getClaude().account().getExtras().get("note"));
            assertEquals(List.of("/src/it's [x: y]"), config.getSearchPaths());
            var acme = config.tree().path("acme");
            assertEquals("1", acme.path("say \"k: v\"").asText());
            assertEquals("echo \"a: b\"", acme.path("list").asList().get(0).asText());
            assertEquals("echo 'c: d' it", acme.path("list").asList().get(1).path("cmd").asText());

            var saved = Jjq.toYaml(config);
            assertSame(saved, SavedYaml.requote(saved), "a save writes what needs no repair");
            assertEquals(config.tree(), Jjq.spawnConfig(saved).tree());
        }
    }

    @Test
    void anMcpFileSavedByAnOlderIsxIsReadAsItWas() throws Exception {
        var tools = McpConfig.parse("""
                templates:
                  - tpl-a
                host-tools:
                  hello:
                    command: echo "a: b"
                    description: Says hi
                """, "mcp.yaml").hostTools(warning -> {});
        assertEquals("echo \"a: b\"", tools.values().iterator().next().command());
    }

    /** Quotes around the first line alone would make such a file invalid. */
    @Test
    void aValueOverSeveralLinesIsReadAsItWas() throws Exception {
        for (var value : List.of(
                "Runs the build [default: all] and\n      prints its result",
                "Says \"note: x\" and\n      prints its result",
                "Runs\n      the \"build: x\"\n      it's told",
                "\n      Says \"note: x\" and\n      prints its result")) {
            var yaml = "templates:\n  - tpl-a\nhost-tools:\n  hello:\n    command: make\n    description: " + value + "\n";
            assertEquals(value.strip().replace("\n      ", " "),
                    McpConfig.parse(yaml, "mcp.yaml").hostTools(warning -> {}).values().iterator().next().description());
            assertEquals(value.strip().replace("\n      ", " "), Jjq.spawnConfig(yaml).tree()
                    .path("host-tools").path("hello").path("description").asText());
        }
        var list = Jjq.spawnConfig("x:\n  - say \"a: b\"\n    - c\n\n    d # e\n  - &f say \"g: h\"\n").tree().path("x").asList();
        assertEquals("say \"a: b\" - c\nd", list.get(0).asText());
        assertEquals("say \"g: h\"", list.get(1).asText());
    }

    /** jjq 0.2.4 read these as plain text, though YAML reserves the first character. */
    @Test
    void aValueThatStartsWithAReservedCharacterIsReadAsItWas() throws Exception {
        for (var value : List.of("`make` runs \"x: y\"", "@ann \"x: y\"", "%d \"x: y\"", "?a \"x: y\"", "? \"x: y\"")) {
            var tree = Jjq.spawnConfig("x: " + value + "\ny:\n  - " + value + "\n").tree();
            assertEquals(value, tree.path("x").asText());
            assertEquals(value, tree.path("y").asList().getFirst().asText());
        }
    }

    /** Below its key, only a block scalar's header starts one: other text after the sign is the value. */
    @Test
    void textBelowItsKeyThatStartsLikeABlockScalarIsReadAsItWas() throws Exception {
        for (var value : List.of(">= 2 \"x: y\"", "|x \"a: b\"")) {
            var tree = Jjq.spawnConfig("x:\n  " + value + "\ny: say \"k: v\"\n").tree();
            assertEquals(value, tree.path("x").asText());
            assertEquals("say \"k: v\"", tree.path("y").asText());
        }
        assertEquals(">= 2 and \"x: y\"", Jjq.spawnConfig("x:\n  >= 2\n  and \"x: y\"\n").tree().path("x").asText());
    }

    @Test
    void aKeyAfterAQuestionMarkIsReadAsItWas() throws Exception {
        assertEquals("1", Jjq.spawnConfig("x:\n  ? say \"k: v\"\n  : 1\n").tree().path("x").path("say \"k: v\"").asText());
    }

    /** jjq 0.2.4 trimmed blanks alone, and wrote a string that ends in another space without quotes. */
    @Test
    void aSpaceThatIsNotABlankIsKept() throws Exception {
        for (var value : List.of("say \"a: b\"\u3000", "say \"a: b\"\u2028", "say \"a: b\"\u3000# c")) {
            assertEquals(value, Jjq.spawnConfig("x: " + value + "\n").tree().path("x").asText());
        }
    }

    @Test
    void aQuoteLeftOpenOnTheFirstLineMayCloseOnALaterOne() throws Exception {
        assertEquals("Says \"note: x\" and it's what it's",
                Jjq.spawnConfig("x: Says \"note: x\" and it's\n  what it's\n").tree().path("x").asText());
        var neverClosed = "x: it's \"a: b\"\n";
        assertSame(neverClosed, SavedYaml.requote(neverClosed), "jjq 0.2.4 refused it too");
    }

    /** The value of a list item's first key goes on over any line right of the dash. */
    @Test
    void aValueInAListItemGoesOnAtItsKeysColumn() throws Exception {
        for (var indent : List.of("   ", "    ", "      ")) {
            var item = Jjq.spawnConfig("x:\n  - k: say \"a: b\"\n" + indent + "more\n    z: 1\n").tree().path("x").asList().getFirst();
            assertEquals("say \"a: b\" more", item.path("k").asText());
            assertEquals("1", item.path("z").asText());
        }
    }

    /** jjq 0.3.1 reads a quoted string after {@code "- - "} as a mapping, so quotes would break this file. */
    @Test
    void aFileTheQuotesWouldBreakIsReadAsItIs() throws Exception {
        var yaml = "x:\n  - - b [k: v]\n    c\n";
        assertEquals("b [k: v] c", Jjq.spawnConfig(yaml).tree().path("x").asList().getFirst().asList().getFirst().asText());
    }

    @Test
    void spaceBeforeAKeysColonStaysOutOfTheKey() {
        assertEquals("\"k [a: b]\" : 1\n", SavedYaml.requote("k [a: b] : 1\n"));
    }

    /** A malformed byte must not be read as U+FFFD, which the next save would write over the original. */
    @Test
    void aFileThatIsNotUtf8IsRefusedAlsoWhenALineNeedsQuotes(@TempDir Path dir) throws Exception {
        var file = Files.write(dir.resolve("config.yaml"), "a: say \"b: c\"\ntoken: \u00e9x\n".getBytes(StandardCharsets.ISO_8859_1));
        var refused = assertThrows(IOException.class, () -> Jjq.spawnConfig(file));
        assertTrue(YamlErrors.friendly("config.yaml", refused).contains("Invalid UTF-8"), refused.getMessage());
    }

    /** Text a person wrote over several lines only looks like keys, and is not touched. */
    @Test
    void nothingElseIsChanged() {
        for (var yaml : List.of(
                "a: |\n  k: say \"a: b\"\n\n  - echo \"a: b\"\nb: 1\n",
                "a:\n- |\n  k: say \"a: b\"\n",
                "a:\n-   |\n  k: say \"a: b\"\n",
                "a:\n  |\n  k: say \"a: b\"\n",
                "a:\n    |\n  k: say \"a: b\"\n",
                "a:\n  \"one\n  k: say 'a: b' it\n  two\"\n",
                "a: &x |-\n  k: say \"a: b\"\n",
                "a: \"one\n  k: say 'a: b'\n  two\"\n",
                "a: {k: 1,\n  m: say \"a: b\"}\n",
                "a: 'say \"a: b\"'\n",
                "a: b # say \"c: d\"\n",
                "# k: say \"a: b\"\n",
                "a: it's here\nurl: http://x:80/\n")) {
            assertSame(yaml, SavedYaml.requote(yaml));
        }
        assertEquals("a: |\n  k: say \"a: b\"\nb: \"say \\\"a: b\\\"\"\nc: 1\r\n",
                SavedYaml.requote("a: |\n  k: say \"a: b\"\nb: say \"a: b\" # c\r\nc: 1\r\n"), "after the block it goes on");
    }
}
