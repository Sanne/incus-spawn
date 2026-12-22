package dev.incusspawn.ai;

import dev.incusspawn.config.ImageDef;
import dev.incusspawn.tool.ToolDefLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Shared in-memory index of the bundled Markdown documentation ({@code help/documentation.txt.gz}),
 * editor schemas, and (for AI Help) built-in tool and template YAMLs. Used by both the workshop
 * MCP server ({@code search_docs} / {@code read_doc}, #3338) and AI Help's tool-calling loop.
 * All of it ships inside isx: nothing here reads a file of the host.
 */
public final class BundledDocs {

    /** The most text one {@code read_doc} call returns; a longer page or section is read on from {@code next_offset}. */
    public static final int MAX_READ_CHARS = 16 * 1024;
    /** The most hits one {@code search_docs} call returns. */
    public static final int MAX_HITS = 20;
    private static final int SNIPPET_CHARS = 240;
    /** Direct section spans larger than this are also subdivided on bold lead-ins ({@code **Topic**}). */
    static final int BOLD_LEAD_THRESHOLD_CHARS = 24 * 1024;

    /** The level of a bold lead-in's {@link Section}, below every Markdown heading's. */
    private static final int BOLD_LEAD_LEVEL = 7;

    /** The schemas, under the names an agent reads them by, each from its resource; sorted, as {@link #toc} must not vary. */
    public static final SortedMap<String, String> SCHEMAS = Collections.unmodifiableSortedMap(new TreeMap<>(Map.of(
            "schema/template.json", "help/schema/template.json",
            "schema/tool.json", "help/schema/tool.json")));

    /** Between a section's enclosing headings and its own, where the page repeats that heading: {@code Codex CLI > Parameters}. */
    static final String PATH_SEPARATOR = " > ";

    private static final Pattern PAGE_MARK = Pattern.compile("^--- (\\S+) ---$", Pattern.MULTILINE);
    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.+?)\\s*#*\\s*$");
    private static final Pattern BOLD_LEAD = Pattern.compile("^\\*\\*([^*\n]{4,120})\\*\\*");
    private static final Pattern LEADING_HASHES = Pattern.compile("^#+\\s*");
    private static final Pattern PATH_SEPARATORS = Pattern.compile(Pattern.quote(PATH_SEPARATOR));
    private static final Pattern LEADING_HASHES_ONLY = Pattern.compile("^#+");
    /** The size {@link #buildToc} writes after a large section's heading. */
    private static final Pattern INDEX_SIZE = Pattern.compile("\\s+\\(\\d+ K?B\\)$");
    private static final Pattern WORDS = Pattern.compile("[\\p{L}\\p{N}_.:-]+");
    private static final Pattern NON_SLUG = Pattern.compile("[^a-z0-9_ -]");
    private static final Pattern SPACES = Pattern.compile(" +");
    private static final Pattern TRAILING_HYPHENS = Pattern.compile("-+$");

    private static final Set<String> FALLBACK_STOP_WORDS = Set.of(
            "the", "and", "for", "with", "that", "this", "from", "what", "how", "why", "when", "where",
            "does", "can", "use", "using", "into", "about", "have", "has", "are", "not", "all", "its",
            "you", "your", "one", "out", "get", "set", "run", "add", "new", "make", "need", "want", "isx");

    /** One page: a Markdown file of the bundle, a schema, or a built-in YAML definition. */
    public record Page(String doc, String text, List<Section> sections) {}

    /** A heading's section (or bold lead-in inside a large section), covering {@code [start, end)}. */
    public record Section(String heading, int level, int start, int end) {
        public int length() { return end - start; }
    }

    /** A match: where, under the {@code heading} that {@link #read} finds it by, and the line it was found on. */
    public record Hit(String doc, String heading, String snippet, int score) {}

    /**
     * A piece of a page as read. {@code enclosingHeadings} are the Markdown headings around the
     * section, from its {@code ##} down, as the page writes them: they say whose
     * {@code ### Parameters} it is. {@code nextOffset} is set when the piece was cut.
     */
    public record Read(String doc, String heading, List<String> enclosingHeadings, String text, Integer nextOffset) {}

    private static volatile BundledDocs cachedWorkshop;
    private static volatile BundledDocs cachedHelp;

    private final Map<String, Page> pages;
    private final String tocText;

    public BundledDocs(String bundle, Map<String, String> extraPages) {
        var byDoc = new LinkedHashMap<String, Page>();
        if (bundle != null && !bundle.isEmpty()) {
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
        }
        if (extraPages != null) {
            extraPages.forEach((doc, text) ->
                    byDoc.put(doc, new Page(doc, text, List.of(new Section(doc, 1, 0, text.length())))));
        }
        this.pages = Collections.unmodifiableMap(byDoc);
        this.tocText = buildToc(byDoc);
    }

    /** Documentation and editor schemas (without built-in tool/template YAMLs), for the workshop server. */
    public static BundledDocs forWorkshop() {
        var docs = cachedWorkshop;
        if (docs != null) return docs;
        docs = new BundledDocs(HelpContext.bundledDocumentation(), loadSchemas());
        cachedWorkshop = docs;
        return docs;
    }

    /** Documentation, editor schemas, and built-in tool/template YAMLs, for AI Help's tool loop. */
    public static BundledDocs forHelp() {
        var docs = cachedHelp;
        if (docs != null) return docs;
        var extras = new LinkedHashMap<String, String>();
        extras.putAll(loadSchemas());
        for (var file : ToolDefLoader.BUILTIN_TOOLS) {
            var text = HelpContext.loadResource("tools/" + file);
            if (text != null) extras.put("tools/" + file, text);
        }
        for (var file : ImageDef.BUILTIN_FILES) {
            var text = HelpContext.loadResource(ImageDef.RESOURCE_DIR + file);
            if (text != null) extras.put("images/" + file, text);
        }
        docs = new BundledDocs(HelpContext.bundledDocumentation(), extras);
        cachedHelp = docs;
        return docs;
    }

    private static Map<String, String> loadSchemas() {
        var schemas = new LinkedHashMap<String, String>();
        SCHEMAS.forEach((doc, resource) -> {
            var text = resource(resource);
            if (text != null) schemas.put(doc, text);
        });
        return schemas;
    }

    private static String resource(String path) {
        try (var in = BundledDocs.class.getClassLoader().getResourceAsStream(path)) {
            return in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /** Every page by name, each with its top headings (level {@code <= 2}): what {@code read_doc} with no {@code doc} lists. */
    public Map<String, List<String>> contents() {
        var contents = new LinkedHashMap<String, List<String>>();
        pages.values().forEach(page -> contents.put(page.doc(), page.sections().stream()
                .filter(s -> s.level() <= 2).map(Section::heading).toList()));
        return contents;
    }

    /** Compact table of contents for AI Help's system prompt: the same text in every process, or its prompt cache is missed. */
    public String toc() {
        return tocText;
    }

    /**
     * The sections holding every word of {@code query}, best first (a parent matching only through
     * its child sections gives way to them). When no section contains every word, or only ones too
     * long for one {@link #read} with the words spread over their children, and the query has two or
     * more non-stopword terms, falls back to IDF-ranked partial matches so a multi-word query does
     * not silently return empty, or whole pages whose start has none of it.
     */
    public List<Hit> search(String query, int limit) {
        if (query == null || query.isBlank()) return List.of();
        var terms = WORDS.matcher(query.toLowerCase(Locale.ROOT)).results().map(m -> m.group()).distinct().toList();
        if (terms.isEmpty()) return List.of();
        int cap = Math.max(1, Math.min(limit, MAX_HITS));

        var andHits = new ArrayList<Hit>();
        var spreadHits = new ArrayList<Hit>();
        for (var page : pages.values()) {
            var matched = new ArrayList<Section>();
            var scores = new ArrayList<Integer>();
            var snippets = new ArrayList<String>();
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
                if (all) {
                    matched.add(section);
                    scores.add(score);
                    snippets.add(snippet(body, lower, terms.getFirst()));
                }
            }
            // Drop a broad parent when a narrower child matched too, unless its own heading and text match without the child's
            for (int i = 0; i < matched.size(); i++) {
                var sec = matched.get(i);
                boolean narrower = hasNarrowerMatch(sec, matched);
                boolean spread = (narrower || sec.length() > MAX_READ_CHARS) && !ownTextHolds(page, sec, terms);
                if (spread && narrower) continue;
                (spread ? spreadHits : andHits)
                        .add(new Hit(page.doc(), name(page, sec), snippets.get(i), scores.get(i)));
            }
        }
        if (!andHits.isEmpty()) return best(andHits, cap);

        // Fallback for multi-word queries where exact AND missed (e.g. "exit code 78" vs "exit 78")
        var filtered = terms.stream().filter(t -> t.length() >= 2 && !FALLBACK_STOP_WORDS.contains(t)).toList();
        var partial = filtered.size() < 2 ? List.<Hit>of() : searchPartial(filtered, cap);
        return partial.isEmpty() ? best(spreadHits, cap) : partial;
    }

    private static List<Hit> best(List<Hit> hits, int cap) {
        hits.sort(Comparator.comparingInt(Hit::score).reversed());
        return hits.subList(0, Math.min(cap, hits.size()));
    }

    private List<Hit> searchPartial(List<String> terms, int cap) {
        record Leaf(Page page, Section section, String body, String lower, String lowerHeading) {}
        var leaves = new ArrayList<Leaf>();
        for (var page : pages.values()) {
            for (var sec : leafSections(page)) {
                var body = page.text().substring(sec.start(), sec.end());
                leaves.add(new Leaf(page, sec, body, body.toLowerCase(Locale.ROOT),
                        sec.heading().toLowerCase(Locale.ROOT)));
            }
        }
        int[] docFreq = new int[terms.size()];
        for (var leaf : leaves) {
            for (int i = 0; i < terms.size(); i++) {
                if (leaf.lower().contains(terms.get(i))) docFreq[i]++;
            }
        }
        int minMatches = Math.max(2, (terms.size() + 1) / 2);
        var hits = new ArrayList<Hit>();
        int total = Math.max(1, leaves.size());
        for (var leaf : leaves) {
            int matchedCount = 0;
            double score = 0;
            String bestTerm = null;
            double bestWeight = -1;
            for (int i = 0; i < terms.size(); i++) {
                var term = terms.get(i);
                int count = occurrences(leaf.lower(), term);
                if (count == 0) continue;
                matchedCount++;
                double idf = Math.log(1.0 + (double) total / (1.0 + docFreq[i]));
                double termScore = idf * (Math.min(count, 5) + (leaf.lowerHeading().contains(term) ? 5 : 0));
                score += termScore;
                if (idf > bestWeight) {
                    bestWeight = idf;
                    bestTerm = term;
                }
            }
            if (matchedCount >= minMatches && bestTerm != null) {
                int scaled = (int) Math.round(score * 100.0 * (1.0 + 0.5 * matchedCount));
                hits.add(new Hit(leaf.page().doc(), name(leaf.page(), leaf.section()),
                        snippet(leaf.body(), leaf.lower(), bestTerm), Math.max(1, scaled)));
            }
        }
        return best(hits, cap);
    }

    private static boolean hasNarrowerMatch(Section parent, List<Section> matched) {
        for (var other : matched) {
            if (other != parent && other.level() > parent.level()
                    && other.start() >= parent.start() && other.end() <= parent.end()) {
                return true;
            }
        }
        return false;
    }

    /** Whether {@code section} holds every term before its first child: in its heading, or the text right under it. */
    private static boolean ownTextHolds(Page page, Section section, List<String> terms) {
        int end = page.sections().stream().mapToInt(Section::start)
                .filter(start -> start > section.start() && start < section.end()).min().orElse(section.end());
        var own = page.text().substring(section.start(), end).toLowerCase(Locale.ROOT);
        return terms.stream().allMatch(own::contains);
    }

    /**
     * {@code doc} from {@code offset}, or only its section under {@code heading} (matched whole,
     * by slug, else by the first heading holding it, case ignored), at most {@link #MAX_READ_CHARS}.
     * Null when there is no such page, no such heading in it, or several: {@link #sameHeading}
     * then names them.
     */
    public Read read(String doc, String heading, int offset) {
        var page = resolvePage(doc);
        if (page == null) return null;
        int start = 0;
        int end = page.text().length();
        String found = null;
        var enclosing = List.<String>of();
        if (heading != null && !heading.isBlank()) {
            var matching = matching(page, heading.strip());
            if (matching.size() != 1) return null;
            var section = matching.getFirst();
            start = section.start();
            end = section.end();
            found = name(page, section);
            enclosing = enclosing(page, section).stream()
                    .map(s -> "#".repeat(s.level()) + " " + s.heading()).toList();
        }
        var from = start + Math.clamp(offset, 0, end - start);
        var to = Math.min(end, from + MAX_READ_CHARS);
        // Never between the halves of a surrogate pair
        if (to < end && Character.isHighSurrogate(page.text().charAt(to - 1))) to--;
        var next = to < end ? Integer.valueOf(to - start) : null;
        return new Read(page.doc(), found, enclosing, page.text().substring(from, to), next);
    }

    private Page resolvePage(String raw) {
        if (raw == null || raw.isBlank()) return null;
        var clean = raw.strip();
        if (clean.startsWith("./")) clean = clean.substring(2);
        var direct = pages.get(clean);
        if (direct != null) return direct;
        for (var entry : pages.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(clean)) return entry.getValue();
        }
        var suffix = "/" + clean.toLowerCase(Locale.ROOT);
        Page unique = null;
        for (var entry : pages.entrySet()) {
            if (entry.getKey().toLowerCase(Locale.ROOT).endsWith(suffix)) {
                if (unique != null) return null;
                unique = entry.getValue();
            }
        }
        return unique;
    }

    /**
     * The names that tell apart the sections of {@code doc} which {@code heading} fits equally
     * well, each to pass to {@link #read}; empty when it names one section or none.
     */
    public List<String> sameHeading(String doc, String heading) {
        var page = resolvePage(doc);
        if (page == null || heading == null || heading.isBlank()) return List.of();
        var matching = matching(page, heading.strip());
        return matching.size() < 2 ? List.of() : matching.stream().map(s -> name(page, s)).toList();
    }

    /** The sections {@code heading} names, also when it is copied from the index with its size; more than one when it is ambiguous. */
    private static List<Section> matching(Page page, String heading) {
        var found = matchingName(page, heading);
        var bare = INDEX_SIZE.matcher(heading).replaceFirst("");
        return found.isEmpty() && !bare.equals(heading) ? matchingName(page, bare) : found;
    }

    /** The sections of a bare heading, or of one after those enclosing it. */
    private static List<Section> matchingName(Page page, String heading) {
        for (var section : page.sections()) {
            if (!section.heading().isEmpty() && name(page, section).equalsIgnoreCase(heading)) return List.of(section);
        }
        var bare = matchingHeading(page, heading);
        int cut = heading.lastIndexOf(PATH_SEPARATOR);
        if (!bare.isEmpty() || cut < 0) return bare;
        var parents = PATH_SEPARATORS.split(heading.substring(0, cut), -1);
        var own = matchingHeading(page, heading.substring(cut + PATH_SEPARATOR.length()).strip());
        return own.stream().filter(s -> isUnder(enclosing(page, s), parents)).toList();
    }

    /** Whether {@code parents} are among {@code enclosing}, in that order. */
    private static boolean isUnder(List<Section> enclosing, String[] parents) {
        int next = 0;
        for (var section : enclosing) {
            if (next < parents.length && slug(section.heading()).equals(slug(bareHeading(parents[next])))) next++;
        }
        return next == parents.length;
    }

    /** Every section under the heading {@code raw} fits best: whole, by slug, else the first holding it. */
    private static List<Section> matchingHeading(Page page, String raw) {
        var wanted = bareHeading(raw);
        var found = withHeading(page, h -> h.equals(wanted));
        var wantedSlug = slug(wanted);
        if (found.isEmpty() && !wantedSlug.isEmpty()) found = withHeading(page, h -> slug(h).equals(wantedSlug));
        if (found.isEmpty()) {
            var holding = withHeading(page, h -> h.contains(wanted));
            if (holding.isEmpty()) return holding;
            var first = lower(holding.getFirst());
            found = holding.stream().filter(s -> lower(s).equals(first)).toList();
        }
        if (found.size() < 2) return found;
        // Written as the page has it, "## Topic" says which level it means; without, the page's title is the least likely
        int level = raw.length() - LEADING_HASHES_ONLY.matcher(raw).replaceFirst("").length();
        var narrowed = found.stream().filter(s -> level > 0 ? s.level() == level : s.level() > 1).toList();
        return narrowed.isEmpty() ? found : narrowed;
    }

    private static List<Section> withHeading(Page page, Predicate<String> fits) {
        return page.sections().stream().filter(s -> !s.heading().isEmpty() && fits.test(lower(s))).toList();
    }

    private static String lower(Section section) {
        return section.heading().toLowerCase(Locale.ROOT);
    }

    /** {@code raw} without its {@code ##} or {@code **}, in lower case. */
    private static String bareHeading(String raw) {
        return stripBold(LEADING_HASHES.matcher(raw.strip()).replaceFirst("").strip()).toLowerCase(Locale.ROOT);
    }

    /**
     * What {@link #read} finds {@code section} by: its heading, after those enclosing it when the
     * page repeats it, as the agents' {@code ### Parameters}, and numbered when it repeats under
     * the same ones. No two sections of a page share a name.
     */
    private static String name(Page page, Section section) {
        var same = withHeading(page, lower(section)::equals);
        if (same.size() < 2) return section.heading();
        if (section.level() == 1) return "# " + section.heading();
        var parents = enclosing(page, section);
        var path = new StringBuilder();
        for (var parent : parents) path.append(parent.heading()).append(PATH_SEPARATOR);
        path.append(section.heading());
        var siblings = same.stream().filter(s -> s.level() > 1 && enclosing(page, s).equals(parents)).toList();
        if (siblings.size() > 1) {
            path.append(" (").append(1 + siblings.stream().filter(s -> s.start() < section.start()).count()).append(')');
        }
        return path.toString();
    }

    /** The Markdown headings around {@code section}, from its {@code ##} down; the page's title for a bold lead-in under it alone. */
    private static List<Section> enclosing(Page page, Section section) {
        var around = page.sections().stream()
                .filter(s -> s.level() >= 1 && s.level() < section.level()
                        && s.start() <= section.start() && section.end() <= s.end())
                .toList();
        var belowTitle = around.stream().filter(s -> s.level() >= 2).toList();
        return belowTitle.isEmpty() && section.level() == BOLD_LEAD_LEVEL ? around : belowTitle;
    }

    private static String stripBold(String s) {
        if (s.startsWith("**") && s.endsWith("**") && s.length() > 4) {
            var inner = s.substring(2, s.length() - 2).strip();
            return inner.endsWith(":") ? inner.substring(0, inner.length() - 1).strip() : inner;
        }
        return s;
    }

    /** A page's headings, each running to the next heading of its level or above; code blocks are skipped. */
    private static List<Section> sections(String text) {
        record Mark(String heading, int level, int start) {}
        var marks = new ArrayList<Mark>();
        boolean fenced = false;
        int pos = 0;
        for (var line : text.split("\n", -1)) {
            if (line.startsWith("```") || line.startsWith("~~~")) fenced = !fenced;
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
            end = Math.min(end, text.length());
            sections.add(new Section(mark.heading(), mark.level(), mark.start(), end));

            // Subdivide giant direct spans (>24 KB before first child heading) on bold lead-ins
            int directEnd = end;
            if (i + 1 < marks.size() && marks.get(i + 1).level() > mark.level()
                    && marks.get(i + 1).start() < end) {
                directEnd = marks.get(i + 1).start();
            }
            if (directEnd - mark.start() > BOLD_LEAD_THRESHOLD_CHARS) {
                sections.addAll(parseBoldLeads(text, mark.start(), directEnd));
            }
        }
        return List.copyOf(sections);
    }

    private static List<Section> parseBoldLeads(String text, int sectionStart, int sectionEnd) {
        record Lead(String title, int offset) {}
        var leads = new ArrayList<Lead>();
        boolean fenced = false;
        int nl = text.indexOf('\n', sectionStart);
        int pos = (nl < 0 || nl >= sectionEnd) ? sectionEnd : nl + 1;
        while (pos < sectionEnd) {
            int nextNl = text.indexOf('\n', pos);
            int lineEnd = (nextNl < 0 || nextNl > sectionEnd) ? sectionEnd : nextNl;
            var line = text.substring(pos, lineEnd);
            if (line.startsWith("```") || line.startsWith("~~~")) {
                fenced = !fenced;
            } else if (!fenced) {
                var m = BOLD_LEAD.matcher(line);
                if (m.find()) {
                    var title = m.group(1).strip();
                    if (title.endsWith(":")) title = title.substring(0, title.length() - 1).strip();
                    leads.add(new Lead(title, pos));
                }
            }
            pos = (nextNl < 0 || nextNl >= sectionEnd) ? sectionEnd : nextNl + 1;
        }
        if (leads.size() < 2) return List.of();
        var sub = new ArrayList<Section>(leads.size());
        for (int i = 0; i < leads.size(); i++) {
            int start = leads.get(i).offset();
            int end = (i + 1 < leads.size()) ? leads.get(i + 1).offset() : sectionEnd;
            sub.add(new Section(leads.get(i).title(), BOLD_LEAD_LEVEL, start, end));
        }
        return sub;
    }

    private static List<Section> leafSections(Page page) {
        var leaves = new ArrayList<Section>();
        var secs = page.sections();
        for (int i = 0; i < secs.size(); i++) {
            var sec = secs.get(i);
            if (sec.level() >= 1 && sec.level() <= 6
                    && i + 1 < secs.size()
                    && secs.get(i + 1).level() > sec.level()
                    && secs.get(i + 1).start() < sec.end()) {
                int childStart = secs.get(i + 1).start();
                if (childStart > sec.start()) {
                    leaves.add(new Section(sec.heading(), sec.level(), sec.start(), childStart));
                }
                continue;
            }
            leaves.add(sec);
        }
        return leaves;
    }

    private static String buildToc(Map<String, Page> pages) {
        var sb = new StringBuilder(36 * 1024);
        sb.append("# Documentation Index\n\n");
        var extras = new ArrayList<String>();
        for (var page : pages.values()) {
            var doc = page.doc();
            if (doc.startsWith("tools/") || doc.startsWith("images/") || doc.startsWith("schema/")) {
                extras.add(doc);
                continue;
            }
            boolean includeLevel4 = "README.md".equals(doc);
            sb.append("FILE: ").append(doc).append(" (").append(kb(page.text().length())).append(")\n");
            for (var sec : page.sections()) {
                if (sec.level() == 0 || sec.level() == 1) continue;
                if (sec.level() == 4 && !includeLevel4) continue;
                if (sec.level() == 5 || sec.level() == 6) continue;
                if (sec.level() == BOLD_LEAD_LEVEL) {
                    sb.append("      **").append(sec.heading()).append("**\n");
                } else {
                    sb.append("  ".repeat(sec.level() - 1))
                            .append("#".repeat(sec.level())).append(' ').append(sec.heading());
                    if ((sec.level() == 2 || sec.level() == 3) && sec.length() >= 4096) {
                        sb.append(" (").append(kb(sec.length())).append(")");
                    }
                    sb.append('\n');
                }
            }
        }
        if (!extras.isEmpty()) {
            Collections.sort(extras);
            sb.append("\n# Schemas and built-in tool/template YAML files (readable with read_doc)\n");
            sb.append(String.join(", ", extras)).append('\n');
        }
        return sb.toString();
    }

    private static String kb(int chars) {
        return chars < 1024 ? chars + " B" : ((chars + 512) / 1024) + " KB";
    }

    private static String slug(String heading) {
        var lower = heading.toLowerCase(Locale.ROOT);
        var kept = NON_SLUG.matcher(lower).replaceAll("");
        var dashed = SPACES.matcher(kept).replaceAll("-");
        return TRAILING_HYPHENS.matcher(dashed).replaceAll("");
    }

    private static int occurrences(String text, String term) {
        int count = 0;
        for (int i = text.indexOf(term); i >= 0; i = text.indexOf(term, i + term.length())) count++;
        return count;
    }

    private static String snippet(String body, String lower, String term) {
        var at = lower.indexOf(term);
        if (at < 0) at = 0;
        var lineStart = body.lastIndexOf('\n', at) + 1;
        var lineEnd = body.indexOf('\n', at);
        if (lineEnd < 0) lineEnd = body.length();
        var line = body.substring(lineStart, lineEnd).strip();
        if (line.length() <= SNIPPET_CHARS) return line;
        var rel = Math.max(0, at - lineStart - SNIPPET_CHARS / 2);
        var start = Math.min(rel, line.length() - SNIPPET_CHARS);
        var cut = line.substring(start, Math.min(line.length(), start + SNIPPET_CHARS));
        return "..." + cut + "...";
    }
}
