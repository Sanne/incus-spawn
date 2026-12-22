package dev.incusspawn.mcp;

import dev.incusspawn.ai.BundledDocs;

import java.util.List;
import java.util.Map;

/**
 * The documentation a workshop agent may read (#3338): delegates to {@link BundledDocs} so the
 * workshop MCP server and AI Help share one parser over {@code help/documentation.txt.gz} and the
 * editor schemas.
 */
final class WorkshopDocs {

    /** The most text one {@code read_doc} call returns; a longer page or section is read on from {@code next_offset}. */
    static final int MAX_READ_CHARS = BundledDocs.MAX_READ_CHARS;
    /** The most hits one {@code search_docs} call returns. */
    static final int MAX_HITS = BundledDocs.MAX_HITS;
    /** The schemas, under the names an agent reads them by, each from its resource. */
    static final Map<String, String> SCHEMAS = BundledDocs.SCHEMAS;

    /** A match: where, and the line it was found on. */
    record Hit(String doc, String heading, String snippet, int score) {}

    /** A piece of a page as read, and where the next piece starts when it was cut. */
    record Read(String doc, String heading, String text, Integer nextOffset) {}

    private final BundledDocs docs;

    WorkshopDocs(String bundle, Map<String, String> schemas) {
        this(new BundledDocs(bundle, schemas));
    }

    private WorkshopDocs(BundledDocs docs) {
        this.docs = docs;
    }

    /** The documentation this isx ships, read once. */
    static WorkshopDocs bundled() {
        return new WorkshopDocs(BundledDocs.forWorkshop());
    }

    /** Every page by name, each with its top headings: what {@code read_doc} with no {@code doc} lists. */
    Map<String, List<String>> contents() {
        return docs.contents();
    }

    /** The sections holding every word of {@code query}, else those holding most of them, best first. */
    List<Hit> search(String query, int limit) {
        return docs.search(query, limit).stream()
                .map(h -> new Hit(h.doc(), h.heading(), h.snippet(), h.score()))
                .toList();
    }

    /** {@code doc} from {@code offset}, or only its section under {@code heading}, at most {@link #MAX_READ_CHARS}. */
    Read read(String doc, String heading, int offset) {
        var read = docs.read(doc, heading, offset);
        return read == null ? null : new Read(read.doc(), read.heading(), read.text(), read.nextOffset());
    }

    /** The names that tell apart the sections {@code heading} fits equally well, when {@link #read} finds several. */
    List<String> sameHeading(String doc, String heading) {
        return docs.sameHeading(doc, heading);
    }
}
