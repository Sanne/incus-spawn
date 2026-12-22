package dev.incusspawn.ai;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BundledDocsTest {

    private static final String SAMPLE_BUNDLE = """
            --- README.md ---
            # isx

            ## Quick Start

            #### Ubuntu / Debian
            Install `incus-spawn` via apt.

            #### JBang
            Run `jbang app install isx-proxy@Sanne/incus-spawn`.

            --- docs/CLI.md ---
            # CLI Reference

            ## `isx branch`
            Pass `--airgap` for no network access.

            ```markdown
            ## Not a real heading
            ```

            ## `isx proxy start`
            Exits with code 78 when `isx-proxy` is missing.
            """;

    @Test
    void parsesHeadingsIgnoresCodeFencesAndSearchesCleanly() {
        var docs = new BundledDocs(SAMPLE_BUNDLE, Map.of("tools/claude.yaml", "name: claude\n"));

        var toc = docs.toc();
        assertEquals(List.of("README.md", "docs/CLI.md", "tools/claude.yaml"),
                List.copyOf(docs.contents().keySet()), "contents() must preserve bundle order");
        assertTrue(toc.contains("FILE: README.md"), toc);
        assertTrue(toc.contains("#### Ubuntu / Debian"), "README level-4 headings must be in TOC");
        assertTrue(toc.contains("#### JBang"), toc);
        assertFalse(toc.contains("Not a real heading"), "fenced headings must be ignored");
        assertTrue(toc.contains("tools/claude.yaml"), toc);

        var hits = docs.search("exit 78", 5);
        assertFalse(hits.isEmpty());
        assertEquals("docs/CLI.md", hits.getFirst().doc());
        assertEquals("`isx proxy start`", hits.getFirst().heading());

        // Multi-word query with an extra word falls back gracefully instead of returning empty
        var partial = docs.search("isx proxy start exit code 78 missing binary", 5);
        assertFalse(partial.isEmpty(), "partial fallback should still find exit 78 section");
        assertEquals("docs/CLI.md", partial.getFirst().doc());
    }

    @Test
    @Tag("docs")
    void bundledHelpDocsSubdivideGiantDesignSectionsWithEnclosingHeadings() {
        var docs = BundledDocs.forHelp();
        int tocBytes = docs.toc().getBytes(StandardCharsets.UTF_8).length;
        assertTrue(tocBytes > 15_000 && tocBytes < 55_000, "unexpected TOC size: " + tocBytes);

        // A bold lead-in of a section past the threshold is a subtopic of its own
        var topic = docs.toc().lines().dropWhile(l -> !l.startsWith("FILE: design/proxy.md")).skip(1)
                .takeWhile(l -> !l.startsWith("FILE: ")).map(String::strip).filter(l -> l.startsWith("**"))
                .findFirst().orElseThrow(() -> new AssertionError("no subtopic of design/proxy.md in the index"));
        var read = docs.read("design/proxy.md", topic, 0);
        assertNotNull(read, topic);
        assertTrue(read.text().startsWith(topic.substring(0, topic.length() - 2)), read.text());
        assertTrue(read.enclosingHeadings().getFirst().startsWith("## "), read.enclosingHeadings().toString());

        // Built-in YAMLs and schemas are readable in forHelp()
        assertNotNull(docs.read("schema/template.json", null, 0));
        assertNotNull(docs.read("tools/maven-3.yaml", null, 0));
        assertNotNull(docs.read("images/minimal.yaml", null, 0));
    }

    @Test
    void aLargeSectionIsReadByItsBoldLeadIns() {
        var filler = "Words of the topic.\n".repeat(BundledDocs.BOLD_LEAD_THRESHOLD_CHARS / 20);
        var docs = new BundledDocs("--- design/a.md ---\n# A\n\n## Large\n**First topic.** One.\n" + filler
                + "**Second topic:** Two.\n\n## Small\n**Not indexed.** Three.\n", Map.of());

        var read = docs.read("design/a.md", "Second topic", 0);
        assertEquals("**Second topic:** Two.\n\n", read.text());
        assertEquals(List.of("## Large"), read.enclosingHeadings());
        assertNull(docs.read("design/a.md", "Not indexed.", 0), "a small section is read whole");
    }

    @Test
    void aRepeatedHeadingIsReadByItsParent() {
        var docs = new BundledDocs("""
                --- docs/AGENTS.md ---
                # Agents

                ## Claude Code

                ### Parameters
                claude-model

                ## Gemini CLI

                ### Parameters
                gemini-model

                #### Notes
                gemini-note

                ## Agents
                all of them
                """, Map.of());
        var names = List.of("Claude Code > Parameters", "Gemini CLI > Parameters");
        for (var ambiguous : List.of("Parameters", "### Parameters", "parameter")) {
            assertNull(docs.read("docs/AGENTS.md", ambiguous, 0), ambiguous);
            assertEquals(names, docs.sameHeading("docs/AGENTS.md", ambiguous));
        }
        for (var qualified : List.of("Gemini CLI > Parameters", "## Gemini CLI > ### Parameters")) {
            var read = docs.read("docs/AGENTS.md", qualified, 0);
            assertTrue(read.text().contains("gemini-model"), read.text());
            assertEquals("Gemini CLI > Parameters", read.heading());
            assertEquals(List.of("## Gemini CLI"), read.enclosingHeadings());
        }
        assertEquals(List.of("## Gemini CLI", "### Parameters"),
                docs.read("docs/AGENTS.md", "Notes", 0).enclosingHeadings());
        assertNull(docs.read("docs/AGENTS.md", "Pi > Parameters", 0));
        assertEquals(List.of(), docs.sameHeading("docs/AGENTS.md", "Pi > Parameters"));

        // Under the same parent, only a number tells them apart
        var twice = new BundledDocs("--- a.md ---\n# A\n\n## B\n\n### C\none\n\n### C\ntwo\n", Map.of());
        assertEquals(List.of("B > C (1)", "B > C (2)"), twice.sameHeading("a.md", "B > C"));
        assertTrue(twice.read("a.md", "B > C (2)", 0).text().contains("two"));

        // What a search returns, read_doc finds
        assertEquals("Gemini CLI > Parameters", docs.search("gemini-model", 5).getFirst().heading());

        // A section named as the page's title is the one meant, unless the title is asked for as such
        assertTrue(docs.read("docs/AGENTS.md", "Agents", 0).text().contains("all of them"));
        assertTrue(docs.read("docs/AGENTS.md", "# Agents", 0).text().startsWith("# Agents"));
    }

    @Test
    @Tag("docs")
    void everySectionOfTheBundledDocsIsReadableByTheNameSearchGivesIt() {
        var docs = BundledDocs.forHelp();
        for (var query : List.of("parameters", "alternatives", "proxy", "host")) {
            for (var hit : docs.search(query, BundledDocs.MAX_HITS)) {
                if (hit.heading().isEmpty()) continue;
                assertNotNull(docs.read(hit.doc(), hit.heading(), 0), hit.doc() + " :: " + hit.heading());
            }
        }
    }

    @Test
    void aSectionMatchingByItsOwnHeadingIsFoundBesideItsChild() {
        var docs = new BundledDocs("--- a.md ---\n# A\n\n## Custom Tools\nWrite one.\n\n"
                + "### Parameters\nCustom tools take them.\n", Map.of());
        assertEquals(List.of("Custom Tools", "Parameters"),
                docs.search("custom tools", 5).stream().map(BundledDocs.Hit::heading).toList());
    }

    @Test
    void wordsSpreadOverALongPageGiveWayToTheSectionsHoldingMostOfThem() {
        var filler = "Words of the topic.\n".repeat(BundledDocs.MAX_READ_CHARS / 20 + 1);
        var docs = new BundledDocs("--- long.md ---\n# Long\n\n## Other\n" + filler + "A widget.\n\n"
                + "## Resizing\nResize the memory.\n", Map.of());
        assertEquals(List.of("Resizing"),
                docs.search("resize memory widget", 5).stream().map(BundledDocs.Hit::heading).toList());
        // With no section holding most of them, the page is still named
        assertEquals(List.of("Long"),
                docs.search("widget memory", 5).stream().map(BundledDocs.Hit::heading).toList());
    }

    @Test
    @Tag("docs")
    void everyHeadingOfTheIndexIsReadableAsTheIndexWritesIt() {
        var docs = BundledDocs.forHelp();
        String doc = null;
        for (var line : docs.toc().lines().toList()) {
            var heading = line.strip();
            if (line.startsWith("FILE: ")) {
                doc = line.substring("FILE: ".length(), line.lastIndexOf(" ("));
            } else if (heading.startsWith("##") || heading.startsWith("**")) {
                assertTrue(docs.read(doc, heading, 0) != null || !docs.sameHeading(doc, heading).isEmpty(),
                        doc + " :: " + heading);
            }
        }
    }

    @Test
    void theIndexIsTheSameTextWhateverOrderTheFilesComeIn() {
        assertEquals(List.of("schema/template.json", "schema/tool.json"), List.copyOf(BundledDocs.SCHEMAS.keySet()));
        var one = new LinkedHashMap<String, String>();
        one.put("schema/tool.json", "{}");
        one.put("schema/template.json", "{}");
        var other = new LinkedHashMap<String, String>();
        other.put("schema/template.json", "{}");
        other.put("schema/tool.json", "{}");
        assertEquals(new BundledDocs(SAMPLE_BUNDLE, one).toc(), new BundledDocs(SAMPLE_BUNDLE, other).toc());
    }

    @Test
    void anOffsetPastTheEndReadsNothing() {
        var docs = new BundledDocs(SAMPLE_BUNDLE, Map.of());
        var read = docs.read("docs/CLI.md", "`isx proxy start`", Integer.MAX_VALUE);
        assertEquals("", read.text());
        assertNull(read.nextOffset());
    }

    @Test
    @Tag("docs")
    void bundledHelpIndexesEveryUserAndDesignPage() throws IOException {
        var docs = BundledDocs.forHelp();
        assertNotNull(docs.read("README.md", null, 0));
        assertNotNull(docs.read("DESIGN.md", null, 0));
        for (var dir : List.of("docs", "docs/guides", "design")) {
            try (var pages = Files.list(Path.of("..", dir))) {
                var expected = pages.map(p -> p.getFileName().toString())
                        .filter(f -> f.endsWith(".md"))
                        .map(f -> dir + "/" + f).sorted().toList();
                assertFalse(expected.isEmpty(), dir);
                for (var page : expected) {
                    assertNotNull(docs.read(page, null, 0), page + " must be readable via BundledDocs.forHelp()");
                }
            }
        }
    }
}
