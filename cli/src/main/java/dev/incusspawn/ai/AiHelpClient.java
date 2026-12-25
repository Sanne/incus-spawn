package dev.incusspawn.ai;

import dev.incusspawn.Platform;
import dev.incusspawn.config.ModelIds;
import dev.incusspawn.config.Jjq;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.config.AccountResolver;
import dev.incusspawn.proxy.GoogleAccounts;

import dev.incusspawn.proxy.ProxyConfig;
import dev.incusspawn.util.ByteLines;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.Subprocess;
import dev.incusspawn.util.SystemTrust;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public class AiHelpClient {

    private static final java.util.concurrent.atomic.AtomicReference<HttpClient> HTTP_CLIENT =
            new java.util.concurrent.atomic.AtomicReference<>();

    private static HttpClient client() {
        var existing = HTTP_CLIENT.get();
        if (existing != null) return existing;
        var made = SystemTrust.httpClient()
                .connectTimeout(Duration.ofSeconds(15))
                .build();
        var winner = HTTP_CLIENT.compareAndExchange(null, made);
        if (winner != null) {
            made.close();
            return winner;
        }
        return made;
    }

    public enum Provider {
        ANTHROPIC("Anthropic API key"),
        OPENAI("OpenAI API key"),
        VERTEX("Vertex AI"),
        GEMINI("Gemini API key");

        private final String credentialKind;

        Provider(String credentialKind) {
            this.credentialKind = credentialKind;
        }

        /** The kind of credential an account for this provider holds. */
        public String credentialKind() { return credentialKind; }
    }

    /** An answer, what it cost, and {@link StreamEnd#note() why it ended early}, if it did. */
    public record AiResponse(String content, Usage usage, String note) {
        public AiResponse(String content, Usage usage) {
            this(content, usage, null);
        }
    }

    /**
     * How a streamed answer ended: what it cost, and isx's note when the answer is not whole
     * ({@link #REFUSAL_NOTE}, {@link #TRUNCATED_NOTE}), else null. The note is isx's own
     * word, so it is reported beside the answer and never streamed as part of it.
     */
    public record StreamEnd(Usage usage, String note) {
        StreamEnd(Usage usage) {
            this(usage, null);
        }
    }

    /**
     * Input tokens split by how they were billed, as the provider reported them: the uncached
     * remainder, those read from the prompt cache (0.05x on Claude Sonnet), and those written to it (~1.25x).
     * OpenAI caches on its own and reports no writes.
     */
    public record Usage(long inputTokens, long cacheReadTokens, long cacheWriteTokens, long outputTokens) {
        public static final Usage NONE = new Usage(0, 0, 0, 0);

        /** Sums token counts across multiple turns of a tool-calling loop. */
        public Usage plus(Usage other) {
            if (other == null) return this;
            return new Usage(
                    inputTokens + other.inputTokens,
                    cacheReadTokens + other.cacheReadTokens,
                    cacheWriteTokens + other.cacheWriteTokens,
                    outputTokens + other.outputTokens);
        }

        public long totalInputTokens() {
            return inputTokens + cacheReadTokens + cacheWriteTokens;
        }

        /**
         * What the answer cost in tokens, and whether the prompt cache was used -- the only visible
         * sign that caching works, since a broken cache fails silently as a higher bill. Null when
         * the provider reported nothing.
         */
        public String summary() {
            if (totalInputTokens() == 0) return null;
            var cache = new ArrayList<String>();
            if (cacheReadTokens > 0) cache.add(tokens(cacheReadTokens) + " from cache");
            if (cacheWriteTokens > 0) cache.add(tokens(cacheWriteTokens) + " cached for follow-ups within 5 min");
            return tokens(totalInputTokens()) + " tokens in"
                    + (cache.isEmpty() ? "" : " (" + String.join(", ", cache) + ")")
                    + " · " + tokens(outputTokens) + " out";
        }

        private static String tokens(long count) {
            return count < 1000 ? Long.toString(count)
                    : String.format(java.util.Locale.ROOT, "%.1fk", count / 1000.0);
        }
    }

    public static final String ANTHROPIC_MODEL = ModelIds.get("ai-help-anthropic");
    public static final String VERTEX_MODEL = ModelIds.get("ai-help-vertex");
    public static final String OPENAI_MODEL = ModelIds.get("ai-help-openai");
    public static final String GEMINI_MODEL = ModelIds.get("ai-help-gemini");
    /** Reasoning effort requested from a provider. */
    public enum Effort {
        LOW("low", "LOW"),
        MEDIUM("medium", "MEDIUM"),
        HIGH("high", "HIGH");

        private final String lower;
        private final String upper;

        Effort(String lower, String upper) {
            this.lower = lower;
            this.upper = upper;
        }

        public String claudeValue() { return lower; }
        public String openaiValue() { return lower; }
        public String geminiValue() { return upper; }
    }

    /** A read-only tool offered to the model during a multi-turn help loop. */
    public record ToolSpec(String name, String description, JqObject inputSchema) {}

    /** A tool call emitted by the model; {@code thoughtSignature} is echoed back to Gemini when present. */
    public record ToolCall(String id, String name, JqValue arguments, String thoughtSignature) {
        public ToolCall(String id, String name, JqValue arguments) {
            this(id, name, arguments, null);
        }
    }

    /** Result of executing one {@link ToolCall}. */
    public record ToolResult(String callId, String name, String content) {}

    /** One message in a multi-turn help conversation. */
    public sealed interface Message {
        record UserText(String text) implements Message {}
        /**
         * An assistant turn recorded in multi-turn history. {@code contentBlocks} is
         * {@link Turn#contentBlocks}, which a Claude request replays in place of the other two.
         */
        record AssistantTurn(String text, List<ToolCall> toolCalls, List<JqObject> contentBlocks) implements Message {}
        record ToolResults(List<ToolResult> results) implements Message {}
    }

    /**
     * Outcome of one streamed turn: emitted text, any requested tool calls, token usage, and stop
     * note. {@code contentBlocks}, from Claude alone, holds the turn's text, tool calls and signed
     * thinking in the order they streamed: Anthropic wants a turn that called tools back unchanged.
     */
    public record Turn(String text, List<ToolCall> toolCalls, List<JqObject> contentBlocks, Usage usage, String note) {
        public Turn(String text, List<ToolCall> toolCalls, Usage usage, String note) {
            this(text, toolCalls, List.of(), usage, note);
        }
        public StreamEnd streamEnd() { return new StreamEnd(usage, note); }
    }

    /** How hard each model thinks before answering (see {@link #messagesBody}, {@link #openAiBody}, {@link #geminiBody}). */
    static final String EFFORT = Effort.MEDIUM.claudeValue();
    /** The Messages API version a Vertex request names in its body. */
    static final String VERTEX_VERSION = "vertex-2023-10-16";
    /**
     * Shown with every answer, apart from it: the answer is a model's, and can be wrong or name
     * commands and flags isx does not have (#1675 measured both).
     */
    public static final String DISCLAIMER =
            "AI-generated and may be wrong: check it against https://isx.run/docs";
    /** Why an answer is empty or stops short: the model declined to give it. */
    static final String REFUSAL_NOTE = "The model declined to answer this question.";
    /** Why an answer stops short: {@code max_tokens} or the context window cut it off. */
    static final String TRUNCATED_NOTE = "The answer was cut off at its length limit.";
    /** Where Anthropic explains the API credits Max and Team plans include, which can pay for this (#1674). */
    public static final String API_CREDITS_URL =
            "https://platform.claude.com/docs/en/about-claude/api-credits-for-subscribers";
    /** The Claude Console's page for API keys, Settings > API keys (platform.claude.com/docs/en/get-api-key). */
    public static final String API_KEYS_URL = "https://platform.claude.com/settings/keys";

    /**
     * A configured account a question can be sent to. {@code accountName} is the account's name
     * in {@code config.yaml}, under the provider's namespace ({@link #namespace}).
     */
    public record Target(Provider provider, String accountName, String model) {

        /**
         * Compact description for choosing between targets: the account's name as the user gave
         * it, with its kind -- {@code redhat (Vertex AI)}. The model is left out: it is fixed per
         * provider, so it never tells two accounts apart.
         */
        public String label() {
            // The legacy flat config has no user-chosen name, so the kind alone names it.
            var named = !accountName.isEmpty()
                    && !accountName.equals(SpawnConfig.ClaudeConfig.LEGACY_ACCOUNT_NAME);
            return named ? accountName + " (" + provider.credentialKind() + ")" : provider.credentialKind();
        }

        /** The account as an error names it: {@code the gemini account 'free'} (#2605). */
        public String named() {
            return "the " + namespace(provider) + " account '" + accountName + "'";
        }

        /** How a person names this account to {@code --account}: {@code <namespace>=<account>}, as {@code isx branch} takes it. */
        public String selection() {
            return namespace(provider) + "=" + accountName;
        }
    }

    /** The credential namespace whose accounts each provider's targets come from. */
    public static String namespace(Provider provider) {
        return switch (provider) {
            case ANTHROPIC, VERTEX -> SpawnConfig.ClaudeConfig.NAMESPACE;
            case OPENAI -> OPENAI_NAMESPACE;
            case GEMINI -> GoogleAccounts.NAMESPACE;
        };
    }

    static final String OPENAI_NAMESPACE = "openai";
    static final String API_KEY = "apiKey";

    /**
     * Every configured account that can answer, the one to use by default first: Claude
     * accounts that serve the API directly (in file order, the default account leading), then
     * OpenAI's and Gemini's API key accounts, in the same order. Empty when nothing can answer:
     * see {@link #noProvider}.
     *
     * <p>Selection is by what an account <em>is</em>, not by any designation: a Claude Pro/Max
     * OAuth account cannot serve this, because such a token is only valid for Claude Code
     * itself and the Messages API answers anything else with an opaque HTTP 429. So a Pro/Max
     * account keeps serving instances while an API-key or Vertex account answers here, without
     * either being set aside for the purpose.
     */
    public static List<Target> targets(SpawnConfig config) {
        var result = new ArrayList<Target>();
        var claude = config.getClaude();
        var accounts = claude.effectiveAccounts();
        var preferred = claude.accountNameFor(SpawnConfig.ClaudeAccount::servesDirectApi);
        if (!preferred.isEmpty()) result.add(claudeTarget(preferred, accounts.get(preferred)));
        accounts.forEach((name, account) -> {
            if (!name.equals(preferred) && account.servesDirectApi()) {
                result.add(claudeTarget(name, account));
            }
        });
        var tree = config.tree();
        for (var name : apiKeyAccounts(config, tree, OPENAI_NAMESPACE)) result.add(new Target(Provider.OPENAI, name, OPENAI_MODEL));
        for (var name : apiKeyAccounts(config, tree, GoogleAccounts.NAMESPACE)) result.add(new Target(Provider.GEMINI, name, GEMINI_MODEL));
        return result;
    }

    /**
     * The accounts of {@code namespace} that hold an API key, its default first, then file order
     * (#2541). Every one counts, not only the default: an {@code openai} default of
     * {@code type: chatgpt} or a {@code gemini} default of {@code type: google} is a sign-in the
     * proxy serves only for its agent's own operations, so it cannot answer, while a key beside it can.
     */
    static List<String> apiKeyAccounts(SpawnConfig config, String namespace) {
        return apiKeyAccounts(config, config.tree(), namespace);
    }

    private static List<String> apiKeyAccounts(SpawnConfig config, JqValue tree, String namespace) {
        var names = new ArrayList<>(AccountResolver.accountNames(tree, namespace, AccountResolver.shapeOf(config, namespace)));
        var preferred = AccountResolver.defaultName(tree, namespace);
        if (names.remove(preferred)) names.addFirst(preferred);
        var result = new ArrayList<String>();
        for (var name : names) {
            if (AccountResolver.INHERIT.equals(name)) continue;
            var type = AccountResolver.value(tree, namespace, name, "type");
            if (!type.isBlank() && !type.equals("api-key")) continue;
            if (!AccountResolver.value(tree, namespace, name, API_KEY).isBlank()) result.add(name);
        }
        return result;
    }

    private static String apiKey(SpawnConfig config, String namespace, String account) {
        return AccountResolver.value(config.tree(), namespace, account, API_KEY).strip();
    }

    /**
     * Claude accounts that are configured but can never answer here: Pro/Max subscriptions,
     * whose token is only valid for Claude Code itself (see {@link #targets}).
     */
    public static List<String> subscriptionAccounts(SpawnConfig config) {
        var names = new ArrayList<String>();
        config.getClaude().effectiveAccounts().forEach((name, account) -> {
            if (account.effectiveType() == SpawnConfig.ClaudeAccountType.OAUTH) names.add(name);
        });
        return names;
    }

    private static Target claudeTarget(String name, SpawnConfig.ClaudeAccount account) {
        return account.effectiveType() == SpawnConfig.ClaudeAccountType.VERTEX
                ? new Target(Provider.VERTEX, name, VERTEX_MODEL)
                : new Target(Provider.ANTHROPIC, name, ANTHROPIC_MODEL);
    }

    /** Why nothing can answer, and what to do about it, one line each. */
    public record NoProvider(String cause, List<String> advice) {

        /** The cause and its advice as one message: one line when a single advice follows it. */
        public String message() {
            return cause + (advice.size() > 1 ? "\n" + String.join("\n", advice)
                    : " " + advice.getFirst());
        }
    }

    /** The kinds of account that can answer, as the person reads them. */
    public static final String KINDS =
            "An Anthropic API key, Claude on Vertex AI, an OpenAI API key or a Gemini API key can answer.";
    /** The note on API credits for a subscription's user, before the link (#1674). */
    public static final String API_CREDITS_NOTE = "Max and Team plans include monthly API credits for an Anthropic API key:";
    /** The commands that add each kind, never {@code isx init}, which asks everything else too (#2541). */
    public static final String ADD_ONE = "Add one with 'isx account add claude', 'isx account add openai'"
            + " or 'isx account add gemini'.";

    /**
     * Why {@link #targets} found nothing usable, and what to do about it. A Claude subscription
     * counts as configured credentials to the rest of isx, so "no account" would be a confusing
     * thing to tell that user: name the real reason instead. The cause's first sentence is short,
     * so it fits on the TUI's status bar (#1765).
     */
    public static NoProvider noProvider(SpawnConfig config) {
        var subscriptions = subscriptionAccounts(config);
        var claude = config.getClaude().effectiveAccounts();
        if (!claude.isEmpty() && subscriptions.size() == claude.size()) {
            return new NoProvider(subscriptions.size() > 1
                    ? "Your Claude subscriptions cannot answer this. Their tokens work only in Claude Code."
                    : "Your Claude subscription cannot answer this. Its token works only in Claude Code.",
                    List.of(KINDS, API_CREDITS_NOTE + " " + API_CREDITS_URL, ADD_ONE));
        }
        // Describe what is configured rather than inferring it: an account can be present but
        // unusable (a flat 'useVertex: true' missing its project is kept so ProxyMain can report
        // it), and a ChatGPT or Google sign-in answers only its own agent
        var anyAccount = !claude.isEmpty() || !config.getClaude().allAccounts().isEmpty()
                || !AccountResolver.accountNames(config, OPENAI_NAMESPACE).isEmpty()
                || !AccountResolver.accountNames(config, GoogleAccounts.NAMESPACE).isEmpty();
        return new NoProvider(anyAccount
                ? "The accounts on " + Platform.thisComputer() + " cannot answer this."
                : "isx does not have an account that can answer this.", List.of(KINDS, ADD_ONE));
    }

    /**
     * Asks {@code target}, which must be one of {@link #targets}. {@code systemBlocks} are sent
     * as separately cacheable blocks where the provider supports it (see
     * {@link HelpContext#systemBlocks}).
     */
    public static AiResponse ask(String question, List<String> systemBlocks, SpawnConfig config,
                                 Target target) throws IOException {
        var sb = new StringBuilder();
        var end = askStreaming(question, systemBlocks, config, target, sb::append);
        return new AiResponse(sb.toString(), end.usage(), end.note());
    }

    /** Like {@link #ask}, handing the answer to {@code onChunk} as it arrives. */
    public static StreamEnd askStreaming(String question, List<String> systemBlocks, SpawnConfig config,
                                     Target target, Consumer<String> onChunk) throws IOException {
        return askStreaming(question, systemBlocks, config, target, Effort.MEDIUM, onChunk);
    }

    /** Like {@link #askStreaming}, with an explicit reasoning {@code effort}. */
    public static StreamEnd askStreaming(String question, List<String> systemBlocks, SpawnConfig config,
                                     Target target, Effort effort, Consumer<String> onChunk) throws IOException {
        try {
            var limits = effort == null || effort == Effort.MEDIUM
                    ? HELP : new Limits(HELP.timeout(), null, effort.claudeValue());
            return send(question, systemBlocks, config, target, limits, onChunk);
        } catch (ApiError e) {
            throw e.withAdvice(rejectedKeyAdvice(target, e.status(), e.keyInvalid));
        }
    }

    /** The host's gcloud access token, for the turns of one question: gcloud starts at the first Vertex request, and not again. */
    static final class GcloudToken {
        private String token;

        String get() throws IOException {
            if (token == null) token = getGcloudAccessToken();
            return token;
        }
    }

    /**
     * Sends one turn of a multi-turn conversation to {@code target}, streaming any text deltas to
     * {@code onChunk} and collecting any tool calls returned in the stream. When {@code allowToolCalls}
     * is false, {@code tools} are still sent (required by Anthropic whenever history holds
     * {@code tool_use}/{@code tool_result} blocks, and preserves the prompt-cache prefix) with
     * tool calling disabled via the provider's {@code none} mode.
     */
    static Turn sendTurn(List<Message> history, List<String> systemBlocks, List<ToolSpec> tools,
                                boolean allowToolCalls, SpawnConfig config, Target target, GcloudToken gcloud, Effort effort,
                                Consumer<String> onChunk) throws IOException {
        try {
            var limits = effort == null || effort == Effort.MEDIUM
                    ? HELP : new Limits(HELP.timeout(), null, effort.claudeValue());
            var toolList = tools == null ? List.<ToolSpec>of() : tools;
            return switch (target.provider()) {
                case ANTHROPIC -> streamAnthropicTurn(history, systemBlocks, toolList, allowToolCalls, target.model(),
                        claudeAccount(config, target), limits, onChunk);
                case VERTEX -> streamVertexTurn(history, systemBlocks, toolList, allowToolCalls, target.model(),
                        claudeAccount(config, target), gcloud, limits, onChunk);
                case OPENAI -> streamOpenAiTurn(history,
                        systemBlocks.size() == 1 ? systemBlocks.getFirst() : String.join("", systemBlocks),
                        toolList, allowToolCalls, target.model(), targetKey(config, target), limits, onChunk);
                case GEMINI -> streamGeminiTurn(history, systemBlocks, toolList, allowToolCalls, target.model(),
                        targetKey(config, target), limits, onChunk);
            };
        } catch (ApiError e) {
            throw e.withAdvice(rejectedKeyAdvice(target, e.status(), e.keyInvalid));
        }
    }

    private static StreamEnd send(String question, List<String> systemBlocks, SpawnConfig config,
                                  Target target, Limits limits, Consumer<String> onChunk) throws IOException {
        return switch (target.provider()) {
            case ANTHROPIC -> streamAnthropic(question, systemBlocks, target.model(),
                    claudeAccount(config, target), limits, onChunk);
            case VERTEX -> streamVertex(question, systemBlocks, target.model(),
                    claudeAccount(config, target), limits, onChunk);
            case OPENAI -> streamOpenAI(question,
                    systemBlocks.size() == 1 ? systemBlocks.getFirst() : String.join("", systemBlocks),
                    target.model(), targetKey(config, target), limits, onChunk);
            case GEMINI -> streamGemini(question, systemBlocks, target.model(), targetKey(config, target), limits, onChunk);
        };
    }

    /**
     * How long a request may wait for its answer to start, and then for each further part of it,
     * how many tokens it may answer with, and how hard the model thinks: null leaves the
     * provider's own default for OpenAI's output cap, and {@link #GEMINI_MAX_OUTPUT} for Gemini.
     */
    private record Limits(Duration timeout, Long maxOutputTokens, String effort) {}

    private static final Limits HELP = new Limits(Duration.ofSeconds(120), null, EFFORT);
    /** A one-word answer: no two-minute wait, no deep thinking and no thousands of tokens for it (#2606). */
    private static final Limits KEY_CHECK = new Limits(Duration.ofSeconds(15), 256L, "low");
    private static final long GEMINI_MAX_OUTPUT = 8192L;

    private static final String KEY_CHECK_QUESTION = "Reply with the single word OK.";
    private static final String KEY_CHECK_SYSTEM = "You check that an API key works.";

    /**
     * Asks {@code target}, an OpenAI or Gemini key account of {@link #targets}, for one word, to
     * check its key before the AI Help offer saves it (#2606). A question, not a list of models,
     * since only a question finds a key with no quota left. Throws {@link ApiError} when the
     * provider answered with an error, and another {@link IOException} when it was not reached.
     */
    public static void checkKey(SpawnConfig config, Target target) throws IOException {
        Consumer<String> ignored = chunk -> { };
        switch (target.provider()) {
            case OPENAI -> streamOpenAiResponses(openAiKeyCheckBody(target.model()), targetKey(config, target), KEY_CHECK.timeout(), ignored);
            case GEMINI -> streamGemini(geminiKeyCheckBody(), target.model(), targetKey(config, target), KEY_CHECK.timeout(), ignored);
            case ANTHROPIC, VERTEX -> throw new IllegalArgumentException("only an OpenAI or Gemini key is checked this way");
        }
    }

    /** A provider's error answer, with its HTTP status and, when the key is the likely cause, what replaces it. */
    public static final class ApiError extends IOException {
        private final int status;
        /** The body names the key as the cause: Gemini's {@code API_KEY_INVALID} reason. */
        private final boolean keyInvalid;
        private final String advice;

        ApiError(int status, String message, boolean keyInvalid) {
            this(status, message, keyInvalid, null);
        }

        private ApiError(int status, String message, boolean keyInvalid, String advice) {
            super(message);
            this.status = status;
            this.keyInvalid = keyInvalid;
            this.advice = advice;
        }

        public int status() { return status; }

        /**
         * The answer refuses the key {@link #checkKey} sent (#2606): a 401, a 429 (no quota left),
         * or Gemini's 400 naming {@code API_KEY_INVALID}. A 403, a retired model's 404, a 400 from
         * a region Gemini does not serve or a 5xx says nothing of the key.
         */
        public boolean refusesKey() {
            return status == 401 || status == 429 || (status == 400 && keyInvalid);
        }

        /**
         * The account asked failed, not the question (#2605): a 401, a 403, a 429 or Gemini's
         * 400 naming {@code API_KEY_INVALID}. Another account may answer the same question. Any
         * other 400 and a retired model's 404 are the request's, and a 5xx the provider's moment.
         */
        public boolean accountFailed() {
            return status == 401 || status == 403 || status == 429 || (status == 400 && keyInvalid);
        }

        ApiError withAdvice(String advice) {
            if (advice == null) return this;
            var withIt = new ApiError(status, getMessage(), keyInvalid, advice);
            withIt.setStackTrace(getStackTrace());
            return withIt;
        }
    }

    /**
     * What replaces the key behind {@code e}, one line, when it is an {@link ApiError} that a wrong
     * or revoked key gives; else none. The error is where the person learns how to replace it (#2541).
     */
    public static String[] advice(Throwable e) {
        return e instanceof ApiError api && api.advice != null ? new String[] {api.advice} : new String[0];
    }

    /**
     * Each provider's answer to a key it does not take: 401 from Anthropic and OpenAI,
     * 400 {@code API_KEY_INVALID} (or 401) from Gemini. Vertex signs with gcloud, not a key.
     * Gemini's other 400s, such as a request too large, say nothing of the key.
     */
    static String rejectedKeyAdvice(Target target, int status, boolean keyInvalid) {
        var rejected = switch (target.provider()) {
            // A 403 is left out: it is a permission, a model or a disabled API more often than the key
            case ANTHROPIC, OPENAI -> status == 401;
            case GEMINI -> (status == 400 && keyInvalid) || status == 401;
            case VERTEX -> false;
        };
        var namespace = namespace(target.provider());
        // Named by its account, which the person chooses to replace in the command's menu
        return rejected ? "If the key of the " + namespace + " account '" + target.accountName()
                + "' is wrong, replace that account with 'isx account add " + namespace + "'." : null;
    }

    /**
     * The Messages API {@code system} field as text blocks, each ending in a cache breakpoint.
     * The documentation is the same for every question, so after the first one it is read from
     * the cache at a twentieth of the input price on Claude Sonnet. The default 5-minute lifetime
     * fits help traffic: a cache read renews it, so follow-ups keep it warm, while the 1-hour
     * lifetime doubles the write cost for questions too sparse to repay it.
     */
    static JqArray cachedSystem(List<String> systemBlocks) {
        var system = JqArray.arrayBuilder();
        for (var text : systemBlocks) {
            system.add(JqObject.builder(3)
                    .put("type", "text")
                    .put("text", text)
                    .put("cache_control", JqObject.builder(1).put("type", "ephemeral").build())
                    .build());
        }
        return system.build();
    }

    /**
     * A Messages API request for one question, on the Claude API ({@code model}) or Vertex
     * ({@code anthropic_version}, the model being in the URL), at {@link #EFFORT}. Claude Sonnet's thinking
     * cannot be turned off, so effort is what bounds it (design/accounts.md "AI help credentials").
     */
    static JqObject messagesBody(String versionKey, String version, String question, List<String> systemBlocks) {
        return messagesBody(versionKey, version, List.of(new Message.UserText(question)), systemBlocks, List.of(), true, HELP);
    }

    static JqObject messagesBody(String versionKey, String version, List<Message> history,
                                 List<String> systemBlocks, List<ToolSpec> tools, boolean allowToolCalls, Effort effort) {
        var limits = effort == null || effort == Effort.MEDIUM
                ? HELP : new Limits(HELP.timeout(), null, effort.claudeValue());
        return messagesBody(versionKey, version, history, systemBlocks, tools, allowToolCalls, limits);
    }

    private static JqObject messagesBody(String versionKey, String version, List<Message> history,
                                         List<String> systemBlocks, List<ToolSpec> tools,
                                         boolean allowToolCalls, Limits limits) {
        boolean offersTools = tools != null && !tools.isEmpty();
        var messages = JqArray.arrayBuilder();
        for (int idx = 0; idx < history.size(); idx++) {
            var msg = history.get(idx);
            // Cached only for a next round to read: a turn without tool calls is the last, and its
            // changed tool_choice already loses the messages' cache
            boolean cached = idx == history.size() - 1 && offersTools && allowToolCalls;
            switch (msg) {
                case Message.UserText u -> {
                    var message = JqObject.builder(2).put("role", "user");
                    if (cached) {
                        // A tool round sends the question again, and isx doctor --explain's holds a whole bundle
                        message.put("content", JqArray.arrayBuilder().add(JqObject.builder(3)
                                .put("type", "text").put("text", u.text())
                                .put("cache_control", JqObject.builder(1).put("type", "ephemeral").build())
                                .build()).build());
                    } else {
                        message.put("content", u.text());
                    }
                    messages.add(message.build());
                }
                case Message.AssistantTurn a -> {
                    var content = JqArray.arrayBuilder();
                    a.contentBlocks().forEach(content::add);
                    messages.add(JqObject.builder(2).put("role", "assistant").put("content", content.build()).build());
                }
                case Message.ToolResults tr -> {
                    var content = JqArray.arrayBuilder();
                    for (int rIdx = 0; rIdx < tr.results().size(); rIdx++) {
                        var r = tr.results().get(rIdx);
                        var item = JqObject.builder(4)
                                .put("type", "tool_result")
                                .put("tool_use_id", r.callId())
                                .put("content", r.content());
                        if (cached && rIdx == tr.results().size() - 1) {
                            item.put("cache_control", JqObject.builder(1).put("type", "ephemeral").build());
                        }
                        content.add(item.build());
                    }
                    messages.add(JqObject.builder(2).put("role", "user").put("content", content.build()).build());
                }
            }
        }
        var builder = JqObject.builder(8)
                .put(versionKey, version)
                .put("max_tokens", 4096L)
                .put("stream", true)
                .put("output_config", JqObject.builder(1).put("effort", limits.effort()).build())
                .put("system", cachedSystem(systemBlocks))
                .put("messages", messages.build());
        if (offersTools) {
            var arr = JqArray.arrayBuilder();
            for (var t : tools) {
                arr.add(JqObject.builder(3)
                        .put("name", t.name())
                        .put("description", t.description())
                        .put("input_schema", t.inputSchema())
                        .build());
            }
            builder.put("tools", arr.build());
            if (!allowToolCalls) {
                builder.put("tool_choice", JqObject.builder(1).put("type", "none").build());
            }
        }
        return builder.build();
    }

    private static SpawnConfig.ClaudeAccount claudeAccount(SpawnConfig config, Target target) throws IOException {
        var account = config.getClaude().effectiveAccounts().get(target.accountName());
        if (account == null || !account.servesDirectApi()) {
            throw new IOException("Claude account '" + target.accountName() + "' can no longer answer."
                    + " Check it with 'isx account add claude'.");
        }
        return account;
    }

    /** The API key of an OpenAI or Gemini target, read again: it may have changed since {@link #targets}. */
    private static String targetKey(SpawnConfig config, Target target) throws IOException {
        var namespace = namespace(target.provider());
        var key = apiKey(config, namespace, target.accountName());
        if (key.isEmpty()) {
            throw new IOException("The " + namespace + " account '" + target.accountName() + "' no longer has an API key."
                    + " Add one with 'isx account add " + namespace + "'.");
        }
        return key;
    }

    private static StreamEnd streamAnthropic(String question, List<String> systemBlocks, String model,
                                         SpawnConfig.ClaudeAccount account, Limits limits,
                                         Consumer<String> onChunk) throws IOException {
        return streamAnthropicTurn(List.of(new Message.UserText(question)), systemBlocks, List.of(), true,
                model, account, limits, onChunk).streamEnd();
    }

    private static Turn streamAnthropicTurn(List<Message> history, List<String> systemBlocks, List<ToolSpec> tools,
                                            boolean allowToolCalls, String model, SpawnConfig.ClaudeAccount account,
                                            Limits limits, Consumer<String> onChunk) throws IOException {
        var body = messagesBody("model", model, history, systemBlocks, tools, allowToolCalls, limits);

        var builder = HttpRequest.newBuilder()
                .uri(URI.create("https://api.anthropic.com/v1/messages"))
                .header("Content-Type", "application/json")
                .header("anthropic-version", "2023-06-01")
                .timeout(limits.timeout())
                .POST(HttpRequest.BodyPublishers.ofString(body.toJsonString()));

        builder.header("x-api-key", account.getApiKey());

        return processTurn(sendStream(builder.build()), onChunk);
    }

    private static StreamEnd streamVertex(String question, List<String> systemBlocks, String model,
                                      SpawnConfig.ClaudeAccount account, Limits limits,
                                      Consumer<String> onChunk) throws IOException {
        return streamVertexTurn(List.of(new Message.UserText(question)), systemBlocks, List.of(), true,
                model, account, new GcloudToken(), limits, onChunk).streamEnd();
    }

    private static Turn streamVertexTurn(List<Message> history, List<String> systemBlocks, List<ToolSpec> tools,
                                         boolean allowToolCalls, String model, SpawnConfig.ClaudeAccount account,
                                         GcloudToken gcloud, Limits limits, Consumer<String> onChunk) throws IOException {
        var gcpToken = gcloud.get();

        var body = messagesBody("anthropic_version", VERTEX_VERSION, history, systemBlocks, tools, allowToolCalls, limits);

        var region = account.getCloudMlRegion();
        var project = account.getVertexProjectId();
        var host = ProxyConfig.vertexHost(region);
        var uri = "https://" + host + "/v1/projects/" + project
                + "/locations/" + region + "/publishers/anthropic/models/"
                + model + ":streamRawPredict";

        var request = HttpRequest.newBuilder()
                .uri(URI.create(uri))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + gcpToken)
                .timeout(limits.timeout())
                .POST(HttpRequest.BodyPublishers.ofString(body.toJsonString()))
                .build();

        return processTurn(sendStream(request), onChunk);
    }

    private static StreamEnd streamOpenAI(String question, String systemPrompt, String model,
                                      String apiKey, Limits limits,
                                      Consumer<String> onChunk) throws IOException {
        return streamOpenAI(openAiBody(question, systemPrompt, model, limits), apiKey, limits.timeout(), onChunk);
    }

    private static Turn streamOpenAiTurn(List<Message> history, String systemPrompt, List<ToolSpec> tools,
                                         boolean allowToolCalls, String model, String apiKey, Limits limits,
                                         Consumer<String> onChunk) throws IOException {
        // GPT-6 models reject reasoning_effort + tools on /v1/chat/completions and support both on /v1/responses
        return streamOpenAiResponses(openAiResponsesBody(history, systemPrompt, tools, allowToolCalls, model, limits),
                apiKey, limits.timeout(), onChunk);
    }

    private static Turn streamOpenAiResponses(JqObject body, String apiKey, Duration timeout,
                                              Consumer<String> onChunk) throws IOException {
        var request = HttpRequest.newBuilder()
                .uri(URI.create("https://api.openai.com/v1/responses"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .timeout(timeout)
                .POST(HttpRequest.BodyPublishers.ofString(body.toJsonString()))
                .build();
        return processOpenAiResponsesTurn(sendStream(request), onChunk);
    }

    /** An OpenAI Responses API request for a multi-turn tool-calling conversation (with reasoning enabled). */
    static JqObject openAiResponsesBody(List<Message> history, String systemPrompt, List<ToolSpec> tools,
                                        boolean allowToolCalls, String model, Effort effort) {
        var limits = effort == null || effort == Effort.MEDIUM
                ? HELP : new Limits(HELP.timeout(), null, effort.openaiValue());
        return openAiResponsesBody(history, systemPrompt, tools, allowToolCalls, model, limits);
    }

    private static JqObject openAiResponsesBody(List<Message> history, String systemPrompt, List<ToolSpec> tools,
                                                boolean allowToolCalls, String model, Limits limits) {
        var input = JqArray.arrayBuilder();
        for (var msg : history) {
            switch (msg) {
                case Message.UserText u -> input.add(JqObject.builder(2)
                        .put("role", "user").put("content", u.text()).build());
                case Message.AssistantTurn a -> {
                    if (a.text() != null && !a.text().isEmpty()) {
                        input.add(JqObject.builder(2).put("role", "assistant").put("content", a.text()).build());
                    }
                    for (var call : a.toolCalls()) {
                        input.add(JqObject.builder(4)
                                .put("type", "function_call")
                                .put("call_id", call.id())
                                .put("name", call.name())
                                .put("arguments", call.arguments().toJsonString())
                                .build());
                    }
                }
                case Message.ToolResults tr -> {
                    for (var r : tr.results()) {
                        input.add(JqObject.builder(3)
                                .put("type", "function_call_output")
                                .put("call_id", r.callId())
                                .put("output", r.content())
                                .build());
                    }
                }
            }
        }
        var builder = JqObject.builder(9)
                .put("model", model)
                .put("stream", true)
                .put("store", false)
                .put("reasoning", JqObject.builder(1).put("effort", limits.effort()).build())
                .put("instructions", systemPrompt)
                .put("input", input.build());
        if (tools != null && !tools.isEmpty()) {
            var arr = JqArray.arrayBuilder();
            for (var t : tools) {
                arr.add(JqObject.builder(5)
                        .put("type", "function")
                        .put("name", t.name())
                        .put("description", t.description())
                        .put("parameters", t.inputSchema())
                        .put("strict", false)
                        .build());
            }
            builder.put("tools", arr.build());
            if (!allowToolCalls) {
                builder.put("tool_choice", "none");
            }
        }
        if (limits.maxOutputTokens() != null) builder.put("max_output_tokens", limits.maxOutputTokens());
        return builder.build();
    }

    private static StreamEnd streamOpenAI(JqObject body, String apiKey, Duration timeout,
                                      Consumer<String> onChunk) throws IOException {
        var request = HttpRequest.newBuilder()
                .uri(URI.create("https://api.openai.com/v1/chat/completions"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .timeout(timeout)
                .POST(HttpRequest.BodyPublishers.ofString(body.toJsonString()))
                .build();

        return processOpenAiStream(sendStream(request), onChunk);
    }

    /** A Chat Completions request for one question, at {@link #EFFORT}. */
    static JqObject openAiBody(String question, String systemPrompt, String model) {
        return openAiBody(question, systemPrompt, model, HELP);
    }

    /**
     * The OpenAI request {@link #checkKey} sends: low reasoning effort and a 256-token cap (#2606). It
     * goes to the Responses API, which AI Help asks, since a restricted key may allow only the other one.
     */
    static JqObject openAiKeyCheckBody(String model) {
        return openAiResponsesBody(List.of(new Message.UserText(KEY_CHECK_QUESTION)), KEY_CHECK_SYSTEM,
                List.of(), true, model, KEY_CHECK);
    }

    private static JqObject openAiBody(String question, String systemPrompt, String model, Limits limits) {
        var builder = JqObject.builder(6)
                .put("model", model)
                .put("stream", true)
                // Streamed responses only report token usage when asked to, in a final chunk.
                .put("stream_options", JqObject.builder(1).put("include_usage", true).build())
                .put("reasoning_effort", limits.effort())
                .put("messages", JqArray.arrayBuilder()
                        .add(JqObject.builder(2).put("role", "system").put("content", systemPrompt).build())
                        .add(JqObject.builder(2).put("role", "user").put("content", question).build())
                        .build());
        if (limits.maxOutputTokens() != null) builder.put("max_completion_tokens", limits.maxOutputTokens());
        return builder.build();
    }

    /**
     * Gemini's {@code streamGenerateContent} as server-sent events, the documentation as the
     * system instruction. Gemini caches a repeated prefix on its own (implicit caching) and
     * reports what it read as {@code cachedContentTokenCount}; it reports no writes. Its thinking
     * is held at {@code MEDIUM} ({@code LOW} for {@link #checkKey}), as Claude's and OpenAI's
     * effort is, and its thoughts are not shown.
     */
    private static StreamEnd streamGemini(String question, List<String> systemBlocks, String model,
                                          String apiKey, Limits limits, Consumer<String> onChunk) throws IOException {
        return streamGemini(geminiBody(question, systemBlocks, limits), model, apiKey, limits.timeout(), onChunk);
    }

    private static Turn streamGeminiTurn(List<Message> history, List<String> systemBlocks, List<ToolSpec> tools,
                                         boolean allowToolCalls, String model, String apiKey, Limits limits,
                                         Consumer<String> onChunk) throws IOException {
        var body = geminiBody(history, systemBlocks, tools, allowToolCalls, limits);
        var request = HttpRequest.newBuilder()
                .uri(URI.create("https://generativelanguage.googleapis.com/v1beta/models/" + model
                        + ":streamGenerateContent?alt=sse"))
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", apiKey)
                .timeout(limits.timeout())
                .POST(HttpRequest.BodyPublishers.ofString(body.toJsonString()))
                .build();
        return processGeminiTurn(sendStream(request), onChunk);
    }

    private static StreamEnd streamGemini(JqObject body, String model, String apiKey, Duration timeout,
                                          Consumer<String> onChunk) throws IOException {
        var request = HttpRequest.newBuilder()
                .uri(URI.create("https://generativelanguage.googleapis.com/v1beta/models/" + model
                        + ":streamGenerateContent?alt=sse"))
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", apiKey)
                .timeout(timeout)
                .POST(HttpRequest.BodyPublishers.ofString(body.toJsonString()))
                .build();
        return processGeminiStream(sendStream(request), onChunk);
    }

    /** A {@code generateContent} request for one question, {@code systemBlocks} as the system instruction's parts. */
    static JqObject geminiBody(String question, List<String> systemBlocks) {
        return geminiBody(question, systemBlocks, HELP);
    }

    /** A {@code generateContent} request for a multi-turn tool-calling conversation. */
    static JqObject geminiBody(List<Message> history, List<String> systemBlocks, List<ToolSpec> tools,
                               boolean allowToolCalls, Effort effort) {
        var limits = effort == null || effort == Effort.MEDIUM
                ? HELP : new Limits(HELP.timeout(), null, effort.claudeValue());
        return geminiBody(history, systemBlocks, tools, allowToolCalls, limits);
    }

    /** The Gemini request {@link #checkKey} sends: LOW thinking and a 256-token cap (#2606). */
    static JqObject geminiKeyCheckBody() {
        return geminiBody(KEY_CHECK_QUESTION, List.of(KEY_CHECK_SYSTEM), KEY_CHECK);
    }

    private static JqObject geminiBody(String question, List<String> systemBlocks, Limits limits) {
        return geminiBody(List.of(new Message.UserText(question)), systemBlocks, List.of(), true, limits);
    }

    private static JqObject geminiBody(List<Message> history, List<String> systemBlocks,
                                       List<ToolSpec> tools, boolean allowToolCalls, Limits limits) {
        long maxOutputTokens = limits.maxOutputTokens() != null ? limits.maxOutputTokens() : GEMINI_MAX_OUTPUT;
        var system = JqArray.arrayBuilder();
        for (var text : systemBlocks) system.add(JqObject.builder(1).put("text", text).build());
        var contents = JqArray.arrayBuilder();
        for (var msg : history) {
            switch (msg) {
                case Message.UserText u -> contents.add(JqObject.builder(2)
                        .put("role", "user")
                        .put("parts", JqArray.arrayBuilder()
                                .add(JqObject.builder(1).put("text", u.text()).build()).build())
                        .build());
                case Message.AssistantTurn a -> {
                    var parts = JqArray.arrayBuilder();
                    if (a.text() != null && !a.text().isEmpty()) {
                        parts.add(JqObject.builder(1).put("text", a.text()).build());
                    }
                    for (var call : a.toolCalls()) {
                        var fn = JqObject.builder(3)
                                .put("name", call.name())
                                .put("args", call.arguments().isObject() ? call.arguments() : JqObject.builder(0).build());
                        if (call.id() != null && !call.id().isEmpty()) {
                            fn.put("id", call.id());
                        }
                        var part = JqObject.builder(2).put("functionCall", fn.build());
                        if (call.thoughtSignature() != null && !call.thoughtSignature().isEmpty()) {
                            part.put("thoughtSignature", call.thoughtSignature());
                        }
                        parts.add(part.build());
                    }
                    contents.add(JqObject.builder(2).put("role", "model").put("parts", parts.build()).build());
                }
                case Message.ToolResults tr -> {
                    var parts = JqArray.arrayBuilder();
                    for (var r : tr.results()) {
                        var fnResp = JqObject.builder(3)
                                .put("name", r.name())
                                .put("response", JqObject.builder(1).put("content", r.content()).build());
                        if (r.callId() != null && !r.callId().isEmpty()) {
                            fnResp.put("id", r.callId());
                        }
                        parts.add(JqObject.builder(1).put("functionResponse", fnResp.build()).build());
                    }
                    contents.add(JqObject.builder(2).put("role", "user").put("parts", parts.build()).build());
                }
            }
        }
        var builder = JqObject.builder(5)
                .put("systemInstruction", JqObject.builder(1).put("parts", system.build()).build())
                .put("contents", contents.build())
                .put("generationConfig", JqObject.builder(2)
                        // Gemini counts its thinking against this, so it leaves room beyond Claude's 4096
                        .put("maxOutputTokens", maxOutputTokens)
                        .put("thinkingConfig", JqObject.builder(1)
                                .put("thinkingLevel", limits.effort().toUpperCase(java.util.Locale.ROOT)).build())
                        .build());
        if (tools != null && !tools.isEmpty()) {
            var decls = JqArray.arrayBuilder();
            for (var t : tools) {
                decls.add(JqObject.builder(3)
                        .put("name", t.name())
                        .put("description", t.description())
                        .put("parameters", t.inputSchema())
                        .build());
            }
            builder.put("tools", JqArray.arrayBuilder()
                    .add(JqObject.builder(1).put("functionDeclarations", decls.build()).build())
                    .build());
            if (!allowToolCalls) {
                builder.put("toolConfig", JqObject.builder(1)
                        .put("functionCallingConfig", JqObject.builder(1).put("mode", "NONE").build())
                        .build());
            }
        }
        return builder.build();
    }

    static StreamEnd processGeminiStream(InputStream is, Consumer<String> onChunk) throws IOException {
        return processGeminiTurn(is, onChunk).streamEnd();
    }

    static Turn processGeminiTurn(InputStream is, Consumer<String> onChunk) throws IOException {
        var usage = Usage.NONE;
        String finish = "";
        boolean blocked = false;
        var textBuf = new StringBuilder();
        var toolCalls = new ArrayList<ToolCall>();
        try (var lines = new ByteLines(is)) {
            byte[] line;
            while ((line = lines.next()) != null) {
                var data = sseData(line);
                if (data == null || data.length == 0) continue;
                // Gemini ends a stream by closing it; a [DONE] is ended on as everywhere else
                if (Arrays.equals(data, SSE_DONE)) break;
                var node = Jjq.parseForeign(data, "the AI provider's stream event");
                if (node.getField("error").isObject()) {
                    throw new IOException("API stream error: "
                            + OutputFormat.oneLine(node.getField("error").pathText("message", "Unknown error")));
                }
                blocked |= !node.getField("promptFeedback").pathText("blockReason", "").isEmpty();
                var candidate = node.getField("candidates").getElement(0);
                if (candidate.getField("content").getField("parts") instanceof JqArray parts) {
                    for (var part : parts) {
                        // A thought is the model's reasoning, not its answer
                        if (part.pathBoolean("thought", false)) continue;
                        var fnCall = part.getField("functionCall");
                        if (fnCall.isObject()) {
                            var callId = fnCall.pathText("id", "");
                            var name = fnCall.pathText("name", "");
                            var args = fnCall.getField("args");
                            var sig = part.pathText("thoughtSignature", null);
                            toolCalls.add(new ToolCall(callId, name,
                                    args.isObject() ? args : JqObject.builder(0).build(), sig));
                            continue;
                        }
                        var text = part.pathText("text", null);
                        if (text != null) {
                            textBuf.append(text);
                            onChunk.accept(text);
                        }
                    }
                }
                finish = candidate.pathText("finishReason", finish);
                var reported = node.getField("usageMetadata");
                if (reported.isObject()) {
                    long cached = Jjq.longOr(reported.getField("cachedContentTokenCount"), 0);
                    usage = new Usage(Jjq.longOr(reported.getField("promptTokenCount"), 0) - cached, cached, 0,
                            Jjq.longOr(reported.getField("candidatesTokenCount"), 0)
                                    + Jjq.longOr(reported.getField("thoughtsTokenCount"), 0));
                }
            }
        }
        String note;
        if (blocked) {
            note = REFUSAL_NOTE;
        } else {
            note = switch (finish) {
                case "", "STOP", "FINISH_REASON_UNSPECIFIED" -> null;
                case "MAX_TOKENS" -> TRUNCATED_NOTE;
                // What Gemini's safety and policy filters give: the answer was withheld
                case "SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII" -> REFUSAL_NOTE;
                // Any other reason, such as OTHER, is no refusal: it is named as Gemini gave it
                default -> "The answer ended early, for the reason Gemini gives as " + OutputFormat.oneLine(finish) + ".";
            };
        }
        return new Turn(textBuf.toString(), List.copyOf(toolCalls), usage, note);
    }

    private static final byte[] SSE_DATA = "data: ".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SSE_DONE = "[DONE]".getBytes(StandardCharsets.US_ASCII);

    /**
     * The payload of an SSE {@code data:} line, trimmed, as the bytes it came in, so
     * {@link Jjq#parseForeign(byte[], String)} refuses invalid UTF-8; null for any other line.
     */
    private static byte[] sseData(byte[] line) {
        if (!Arrays.equals(line, 0, Math.min(line.length, SSE_DATA.length), SSE_DATA, 0, SSE_DATA.length)) {
            return null;
        }
        int from = SSE_DATA.length;
        int to = line.length;
        // Bytes are signed: a UTF-8 byte (0x80 and up) is negative, and is not whitespace.
        while (from < to && line[from] >= 0 && line[from] <= ' ') from++;
        while (to > from && line[to - 1] >= 0 && line[to - 1] <= ' ') to--;
        return Arrays.copyOfRange(line, from, to);
    }

    static Turn processOpenAiResponsesTurn(InputStream is, Consumer<String> onChunk) throws IOException {
        var usage = Usage.NONE;
        String note = null;
        var textBuf = new StringBuilder();
        var toolCalls = new ArrayList<ToolCall>();
        try (var lines = new ByteLines(is)) {
            byte[] line;
            while ((line = lines.next()) != null) {
                var data = sseData(line);
                if (data == null || data.length == 0) continue;
                if (Arrays.equals(data, SSE_DONE)) break;
                var node = Jjq.parseForeign(data, "the AI provider's stream event");
                var type = node.pathText("type", "");
                switch (type) {
                    case "response.output_text.delta" -> {
                        var delta = node.pathText("delta", null);
                        if (delta != null) {
                            textBuf.append(delta);
                            onChunk.accept(delta);
                        }
                    }
                    case "response.output_item.done" -> {
                        var item = node.getField("item");
                        if ("function_call".equals(item.pathText("type", ""))) {
                            var callId = item.pathText("call_id", item.pathText("id", ""));
                            var name = item.pathText("name", "");
                            var rawArgs = item.pathText("arguments", "").strip();
                            var parsed = rawArgs.isEmpty() ? JqObject.builder(0).build() : parseToolArgs(rawArgs);
                            toolCalls.add(new ToolCall(callId, name, parsed));
                        }
                    }
                    case "response.refusal.done" -> note = REFUSAL_NOTE;
                    case "response.completed", "response.incomplete" -> {
                        var resp = node.getField("response");
                        var reported = resp.getField("usage");
                        if (reported.isObject()) {
                            long cached = Jjq.longOr(reported.getField("input_tokens_details").getField("cached_tokens"), 0);
                            usage = new Usage(Jjq.longOr(reported.getField("input_tokens"), 0) - cached, cached, 0,
                                    Jjq.longOr(reported.getField("output_tokens"), 0));
                        }
                        if ("response.incomplete".equals(type)) {
                            var reason = resp.getField("incomplete_details").pathText("reason", "");
                            note = "content_filter".equals(reason) ? REFUSAL_NOTE : TRUNCATED_NOTE;
                        }
                    }
                    case "response.failed", "error" -> {
                        // An "error" event is the error itself; "response.failed" holds it in its response
                        var err = "error".equals(type) ? node : node.getField("response").getField("error");
                        if (node.getField("error").isObject()) err = node.getField("error");
                        var code = err.pathText("code", "");
                        var message = err.pathText("message", "Unknown error");
                        var described = "API stream error: "
                                + OutputFormat.oneLine(code.isEmpty() ? message : message + " (" + code + ")");
                        // The account's failure, sent after a 200: the status it has as an HTTP answer offers another account
                        throw switch (code) {
                            case "rate_limit_exceeded", "insufficient_quota" -> new ApiError(429, described, false);
                            case "invalid_api_key" -> new ApiError(401, described, false);
                            default -> new IOException(described);
                        };
                    }
                }
            }
        }
        return new Turn(textBuf.toString(), List.copyOf(toolCalls), usage, note);
    }

    static StreamEnd processOpenAiStream(InputStream is, Consumer<String> onChunk) throws IOException {
        var usage = Usage.NONE;
        String finish = "";
        try (var lines = new ByteLines(is)) {
            byte[] line;
            while ((line = lines.next()) != null) {
                var data = sseData(line);
                if (data == null) continue;
                if (Arrays.equals(data, SSE_DONE)) break;
                var node = Jjq.parseForeign(data, "the AI provider's stream event");
                var choice = node.getField("choices").getElement(0);
                var text = choice.getField("delta").pathText("content", null);
                if (text != null) onChunk.accept(text);
                var fr = choice.pathText("finish_reason", null);
                if (fr != null && !fr.isEmpty()) finish = fr;
                var reported = node.getField("usage");
                if (reported.isObject()) {
                    long cached = Jjq.longOr(reported.getField("prompt_tokens_details").getField("cached_tokens"), 0);
                    usage = new Usage(Jjq.longOr(reported.getField("prompt_tokens"), 0) - cached, cached, 0,
                            Jjq.longOr(reported.getField("completion_tokens"), 0));
                }
            }
        }
        var note = switch (finish) {
            case "length" -> TRUNCATED_NOTE;
            case "content_filter" -> REFUSAL_NOTE;
            default -> null;
        };
        return new StreamEnd(usage, note);
    }

    static StreamEnd processStream(InputStream is, Consumer<String> onChunk) throws IOException {
        return processTurn(is, onChunk).streamEnd();
    }

    static Turn processTurn(InputStream is, Consumer<String> onChunk) throws IOException {
        boolean inTextBlock = false;
        boolean inToolBlock = false;
        boolean inThinkingBlock = false;
        String toolId = "";
        String toolName = "";
        JqValue toolInitialInput = null;
        var toolArgs = new StringBuilder();
        var thinkingText = new StringBuilder();
        var thinkingSignature = new StringBuilder();
        var textBuf = new StringBuilder();
        var toolCalls = new ArrayList<ToolCall>();
        var blockText = new StringBuilder();
        var contentBlocks = new ArrayList<JqObject>();
        String stopReason = "";
        var usage = Usage.NONE;
        try (var lines = new ByteLines(is)) {
            byte[] line;
            while ((line = lines.next()) != null) {
                var data = sseData(line);
                if (data == null) continue;
                if (Arrays.equals(data, SSE_DONE)) break;

                var node = Jjq.parseForeign(data, "the AI provider's stream event");
                var type = node.pathText("type", "");

                switch (type) {
                    case "message_start":
                        usage = withUsage(usage, node.getField("message").getField("usage"));
                        break;
                    case "message_delta":
                        usage = withUsage(usage, node.getField("usage"));
                        stopReason = node.getField("delta").pathText("stop_reason", stopReason);
                        break;
                    case "content_block_start":
                        var block = node.getField("content_block");
                        var blockType = block.pathText("type", "");
                        inTextBlock = "text".equals(blockType);
                        inToolBlock = "tool_use".equals(blockType);
                        inThinkingBlock = "thinking".equals(blockType);
                        if (inTextBlock) {
                            blockText.setLength(0);
                        } else if (inToolBlock) {
                            toolId = block.pathText("id", "");
                            toolName = block.pathText("name", "");
                            toolInitialInput = block.getField("input");
                            toolArgs.setLength(0);
                        } else if (inThinkingBlock) {
                            thinkingText.setLength(0);
                            thinkingSignature.setLength(0);
                            var initialThinking = block.pathText("thinking", null);
                            if (initialThinking != null) thinkingText.append(initialThinking);
                            var initialSig = block.pathText("signature", null);
                            if (initialSig != null) thinkingSignature.append(initialSig);
                        } else if ("redacted_thinking".equals(blockType) && block instanceof JqObject obj) {
                            contentBlocks.add(obj);
                        }
                        break;
                    case "content_block_delta":
                        var delta = node.getField("delta");
                        if (inTextBlock) {
                            var text = delta.pathText("text", null);
                            if (text != null) {
                                blockText.append(text);
                                textBuf.append(text);
                                onChunk.accept(text);
                            }
                        } else if (inToolBlock) {
                            var partial = delta.pathText("partial_json", null);
                            if (partial != null) toolArgs.append(partial);
                        } else if (inThinkingBlock) {
                            var thought = delta.pathText("thinking", null);
                            if (thought != null) thinkingText.append(thought);
                            var sig = delta.pathText("signature", null);
                            if (sig != null) thinkingSignature.append(sig);
                        }
                        break;
                    case "content_block_stop":
                        if (inTextBlock) {
                            // Anthropic refuses a request that holds a blank text block
                            if (!blockText.toString().isBlank()) {
                                contentBlocks.add(JqObject.builder(2)
                                        .put("type", "text").put("text", blockText.toString()).build());
                            }
                        } else if (inToolBlock) {
                            var raw = toolArgs.toString().strip();
                            JqValue parsed = !raw.isEmpty() ? parseToolArgs(raw)
                                    : (toolInitialInput != null && toolInitialInput.isObject()
                                            ? toolInitialInput : JqObject.builder(0).build());
                            toolCalls.add(new ToolCall(toolId, toolName, parsed));
                            contentBlocks.add(JqObject.builder(4).put("type", "tool_use")
                                    .put("id", toolId).put("name", toolName).put("input", parsed).build());
                            inToolBlock = false;
                            toolInitialInput = null;
                        } else if (inThinkingBlock) {
                            var tb = JqObject.builder(3)
                                    .put("type", "thinking")
                                    .put("thinking", thinkingText.toString());
                            if (!thinkingSignature.isEmpty()) {
                                tb.put("signature", thinkingSignature.toString());
                            }
                            contentBlocks.add(tb.build());
                            inThinkingBlock = false;
                        }
                        inTextBlock = false;
                        break;
                    case "error":
                        var errMsg = node.getField("error").pathText("message", "Unknown error");
                        throw new IOException("API stream error: " + OutputFormat.oneLine(errMsg));
                }
            }
        }
        var note = switch (stopReason) {
            case "refusal" -> REFUSAL_NOTE;
            case "max_tokens", "model_context_window_exceeded" -> TRUNCATED_NOTE;
            default -> null;
        };
        return new Turn(textBuf.toString(), List.copyOf(toolCalls), List.copyOf(contentBlocks), usage, note);
    }

    private static JqValue parseToolArgs(String raw) {
        try {
            var parsed = Jjq.parseForeign(raw.getBytes(StandardCharsets.UTF_8), "the AI model's tool arguments");
            return parsed.isObject() ? parsed : JqObject.builder(0).build();
        } catch (IllegalArgumentException e) {
            return JqObject.builder(0).build();
        }
    }

    /**
     * Folds a Messages API {@code usage} object into {@code usage}. {@code message_start}
     * carries the input counts and {@code message_delta} the final output count (and may
     * repeat the input counts), so each field keeps the latest value it was given.
     */
    static Usage withUsage(Usage usage, JqValue reported) {
        if (!reported.isObject()) return usage;
        return new Usage(
                Jjq.longOr(reported.getField("input_tokens"), usage.inputTokens()),
                Jjq.longOr(reported.getField("cache_read_input_tokens"), usage.cacheReadTokens()),
                Jjq.longOr(reported.getField("cache_creation_input_tokens"), usage.cacheWriteTokens()),
                Jjq.longOr(reported.getField("output_tokens"), usage.outputTokens()));
    }

    /** How long gcloud may take to print a token: a refresh asks Google, in a second or two. */
    private static final Duration GCLOUD_LIMIT = Duration.ofSeconds(15);
    /** The most of gcloud's output kept: a token, or an error of a few lines. */
    private static final int GCLOUD_OUTPUT = 64 * 1024;

    private static String getGcloudAccessToken() throws IOException {
        var outcome = Subprocess.command(List.of("gcloud", "auth", "print-access-token"))
                .timeout(GCLOUD_LIMIT).noInput().capture(GCLOUD_OUTPUT, GCLOUD_OUTPUT).run();
        var exited = switch (outcome) {
            case Subprocess.Outcome.Exited e -> e;
            case Subprocess.Outcome.TimedOut t -> throw new IOException("gcloud auth print-access-token timed out");
            case Subprocess.Outcome.Interrupted i -> throw new IOException("Interrupted while getting GCP token");
            case Subprocess.Outcome.Cancelled c -> throw new IOException("gcloud auth print-access-token was cancelled");
            case Subprocess.Outcome.FailedToStart f -> throw f.cause();
        };
        if (exited.code() != 0) {
            throw new IOException("gcloud auth print-access-token failed: "
                    + exited.out().stderr());
        }
        var stdout = exited.out().stdout().forParsing().strip();
        if (stdout.isBlank()) {
            throw new IOException("gcloud returned an empty token. Run 'gcloud auth login'.");
        }
        return stdout;
    }

    /**
     * Renders an error response as a diagnosable one-liner. Providers sometimes answer with a
     * deliberately unhelpful {@code message} (an OAuth token used outside Claude Code returns a
     * bare "Error"), so the error type and request id carry the signal and must survive. The
     * provider wrote all of it, so it goes through {@link OutputFormat#oneLine}: it cannot drive
     * the terminal it is shown on.
     */
    static String describeError(int status, byte[] bytes) {
        var detail = new StringBuilder("API error (").append(status);
        String message = null;
        try {
            var tree = Jjq.parseForeign(bytes, "the AI provider's error");
            message = tree.getField("error").pathText("message", null);
            var type = tree.getField("error").pathText("type", null);
            if (type != null) detail.append(", ").append(type);
            var requestId = tree.pathText("request_id", null);
            if (requestId != null) detail.append(", ").append(requestId);
        } catch (RuntimeException e) {
            // Not JSON -- fall through and report the raw body below.
        }
        detail.append("): ");
        var body = new String(bytes, StandardCharsets.UTF_8);
        if (message != null && !message.isBlank()) {
            detail.append(message);
        } else if (!body.isBlank()) {
            detail.append(body.codePointCount(0, body.length()) > 200
                    ? body.substring(0, body.offsetByCodePoints(0, 200)) + "..." : body);
        } else {
            detail.append("no response body");
        }
        return OutputFormat.oneLine(detail.toString());
    }

    /** The most of an error's body read: a provider's error is a few hundred bytes of JSON. */
    private static final int MAX_ERROR_BYTES = 64 * 1024;

    /**
     * The answer's body. The request's timeout ends once the headers arrive, so the body is read
     * through {@link StallLimited}, which allows each wait for more of it the same time.
     */
    static InputStream sendStream(HttpRequest request) throws IOException {
        try {
            var response = client().send(request, HttpResponse.BodyHandlers.ofInputStream());
            var body = new StallLimited(response.body(), request.timeout().orElse(HELP.timeout()));
            if (response.statusCode() >= 400) {
                try (body) {
                    var bytes = errorBody(body);
                    throw new ApiError(response.statusCode(), describeError(response.statusCode(), bytes),
                            new String(bytes, StandardCharsets.UTF_8).contains("API_KEY_INVALID"));
                }
            }
            return body;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Request interrupted", e);
        }
    }

    /**
     * What arrived of an error's body, at most {@link #MAX_ERROR_BYTES}. A body that stalls or
     * breaks off ends there: the status is known, and says whether the account or its key failed.
     */
    private static byte[] errorBody(InputStream body) {
        var arrived = new ByteArrayOutputStream();
        var buffer = new byte[8192];
        try {
            int n;
            while (arrived.size() < MAX_ERROR_BYTES
                    && (n = body.read(buffer, 0, Math.min(buffer.length, MAX_ERROR_BYTES - arrived.size()))) >= 0) {
                arrived.write(buffer, 0, n);
            }
        } catch (IOException ignored) {
            // The status and what arrived before are reported
        }
        return arrived.toByteArray();
    }

    /**
     * A response body whose read fails when nothing arrives within {@code limit} (#3622). Only the
     * wait for the provider counts, never the time the caller takes between two reads.
     */
    private static final class StallLimited extends InputStream {
        private final InputStream body;
        private final Duration limit;

        StallLimited(InputStream body, Duration limit) {
            this.body = body;
            this.limit = limit;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            var arrived = new CompletableFuture<Void>();
            // Closing the body is what ends a read blocked on it
            arrived.orTimeout(limit.toMillis(), TimeUnit.MILLISECONDS).whenComplete((v, stalled) -> {
                if (stalled != null) closeQuietly();
            });
            int n;
            try {
                n = body.read(b, off, len);
            } catch (IOException e) {
                throw arrived.complete(null) ? e : stalled();
            }
            if (!arrived.complete(null)) throw stalled();
            return n;
        }

        @Override
        public int read() throws IOException {
            var one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        private IOException stalled() {
            return new IOException("The AI provider sent nothing for " + limit.toSeconds()
                    + " s, so isx stopped waiting for the rest of its answer");
        }

        private void closeQuietly() {
            try {
                body.close();
            } catch (IOException ignored) {
                // The read it was to end reports the stall
            }
        }

        @Override
        public void close() throws IOException {
            body.close();
        }
    }
}
