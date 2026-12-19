package dev.incusspawn.mcp;

import dev.incusspawn.ai.HelpContext;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The documentation a workshop agent may read (#3338): the pages {@code isx ask} is given, from the
 * bundle {@code scripts/pack-help-docs.sh} packs, and the editor schemas of a template and a tool.
 * Searched and read a section at a time, so an agent never takes the whole bundle into its context.
 * All of it ships inside isx: nothing here reads a file of the host.
 */
final class WorkshopDocs {

    /** The most text one {@code read_doc} call returns; a longer page or section is read on from {@code next_offset}. */
    static final int MAX_READ_CHARS = 16 * 1024;
    /** The most hits one {@code search_docs} call returns. */
    static final int MAX_HITS = 20;
    private static final int SNIPPET_CHARS = 240;

    /** The schemas, under the names an agent reads them by, each from its resource. */
    static final Map<String, String> SCHEMAS = Map.of(
            "schema/template.json", "help/schema/template.json",
            "schema/tool.json", "help/schema/tool.json");

    private static final Pattern PAGE_MARK = Pattern.compile("^--- (\\S+) ---$", Pattern.MULTILINE);
    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.+?)\\s*#*\\s*$");
    private static final Pattern LEADING_HASHES = Pattern.compile("^#+\\s*");
    private static final Pattern WORDS = Pattern.compile("[\\p{L}\\p{N}_.:-]+");

    /** One page: a Markdown file of the bundle, or a schema. */
    record Page(String doc, String text, List<Section> sections) {}

    /** A heading's section of a page, up to the next heading of its level or above. */
    record Section(String heading, int level, int start, int end) {}

    /** A match: where, and the line it was found on. */
    record Hit(String doc, String heading, String snippet, int score) {}

    /** A piece of a page as read, and where the next piece starts when it was cut. */
    record Read(String doc, String heading, String text, Integer nextOffset) {}

    private static volatile WorkshopDocs bundled;

    private final Map<String, Page> pages;

    WorkshopDocs(String bundle, Map<String, String> schemas) {
        var byDoc = new LinkedHashMap<String, Page>();
        var marks = PAGE_MARK.matcher(bundle);
        var starts = new ArrayList<int[]>();
        var names = new ArrayList<String>();
        while (marks.find()) {
            starts.add(new int[] {marks.start(), marks.end()});
            names.add(marks.group(1));
        }
        for (int i = 0; i < names.size(); i++) {
            var from = starts.get(i)[1];
            var to = i + 1 < names.size() ? starts.get(i + 1)[0] : bundle.length();
            var text = bundle.substring(from, to).strip();
            byDoc.put(names.get(i), new Page(names.get(i), text, sections(text)));
        }
        schemas.forEach((doc, text) -> byDoc.put(doc, new Page(doc, text, List.of(new Section(doc, 1, 0, text.length())))));
        this.pages = byDoc;
    }

    /** The documentation this isx ships, read once. */
    static WorkshopDocs bundled() {
        var docs = bundled;
        if (docs != null) return docs;
        var schemas = new LinkedHashMap<String, String>();
        SCHEMAS.forEach((doc, resource) -> {
            var text = resource(resource);
            if (text != null) schemas.put(doc, text);
        });
        docs = new WorkshopDocs(HelpContext.bundledDocumentation(), schemas);
        bundled = docs;
        return docs;
    }

    private static String resource(String path) {
        try (var in = WorkshopDocs.class.getClassLoader().getResourceAsStream(path)) {
            return in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /** Every page by name, each with its top headings: what {@code read_doc} with no {@code doc} lists. */
    Map<String, List<String>> contents() {
        var contents = new LinkedHashMap<String, List<String>>();
        pages.values().forEach(page -> contents.put(page.doc(), page.sections().stream()
                .filter(s -> s.level() <= 2).map(Section::heading).toList()));
        return contents;
    }

    /**
     * The sections holding every word of {@code query}, best first: a word in the heading counts
     * more than one in the text. Case is ignored.
     */
    List<Hit> search(String query, int limit) {
        var terms = WORDS.matcher(query.toLowerCase(Locale.ROOT)).results().map(m -> m.group()).distinct().toList();
        if (terms.isEmpty()) return List.of();
        var hits = new ArrayList<Hit>();
        for (var page : pages.values()) {
            for (var section : page.sections()) {
                var body = page.text().substring(section.start(), section.end());
                var lower = body.toLowerCase(Locale.ROOT);
                var heading = section.heading().toLowerCase(Locale.ROOT);
                int score = 0;
                boolean all = true;
                for (var term : terms) {
                    int count = occurrences(lower, term);
                    if (count == 0) {
                        all = false;
                        break;
                    }
                    score += Math.min(count, 10) + (heading.contains(term) ? 10 : 0);
                }
                if (all) hits.add(new Hit(page.doc(), section.heading(), snippet(body, lower, terms.getFirst()), score));
            }
        }
        hits.sort(Comparator.comparingInt(Hit::score).reversed());
        return hits.subList(0, Math.min(Math.max(1, Math.min(limit, MAX_HITS)), hits.size()));
    }

    /**
     * {@code doc} from {@code offset}, or only its section under {@code heading} (matched whole,
     * else by the first heading holding it, case ignored), at most {@link #MAX_READ_CHARS}.
     * Null when there is no such page, or no such heading in it.
     */
    Read read(String doc, String heading, int offset) {
        var page = pages.get(doc);
        if (page == null) return null;
        int start = 0;
        int end = page.text().length();
        String found = null;
        if (heading != null && !heading.isBlank()) {
            var section = section(page, heading.strip());
            if (section == null) return null;
            start = section.start();
            end = section.end();
            found = section.heading();
        }
        var from = Math.min(end, start + Math.max(0, offset));
        var to = Math.min(end, from + MAX_READ_CHARS);
        // Never between the halves of a surrogate pair
        if (to < end && Character.isHighSurrogate(page.text().charAt(to - 1))) to--;
        var next = to < end ? Integer.valueOf(to - start) : null;
        return new Read(doc, found, page.text().substring(from, to), next);
    }

    private static Section section(Page page, String heading) {
        var wanted = LEADING_HASHES.matcher(heading).replaceFirst("").toLowerCase(Locale.ROOT);
        for (var section : page.sections()) {
            if (section.heading().toLowerCase(Locale.ROOT).equals(wanted)) return section;
        }
        for (var section : page.sections()) {
            if (section.heading().toLowerCase(Locale.ROOT).contains(wanted)) return section;
        }
        return null;
    }

    /** A page's headings, each running to the next heading of its level or above; code blocks are skipped. */
    private static List<Section> sections(String text) {
        record Mark(String heading, int level, int start) {}
        var marks = new ArrayList<Mark>();
        boolean fenced = false;
        int pos = 0;
        for (var line : text.split("\n", -1)) {
            if (line.startsWith("```")) fenced = !fenced;
            else if (!fenced) {
                var m = HEADING.matcher(line);
                if (m.matches()) marks.add(new Mark(m.group(2), m.group(1).length(), pos));
            }
            pos += line.length() + 1;
        }
        var sections = new ArrayList<Section>();
        if (marks.isEmpty() || marks.getFirst().start() > 0) {
            sections.add(new Section("", 0, 0, marks.isEmpty() ? text.length() : marks.getFirst().start()));
        }
        for (int i = 0; i < marks.size(); i++) {
            var mark = marks.get(i);
            int end = text.length();
            for (int j = i + 1; j < marks.size(); j++) {
                if (marks.get(j).level() <= mark.level()) {
                    end = marks.get(j).start();
                    break;
                }
            }
            sections.add(new Section(mark.heading(), mark.level(), mark.start(), Math.min(end, text.length())));
        }
        return sections;
    }

    private static int occurrences(String text, String term) {
        int count = 0;
        for (int i = text.indexOf(term); i >= 0; i = text.indexOf(term, i + term.length())) count++;
        return count;
    }

    private static String snippet(String body, String lower, String term) {
        var at = lower.indexOf(term);
        var lineStart = body.lastIndexOf('\n', at) + 1;
        var lineEnd = body.indexOf('\n', at);
        if (lineEnd < 0) lineEnd = body.length();
        var line = body.substring(lineStart, lineEnd).strip();
        if (line.length() <= SNIPPET_CHARS) return line;
        var rel = Math.max(0, at - lineStart - SNIPPET_CHARS / 2);
        var cut = line.substring(Math.min(rel, line.length() - SNIPPET_CHARS), Math.min(line.length(), Math.min(rel, line.length() - SNIPPET_CHARS) + SNIPPET_CHARS));
        return "..." + cut + "...";
    }
}
