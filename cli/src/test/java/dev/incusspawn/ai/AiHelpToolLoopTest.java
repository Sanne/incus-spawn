package dev.incusspawn.ai;

import dev.incusspawn.config.Jjq;
import io.hyperfoil.tools.jjq.value.JqObject;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AiHelpToolLoopTest {

    private static final String BUNDLE = """
            --- README.md ---
            # isx

            #### JBang
            Install `isx-proxy` with `jbang app install isx-proxy@Sanne/incus-spawn`.

            --- docs/CLI.md ---
            # CLI

            ## `isx proxy start`
            Exits with code 78 when `isx-proxy` is missing.
            """;

    private static final AiHelpClient.Target CLAUDE =
            new AiHelpClient.Target(AiHelpClient.Provider.ANTHROPIC, "work", AiHelpClient.ANTHROPIC_MODEL);

    @Test
    void executesMultiTurnToolCallsAndSumsUsage() throws Exception {
        var docs = new BundledDocs(BUNDLE, Map.of());
        var target = new AiHelpClient.Target(AiHelpClient.Provider.OPENAI, "work", AiHelpClient.OPENAI_MODEL);
        var seenHistories = new ArrayList<List<AiHelpClient.Message>>();

        AiHelpToolLoop.TurnSender sender = (history, blocks, tools, allowTools, t, eff, chunks) -> {
            seenHistories.add(history);
            if (seenHistories.size() == 1) {
                assertTrue(allowTools);
                assertFalse(tools.isEmpty());
                var searchArgs = JqObject.builder(1).put("query", "jbang isx-proxy").build();
                var readArgs = JqObject.builder(2).put("doc", "docs/CLI.md").put("heading", "`isx proxy start`").build();
                return new AiHelpClient.Turn("",
                        List.of(
                                new AiHelpClient.ToolCall("c1", "search_docs", searchArgs),
                                new AiHelpClient.ToolCall("c2", "read_doc", readArgs)),
                        new AiHelpClient.Usage(1000, 8000, 0, 60), null);
            }
            // Turn 2: verify both tool results are in history, then stream final answer
            var toolResults = (AiHelpClient.Message.ToolResults) history.getLast();
            assertEquals(2, toolResults.results().size());
            assertTrue(toolResults.results().get(0).content().contains("README.md"));
            assertTrue(toolResults.results().get(1).content().contains("code 78"));
            chunks.accept("Exit code 78 means `isx-proxy` is missing.");
            return new AiHelpClient.Turn("Exit code 78 means `isx-proxy` is missing.",
                    List.of(), new AiHelpClient.Usage(500, 9000, 0, 40), null);
        };

        var answer = new StringBuilder();
        var result = AiHelpToolLoop.askStreaming(docs, "Why does isx proxy start exit 78?",
                AiHelpToolLoop.systemBlocks(docs, List.of()), target, AiHelpClient.Effort.MEDIUM,
                sender, answer::append);

        assertEquals(2, result.trace().rounds());
        assertEquals(2, result.trace().toolCalls().size());
        assertEquals("Exit code 78 means `isx-proxy` is missing.", answer.toString());
        assertEquals(new AiHelpClient.Usage(1500, 17000, 0, 100), result.end().usage());
        assertNull(result.end().note());
    }

    @Test
    void forcesFinalAnswerWithoutToolsAfterMaxRounds() throws Exception {
        var docs = new BundledDocs(BUNDLE, Map.of());
        var target = new AiHelpClient.Target(AiHelpClient.Provider.ANTHROPIC, "work", AiHelpClient.ANTHROPIC_MODEL);
        var allowFlags = new ArrayList<Boolean>();

        AiHelpToolLoop.TurnSender sender = (history, blocks, tools, allowTools, t, eff, chunks) -> {
            assertEquals(2, tools.size(), "tools definitions must stay attached on every turn");
            allowFlags.add(allowTools);
            if (allowTools) {
                return new AiHelpClient.Turn("",
                        List.of(new AiHelpClient.ToolCall("c" + allowFlags.size(), "search_docs",
                                JqObject.builder(1).put("query", "proxy").build())),
                        new AiHelpClient.Usage(100, 0, 0, 20), null);
            }
            chunks.accept("Final answer after max rounds.");
            return new AiHelpClient.Turn("Final answer after max rounds.",
                    List.of(), new AiHelpClient.Usage(200, 0, 0, 30), null);
        };

        var answer = new StringBuilder();
        var result = AiHelpToolLoop.askStreaming(docs, "q", AiHelpToolLoop.systemBlocks(docs, List.of()),
                target, AiHelpClient.Effort.MEDIUM, sender, answer::append);

        assertEquals(AiHelpToolLoop.MAX_TOOL_ROUNDS + 1, result.trace().rounds());
        assertFalse(allowFlags.getLast(), "final turn after MAX_TOOL_ROUNDS must disable tool calls");
        assertEquals("Final answer after max rounds.", answer.toString());
    }

    @Test
    void encodesMultiTurnToolHistoryForAnthropicOpenAiAndGemini() {
        var callArgs = JqObject.builder(1).put("query", "exit 78").build();
        var call = JqObject.builder(4).put("type", "tool_use").put("id", "call_1")
                .put("name", "search_docs").put("input", callArgs).build();
        var thinking = JqObject.builder(3)
                .put("type", "thinking")
                .put("thinking", "Let me search first.")
                .put("signature", "sig-claude-1")
                .build();
        var history = List.<AiHelpClient.Message>of(
                new AiHelpClient.Message.UserText("Why 78?"),
                new AiHelpClient.Message.AssistantTurn("", List.of(
                        new AiHelpClient.ToolCall("call_1", "search_docs", callArgs, "sig-abc")),
                        List.of(thinking, call)),
                new AiHelpClient.Message.ToolResults(List.of(
                        new AiHelpClient.ToolResult("call_1", "search_docs", "docs/CLI.md :: isx proxy start")))
        );

        // Anthropic / Vertex (with thinking block preserved and tool_choice=none keeping tools on forced final turn)
        var claude = AiHelpClient.messagesBody("model", AiHelpClient.ANTHROPIC_MODEL, history,
                List.of("sys"), AiHelpToolLoop.TOOLS, false, AiHelpClient.Effort.MEDIUM);
        assertEquals(2, claude.getField("tools").size());
        assertEquals("none", claude.getField("tool_choice").pathText("type", ""));
        var claudeAssistantContent = claude.getField("messages").getElement(1).getField("content");
        assertEquals("thinking", claudeAssistantContent.getElement(0).pathText("type", ""));
        assertEquals("sig-claude-1", claudeAssistantContent.getElement(0).pathText("signature", ""));
        assertEquals("tool_use", claudeAssistantContent.getElement(1).pathText("type", ""));
        assertEquals("tool_result", claude.getField("messages").getElement(2).getField("content").getElement(0).pathText("type", ""));
        assertFalse(claude.getField("messages").toJsonString().contains("cache_control"),
                "no round follows the final turn to read what it would cache");
        var claudeRound = AiHelpClient.messagesBody("model", AiHelpClient.ANTHROPIC_MODEL, history,
                List.of("sys"), AiHelpToolLoop.TOOLS, true, AiHelpClient.Effort.MEDIUM);
        assertEquals("ephemeral", claudeRound.getField("messages").getElement(2).getField("content").getElement(0)
                .getField("cache_control").pathText("type", ""));

        // OpenAI Responses API (supports reasoning + tools together, and tool_choice="none" on final turn)
        var openai = AiHelpClient.openAiResponsesBody(history, "sys", AiHelpToolLoop.TOOLS,
                false, AiHelpClient.OPENAI_MODEL, AiHelpClient.Effort.HIGH);
        assertEquals("high", openai.getField("reasoning").pathText("effort", ""));
        assertEquals("false", openai.getField("store").toJsonString());
        assertEquals(2, openai.getField("tools").size());
        assertEquals("none", openai.pathText("tool_choice", ""));
        assertEquals("function_call", openai.getField("input").getElement(1).pathText("type", ""));
        assertEquals("call_1", openai.getField("input").getElement(1).pathText("call_id", ""));
        assertEquals("function_call_output", openai.getField("input").getElement(2).pathText("type", ""));
        assertEquals("call_1", openai.getField("input").getElement(2).pathText("call_id", ""));

        // Gemini (thoughtSignature + optional call id + functionCallingConfig.mode=NONE on final turn)
        var gemini = AiHelpClient.geminiBody(history, List.of("sys"), AiHelpToolLoop.TOOLS, false, AiHelpClient.Effort.HIGH);
        assertEquals(2, gemini.getField("tools").getElement(0).getField("functionDeclarations").size());
        assertEquals("NONE", gemini.getField("toolConfig").getField("functionCallingConfig").pathText("mode", ""));
        var modelPart = gemini.getField("contents").getElement(1).getField("parts").getElement(0);
        assertEquals("search_docs", modelPart.getField("functionCall").pathText("name", ""));
        assertEquals("call_1", modelPart.getField("functionCall").pathText("id", ""));
        assertEquals("sig-abc", modelPart.pathText("thoughtSignature", ""));
        var respPart = gemini.getField("contents").getElement(2).getField("parts").getElement(0);
        assertEquals("search_docs", respPart.getField("functionResponse").pathText("name", ""));
        assertEquals("call_1", respPart.getField("functionResponse").pathText("id", ""));
    }

    @Test
    void parsesToolCallsFromAllThreeProviderStreams() throws Exception {
        // Anthropic thinking + tool_use SSE stream
        var claudeTurn = AiHelpClient.processTurn(sse("""
                {"type":"message_start","message":{"usage":{"input_tokens":50,"output_tokens":1}}}
                {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}
                {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"Check README"}}
                {"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"sig-123"}}
                {"type":"content_block_stop","index":0}
                {"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_1","name":"read_doc","input":{}}}
                {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\\"doc\\":\\"README.md\\"}"}}
                {"type":"content_block_stop","index":1}
                {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":20}}
                {"type":"message_stop"}
                """), s -> {});
        assertEquals(2, claudeTurn.contentBlocks().size());
        assertEquals("Check README", claudeTurn.contentBlocks().getFirst().pathText("thinking", ""));
        assertEquals("sig-123", claudeTurn.contentBlocks().getFirst().pathText("signature", ""));
        assertEquals(1, claudeTurn.toolCalls().size());
        assertEquals("toolu_1", claudeTurn.toolCalls().getFirst().id());
        assertEquals("read_doc", claudeTurn.toolCalls().getFirst().name());
        assertEquals("README.md", claudeTurn.toolCalls().getFirst().arguments().pathText("doc", ""));
        assertNull(claudeTurn.note());

        // OpenAI Responses API tool call SSE stream + refusal stream
        var openaiTurn = AiHelpClient.processOpenAiResponsesTurn(sse("""
                {"type":"response.output_item.done","item":{"type":"function_call","call_id":"call_9","name":"search_docs","arguments":"{\\"query\\":\\"78\\"}"}}
                {"type":"response.completed","response":{"usage":{"input_tokens":100,"input_tokens_details":{"cached_tokens":20},"output_tokens":15}}}
                """), s -> {});
        assertEquals(1, openaiTurn.toolCalls().size());
        assertEquals("call_9", openaiTurn.toolCalls().getFirst().id());
        assertEquals("search_docs", openaiTurn.toolCalls().getFirst().name());
        assertEquals("78", openaiTurn.toolCalls().getFirst().arguments().pathText("query", ""));
        assertEquals(100, openaiTurn.usage().totalInputTokens());
        assertEquals(20, openaiTurn.usage().cacheReadTokens());
        var openaiRefusal = AiHelpClient.processOpenAiResponsesTurn(sse("""
                {"type":"response.refusal.done","refusal":"Cannot help"}
                {"type":"response.completed","response":{"usage":{"input_tokens":10,"output_tokens":5}}}
                """), s -> {});
        assertEquals(AiHelpClient.REFUSAL_NOTE, openaiRefusal.note());

        // Gemini functionCall + thoughtSignature SSE stream
        var geminiTurn = AiHelpClient.processGeminiTurn(sse("""
                {"candidates":[{"content":{"role":"model","parts":[{"text":"thinking","thought":true},{"functionCall":{"id":"g1","name":"read_doc","args":{"doc":"docs/FAQ.md"}},"thoughtSignature":"sig-xyz"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":200,"candidatesTokenCount":10}}
                """), s -> {});
        assertEquals(1, geminiTurn.toolCalls().size());
        assertEquals("g1", geminiTurn.toolCalls().getFirst().id());
        assertEquals("read_doc", geminiTurn.toolCalls().getFirst().name());
        assertEquals("docs/FAQ.md", geminiTurn.toolCalls().getFirst().arguments().pathText("doc", ""));
        assertEquals("sig-xyz", geminiTurn.toolCalls().getFirst().thoughtSignature());
    }

    @Test
    void replaysAClaudeTurnInTheOrderItStreamedWithoutBlankText() throws Exception {
        var turn = AiHelpClient.processTurn(sse("""
                {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}
                {"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"s1"}}
                {"type":"content_block_stop","index":0}
                {"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}
                {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"Looking."}}
                {"type":"content_block_stop","index":1}
                {"type":"content_block_start","index":2,"content_block":{"type":"redacted_thinking","data":"d2"}}
                {"type":"content_block_stop","index":2}
                {"type":"content_block_start","index":3,"content_block":{"type":"text","text":""}}
                {"type":"content_block_delta","index":3,"delta":{"type":"text_delta","text":"\\n\\n"}}
                {"type":"content_block_stop","index":3}
                {"type":"content_block_start","index":4,"content_block":{"type":"tool_use","id":"t4","name":"read_doc","input":{}}}
                {"type":"content_block_delta","index":4,"delta":{"type":"input_json_delta","partial_json":"{\\"doc\\":\\"README.md\\"}"}}
                {"type":"content_block_stop","index":4}
                {"type":"message_delta","delta":{"stop_reason":"tool_use"}}
                """), s -> {});
        var body = AiHelpClient.messagesBody("model", AiHelpClient.ANTHROPIC_MODEL,
                List.of(new AiHelpClient.Message.AssistantTurn(turn.text(), turn.toolCalls(), turn.contentBlocks())),
                List.of("sys"), AiHelpToolLoop.TOOLS, true, AiHelpClient.Effort.MEDIUM);
        assertEquals("[{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"s1\"},"
                + "{\"type\":\"text\",\"text\":\"Looking.\"},"
                + "{\"type\":\"redacted_thinking\",\"data\":\"d2\"},"
                + "{\"type\":\"tool_use\",\"id\":\"t4\",\"name\":\"read_doc\",\"input\":{\"doc\":\"README.md\"}}]",
                body.getField("messages").getElement(0).getField("content").toJsonString());
    }

    @Test
    void aClaudeQuestionThatMayTakeToolRoundsIsCachedForThem() {
        var question = List.<AiHelpClient.Message>of(new AiHelpClient.Message.UserText("q"));
        var content = AiHelpClient.messagesBody("model", "m", question, List.of("sys"), AiHelpToolLoop.TOOLS, true,
                AiHelpClient.Effort.MEDIUM).getField("messages").getElement(0).getField("content");
        assertEquals("q", content.getElement(0).pathText("text", ""));
        assertEquals("ephemeral", content.getElement(0).getField("cache_control").pathText("type", ""));
    }

    @Test
    void readsAnOpenAiErrorWhereverTheEventHoldsIt() {
        for (var event : List.of(
                "{\"type\":\"error\",\"code\":\"rate_limit_exceeded\",\"message\":\"Rate limit reached\"}",
                "{\"type\":\"error\",\"error\":{\"code\":\"rate_limit_exceeded\",\"message\":\"Rate limit reached\"}}",
                "{\"type\":\"response.failed\",\"response\":{\"error\":{\"code\":\"rate_limit_exceeded\",\"message\":\"Rate limit reached\"}}}")) {
            var e = assertThrows(AiHelpClient.ApiError.class,
                    () -> AiHelpClient.processOpenAiResponsesTurn(sse(event), s -> {}));
            assertTrue(e.accountFailed(), "another account is offered, as for an HTTP 429");
            assertEquals("API stream error: Rate limit reached (rate_limit_exceeded)", e.getMessage());
        }
        var e = assertThrows(java.io.IOException.class, () -> AiHelpClient.processOpenAiResponsesTurn(
                sse("{\"type\":\"error\",\"code\":null,\"message\":\"Server error\"}"), s -> {}));
        assertEquals("API stream error: Server error", e.getMessage());
    }

    @Test
    void textBeforeAToolCallIsNoPartOfTheAnswer() throws Exception {
        assertEquals(List.of("The answer."), streamedAfter("Let me check the docs."));
    }

    @Test
    void textTooLongToHoldStreamsAndIsSetApartFromTheAnswer() throws Exception {
        var text = "x".repeat(AiHelpToolLoop.HELD_CHARS + 1);
        assertEquals(List.of(text, "\n\n", "The answer."), streamedAfter(text));
    }

    /** The TUI's answer, which is not streamed, holds the same text as the one {@code isx ask} streams. */
    @Test
    void theWholeAnswerIsTheTextThatWasStreamed() throws Exception {
        var text = "x".repeat(AiHelpToolLoop.HELD_CHARS + 1);
        assertEquals(text + "\n\nThe answer.", askedAfter(text));
        assertEquals("The answer.", askedAfter("Let me check the docs."));
    }

    private static String askedAfter(String preamble) throws Exception {
        var docs = new BundledDocs(BUNDLE, Map.of());
        return AiHelpToolLoop.ask(docs, "q", AiHelpToolLoop.systemBlocks(docs, List.of()), CLAUDE, answersAfter(preamble)).content();
    }

    /** What reaches the person when a turn writes {@code preamble} and calls a tool, and the next one answers. */
    private static List<String> streamedAfter(String preamble) throws Exception {
        var streamed = new ArrayList<String>();
        ask(new BundledDocs(BUNDLE, Map.of()), answersAfter(preamble), streamed::add);
        return streamed;
    }

    private static AiHelpToolLoop.TurnSender answersAfter(String preamble) {
        return (history, blocks, tools, allowTools, t, eff, chunks) -> {
            var first = history.size() == 1;
            var text = first ? preamble : "The answer.";
            chunks.accept(text);
            return new AiHelpClient.Turn(text, first ? List.of(readCall("c1", "README.md")) : List.of(),
                    AiHelpClient.Usage.NONE, null);
        };
    }

    @Test
    void aRefusedTurnEndsTheQuestionAndACutOffOneDoesNot() throws Exception {
        for (var note : List.of(AiHelpClient.REFUSAL_NOTE, AiHelpClient.TRUNCATED_NOTE)) {
            AiHelpToolLoop.TurnSender sender = (history, blocks, tools, allowTools, t, eff, chunks) -> history.size() == 1
                    ? new AiHelpClient.Turn("", List.of(readCall("c1", "README.md")), AiHelpClient.Usage.NONE, note)
                    : new AiHelpClient.Turn("The answer.", List.of(), AiHelpClient.Usage.NONE, null);
            var result = ask(new BundledDocs(BUNDLE, Map.of()), sender, s -> {});
            boolean refused = note.equals(AiHelpClient.REFUSAL_NOTE);
            assertEquals(refused ? 1 : 2, result.trace().rounds(), note);
            assertEquals(refused ? note : null, result.end().note());
        }
    }

    @Test
    void anAnswerStreamsOnceItIsTooLongToBeAPreamble() throws Exception {
        var streamed = new StringBuilder();
        var half = "x".repeat(AiHelpToolLoop.HELD_CHARS / 2);
        AiHelpToolLoop.TurnSender sender = (history, blocks, tools, allowTools, t, eff, chunks) -> {
            chunks.accept(half);
            chunks.accept(half);
            assertEquals("", streamed.toString());
            chunks.accept("y");
            assertEquals(half + half + "y", streamed.toString());
            chunks.accept("z");
            assertEquals(half + half + "yz", streamed.toString(), "the rest streams as it comes");
            return new AiHelpClient.Turn(half + half + "yz", List.of(), AiHelpClient.Usage.NONE, null);
        };
        ask(new BundledDocs(BUNDLE, Map.of()), sender, streamed::append);
        assertEquals(half + half + "yz", streamed.toString());
    }

    @Test
    void theOutputBudgetCutsOneRoundAndEndsTheToolRounds() throws Exception {
        var docs = new BundledDocs("", Map.of("tools/large.yaml", "x".repeat(2 * BundledDocs.MAX_READ_CHARS)));
        // The last read that fits is cut to what is left of the budget
        int reads = AiHelpToolLoop.MAX_TOTAL_TOOL_CHARS / BundledDocs.MAX_READ_CHARS;
        var allowed = new ArrayList<Boolean>();
        var results = new ArrayList<AiHelpClient.ToolResult>();
        AiHelpToolLoop.TurnSender sender = (history, blocks, tools, allowTools, t, eff, chunks) -> {
            allowed.add(allowTools);
            if (history.getLast() instanceof AiHelpClient.Message.ToolResults tr) results.addAll(tr.results());
            var calls = new ArrayList<AiHelpClient.ToolCall>();
            for (int i = 0; allowTools && i < reads; i++) calls.add(readCall("c" + i, "tools/large.yaml"));
            return new AiHelpClient.Turn("", calls, AiHelpClient.Usage.NONE, null);
        };
        var trace = ask(docs, sender, s -> {}).trace();

        assertEquals(List.of(true, false), allowed, "a spent budget ends the tool rounds before MAX_TOOL_ROUNDS");
        assertTrue(trace.toolOutputChars() <= AiHelpToolLoop.MAX_TOTAL_TOOL_CHARS, "read " + trace.toolOutputChars());
        assertEquals(reads, results.size());
        assertTrue(results.getLast().content().endsWith("[Truncated by tool budget.]\n"));
        assertTrue(AiHelpToolLoop.executeTool(docs, readCall("c", "tools/large.yaml"), 0).content()
                .startsWith("Tool output budget reached."));
    }

    @Test
    @Tag("docs")
    void aRepeatedHeadingIsAnsweredWithTheNamesToChooseFrom() {
        var docs = BundledDocs.forHelp();
        var asked = AiHelpToolLoop.executeTool(docs, readCall("c", "docs/AGENTS.md", "Parameters"), 100_000).content();
        assertTrue(asked.contains("- Gemini CLI > Parameters\n"), asked);
        var read = AiHelpToolLoop.executeTool(docs, readCall("c", "docs/AGENTS.md", "Gemini CLI > Parameters"), 100_000).content();
        assertTrue(read.contains("## Gemini CLI\n\n### Parameters\n"), read);
    }

    private static AiHelpToolLoop.Result ask(BundledDocs docs, AiHelpToolLoop.TurnSender sender,
                                             java.util.function.Consumer<String> chunks) throws Exception {
        return AiHelpToolLoop.askStreaming(docs, "q", AiHelpToolLoop.systemBlocks(docs, List.of()), CLAUDE,
                AiHelpClient.Effort.MEDIUM, sender, chunks);
    }

    private static AiHelpClient.ToolCall readCall(String id, String doc) {
        return new AiHelpClient.ToolCall(id, "read_doc", JqObject.builder(1).put("doc", doc).build());
    }

    private static AiHelpClient.ToolCall readCall(String id, String doc, String heading) {
        return new AiHelpClient.ToolCall(id, "read_doc",
                JqObject.builder(2).put("doc", doc).put("heading", heading).build());
    }

    @Test
    void systemBlocksKeepAByteIdenticalPrefixWithOrWithoutDefinitions() {
        var base = AiHelpToolLoop.systemBlocks(false);
        var withDefs = AiHelpToolLoop.systemBlocks("# custom-tool.yaml\nname: custom\n");
        assertEquals(1, base.size());
        assertEquals(2, withDefs.size());
        assertEquals(base.getFirst(), withDefs.getFirst());
        assertTrue(base.getFirst().contains("`Sources:`"), "citation rules must remain in the tool-loop prompt");
        assertTrue(base.getFirst().contains("FILE: README.md"), "compact TOC must be embedded in the first block");
    }

    private static ByteArrayInputStream sse(String jsonLines) {
        var sb = new StringBuilder();
        jsonLines.lines().forEach(l -> sb.append("data: ").append(l).append("\n\n"));
        sb.append("data: [DONE]\n\n");
        return new ByteArrayInputStream(sb.toString().getBytes(StandardCharsets.UTF_8));
    }
}
