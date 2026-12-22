package dev.incusspawn.ai;

import dev.incusspawn.config.Jjq;
import dev.incusspawn.config.SpawnConfig;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Multi-turn tool-calling loop for AI Help over {@link BundledDocs}: gives the model
 * {@code search_docs} and {@code read_doc} seeded with the compact documentation index
 * instead of stuffing the full bundle into every request.
 */
public final class AiHelpToolLoop {

    /** Maximum number of tool-calling rounds before forcing a final answer with tools disabled. */
    public static final int MAX_TOOL_ROUNDS = 3;
    /** The most requests one question takes, each holding all of it: the tool rounds, then the final answer. */
    public static final int MAX_REQUESTS = MAX_TOOL_ROUNDS + 1;
    /** Cap on total tool output characters returned across all rounds of one question. */
    static final int MAX_TOTAL_TOOL_CHARS = 160 * 1024;
    /** With less than this left of {@link #MAX_TOTAL_TOOL_CHARS}, no tool runs and none is offered. */
    private static final int MIN_TOOL_CHARS = 256;
    /**
     * How much of a turn's text is held back while the turn may still call a tool, which makes the
     * text a preamble and no part of the answer. Longer text is taken for the answer and streams.
     */
    static final int HELD_CHARS = 600;
    /** Default hit limit for {@code search_docs} when the model omits {@code limit}. */
    static final int DEFAULT_SEARCH_LIMIT = 8;

    static final String TOOL_INSTRUCTIONS = """
            The full documentation is NOT pasted below. Instead, you have the Documentation Index \
            below plus two read-only tools — `search_docs` and `read_doc` — covering every bundled \
            page (README.md, docs/*.md, docs/guides/*.md, DESIGN.md, design/*.md), the editor \
            schemas (schema/template.json, schema/tool.json), and the built-in tool and template \
            YAMLs (tools/*.yaml, images/*.yaml).

            How to use your tools:
            - Call tools directly without conversational filler ("Let me check..."). Write your \
            final answer only once you have read what you need.
            - You may call multiple tools in parallel in one turn (for example, `read_doc` on \
            obvious sections from the index alongside `search_docs` for specific flags, exit codes, \
            HTTP status codes, or config keys). Aim to gather what you need in 1 to 2 parallel \
            tool rounds and answer as soon as you have verified the facts.
            - For large `design/*.md` sections that list indented `**Bold subtopics**` in the \
            index, pass that subtopic heading to `read_doc` rather than reading the whole giant \
            parent section.
            - Where a page repeats a heading, such as the `### Parameters` of each agent in \
            docs/AGENTS.md, pass it to `read_doc` after its parent: `Gemini CLI > Parameters`.
            - Before stating that a command, flag, config field, or behaviour is NOT documented or \
            does NOT exist, run at least one `search_docs` query for its keywords and closest \
            alternatives so you do not miss something on another page (such as README.md, \
            docs/CLI.md, docs/FAQ.md, or design/*.md).
            - Cite verbatim Markdown headings from the sections you read via `read_doc` in \
            `Sources:`. `read_doc` shows the headings enclosing a section before its text: for a \
            bold subtopic, cite the last of them. Never cite `schema/*`, `tools/*`, or `images/*` \
            files in `Sources:`.

            """;

    /** The two read-only documentation tools offered to the model. */
    public static final List<AiHelpClient.ToolSpec> TOOLS = List.of(
            new AiHelpClient.ToolSpec(
                    "search_docs",
                    "Search bundled isx documentation, editor schemas, and built-in tool/template YAMLs. "
                            + "Returns matching sections (doc, heading, snippet) best first; read one with read_doc.",
                    JqObject.builder(3)
                            .put("type", "object")
                            .put("properties", JqObject.builder(2)
                                    .put("query", JqObject.builder(2)
                                            .put("type", "string")
                                            .put("description", "Keywords, flags, error codes, or phrases to search for")
                                            .build())
                                    .put("limit", JqObject.builder(2)
                                            .put("type", "integer")
                                            .put("description", "Maximum hits to return (default 8, max " + BundledDocs.MAX_HITS + ")")
                                            .build())
                                    .build())
                            .put("required", JqArray.arrayBuilder().add("query").build())
                            .build()),
            new AiHelpClient.ToolSpec(
                    "read_doc",
                    "Read a bundled documentation page, schema, or built-in YAML by doc path and optional heading. "
                            + "Returns up to 16 KB of text and next_offset if the section continues.",
                    JqObject.builder(3)
                            .put("type", "object")
                            .put("properties", JqObject.builder(3)
                                    .put("doc", JqObject.builder(2)
                                            .put("type", "string")
                                            .put("description", "Page path from the index or search_docs, e.g. 'docs/CLI.md', 'design/proxy.md', 'tools/claude.yaml'")
                                            .build())
                                    .put("heading", JqObject.builder(2)
                                            .put("type", "string")
                                            .put("description", "Optional section heading or bold subtopic within doc, "
                                                    + "after its parent when the page repeats it: 'Gemini CLI > Parameters'")
                                            .build())
                                    .put("offset", JqObject.builder(2)
                                            .put("type", "integer")
                                            .put("description", "Optional character offset from a previous next_offset")
                                            .build())
                                    .build())
                            .put("required", JqArray.arrayBuilder().add("doc").build())
                            .build())
    );

    /** Sends one turn of a multi-turn conversation. Overridden in unit tests. */
    @FunctionalInterface
    public interface TurnSender {
        AiHelpClient.Turn send(List<AiHelpClient.Message> history, List<String> systemBlocks,
                               List<AiHelpClient.ToolSpec> tools, boolean allowToolCalls,
                               AiHelpClient.Target target, AiHelpClient.Effort effort,
                               Consumer<String> onChunk) throws IOException;
    }

    /** Diagnostics for benchmarking and debugging the tool-calling loop. */
    public record Trace(int rounds, List<String> toolCalls, int toolOutputChars,
                        long ttftMs, long totalMs) {}

    /** Final streamed result (with summed usage across all turns) plus execution trace. */
    public record Result(AiHelpClient.StreamEnd end, Trace trace) {}

    private static volatile String cachedIndexBlock;

    private AiHelpToolLoop() {}

    /** Fixed first block shared by {@code isx ask}, the TUI, and {@code isx doctor --explain}. */
    static String indexBlock() {
        var cached = cachedIndexBlock;
        if (cached != null) return cached;
        cached = HelpContext.wrapDocumentation(TOOL_INSTRUCTIONS + BundledDocs.forHelp().toc());
        cachedIndexBlock = cached;
        return cached;
    }

    /**
     * Cacheable system blocks for the tool loop: the fixed documentation index first, then the
     * user's definitions when {@code includeTemplates} is set. Byte-identical across {@code isx ask},
     * the TUI, and {@code isx doctor --explain} so all three reuse the same prompt cache.
     */
    public static List<String> systemBlocks(boolean includeTemplates) {
        return includeTemplates ? systemBlocks(HelpContext.definitions()) : List.of(indexBlock());
    }

    /** Cacheable system blocks with a pre-built {@link HelpContext#definitions()} attachment. */
    public static List<String> systemBlocks(String definitions) {
        return definitions != null && !definitions.isEmpty()
                ? List.of(indexBlock(), definitions) : List.of(indexBlock());
    }

    /** Cacheable system blocks for an explicit {@link BundledDocs} instance (used by tests). */
    static List<String> systemBlocks(BundledDocs docs, List<String> extraBlocks) {
        var blocks = new ArrayList<String>();
        blocks.add(HelpContext.wrapDocumentation(TOOL_INSTRUCTIONS + docs.toc()));
        if (extraBlocks != null) {
            for (var extra : extraBlocks) {
                if (extra != null && !extra.isEmpty()) blocks.add(extra);
            }
        }
        return List.copyOf(blocks);
    }

    /** Runs the multi-turn tool loop and returns the final answer with summed usage. */
    public static AiHelpClient.AiResponse ask(String question, List<String> systemBlocks, SpawnConfig config,
                                              AiHelpClient.Target target) throws IOException {
        return ask(BundledDocs.forHelp(), question, systemBlocks, target, sender(config));
    }

    /** As above, with an explicit {@link TurnSender}: the answer is what {@link #askStreaming} streams, for the TUI too. */
    static AiHelpClient.AiResponse ask(BundledDocs docs, String question, List<String> systemBlocks,
                                       AiHelpClient.Target target, TurnSender sender) throws IOException {
        var answer = new StringBuilder();
        var end = askStreaming(docs, question, systemBlocks, target, AiHelpClient.Effort.MEDIUM, sender, answer::append).end();
        return new AiHelpClient.AiResponse(answer.toString(), end.usage(), end.note());
    }

    /** Sends the turns of one question. */
    private static TurnSender sender(SpawnConfig config) {
        var gcloud = new AiHelpClient.GcloudToken();
        return (history, blocks, tools, allowTools, target, effort, chunks) ->
                AiHelpClient.sendTurn(history, blocks, tools, allowTools, config, target, gcloud, effort, chunks);
    }

    /** Runs the multi-turn tool loop at default effort ({@link AiHelpClient.Effort#MEDIUM}). */
    public static Result askStreaming(String question, List<String> systemBlocks, SpawnConfig config,
                                      AiHelpClient.Target target, Consumer<String> onChunk) throws IOException {
        return askStreaming(question, systemBlocks, config, target, AiHelpClient.Effort.MEDIUM, onChunk);
    }

    /** Runs the multi-turn tool loop against {@link BundledDocs#forHelp()} and {@link AiHelpClient#sendTurn}. */
    public static Result askStreaming(String question, List<String> systemBlocks, SpawnConfig config,
                                      AiHelpClient.Target target, AiHelpClient.Effort effort,
                                      Consumer<String> onChunk) throws IOException {
        return askStreaming(BundledDocs.forHelp(), question, systemBlocks, target, effort, sender(config), onChunk);
    }

    /** Testable multi-turn tool loop with explicit {@link BundledDocs} and {@link TurnSender}. */
    public static Result askStreaming(BundledDocs docs, String question, List<String> systemBlocks,
                                      AiHelpClient.Target target, AiHelpClient.Effort effort,
                                      TurnSender sender, Consumer<String> onChunk) throws IOException {
        long startNanos = System.nanoTime();
        var blocks = List.copyOf(systemBlocks);
        var history = new ArrayList<AiHelpClient.Message>();
        history.add(new AiHelpClient.Message.UserText(question));

        var totalUsage = AiHelpClient.Usage.NONE;
        var executedTools = new ArrayList<String>();
        int toolChars = 0;
        int rounds = 0;
        long[] firstAnswerChunkNanos = {-1L};
        String finalNote = null;

        for (int round = 0; round <= MAX_TOOL_ROUNDS; round++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IOException("Request interrupted");
            }
            rounds++;
            boolean allowTools = round < MAX_TOOL_ROUNDS && MAX_TOTAL_TOOL_CHARS - toolChars > MIN_TOOL_CHARS;

            // Keep TOOLS in every turn (even when allowTools is false, disabled via tool_choice=none):
            // Anthropic rejects tool_use/tool_result in messages without tools, and keeping tools keeps the cached tools and system blocks.
            var turnText = new TurnText(allowTools ? HELD_CHARS : 0, chunk -> {
                if (firstAnswerChunkNanos[0] < 0) firstAnswerChunkNanos[0] = System.nanoTime();
                onChunk.accept(chunk);
            });
            var turn = sender.send(List.copyOf(history), blocks, TOOLS, allowTools, target, effort, turnText);
            totalUsage = totalUsage.plus(turn.usage());
            finalNote = turn.note();

            // A refusal ends the question, whatever the turn called. A turn cut off at its length limit goes on:
            // its last call may have lost its arguments, which the tool answers, and a later turn can still answer in full.
            boolean refused = AiHelpClient.REFUSAL_NOTE.equals(turn.note());
            if (!allowTools || refused || turn.toolCalls().isEmpty()) {
                turnText.release();
                break;
            }

            // Held text was a preamble and is dropped; one too long to hold is out, so set the answer apart from it
            if (turnText.released()) {
                onChunk.accept("\n\n");
                firstAnswerChunkNanos[0] = -1L;
            }

            history.add(new AiHelpClient.Message.AssistantTurn(turn.text(), turn.toolCalls(), turn.contentBlocks()));
            var results = new ArrayList<AiHelpClient.ToolResult>(turn.toolCalls().size());
            for (var call : turn.toolCalls()) {
                int remaining = Math.max(0, MAX_TOTAL_TOOL_CHARS - toolChars);
                var outcome = executeTool(docs, call, remaining);
                executedTools.add(outcome.label());
                toolChars += outcome.content().length();
                results.add(new AiHelpClient.ToolResult(call.id(), call.name(), outcome.content()));
            }
            history.add(new AiHelpClient.Message.ToolResults(List.copyOf(results)));
        }

        long endNanos = System.nanoTime();
        long totalMs = (endNanos - startNanos) / 1_000_000L;
        long ttftMs = firstAnswerChunkNanos[0] < 0 ? totalMs : (firstAnswerChunkNanos[0] - startNanos) / 1_000_000L;
        var end = new AiHelpClient.StreamEnd(totalUsage, finalNote);
        var trace = new Trace(rounds, List.copyOf(executedTools), toolChars, ttftMs, totalMs);
        return new Result(end, trace);
    }

    /** One turn's text: held up to {@code hold} characters, then passed on as it comes. */
    private static final class TurnText implements Consumer<String> {
        private final int hold;
        private final Consumer<String> answer;
        private final StringBuilder held = new StringBuilder();
        private boolean released;

        TurnText(int hold, Consumer<String> answer) {
            this.hold = hold;
            this.answer = answer;
        }

        @Override
        public void accept(String chunk) {
            if (chunk.isEmpty()) return;
            held.append(chunk);
            if (released || held.length() > hold) release();
        }

        /** Passes on what is held: it is the answer's. */
        void release() {
            if (held.isEmpty()) return;
            released = true;
            var text = held.toString();
            held.setLength(0);
            answer.accept(text);
        }

        boolean released() {
            return released;
        }
    }

    record ToolOutcome(String label, String content) {}

    static ToolOutcome executeTool(BundledDocs docs, AiHelpClient.ToolCall call, int remainingChars) {
        if (remainingChars <= MIN_TOOL_CHARS) {
            return new ToolOutcome(call.name() + " (budget reached)",
                    "Tool output budget reached. Answer now using the sections already read.");
        }
        return switch (call.name()) {
            case "search_docs" -> runSearch(docs, call, remainingChars);
            case "read_doc" -> runRead(docs, call, remainingChars);
            default -> new ToolOutcome(call.name() + " (unknown)",
                    "Unknown tool '" + call.name() + "'. Available tools: search_docs, read_doc.");
        };
    }

    private static ToolOutcome runSearch(BundledDocs docs, AiHelpClient.ToolCall call, int remainingChars) {
        var query = call.arguments().pathText("query", "").strip();
        int limit = Math.clamp(Jjq.longOr(call.arguments().getField("limit"), DEFAULT_SEARCH_LIMIT), 1, BundledDocs.MAX_HITS);
        if (query.isEmpty()) {
            return new ToolOutcome("search_docs(\"\")", "Error: 'query' must be non-empty.");
        }
        var hits = docs.search(query, limit);
        var label = "search_docs(" + query + ") -> " + hits.size();
        if (hits.isEmpty()) {
            return new ToolOutcome(label, "No matching sections found for '" + query
                    + "'. Try fewer or simpler keywords, or check the Documentation Index.");
        }
        var sb = new StringBuilder();
        sb.append("Matches for '").append(query).append("':\n");
        for (var hit : hits) {
            sb.append("- ").append(hit.doc());
            if (!hit.heading().isEmpty()) sb.append(" :: ").append(hit.heading());
            sb.append("\n  ").append(hit.snippet()).append('\n');
            if (sb.length() >= remainingChars) break;
        }
        return new ToolOutcome(label, trimTo(sb.toString(), remainingChars));
    }

    private static ToolOutcome runRead(BundledDocs docs, AiHelpClient.ToolCall call, int remainingChars) {
        var doc = call.arguments().pathText("doc", "").strip();
        var heading = call.arguments().pathText("heading", null);
        int offset = Math.clamp(Jjq.longOr(call.arguments().getField("offset"), 0), 0, Integer.MAX_VALUE);
        if (doc.isEmpty()) {
            return new ToolOutcome("read_doc(\"\")",
                    "Error: 'doc' is required. Use a path from the Documentation Index or search_docs.");
        }
        var label = "read_doc(" + doc
                + (heading != null && !heading.isBlank() ? " :: " + heading.strip() : "")
                + (offset > 0 ? " @" + offset : "") + ")";
        var read = docs.read(doc, heading, offset);
        if (read == null) {
            var same = docs.sameHeading(doc, heading);
            if (!same.isEmpty()) {
                return new ToolOutcome(label + " -> ambiguous", "Several sections of '" + doc
                        + "' have that heading. Call read_doc again with one of these as heading:\n- "
                        + String.join("\n- ", same) + "\n");
            }
            return new ToolOutcome(label + " -> not found",
                    "Not found: doc='" + doc + "'"
                            + (heading != null && !heading.isBlank() ? ", heading='" + heading + "'" : "")
                            + ". Check the Documentation Index or call search_docs.");
        }
        var sb = new StringBuilder();
        sb.append("--- ").append(read.doc()).append(" ---\n");
        for (var enclosing : read.enclosingHeadings()) sb.append(enclosing).append("\n\n");
        sb.append(read.text());
        if (!read.text().endsWith("\n")) sb.append('\n');
        if (read.nextOffset() != null) {
            sb.append("\n[Truncated at ").append(read.text().length())
                    .append(" chars; call read_doc with offset=").append(read.nextOffset())
                    .append(" to read more.]\n");
        }
        return new ToolOutcome(label, trimTo(sb.toString(), remainingChars));
    }

    private static String trimTo(String s, int maxChars) {
        if (s.length() <= maxChars) return s;
        return s.substring(0, Math.max(0, maxChars - 32)) + "\n[Truncated by tool budget.]\n";
    }
}
