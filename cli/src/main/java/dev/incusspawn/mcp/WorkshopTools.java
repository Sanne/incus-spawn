package dev.incusspawn.mcp;

import dev.incusspawn.config.AccountResolver;
import dev.incusspawn.config.AccountSelection;
import dev.incusspawn.config.CredentialCheck;
import dev.incusspawn.config.EnvEntry;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.config.TemplateFinding;
import dev.incusspawn.config.TemplateReach;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolDefValidator;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.Report;
import dev.incusspawn.workshop.DestinationPolicy;
import dev.incusspawn.workshop.OverlayValidator;
import dev.incusspawn.workshop.StagingStore;
import dev.incusspawn.workshop.WorkshopManifest;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import dev.incusspawn.workshop.WorkshopManifest.Operation;
import dev.incusspawn.workshop.WorkshopManifest.PendingReadRequest;
import dev.incusspawn.workshop.WorkshopManifest.ReadTier;
import dev.incusspawn.workshop.WorkshopManifest.StagedEntry;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The tools of the workshop server (#3338): what an agent in an {@code isx workshop} instance may
 * read of the host, and the staging of its proposals.
 *
 * <p>Always readable: the documentation and schemas isx ships, the built-in templates and tools,
 * and the names of the credential namespaces and their accounts. A user or {@code searchPaths}
 * definition is read only as far as the session's grant goes ({@link ReadTier}, and the per-file
 * allowlist a person approved for that very file), and its text is scrubbed of anything shaped
 * like a credential before it leaves the host. A read past the grant is refused and recorded as a
 * request the person answers in {@code isx workshop review}.
 *
 * <p>Nothing here writes a host file but the session's own manifest, through {@link StagingStore},
 * and nothing applies, builds or branches: the person's review on the host does
 * ({@code WorkshopNoWritePathTest}). {@code config.yaml} and {@code mcp.yaml} are read only for
 * what the checks need, and never returned.
 */
final class WorkshopTools {

    /** The largest definition file a read returns, as the staging store's own cap on a staged file. */
    static final int MAX_READ_BYTES = StagingStore.DEFAULT_MAX_ENTRY_BYTES;
    private static final int MAX_REASON_CHARS = 1000;

    /** The longest {@code wait_for_read_answer}, within the deadline isx gives this server in Codex and Antigravity CLI ({@code McpClientRegistration.CALL_TIMEOUT_SECONDS}). */
    static final Duration READ_ANSWER_LIMIT = Duration.ofMinutes(10);
    /** How often that wait reads the session, and reports progress, which starts Pi's deadline again. */
    private static final long READ_ANSWER_POLL_MS = 1000;

    private static final String HOW_TO_APPROVE = "Tell the user what you want to read and why: they can allow it "
            + "with isx workshop review in another terminal, or in the review that opens when they exit you.";

    private final WorkshopBinding binding;
    private final InstanceBackend backend;
    private final StagingStore store;
    private final Supplier<WorkshopDocs> docs;
    private final Duration readAnswerLimit;
    /**
     * The read requests this server refused and recorded that the user has not answered as far
     * as the agent knows, by kind and name (#3484): the next result after an answer says it.
     */
    private final Map<String, Waiting> waiting = new LinkedHashMap<>();

    /** A read request the agent waits on: the file the host recorded for it. */
    private record Waiting(DefinitionKind kind, String name, Path path) {
        String what() {
            return "the " + kind.wireName() + " '" + name + "'";
        }

        JqObject.Builder json() {
            return JqObject.builder(3).put("kind", kind.wireName()).put("name", name);
        }
    }

    /** What the user answered to one read request. */
    private record Answer(Waiting request, boolean allowed) {
        String line() {
            return allowed
                    ? "The user allowed your read of " + request.what() + ": read_" + request.kind().wireName() + " reads it now."
                    : "The user declined your read of " + request.what() + ": carry on without it, or ask the user why.";
        }
    }

    WorkshopTools(WorkshopBinding binding, InstanceBackend backend, StagingStore store, Supplier<WorkshopDocs> docs) {
        this(binding, backend, store, docs, READ_ANSWER_LIMIT);
    }

    /** {@code readAnswerLimit} is shorter than {@link #READ_ANSWER_LIMIT} only in a test. */
    WorkshopTools(WorkshopBinding binding, InstanceBackend backend, StagingStore store, Supplier<WorkshopDocs> docs,
                  Duration readAnswerLimit) {
        this.binding = binding;
        this.backend = backend;
        this.store = store;
        this.docs = docs;
        this.readAnswerLimit = readAnswerLimit;
    }

    /** What one call reads of the host, at most once: config, live definitions, tools, the session. */
    private final class Host {
        final SpawnConfig config = SpawnConfig.load();
        final List<String> searchPaths = config.getSearchPaths();
        private Map<String, ImageDef> defs;
        private ToolDefLoader tools;
        private WorkshopManifest manifest;
        private Map<String, String> secrets;
        /** What a check of this call reads ({@link #validate}), once. */
        Map<String, ImageDef> checkDefs;
        ToolDefLoader checkTools;
        /** Tools the session may list but not read, which a check reads as unknown. */
        final Set<String> listedOnlyTools = new HashSet<>();

        Map<String, ImageDef> defs() {
            if (defs == null) defs = ImageDef.loadTrusted(searchPaths, ignored -> {});
            return defs;
        }

        ToolDefLoader tools() {
            if (tools == null) tools = ToolDefLoader.withoutProjectTools(searchPaths).withoutReportingWarnings();
            return tools;
        }

        WorkshopManifest manifest() {
            if (manifest == null) manifest = loadManifest();
            return manifest;
        }

        DestinationPolicy policy() {
            return DestinationPolicy.of(config);
        }

        /** The host's own credential values, each to be redacted wherever a definition holds it. */
        Map<String, String> secrets() {
            if (secrets == null) {
                var values = new HashMap<String, String>();
                SecretRedactor.redactConfig(config).secretValues().keySet().forEach(v -> values.put(v, "host-credential"));
                secrets = values;
            }
            return secrets;
        }
    }

    private WorkshopManifest loadManifest() {
        try {
            return store.loadRequired(binding.sessionId());
        } catch (NoSuchFileException e) {
            throw new ToolError(ToolError.Code.REFUSED, "This workshop session has ended: the host discarded it. "
                    + "Ask the user to start isx workshop again.");
        } catch (IOException | RuntimeException e) {
            throw new ToolError(ToolError.Code.UNAVAILABLE, "isx could not read this workshop session ("
                    + OutputFormat.oneLine(String.valueOf(e.getMessage())) + ")");
        }
    }

    List<McpTool> all() {
        var tools = new ArrayList<McpTool>();
        List.of(searchDocs(), readDoc(), listTemplates(), readTemplate(), listTools(), readTool(),
                listAccounts(), validateTemplate(), stageTemplate(), stageDeleteTemplate(), validateTool(), stageTool(),
                stageDeleteTool(), listStaged(), unstage()).forEach(t -> tools.add(tellingAnswers(t)));
        // It reports the answers itself: one told after its own result would contradict its structured content
        tools.add(waitForReadAnswer());
        return List.copyOf(tools);
    }

    /**
     * {@code tool}, whose result, a refusal's included, ends with the user's answers to the read
     * requests the agent waits on, so the agent learns of a grant without the user relaying it.
     */
    private McpTool tellingAnswers(McpTool tool) {
        return new McpTool(tool.name(), tool.description(), tool.inputSchema(), tool.outputSchema(), tool.annotations(),
                (args, ctx) -> {
                    ToolResult result;
                    try {
                        result = tool.handler().call(args, ctx);
                    } catch (ToolError e) {
                        var answers = answers(ctx);
                        if (answers.isEmpty()) throw e;
                        throw new ToolError(e.code, e.getMessage() + "\n\n" + answers, e);
                    }
                    var answers = answers(ctx);
                    return answers.isEmpty() ? result
                            : new ToolResult(result.text() + "\n\n" + answers, result.structured(), result.error());
                });
    }

    /**
     * One line for each read request the user answered since the agent last heard of it. "" when
     * there is none, and without reading the session when nothing waits.
     */
    private String answers(ToolContext ctx) {
        var asked = waiting();
        if (asked.isEmpty()) return "";
        WorkshopManifest manifest;
        try {
            manifest = store.loadRequired(binding.sessionId());
        } catch (IOException | RuntimeException e) {
            // The call's own result says what is wrong with the session
            return "";
        }
        return lines(answersIn(manifest, asked).stream().filter(a -> tell(a, ctx)).toList());
    }

    private static String lines(List<Answer> answers) {
        return answers.stream().map(Answer::line).collect(Collectors.joining("\n"));
    }

    private List<Waiting> waiting() {
        synchronized (waiting) {
            return List.copyOf(waiting.values());
        }
    }

    /**
     * The answers {@code manifest} holds to the requests in {@code asked}: allowed when the session
     * may now read the file whole, declined when the request is gone without that. {@code asked} is
     * {@link #waiting()} from before {@code manifest} was read: a request another call recorded
     * since is missing from it, and would read as declined.
     */
    private static List<Answer> answersIn(WorkshopManifest manifest, Collection<Waiting> asked) {
        var answers = new ArrayList<Answer>();
        for (var w : asked) {
            var allowed = grant(manifest, w.kind(), w.name(), w.path()) == Grant.FULL;
            if (allowed || manifest.pendingReadRequests().stream()
                    .noneMatch(p -> p.kind() == w.kind() && p.name().equals(w.name()))) {
                answers.add(new Answer(w, allowed));
            }
        }
        return answers;
    }

    /**
     * Marks {@code answer} told by the result of the call {@code ctx} is of. Whether it was untold
     * until now. A cancelled call's result reaches nobody, so its answer is untold again, whether
     * the cancel came before this or comes after it.
     */
    private boolean tell(Answer answer, ToolContext ctx) {
        var request = answer.request();
        var key = key(request.kind(), request.name());
        synchronized (waiting) {
            if (!waiting.remove(key, request)) return false;
        }
        ctx.onCancel(() -> {
            synchronized (waiting) {
                waiting.putIfAbsent(key, request);
            }
        });
        return true;
    }

    private static String key(DefinitionKind kind, String name) {
        return kind.wireName() + ":" + name;
    }

    // ---- Documentation ----

    private McpTool searchDocs() {
        var hit = Schema.object()
                .string("doc", "The page, to pass to read_doc", true)
                .string("heading", "The section's heading, to pass to read_doc", true)
                .string("snippet", "The line the first word was found on", true);
        return new McpTool("search_docs",
                "Search the isx documentation and the template and tool schemas this isx ships. "
                        + "Returns the sections holding every word of the query, or, when there is no such "
                        + "section, those holding most of the words, best first; read one with read_doc.",
                Schema.object()
                        .string("query", "Words to find, such as 'prime repos' or 'host-resources'", true)
                        .integer("limit", "How many sections to return, at most " + WorkshopDocs.MAX_HITS, false)
                        .build(),
                Schema.object().list("results", null, true, hit).build(),
                McpTool.annotations(true, false, true),
                (args, ctx) -> {
                    var query = args.requireString("query");
                    var limit = args.integer("limit");
                    var list = JqArray.arrayBuilder();
                    for (var h : docs.get().search(query, limit == null ? 8 : limit)) {
                        list.add(JqObject.builder(3).put("doc", h.doc()).put("heading", h.heading())
                                .put("snippet", h.snippet()).build());
                    }
                    return ToolResult.json(JqObject.builder(1).put("results", list.build()).build());
                });
    }

    private McpTool readDoc() {
        var page = Schema.object()
                .string("doc", null, true)
                .stringList("headings", "Its top headings", true);
        return new McpTool("read_doc",
                "Read a page of the isx documentation, or one section of it, or a schema "
                        + "('schema/template.json', 'schema/tool.json'). Without doc it lists the pages.",
                Schema.object()
                        .string("doc", "The page, as search_docs names it: 'docs/TEMPLATES.md', 'schema/template.json'", false)
                        .string("heading", "Read only the section under this heading, after its parent when the page "
                                + "repeats it: 'Gemini CLI > Parameters'", false)
                        .integer("offset", "Where to go on reading from: the next_offset of the previous read", false)
                        .build(),
                Schema.object()
                        .string("doc", null, false)
                        .string("heading", null, false)
                        .string("text", null, false)
                        .integer("next_offset", "Present when the text was cut: pass it as offset to read on", false)
                        .list("pages", "Every page, when doc was left out", false, page)
                        .build(),
                McpTool.annotations(true, false, true),
                (args, ctx) -> {
                    var doc = args.string("doc");
                    if (doc == null || doc.isBlank()) {
                        var pages = JqArray.arrayBuilder();
                        docs.get().contents().forEach((name, headings) -> {
                            var list = JqArray.arrayBuilder();
                            headings.forEach(list::add);
                            pages.add(JqObject.builder(2).put("doc", name).put("headings", list.build()).build());
                        });
                        return ToolResult.json(JqObject.builder(1).put("pages", pages.build()).build());
                    }
                    var offset = args.integer("offset");
                    var read = docs.get().read(doc.strip(), args.string("heading"), offset == null ? 0 : offset);
                    if (read == null) {
                        var same = docs.get().sameHeading(doc.strip(), args.string("heading"));
                        if (!same.isEmpty()) {
                            throw new ToolError(ToolError.Code.INVALID_ARGUMENT, "Several sections of '"
                                    + OutputFormat.oneLine(doc) + "' have that heading. Pass one of these as heading: '"
                                    + String.join("', '", same) + "'.");
                        }
                        throw new ToolError(ToolError.Code.NOT_FOUND, "There is no page '" + OutputFormat.oneLine(doc)
                                + "'" + (args.string("heading") == null ? "" : " with that heading")
                                + ". read_doc without doc lists the pages, and search_docs finds a section.");
                    }
                    var out = JqObject.builder(4).put("doc", read.doc());
                    if (read.heading() != null) out.put("heading", read.heading());
                    out.put("text", read.text());
                    if (read.nextOffset() != null) out.put("next_offset", (long) read.nextOffset());
                    return ToolResult.json(out.build());
                });
    }

    // ---- Templates ----

    private McpTool listTemplates() {
        var template = Schema.object()
                .string("name", null, true)
                .choice("layer", "Where the host reads it from", true, "built-in", "user", "search-path")
                .string("description", null, true)
                .string("parent", null, false)
                .stringList("chain", "Its inheritance chain, the root first and this template last", true)
                .stringList("tools", "The tools its chain installs", true)
                .bool("built", "Whether the host has built it; absent when isx could not ask Incus", false)
                .choice("access", "What read_template may read of it: 'full' its file, 'metadata' only this entry", true,
                        "full", "metadata")
                .bool("overridden", "A built-in the host reads from a file of the user's that this session may not see", false)
                .bool("overrides_builtin", "A file of the user's in place of the built-in of the same name", false);
        return new McpTool("list_templates",
                "List the templates defined on the host, with their inheritance and whether each is built. "
                        + "Built-in templates are always listed; the user's own only as far as this session may read them.",
                Schema.object().build(),
                Schema.object()
                        .choice("read_tier", "What the user lets this session read of their own definitions", true,
                                "builtin", "metadata", "full")
                        .list("templates", null, true, template)
                        .integer("hidden", "How many of the user's templates this session may not list", true)
                        .list("destinations", "Where stage_template may create a template", true, destinationSchema())
                        .build(),
                McpTool.annotations(true, false, true),
                (args, ctx) -> listTemplatesResult());
    }

    private static Schema destinationSchema() {
        return Schema.object()
                .string("directory", null, true)
                .choice("layer", null, true, "user", "search-path")
                .bool("default", "Where a create goes when it leaves destination out", true);
    }

    private ToolResult listTemplatesResult() {
        var host = new Host();
        var manifest = host.manifest();
        var defs = host.defs();
        Map<String, Map<String, String>> instances;
        try {
            instances = backend.instances();
        } catch (RuntimeException e) {
            instances = null;
        }
        var list = JqArray.arrayBuilder();
        int hidden = 0;
        var names = new LinkedHashSet<String>(ImageDef.builtinNames());
        names.addAll(defs.keySet());
        for (var name : names) {
            var live = defs.get(name);
            var builtin = ImageDef.loadBuiltinByName(name);
            ImageDef shown;
            String access;
            boolean overridden = false;
            if (live == null || live.isBuiltIn()) {
                shown = live != null ? live : builtin;
                access = "full";
            } else {
                var grant = grant(manifest, DefinitionKind.TEMPLATE, name, sourceOf(live));
                if (grant == Grant.NONE) {
                    if (builtin == null) {
                        hidden++;
                        continue;
                    }
                    shown = builtin;
                    access = "full";
                    overridden = true;
                } else {
                    shown = live;
                    access = grant == Grant.FULL ? "full" : "metadata";
                }
            }
            if (shown == null) continue;
            var chainDefs = overridden ? builtinChain(shown) : ImageDef.chain(shown, visibleDefs(host));
            var chain = JqArray.arrayBuilder();
            var tools = new LinkedHashSet<String>();
            for (var d : chainDefs) {
                chain.add(d.getName());
                d.getTools().forEach(ref -> tools.add(ref.getName()));
            }
            var toolList = JqArray.arrayBuilder();
            tools.forEach(toolList::add);
            var node = JqObject.builder(10)
                    .put("name", name)
                    .put("layer", overridden ? "built-in" : layerOf(shown))
                    .put("description", scrub(Objects.requireNonNullElse(shown.getDescription(), ""), host));
            if (shown.getParent() != null) node.put("parent", shown.getParent());
            node.put("chain", chain.build()).put("tools", toolList.build());
            if (instances != null) {
                var config = instances.get(name);
                node.put("built", config != null && Metadata.TYPE_BASE.equals(config.get(Metadata.TYPE)));
            }
            node.put("access", access);
            if (overridden) node.put("overridden", true);
            if (!shown.isBuiltIn() && builtin != null) node.put("overrides_builtin", true);
            list.add(node.build());
        }
        var destinations = JqArray.arrayBuilder();
        for (var d : destinations(host, manifest, DefinitionKind.TEMPLATE)) destinations.add(d);
        var result = JqObject.builder(4)
                .put("read_tier", manifest.readTier().wireName())
                .put("templates", list.build())
                .put("hidden", (long) hidden)
                .put("destinations", destinations.build())
                .build();
        audit("list_templates", "tier=" + manifest.readTier().wireName() + " hidden=" + hidden, "ok");
        return hidden == 0 ? ToolResult.json(result)
                : ToolResult.json(result, hidden + " of the user's templates are not listed. " + HOW_TO_APPROVE);
    }

    /**
     * The live definitions as this session may see them: a file of the user's it may not read is
     * replaced by the built-in of its name, or left out when there is none, so a chain never names
     * a hidden ancestor or lists its tools.
     */
    private static Map<String, ImageDef> visibleDefs(Host host) {
        var visible = new LinkedHashMap<String, ImageDef>();
        var manifest = host.manifest();
        host.defs().forEach((name, def) -> {
            if (def.isBuiltIn() || grant(manifest, DefinitionKind.TEMPLATE, name, sourceOf(def)) != Grant.NONE) {
                visible.put(name, def);
                return;
            }
            var builtin = ImageDef.loadBuiltinByName(name);
            if (builtin != null) visible.put(name, builtin);
        });
        return visible;
    }

    /** A built-in's chain of built-ins: what the host would read for it without the user's files. */
    private static List<ImageDef> builtinChain(ImageDef builtin) {
        var chain = new ArrayList<ImageDef>();
        var seen = new LinkedHashSet<String>();
        for (var d = builtin; d != null && seen.add(d.getName()); d = d.getParent() == null ? null : ImageDef.loadBuiltinByName(d.getParent())) {
            chain.addFirst(d);
        }
        return chain;
    }

    /**
     * The trusted directories a create may name. Below the {@code metadata} tier a session sees
     * only the default one, so the {@code searchPaths} of config.yaml stay unseen.
     */
    private List<JqObject> destinations(Host host, WorkshopManifest manifest, DefinitionKind kind) {
        var out = new ArrayList<JqObject>();
        var policy = host.policy();
        DestinationPolicy.TrustedDestination fallback;
        try {
            fallback = policy.defaultDestination(kind);
        } catch (RuntimeException e) {
            fallback = null;
        }
        for (var d : policy.trustedDestinations(kind)) {
            if (!d.writable()) continue;
            var isDefault = fallback != null && fallback.realDirectory().equals(d.realDirectory());
            // Below metadata only the default, and only when it is the user's own directory: a
            // default the person set to a searchPaths directory stays unseen like the others
            if (manifest.readTier() == ReadTier.BUILTIN
                    && (!isDefault || d.layer() != DestinationPolicy.Layer.USER)) continue;
            out.add(JqObject.builder(3)
                    .put("directory", d.directory().toString())
                    .put("layer", d.layer() == DestinationPolicy.Layer.USER ? "user" : "search-path")
                    .put("default", isDefault)
                    .build());
        }
        return out;
    }

    private McpTool readTemplate() {
        return new McpTool("read_template",
                "Read a template's YAML as the host has it. A built-in always; one of the user's only when this session may, "
                        + "and with anything shaped like a credential replaced by a marker. When it may not, the call is refused "
                        + "and a read request is recorded for the user to answer.",
                Schema.object()
                        .string("name", null, true)
                        .bool("builtin", "Read the built-in of this name as isx ships it, even where a file of the user's replaces it")
                        .string("reason", "Why you need it, shown to the user with a read request", false)
                        .build(),
                definitionSchema(),
                McpTool.annotations(true, false, true),
                (args, ctx) -> readDefinition(DefinitionKind.TEMPLATE, args));
    }

    private static JqObject definitionSchema() {
        var redaction = Schema.object()
                .string("kind", "What was redacted, as its marker names it", true)
                .integer("count", null, true);
        return Schema.object()
                .string("name", null, true)
                .choice("layer", null, true, "built-in", "user", "search-path")
                .string("yaml", "Its file; absent for a tool isx defines in Java", false)
                .string("description", null, false)
                .stringList("chain", "A template's inheritance chain, the root first", false)
                .bool("overrides_builtin", "A file of the user's in place of the built-in of the same name", false)
                .list("redacted", "What was replaced by a marker before the text left the host", true, redaction)
                .build();
    }

    private ToolResult readDefinition(DefinitionKind kind, McpTool.Args args) {
        var name = requireName(kind, args.requireString("name"));
        var reason = args.string("reason");
        var host = new Host();
        if (kind == DefinitionKind.TEMPLATE) {
            var builtin = ImageDef.loadBuiltinByName(name);
            var live = host.defs().get(name);
            if (args.bool("builtin") || (live != null && live.isBuiltIn())) {
                if (builtin == null) throw notFound(kind, name, host);
                var out = JqObject.builder(5).put("name", name).put("layer", "built-in")
                        .put("yaml", builtinResource(ImageDef.RESOURCE_DIR + ImageDef.builtinFilenameFor(name)))
                        .put("chain", names(builtinChain(builtin)))
                        .put("redacted", JqArray.arrayBuilder().build());
                audit("read_template", name + " built-in", "allowed");
                return ToolResult.json(out.build());
            }
            if (live == null) throw notFound(kind, name, host);
            var source = sourceOf(live);
            requireFull(host, kind, name, source, layerOf(live), reason, "read_template");
            var text = readSource(source);
            var scrubbed = scrubDefinition(text, live.getEnv(), List.of(), host, "read_template", name);
            var out = JqObject.builder(6).put("name", name).put("layer", layerOf(live))
                    .put("yaml", scrubbed.text())
                    .put("chain", names(ImageDef.chain(live, visibleDefs(host))));
            if (builtin != null) out.put("overrides_builtin", true);
            out.put("redacted", redactions(scrubbed));
            return ToolResult.json(out.build());
        }
        var java = ToolDefLoader.CDI_TOOLS.stream().filter(t -> t.name().equals(name)).findFirst().orElse(null);
        var builtinFile = ToolDefLoader.builtinToolFilename(name);
        var source = host.tools().getSource(name);
        var userFile = host.tools().find(name) != null && !"built-in".equals(source);
        if (args.bool("builtin") || !userFile) {
            if (builtinFile != null) {
                audit("read_tool", name + " built-in", "allowed");
                return ToolResult.json(JqObject.builder(3).put("name", name).put("layer", "built-in")
                        .put("yaml", builtinResource(ToolDefLoader.RESOURCE_DIR + builtinFile))
                        .put("redacted", JqArray.arrayBuilder().build()).build());
            }
            if (java != null) {
                audit("read_tool", name + " built-in", "allowed");
                return ToolResult.json(JqObject.builder(3).put("name", name).put("layer", "built-in")
                        .put("description", Objects.requireNonNullElse(java.description(), ""))
                        .put("redacted", JqArray.arrayBuilder().build()).build(),
                        "isx defines this tool in Java, so it has no YAML: a template names it under 'tools:', with the "
                                + "parameters docs/TOOLS.md lists for it.");
            }
            throw notFound(kind, name, host);
        }
        var path = Path.of(source);
        var layer = layerOfPath(path);
        requireFull(host, kind, name, path, layer, reason, "read_tool");
        var text = readSource(path);
        List<EnvEntry> env = List.of();
        List<String> declared = List.of();
        try {
            var def = ToolDef.loadFromStream(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
            env = def.getEnv();
            if (def.getProxy() != null) {
                declared = def.getProxy().getPlaceholders().stream().map(ToolDef.PlaceholderDef::getEnv).toList();
            }
        } catch (IOException | RuntimeException e) {
            // Unparsed, it is still scrubbed of every credential shape and of the host's own values
        }
        var scrubbed = scrubDefinition(text, env, declared, host, "read_tool", name);
        var out = JqObject.builder(5).put("name", name).put("layer", layer).put("yaml", scrubbed.text());
        if (builtinFile != null || java != null) out.put("overrides_builtin", true);
        out.put("redacted", redactions(scrubbed));
        return ToolResult.json(out.build());
    }

    // ---- Tools ----

    private McpTool listTools() {
        var tool = Schema.object()
                .string("name", null, true)
                .choice("layer", null, true, "built-in", "user", "search-path")
                .string("description", null, true)
                .choice("defined_in", "'java' for a tool isx defines in code, which read_tool describes but has no YAML of",
                        true, "yaml", "java")
                .choice("access", null, true, "full", "metadata")
                .bool("overridden", "A built-in the host reads from a file of the user's that this session may not see", false)
                .bool("overrides_builtin", "A file of the user's in place of the built-in of the same name", false);
        return new McpTool("list_tools",
                "List the tools a template may name under 'tools:'. Built-in tools are always listed; "
                        + "the user's own only as far as this session may read them.",
                Schema.object().build(),
                Schema.object()
                        .choice("read_tier", null, true, "builtin", "metadata", "full")
                        .list("tools", null, true, tool)
                        .integer("hidden", "How many of the user's tool files this session may not list. A template it may read can still name such a tool", true)
                        .list("destinations", "Where stage_tool may create a tool", true, destinationSchema())
                        .build(),
                McpTool.annotations(true, false, true),
                (args, ctx) -> listToolsResult());
    }

    private ToolResult listToolsResult() {
        var host = new Host();
        var manifest = host.manifest();
        var loader = host.tools();
        var setups = loader.allToolSetups();
        var javaNames = ToolDefLoader.CDI_TOOLS.stream().map(t -> t.name()).toList();
        var list = JqArray.arrayBuilder();
        int hidden = 0;
        var names = new LinkedHashSet<String>(javaNames);
        names.addAll(ToolDefLoader.builtinToolNames());
        names.addAll(setups.keySet());
        for (var name : names) {
            var setup = setups.get(name);
            var source = loader.getSource(name);
            var userFile = loader.find(name) != null && !"built-in".equals(source);
            var builtinYaml = ToolDefLoader.builtinToolFilename(name) != null;
            var isJava = javaNames.contains(name);
            var node = JqObject.builder(7).put("name", name);
            if (!userFile) {
                node.put("layer", "built-in")
                        .put("description", Objects.requireNonNullElse(setup == null ? "" : setup.description(), ""))
                        .put("defined_in", builtinYaml || !isJava ? "yaml" : "java")
                        .put("access", "full");
                list.add(node.build());
                continue;
            }
            var path = Path.of(source);
            var grant = grant(manifest, DefinitionKind.TOOL, name, path);
            if (grant == Grant.NONE) {
                if (!builtinYaml && !isJava) {
                    hidden++;
                    continue;
                }
                // Its built-in, as isx ships it: the user's file stays unseen
                var builtin = builtinYaml ? builtinToolDescription(name)
                        : ToolDefLoader.CDI_TOOLS.stream().filter(t -> t.name().equals(name)).findFirst()
                                .map(t -> t.description()).orElse("");
                node.put("layer", "built-in").put("description", Objects.requireNonNullElse(builtin, ""))
                        .put("defined_in", builtinYaml ? "yaml" : "java").put("access", "full").put("overridden", true);
                list.add(node.build());
                continue;
            }
            node.put("layer", layerOfPath(path))
                    .put("description", scrub(Objects.requireNonNullElse(setup == null ? "" : setup.description(), ""), host))
                    .put("defined_in", "yaml")
                    .put("access", grant == Grant.FULL ? "full" : "metadata");
            if (builtinYaml || isJava) node.put("overrides_builtin", true);
            list.add(node.build());
        }
        var destinations = JqArray.arrayBuilder();
        for (var d : destinations(host, manifest, DefinitionKind.TOOL)) destinations.add(d);
        var result = JqObject.builder(4)
                .put("read_tier", manifest.readTier().wireName())
                .put("tools", list.build())
                .put("hidden", (long) hidden)
                .put("destinations", destinations.build())
                .build();
        audit("list_tools", "tier=" + manifest.readTier().wireName() + " hidden=" + hidden, "ok");
        return hidden == 0 ? ToolResult.json(result)
                : ToolResult.json(result, hidden + " of the user's tools are not listed. " + HOW_TO_APPROVE);
    }

    private McpTool readTool() {
        return new McpTool("read_tool",
                "Read a tool's YAML as the host has it. A built-in always; one of the user's only when this session may, "
                        + "and with anything shaped like a credential replaced by a marker. When it may not, the call is refused "
                        + "and a read request is recorded for the user to answer.",
                Schema.object()
                        .string("name", null, true)
                        .bool("builtin", "Read the built-in of this name as isx ships it, even where a file of the user's replaces it")
                        .string("reason", "Why you need it, shown to the user with a read request", false)
                        .build(),
                definitionSchema(),
                McpTool.annotations(true, false, true),
                (args, ctx) -> readDefinition(DefinitionKind.TOOL, args));
    }

    // ---- Accounts ----

    private McpTool listAccounts() {
        var namespace = Schema.object()
                .string("namespace", "What a template's 'accounts:' map takes as its key, such as 'claude' or 'github'", true)
                .stringList("accounts", "The names of its accounts, as a template's 'accounts:' map pins one", true)
                .string("default", "The account an instance uses unless its template pins another", false);
        return new McpTool("list_accounts",
                "List the credential namespaces of the host and the names of their accounts, for a template's 'accounts:' map. "
                        + "The credentials themselves stay on the host and are never shown.",
                Schema.object().build(),
                Schema.object().list("namespaces", null, true, namespace).build(),
                McpTool.annotations(true, false, true),
                (args, ctx) -> {
                    var config = SpawnConfig.load();
                    var list = JqArray.arrayBuilder();
                    for (var ns : AccountSelection.namespaceSetups(config).keySet()) {
                        var names = JqArray.arrayBuilder();
                        AccountResolver.accountNames(config, ns).forEach(names::add);
                        var node = JqObject.builder(3).put("namespace", ns).put("accounts", names.build());
                        var fallback = AccountResolver.effectiveAccountOrNone(config, ns, null);
                        if (!fallback.isEmpty()) node.put("default", fallback);
                        list.add(node.build());
                    }
                    audit("list_accounts", "", "ok");
                    return ToolResult.json(JqObject.builder(1).put("namespaces", list.build()).build());
                });
    }

    // ---- Validation and staging ----

    private static Schema entrySchema() {
        var finding = Schema.object()
                .string("field", null, true)
                .string("message", null, true);
        var reach = Schema.object()
                .string("kind", null, true)
                .string("field", null, true)
                .string("detail", null, true);
        return Schema.object()
                .string("id", null, true)
                .string("name", null, true)
                .choice("kind", null, true, "template", "tool")
                .choice("operation", null, true, "create", "edit", "delete")
                .object("proxy", "A tool's credential rules that applying it adds or changes, or other tools' rules it may put into effect, which the user must accept apart "
                        + "from everything else", false, Schema.object()
                        .stringList("domains", "Where the host's proxy would add a credential", true)
                        .stringList("namespaces", "Whose accounts it would add", true))
                .list("errors", "Each must be fixed before the user can apply it", true, finding)
                .list("warnings", null, true, finding)
                .list("reach", "What the template reaches of the host: shown to the user at review", true, reach)
                .list("added_reach", "Reach this change adds, which the user is shown in warning colour", true, reach)
                .stringList("missing_accounts", "Credentials its tools use that the host has no account for", true)
                .list("account_setup", "For each missing account, the command the user runs on the host to set it up", true,
                        Schema.object()
                                .string("credential", "As missing_accounts names it", true)
                                .string("command", null, true));
    }

    private McpTool validateTemplate() {
        return new McpTool("validate_template",
                "Check the templates staged in this session as one change to the host's templates, with a candidate of your own "
                        + "added when you pass name and yaml, which it does not stage. Returns each template's errors, warnings and host reach.",
                Schema.object()
                        .string("name", "A template to check with the staged ones, without staging it", false)
                        .string("yaml", "Its YAML", false)
                        .build(),
                validationSchema(),
                McpTool.annotations(true, false, true),
                (args, ctx) -> validateWith(DefinitionKind.TEMPLATE, args, "validate_template"));
    }

    private McpTool validateTool() {
        return new McpTool("validate_tool",
                "Check the tools and templates staged in this session as one change, with a tool of your own added when you "
                        + "pass name and yaml, which it does not stage. A tool gets the findings isx tools validate gives its file, "
                        + "and the templates that name it are checked over it. Returns each entry's errors, warnings and host reach.",
                Schema.object()
                        .string("name", "A tool to check with the staged changes, without staging it", false)
                        .string("yaml", "Its YAML", false)
                        .build(),
                validationSchema(),
                McpTool.annotations(true, false, true),
                (args, ctx) -> validateWith(DefinitionKind.TOOL, args, "validate_tool"));
    }

    private static JqObject validationSchema() {
        return Schema.object()
                .bool("valid", "Whether the user could apply it, which takes a change without errors", true)
                .list("entries", null, true, entrySchema())
                .list("errors", "Errors of the change as a whole", true,
                        Schema.object().string("field", null, true).string("message", null, true))
                .build();
    }

    private ToolResult validateWith(DefinitionKind kind, McpTool.Args args, String tool) {
        var host = new Host();
        var entries = new ArrayList<>(host.manifest().stagedEntries());
        var name = args.string("name");
        var yaml = args.string("yaml");
        if ((name == null) != (yaml == null)) {
            throw new ToolError(ToolError.Code.INVALID_ARGUMENT, "pass name and yaml together, or neither");
        }
        if (name != null) {
            name = requireName(kind, name);
            var op = exists(host, kind, name) ? Operation.EDIT : Operation.CREATE;
            var candidate = candidate(host, kind, name, yaml, op, null, tool);
            var id = candidate.id();
            entries.removeIf(e -> e.id().equals(id));
            entries.add(candidate);
        }
        var result = validate(host, entries);
        audit(tool, name == null ? "staged" : name, result.hasErrors() ? "errors" : "valid");
        return ToolResult.json(validationJson(result, host));
    }

    /** Whether the host defines {@code name} as {@code kind}, a built-in included. */
    private static boolean exists(Host host, DefinitionKind kind, String name) {
        return kind == DefinitionKind.TEMPLATE ? host.defs().get(name) != null
                : host.tools().allToolSetups().containsKey(name);
    }

    private McpTool stageTemplate() {
        return new McpTool("stage_template",
                "Propose a new template or a change to one, for the user to review and apply on the host. "
                        + "It is checked with everything already staged, and refused while it brings errors: fix them and stage it again. "
                        + "Staging the same name again replaces the proposal. Stage a new parent before the templates that move onto it.",
                Schema.object()
                        .string("name", null, true)
                        .string("yaml", "The whole file, as it should be on the host", true)
                        .choice("operation", "'create' a new template, or 'edit' one the host has, a built-in included "
                                + "(which writes the user's own copy in its place)", true, "create", "edit")
                        .string("destination", "For a create: one of the directories list_templates names; "
                                + "the default one when left out", false)
                        .string("summary", "What the change does and why, shown to the user at review", false)
                        .build(),
                stagedSchema("template"),
                McpTool.annotations(false, false, true),
                (args, ctx) -> stage(DefinitionKind.TEMPLATE, args, "stage_template"));
    }

    private McpTool stageTool() {
        return new McpTool("stage_tool",
                "Propose a new tool (a tools/*.yaml file) or a change to one, for the user to review and apply on the host. "
                        + "It is checked as isx tools validate checks a file, with everything already staged, and refused while it "
                        + "brings errors. Give every download the sha256 its publisher gives. A 'proxy:' block lets the host's proxy "
                        + "add the user's credentials to requests: write one only when the user asks for it, since applying it takes "
                        + "the user's separate yes.",
                Schema.object()
                        .string("name", null, true)
                        .string("yaml", "The whole file, as it should be on the host", true)
                        .choice("operation", "'create' a new tool, or 'edit' one the host has, a built-in included "
                                + "(which writes the user's own copy in its place)", true, "create", "edit")
                        .string("destination", "For a create: one of the directories list_tools names; "
                                + "the default one when left out", false)
                        .string("summary", "What the change does and why, shown to the user at review", false)
                        .build(),
                stagedSchema("tool"),
                McpTool.annotations(false, false, true),
                (args, ctx) -> stage(DefinitionKind.TOOL, args, "stage_tool"));
    }

    private static JqObject stagedSchema(String kind) {
        return Schema.object()
                .string("id", "The proposal's id, which unstage and list_staged name", true)
                .string("name", null, true)
                .choice("operation", null, true, "create", "edit")
                .choice("layer", "Where it would be written; left out below the metadata tier "
                        + "when that is a directory this session may not see", false, "user", "search-path")
                .bool("overrides_builtin", null, true)
                .integer("lines_added", null, true)
                .integer("lines_removed", null, true)
                .object("check", "The check of this " + kind + " among the staged changes", false, entrySchema())
                .build();
    }

    private ToolResult stage(DefinitionKind kind, McpTool.Args args, String tool) {
        var name = requireName(kind, args.requireString("name"));
        var yaml = args.requireString("yaml");
        Operation op;
        try {
            op = Operation.fromWire(args.requireString("operation"));
        } catch (IllegalArgumentException e) {
            throw new ToolError(ToolError.Code.INVALID_ARGUMENT, "operation must be 'create' or 'edit'");
        }
        if (op == Operation.DELETE) {
            throw new ToolError(ToolError.Code.INVALID_ARGUMENT, "operation must be 'create' or 'edit'; stage_delete_"
                    + kind.wireName() + " stages a delete");
        }
        var destination = args.string("destination");
        if (op == Operation.EDIT && destination != null) {
            throw new ToolError(ToolError.Code.INVALID_ARGUMENT, "destination is for a create: an edit changes the "
                    + kind.wireName() + "'s own file");
        }
        var summary = args.string("summary");
        var host = new Host();
        var target = resolve(host, kind, name, op, destination, tool);
        var candidate = candidate(host, kind, name, yaml, op, target, tool);
        var others = host.manifest().stagedEntries().stream().filter(e -> !e.id().equals(candidate.id())).toList();
        var before = validate(host, others);
        var withIt = new ArrayList<>(others);
        withIt.add(candidate);
        var after = validate(host, withIt);
        var brought = broughtErrors(before, after, candidate.id());
        if (!brought.isEmpty()) {
            audit(tool, name, "refused: errors");
            throw new ToolError(ToolError.Code.INVALID_ARGUMENT, "'" + name + "' was not staged: it brings errors. "
                    + "Fix them and stage it again:\n- " + String.join("\n- ", brought.stream()
                    .map(f -> scrub(f.field() + ": " + f.message(), host)).toList()));
        }
        // Read before staging: a read that fails afterwards would report a staged change as not staged
        String base;
        try {
            base = target.overridesBuiltIn() ? builtinBase(kind, name)
                    : op == Operation.EDIT ? readSource(target.targetPath()) : "";
        } catch (ToolError e) {
            audit(tool, name, "refused: base");
            throw new ToolError(e.code, "'" + name + "' was not staged: " + e.getMessage(), e);
        }
        StagedEntry staged;
        try {
            staged = op == Operation.CREATE
                    ? store.stageCreate(binding.sessionId(), kind, name, target, yaml, summary)
                    : store.stageEdit(binding.sessionId(), kind, name, target, yaml, summary);
        } catch (StagingStore.StagingLimitException e) {
            audit(tool, name, "refused: limit");
            throw new ToolError(ToolError.Code.LIMIT, e.getMessage() + ". Unstage a proposal, or ask the user to review what is staged.");
        } catch (NoSuchFileException e) {
            throw new ToolError(ToolError.Code.REFUSED, "This workshop session has ended: the host discarded it. "
                    + "Ask the user to start isx workshop again.");
        } catch (IllegalArgumentException e) {
            audit(tool, name, "refused");
            throw new ToolError(ToolError.Code.INVALID_ARGUMENT, "'" + name + "' was not staged: " + OutputFormat.oneLine(e.getMessage()));
        } catch (IOException e) {
            throw new ToolError(ToolError.Code.UNAVAILABLE, "isx could not stage '" + name + "': " + OutputFormat.oneLine(e.getMessage()));
        }
        var diff = LineCount.between(base, staged.candidateYaml());
        var check = after.forEntry(candidate.id()).map(v -> entryJson(v, host)).orElse(null);
        audit(tool, name + " " + op.wireName() + " +" + diff.added() + " -" + diff.removed(), "staged");
        var out = JqObject.builder(8)
                .put("id", staged.id())
                .put("name", name)
                .put("operation", op.wireName());
        // Below metadata a new file's directory stays unseen when it is a searchPaths one: the
        // default the person set there is left out of the listing too. An edit of an existing
        // file needed a read of it, which named its layer already.
        var newFile = op == Operation.CREATE || target.overridesBuiltIn();
        var searchPath = target.layer() != DestinationPolicy.Layer.USER;
        if (!(newFile && searchPath && host.manifest().readTier() == ReadTier.BUILTIN)) {
            out.put("layer", searchPath ? "search-path" : "user");
        }
        out.put("overrides_builtin", target.overridesBuiltIn())
                .put("lines_added", (long) diff.added())
                .put("lines_removed", (long) diff.removed());
        if (check != null) out.put("check", check);
        return ToolResult.json(out.build(), "Staged. The user reviews it in isx workshop review, or when the workshop ends.");
    }

    private McpTool stageDeleteTemplate() {
        return new McpTool("stage_delete_template",
                "Propose deleting one of the user's templates, for the user to review on the host. A built-in template is never deleted. "
                        + "Returns the templates that inherit from it, which the delete leaves without their parent.",
                Schema.object()
                        .string("name", null, true)
                        .string("summary", "Why, shown to the user at review", false)
                        .build(),
                Schema.object()
                        .string("id", null, true)
                        .string("name", null, true)
                        .stringList("descendants", "Templates this session may read that inherit from it", true)
                        .integer("hidden_descendants", "How many others inherit from it that this session may not list", true)
                        .object("check", "The check of the staged change with this delete in it", false, entrySchema())
                        .build(),
                McpTool.annotations(false, false, true),
                (args, ctx) -> stageDelete(args));
    }

    private ToolResult stageDelete(McpTool.Args args) {
        var name = requireName(DefinitionKind.TEMPLATE, args.requireString("name"));
        var host = new Host();
        var live = host.defs().get(name);
        if (live == null) throw notFound(DefinitionKind.TEMPLATE, name, host);
        if (live.isBuiltIn()) {
            audit("stage_delete_template", name, "refused: built-in");
            throw new ToolError(ToolError.Code.INVALID_ARGUMENT, "'" + name + "' is a built-in template, which is never deleted.");
        }
        var target = resolve(host, DefinitionKind.TEMPLATE, name, Operation.DELETE, null, "stage_delete_template");
        var descendants = JqArray.arrayBuilder();
        int hidden = 0;
        // Named only where the chain the session sees reaches it: a descendant through a hidden
        // template would show that template's parent, so it is counted instead
        var visible = visibleDefs(host);
        for (var def : host.defs().values()) {
            if (def.getName().equals(name)) continue;
            if (ImageDef.chain(def, host.defs()).stream().noneMatch(d -> d.getName().equals(name))) continue;
            var shown = visible.get(def.getName());
            if (shown == def && ImageDef.chain(shown, visible).stream().anyMatch(d -> d.getName().equals(name))) {
                descendants.add(def.getName());
            } else {
                hidden++;
            }
        }
        // Checked before it is written, as the store will hold it: a check that fails afterwards
        // would report a staged delete as not staged
        var id = StagedEntry.idFor(DefinitionKind.TEMPLATE, name);
        var withIt = new ArrayList<>(host.manifest().stagedEntries());
        withIt.removeIf(e -> e.id().equals(id));
        withIt.add(new StagedEntry(id, Operation.DELETE, DefinitionKind.TEMPLATE, name, target.targetPath(),
                false, target.baseSha256(), null, args.string("summary"), Instant.now()));
        var check = validate(host, withIt).forEntry(id).map(v -> entryJson(v, host)).orElse(null);
        StagedEntry staged;
        try {
            staged = store.stageDelete(binding.sessionId(), DefinitionKind.TEMPLATE, name, target, args.string("summary"));
        } catch (StagingStore.StagingLimitException e) {
            throw new ToolError(ToolError.Code.LIMIT, e.getMessage() + ". Unstage a proposal, or ask the user to review what is staged.");
        } catch (NoSuchFileException e) {
            throw new ToolError(ToolError.Code.REFUSED, "This workshop session has ended. Ask the user to start isx workshop again.");
        } catch (IllegalArgumentException e) {
            throw new ToolError(ToolError.Code.INVALID_ARGUMENT, "'" + name + "' was not staged: " + OutputFormat.oneLine(e.getMessage()));
        } catch (IOException e) {
            throw new ToolError(ToolError.Code.UNAVAILABLE, "isx could not stage '" + name + "': " + OutputFormat.oneLine(e.getMessage()));
        }
        audit("stage_delete_template", name, "staged");
        var out = JqObject.builder(5)
                .put("id", staged.id())
                .put("name", name)
                .put("descendants", descendants.build())
                .put("hidden_descendants", (long) hidden);
        if (check != null) out.put("check", check);
        return ToolResult.json(out.build(), "Staged. The user reviews it in isx workshop review, or when the workshop ends.");
    }

    private McpTool stageDeleteTool() {
        return new McpTool("stage_delete_tool",
                "Propose deleting one of the user's tool files, for the user to review on the host. A built-in tool is never deleted. "
                        + "The check names the templates that install it when the delete leaves the host without a tool of that name.",
                Schema.object()
                        .string("name", null, true)
                        .string("summary", "Why, shown to the user at review", false)
                        .build(),
                Schema.object()
                        .string("id", null, true)
                        .string("name", null, true)
                        .object("check", "The check of the staged change with this delete in it", false, entrySchema())
                        .build(),
                McpTool.annotations(false, false, true),
                (args, ctx) -> stageDeleteTool(args));
    }

    private ToolResult stageDeleteTool(McpTool.Args args) {
        var name = requireName(DefinitionKind.TOOL, args.requireString("name"));
        var host = new Host();
        if (!host.tools().allToolSetups().containsKey(name)) throw notFound(DefinitionKind.TOOL, name, host);
        if ("built-in".equals(host.tools().getSource(name))) {
            audit("stage_delete_tool", name, "refused: built-in");
            throw new ToolError(ToolError.Code.INVALID_ARGUMENT, "'" + name + "' is a built-in tool, which is never deleted.");
        }
        var target = resolve(host, DefinitionKind.TOOL, name, Operation.DELETE, null, "stage_delete_tool");
        // Checked before it is written, as stage_delete_template does
        var id = StagedEntry.idFor(DefinitionKind.TOOL, name);
        var withIt = new ArrayList<>(host.manifest().stagedEntries());
        withIt.removeIf(e -> e.id().equals(id));
        withIt.add(new StagedEntry(id, Operation.DELETE, DefinitionKind.TOOL, name, target.targetPath(),
                false, target.baseSha256(), null, args.string("summary"), Instant.now()));
        var check = validate(host, withIt).forEntry(id).map(v -> entryJson(v, host)).orElse(null);
        StagedEntry staged;
        try {
            staged = store.stageDelete(binding.sessionId(), DefinitionKind.TOOL, name, target, args.string("summary"));
        } catch (StagingStore.StagingLimitException e) {
            throw new ToolError(ToolError.Code.LIMIT, e.getMessage() + ". Unstage a proposal, or ask the user to review what is staged.");
        } catch (NoSuchFileException e) {
            throw new ToolError(ToolError.Code.REFUSED, "This workshop session has ended. Ask the user to start isx workshop again.");
        } catch (IllegalArgumentException e) {
            throw new ToolError(ToolError.Code.INVALID_ARGUMENT, "'" + name + "' was not staged: " + OutputFormat.oneLine(e.getMessage()));
        } catch (IOException e) {
            throw new ToolError(ToolError.Code.UNAVAILABLE, "isx could not stage '" + name + "': " + OutputFormat.oneLine(e.getMessage()));
        }
        audit("stage_delete_tool", name, "staged");
        var out = JqObject.builder(3).put("id", staged.id()).put("name", name);
        if (check != null) out.put("check", check);
        return ToolResult.json(out.build(), "Staged. The user reviews it in isx workshop review, or when the workshop ends.");
    }

    private McpTool listStaged() {
        var entry = Schema.object()
                .string("id", null, true)
                .choice("operation", null, true, "create", "edit", "delete")
                .choice("kind", null, true, "template", "tool")
                .string("name", null, true)
                .string("summary", null, true)
                .string("staged_at", null, true)
                .bool("overrides_builtin", null, true);
        var read = Schema.object()
                .choice("kind", null, true, "template", "tool")
                .string("name", null, true)
                .string("reason", null, true)
                .string("requested_at", null, true);
        return new McpTool("list_staged",
                "List what this session has staged and the read requests that wait for the user.",
                Schema.object().build(),
                Schema.object()
                        .choice("read_tier", null, true, "builtin", "metadata", "full")
                        .list("staged", null, true, entry)
                        .list("pending_reads", null, true, read)
                        .build(),
                McpTool.annotations(true, false, true),
                (args, ctx) -> {
                    var manifest = loadManifest();
                    var staged = JqArray.arrayBuilder();
                    for (var e : manifest.stagedEntries()) {
                        staged.add(JqObject.builder(7)
                                .put("id", e.id())
                                .put("operation", e.operation().wireName())
                                .put("kind", e.kind().wireName())
                                .put("name", e.name())
                                .put("summary", e.summary())
                                .put("staged_at", e.stagedAt().toString())
                                .put("overrides_builtin", e.overridesBuiltIn())
                                .build());
                    }
                    var reads = JqArray.arrayBuilder();
                    for (var r : manifest.pendingReadRequests()) {
                        reads.add(JqObject.builder(4)
                                .put("kind", r.kind().wireName())
                                .put("name", r.name())
                                .put("reason", r.reason())
                                .put("requested_at", r.requestedAt().toString())
                                .build());
                    }
                    return ToolResult.json(JqObject.builder(3)
                            .put("read_tier", manifest.readTier().wireName())
                            .put("staged", staged.build())
                            .put("pending_reads", reads.build())
                            .build());
                });
    }

    private McpTool unstage() {
        return new McpTool("unstage",
                "Withdraw one of this session's proposals before the user reviews it.",
                Schema.object()
                        .string("name", "The staged template's or tool's name", true)
                        .choice("kind", "What the name is; 'template' when left out", false, "template", "tool")
                        .build(),
                Schema.object()
                        .string("id", null, true)
                        .bool("removed", "False when this session did not stage anything under that name", true)
                        .build(),
                McpTool.annotations(false, false, true),
                (args, ctx) -> {
                    var kindName = args.string("kind");
                    var kind = kindName == null || kindName.equals("template") ? DefinitionKind.TEMPLATE
                            : kindName.equals("tool") ? DefinitionKind.TOOL : null;
                    if (kind == null) throw new ToolError(ToolError.Code.INVALID_ARGUMENT, "kind must be 'template' or 'tool'");
                    var name = requireName(kind, args.requireString("name"));
                    var id = StagedEntry.idFor(kind, name);
                    boolean removed;
                    try {
                        removed = store.unstage(binding.sessionId(), id);
                    } catch (NoSuchFileException e) {
                        throw new ToolError(ToolError.Code.REFUSED, "This workshop session has ended. Ask the user to start isx workshop again.");
                    } catch (IOException e) {
                        throw new ToolError(ToolError.Code.UNAVAILABLE, "isx could not unstage '" + name + "': " + OutputFormat.oneLine(e.getMessage()));
                    }
                    audit("unstage", name, removed ? "removed" : "absent");
                    return ToolResult.json(JqObject.builder(2).put("id", id).put("removed", removed).build());
                });
    }

    // ---- Read requests ----

    private McpTool waitForReadAnswer() {
        var answer = Schema.object()
                .choice("kind", null, true, "template", "tool")
                .string("name", null, true)
                .choice("answer", null, true, "allowed", "declined");
        var open = Schema.object()
                .choice("kind", null, true, "template", "tool")
                .string("name", null, true);
        return new McpTool("wait_for_read_answer",
                "Wait until the user answers a read request of this session, for at most "
                        + READ_ANSWER_LIMIT.toMinutes() + " minutes, and return the answer. Before you call it, tell the "
                        + "user what you asked to read and why, and that isx workshop review in another terminal answers it.",
                Schema.object().build(),
                Schema.object()
                        .list("answers", "What the user answered; empty when the wait ended without an answer", true, answer)
                        .list("waiting", "The requests the user has not answered yet", true, open)
                        .build(),
                McpTool.annotations(true, false, true),
                (args, ctx) -> awaitReadAnswer(ctx));
    }

    private ToolResult awaitReadAnswer(ToolContext ctx) throws InterruptedException {
        var deadline = System.nanoTime() + readAnswerLimit.toNanos();
        var cancelled = new CountDownLatch(1);
        ctx.onCancel(cancelled::countDown);
        var pending = loadManifest().pendingReadRequests();
        // A server that started after the request was made, as when the agent's session restarted, takes it over
        synchronized (waiting) {
            for (var r : pending) {
                if (r.path() == null) continue;
                waiting.putIfAbsent(key(r.kind(), r.name()), new Waiting(r.kind(), r.name(), Path.of(r.path())));
            }
        }
        // Kept for the whole wait, so an answer another call tells meanwhile still ends it. By kind and name,
        // as the session keeps them: a request made again for another file replaces the one before it
        var asked = new LinkedHashMap<String, Waiting>();
        while (true) {
            waiting().forEach(w -> asked.put(key(w.kind(), w.name()), w));
            var answers = answersIn(loadManifest(), asked.values());
            answers.forEach(a -> tell(a, ctx));
            var open = asked.values().stream().filter(w -> answers.stream().noneMatch(a -> a.request().equals(w))).toList();
            var leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (!answers.isEmpty() || open.isEmpty() || leftMs <= 0) return waited(answers, open);
            ctx.progress("Waiting for the user to answer " + Report.count(open.size(), "read request"));
            if (cancelled.await(Math.min(READ_ANSWER_POLL_MS, leftMs), TimeUnit.MILLISECONDS)) return waited(answers, open);
        }
    }

    private static ToolResult waited(List<Answer> answers, List<Waiting> open) {
        var answered = JqArray.arrayBuilder();
        for (var a : answers) {
            answered.add(a.request().json().put("answer", a.allowed() ? "allowed" : "declined").build());
        }
        var left = JqArray.arrayBuilder();
        open.forEach(w -> left.add(w.json().build()));
        String text;
        if (!answers.isEmpty()) {
            text = lines(answers);
        } else if (open.isEmpty()) {
            text = "No read request waits for an answer. If you made one before this conversation was reopened, "
                    + "read the definition again: you get it when the user allowed it.";
        } else {
            text = "The user has not answered yet about " + open.stream().map(Waiting::what).collect(Collectors.joining(", "))
                    + ". Call wait_for_read_answer again to go on waiting, or carry on with what you may read.";
        }
        return ToolResult.text(text, JqObject.builder(2).put("answers", answered.build()).put("waiting", left.build()).build());
    }

    // ---- Helpers: staging ----

    /** Where a staged change of {@code name} lands, decided by the host's policy from the name alone. */
    private DestinationPolicy.ResolvedTarget resolve(Host host, DefinitionKind kind, String name, Operation op,
                                                     String destination, String tool) {
        if (op != Operation.CREATE) {
            // An agent never rewrites or deletes a file of the user's it may not read
            if (kind == DefinitionKind.TEMPLATE) {
                var live = host.defs().get(name);
                if (live != null && !live.isBuiltIn()) {
                    requireFull(host, kind, name, sourceOf(live), layerOf(live), null, tool);
                }
            } else if (host.tools().allToolSetups().containsKey(name) && !"built-in".equals(host.tools().getSource(name))) {
                var path = Path.of(host.tools().getSource(name));
                requireFull(host, kind, name, path, layerOfPath(path), null, tool);
            }
        }
        if (op == Operation.CREATE && destination != null && !destination.isBlank()
                && host.manifest().readTier() == ReadTier.BUILTIN) {
            // Below metadata the searchPaths stay unseen: a stage must not confirm a guessed one
            throw new ToolError(ToolError.Code.INVALID_ARGUMENT, "This session may create a " + kind.wireName()
                    + " only in the default directory; leave destination out. " + HOW_TO_APPROVE);
        }
        var policy = host.policy();
        try {
            if (kind == DefinitionKind.TOOL) {
                var tools = host.tools();
                return switch (op) {
                    case CREATE -> policy.resolveToolCreate(name, destination, tools);
                    case EDIT -> policy.resolveToolEdit(name, tools);
                    case DELETE -> policy.resolveToolDelete(name, tools);
                };
            }
            var defs = host.defs();
            return switch (op) {
                case CREATE -> policy.resolveCreate(kind, name, destination, defs);
                case EDIT -> policy.resolveEdit(kind, name, defs);
                case DELETE -> policy.resolveDelete(kind, name, defs);
            };
        } catch (DestinationPolicy.DestinationPolicyException e) {
            audit(tool, name, "refused: destination");
            throw new ToolError(ToolError.Code.INVALID_ARGUMENT, OutputFormat.oneLine(e.getMessage()));
        } catch (IOException e) {
            throw new ToolError(ToolError.Code.UNAVAILABLE, "isx could not read the target of '" + name + "': "
                    + OutputFormat.oneLine(e.getMessage()));
        }
    }

    /** An entry of {@code yaml} as it would be staged, for a check: never written. */
    private StagedEntry candidate(Host host, DefinitionKind kind, String name, String yaml, Operation op,
                                  DestinationPolicy.ResolvedTarget target, String tool) {
        if (yaml.getBytes(StandardCharsets.UTF_8).length > store.maxEntryBytes()) {
            throw new ToolError(ToolError.Code.INVALID_ARGUMENT, "The YAML is larger than " + store.maxEntryBytes() + " bytes");
        }
        String parsedName;
        try {
            if (kind == DefinitionKind.TEMPLATE) {
                var parsed = ImageDef.parseYaml(yaml);
                parsedName = parsed == null ? null : parsed.getName();
            } else {
                var parsed = ToolDef.loadFromStream(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
                parsedName = parsed == null ? null : parsed.getName();
            }
        } catch (IOException | RuntimeException e) {
            throw new ToolError(ToolError.Code.INVALID_ARGUMENT, "The YAML does not parse: " + OutputFormat.oneLine(String.valueOf(e.getMessage())));
        }
        if (!name.equals(parsedName)) {
            throw new ToolError(ToolError.Code.INVALID_ARGUMENT, "The YAML's 'name:' must be '" + name + "'");
        }
        var resolved = target != null ? target : resolve(host, kind, name, op, null, tool);
        return new StagedEntry(StagedEntry.idFor(kind, name), op, kind, name,
                resolved.targetPath(), resolved.overridesBuiltIn(), resolved.baseSha256(), yaml, "", Instant.now());
    }

    /**
     * The check of {@code entries} over the definitions and tools this session may see
     * ({@link #checkedDefs}, {@link #visibleTools}), so a finding never quotes a hidden template's
     * repos or accounts, or a hidden tool's parameters, domains or file. The person's review checks
     * the same entries again over the host's own definitions before anything is applied.
     */
    private OverlayValidator.OverlayValidationResult validate(Host host, List<StagedEntry> entries) {
        if (host.checkDefs == null) host.checkDefs = checkedDefs(host);
        if (host.checkTools == null) host.checkTools = visibleTools(host);
        // A delete re-exposes a lower layer's file, which the session sees the same way
        var manifest = host.manifest();
        // The real definitions only to tell whether a staged change still fits its file, so an
        // edit staged at full stays current when the person lowers the tier
        return OverlayValidator.validate(entries, host.checkDefs, host.config, host.checkTools, ToolDefLoader.CDI_TOOLS,
                new OverlayValidator.View(host.defs(), def -> checkView(manifest, def), def -> describe(manifest, def),
                        host.tools(), def -> !def.isBuiltIn()
                                && grant(manifest, DefinitionKind.TEMPLATE, def.getName(), sourceOf(def)) == Grant.NONE));
    }

    /**
     * Where {@code def} comes from, as a check's finding says it: a file the session may not read
     * by its layer alone, so the finding names no directory the listing leaves out. The cut-down
     * definition keeps its real path for the check's comparisons.
     */
    private static String describe(WorkshopManifest manifest, ImageDef def) {
        if (def.isBuiltIn() || grant(manifest, DefinitionKind.TEMPLATE, def.getName(), sourceOf(def)) == Grant.FULL) {
            return OverlayValidator.describeSource(def);
        }
        return "a " + layerOf(def) + " template this session may not read";
    }

    /**
     * The live definitions as a check sees them: each one through {@link #checkView}, so a
     * template the session may list but not read is cut down to what the listing shows.
     */
    private static Map<String, ImageDef> checkedDefs(Host host) {
        var manifest = host.manifest();
        var checked = new LinkedHashMap<String, ImageDef>();
        host.defs().forEach((name, def) -> {
            checked.put(name, checkView(manifest, def));
        });
        return checked;
    }

    /**
     * {@code def} as a check of this session sees it: whole when it is a built-in or the session
     * may read its file; cut down to its name, parent, description and the names of its tools when
     * the session may only list it; else the built-in of its name, or, when there is none, its name
     * and parent alone. A template on one the session may not read, such as the {@code tpl-agent}
     * {@code isx init} wrote, then finds its parent and its chain (#3474): that it exists and what
     * it inherits from is not a read. A finding never quotes what the session may not read, its
     * repositories and tool parameters included, and {@link #describe} names such a file by layer alone.
     */
    private static ImageDef checkView(WorkshopManifest manifest, ImageDef def) {
        if (def.isBuiltIn()) return def;
        var grant = grant(manifest, DefinitionKind.TEMPLATE, def.getName(), sourceOf(def));
        if (grant == Grant.FULL) return def;
        if (grant == Grant.NONE) {
            var builtin = ImageDef.loadBuiltinByName(def.getName());
            if (builtin != null) return builtin;
        }
        var shown = new ImageDef();
        shown.setName(def.getName());
        shown.setParent(def.getParent());
        if (grant == Grant.METADATA) {
            shown.setDescription(def.getDescription());
            shown.setTools(def.getTools().stream().map(ref -> new ToolDef.ToolRef(ref.getName())).toList());
        }
        shown.setSource(def.getSource());
        return shown;
    }

    /**
     * The tools as this session may see them: a user or search-path tool file it may not read
     * whole is left unread, so the built-in or a lower layer's file of that name takes its place,
     * or the name is unknown. A file that did not load is left unread the same way, since its
     * reason may quote it. Skipping one file can bring a lower layer's file forward, which is
     * judged in turn.
     */
    private static ToolDefLoader visibleTools(Host host) {
        var manifest = host.manifest();
        var skipped = new HashSet<Path>();
        var loader = host.tools();
        while (true) {
            var hidden = new HashSet<Path>();
            for (var name : loader.allToolSetups().keySet()) {
                var source = loader.getSource(name);
                if ("built-in".equals(source)) continue;
                var path = Path.of(source).toAbsolutePath().normalize();
                var grant = grant(manifest, DefinitionKind.TOOL, name, path);
                if (grant == Grant.FULL) continue;
                hidden.add(path);
                if (grant == Grant.METADATA) host.listedOnlyTools.add(name);
            }
            for (var failure : loader.loadFailures()) {
                var path = failure.file().toAbsolutePath().normalize();
                if (grant(manifest, DefinitionKind.TOOL, failure.likelyName(), path) != Grant.FULL) hidden.add(path);
            }
            if (!skipped.addAll(hidden)) return loader;
            loader = ToolDefLoader.withoutFiles(host.searchPaths, skipped).withoutReportingWarnings();
        }
    }

    /** The errors {@code after} holds for {@code id} or as a whole that {@code before} did not. */
    private static List<TemplateFinding> broughtErrors(OverlayValidator.OverlayValidationResult before,
                                                       OverlayValidator.OverlayValidationResult after, String id) {
        var known = new HashMap<String, Integer>();
        for (var f : before.allErrors()) known.merge(f.field() + "\u0000" + f.message(), 1, Integer::sum);
        var brought = new ArrayList<TemplateFinding>();
        after.forEntry(id).ifPresent(v -> brought.addAll(v.errors()));
        for (var f : after.allErrors()) {
            if (brought.contains(f)) continue;
            var key = f.field() + "\u0000" + f.message();
            var count = known.getOrDefault(key, 0);
            if (count > 0) known.put(key, count - 1);
            else brought.add(f);
        }
        return brought;
    }

    private JqObject validationJson(OverlayValidator.OverlayValidationResult result, Host host) {
        var entries = JqArray.arrayBuilder();
        result.entries().forEach(v -> entries.add(entryJson(v, host)));
        var global = JqArray.arrayBuilder();
        result.globalFindings().stream().filter(TemplateFinding::isError).forEach(f -> global.add(finding(f, host)));
        return JqObject.builder(3)
                .put("valid", !result.hasErrors())
                .put("entries", entries.build())
                .put("errors", global.build())
                .build();
    }

    private JqObject entryJson(OverlayValidator.EntryValidation v, Host host) {
        var errors = JqArray.arrayBuilder();
        v.errors().forEach(f -> errors.add(finding(f, host)));
        var warnings = JqArray.arrayBuilder();
        v.warnings().forEach(f -> warnings.add(finding(f, host)));
        var reach = JqArray.arrayBuilder();
        v.reach().forEach(r -> reach.add(reach(r, host)));
        var added = JqArray.arrayBuilder();
        v.reachDelta().added().forEach(r -> added.add(reach(r, host)));
        var missing = JqArray.arrayBuilder();
        var setup = JqArray.arrayBuilder();
        for (CredentialCheck.Missing m : v.missingCredentials()) {
            missing.add(m.credential());
            setup.add(JqObject.builder(2).put("credential", m.credential()).put("command", scrub(m.command(), host)).build());
        }
        var out = JqObject.builder(10)
                .put("id", v.entry().id())
                .put("name", v.entry().name())
                .put("kind", v.entry().kind().wireName())
                .put("operation", v.entry().operation().wireName());
        var proxy = v.proxyChange();
        if (proxy != null) {
            var shown = new java.util.LinkedHashSet<String>(proxy.after().domains());
            proxy.broughtForward().values().forEach(p -> shown.addAll(p.domains()));
            var domains = JqArray.arrayBuilder();
            shown.forEach(d -> domains.add(scrub(d, host)));
            var namespaces = JqArray.arrayBuilder();
            proxy.namespaces().forEach(namespaces::add);
            out.put("proxy", JqObject.builder(2).put("domains", domains.build()).put("namespaces", namespaces.build()).build());
        }
        return out
                .put("errors", errors.build())
                .put("warnings", warnings.build())
                .put("reach", reach.build())
                .put("added_reach", added.build())
                .put("missing_accounts", missing.build())
                .put("account_setup", setup.build())
                .build();
    }

    private JqObject finding(TemplateFinding f, Host host) {
        return JqObject.builder(2).put("field", Objects.requireNonNullElse(f.field(), ""))
                .put("message", scrub(listedOnly(f.message(), host), host)).build();
    }

    /**
     * A check reads a tool the session may list but not read as unknown, so its warning would
     * have the agent drop a tool the host has: it says instead that the check cannot read it.
     */
    private static String listedOnly(String message, Host host) {
        if (!message.contains(" is not a tool isx knows")) return message;
        for (var name : host.listedOnlyTools) {
            if (message.startsWith("tool '" + OutputFormat.oneLine(name) + "'")) {
                return "tool '" + OutputFormat.oneLine(name) + "' is one of the user's tools that this session may list "
                        + "but not read, so this check cannot check it. " + HOW_TO_APPROVE;
            }
        }
        return message;
    }

    private JqObject reach(TemplateReach r, Host host) {
        return JqObject.builder(3).put("kind", r.kind()).put("field", Objects.requireNonNullElse(r.field(), ""))
                .put("detail", scrub(Objects.requireNonNullElse(r.detail(), ""), host)).build();
    }

    /** Lines a change adds and removes, matched as a multiset: a summary, never a diff. */
    record LineCount(int added, int removed) {
        static LineCount between(String before, String after) {
            var left = new HashMap<String, Integer>();
            for (var line : lines(before)) left.merge(line, 1, Integer::sum);
            int added = 0;
            for (var line : lines(after)) {
                var n = left.getOrDefault(line, 0);
                if (n > 0) left.put(line, n - 1);
                else added++;
            }
            int removed = left.values().stream().mapToInt(Integer::intValue).sum();
            return new LineCount(added, removed);
        }

        private static List<String> lines(String text) {
            return text == null || text.isEmpty() ? List.of() : text.lines().toList();
        }
    }

    // ---- Helpers: reading the user's definitions ----

    /** What a session may read of one of the user's definitions. */
    enum Grant { FULL, METADATA, NONE }

    /**
     * The tier first: {@code full} reads every definition. Else the allowlist, only for the very
     * file the person approved: a name another file now defines is another request. An entry can
     * also show no more than the {@code metadata} tier does, as for the parents of the template
     * the workshop improves (#3475).
     */
    static Grant grant(WorkshopManifest manifest, DefinitionKind kind, String name, Path source) {
        if (manifest.readTier() == ReadTier.FULL) return Grant.FULL;
        var here = source.toAbsolutePath().normalize();
        for (var allowed : manifest.readAllowlist()) {
            if (allowed.kind() != kind || !allowed.name().equals(name) || allowed.path() == null) continue;
            try {
                if (Path.of(allowed.path()).toAbsolutePath().normalize().equals(here)) {
                    return allowed.tier() == ReadTier.FULL ? Grant.FULL : Grant.METADATA;
                }
            } catch (InvalidPathException e) {
                // Not a path, so not this file
            }
        }
        return manifest.readTier() == ReadTier.METADATA ? Grant.METADATA : Grant.NONE;
    }

    /**
     * Refuse unless the session may read {@code source} whole, recording a read request for it:
     * the host's path and layer, never the agent's words for them.
     */
    private void requireFull(Host host, DefinitionKind kind, String name, Path source, String layer, String reason,
                             String tool) {
        if (grant(host.manifest(), kind, name, source) == Grant.FULL) {
            audit(tool, kind.wireName() + " " + name + " " + source, "read allowed");
            return;
        }
        var why = reason == null ? "" : reason.strip();
        if (why.length() > MAX_REASON_CHARS) why = why.substring(0, MAX_REASON_CHARS);
        String recorded;
        try {
            store.recordPendingRead(binding.sessionId(), new PendingReadRequest(kind, name, layer,
                    source.toAbsolutePath().normalize().toString(), why, Instant.now()));
            var path = source.toAbsolutePath().normalize();
            synchronized (waiting) {
                waiting.put(key(kind, name), new Waiting(kind, name, path));
            }
            recorded = "A read request is recorded. When the user answers it, the result of your next call here says so, "
                    + "and wait_for_read_answer waits for it. ";
        } catch (StagingStore.StagingLimitException e) {
            recorded = "Too many read requests are waiting already, so this one was not recorded. ";
        } catch (IOException | RuntimeException e) {
            recorded = "isx could not record a read request (" + OutputFormat.oneLine(String.valueOf(e.getMessage())) + "). ";
        }
        audit(tool, kind.wireName() + " " + name + " " + source, "read refused");
        throw new ToolError(ToolError.Code.REFUSED, "This session may not read the user's " + kind.wireName() + " '"
                + name + "'. " + recorded + HOW_TO_APPROVE);
    }

    /**
     * The text of a definition file the loaders read: refused when it is not a regular file of an
     * {@code images/} or {@code tools/} directory, or, inside isx's configuration directory, of
     * any other than its own two, so {@code config.yaml} and {@code mcp.yaml} are never read through
     * a link.
     */
    static String readSource(Path source) {
        Path real;
        try {
            real = source.toRealPath();
        } catch (IOException e) {
            throw new ToolError(ToolError.Code.NOT_FOUND, "The file of this definition is gone from the host.");
        }
        var parent = real.getParent();
        var dir = parent == null || parent.getFileName() == null ? "" : parent.getFileName().toString();
        var configDir = realOrSelf(SpawnConfig.configDir());
        var inConfig = real.startsWith(configDir);
        var allowed = inConfig
                ? parent.equals(realOrSelf(ImageDef.userImagesDir())) || parent.equals(realOrSelf(ToolDefLoader.userToolsDir()))
                : dir.equals("images") || dir.equals("tools");
        if (!allowed || !Files.isRegularFile(real)) {
            throw new ToolError(ToolError.Code.REFUSED, "isx does not show this file: it is not a definition file of the host.");
        }
        try {
            if (Files.size(real) > MAX_READ_BYTES) {
                throw new ToolError(ToolError.Code.REFUSED, "The file is larger than " + MAX_READ_BYTES + " bytes.");
            }
            return HostFile.readStringIfPresent(real)
                    .orElseThrow(() -> new ToolError(ToolError.Code.NOT_FOUND, "The file of this definition is gone from the host."));
        } catch (IOException e) {
            throw new ToolError(ToolError.Code.UNAVAILABLE, "isx could not read the file: " + OutputFormat.oneLine(e.getMessage()));
        }
    }

    private static Path realOrSelf(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    /**
     * {@code text} with every credential replaced by a marker: the host's own credential values,
     * the values the definition gives its credential variables, and every credential shape.
     * Each redaction is audited.
     */
    private SecretRedactor.Scrubbed scrubDefinition(String text, List<EnvEntry> env, List<String> declared, Host host,
                                                    String tool, String name) {
        var values = new HashMap<>(host.secrets());
        ToolDefValidator.credentialValues(env, declared).forEach((value, variable) -> values.putIfAbsent(value, "credential-variable"));
        // A variable named as a credential that the tool does not declare is redacted too
        if (!declared.isEmpty()) {
            ToolDefValidator.credentialValues(env, List.of()).forEach((value, variable) -> values.putIfAbsent(value, "credential-variable"));
        }
        var scrubbed = SecretRedactor.scrubText(text, values);
        if (!scrubbed.hits().isEmpty()) audit(tool, name + " redacted " + scrubbed.hits(), "redacted");
        return scrubbed;
    }

    /** A short text of the user's, such as a description, scrubbed as a definition is. */
    private static String scrub(String text, Host host) {
        return SecretRedactor.scrubText(text, host.secrets()).text();
    }

    private static JqArray redactions(SecretRedactor.Scrubbed scrubbed) {
        var list = JqArray.arrayBuilder();
        new java.util.TreeMap<>(scrubbed.hits()).forEach((kind, count) ->
                list.add(JqObject.builder(2).put("kind", kind).put("count", (long) count).build()));
        return list.build();
    }

    private static JqArray names(List<ImageDef> defs) {
        var list = JqArray.arrayBuilder();
        defs.forEach(d -> list.add(d.getName()));
        return list.build();
    }

    private static Path sourceOf(ImageDef def) {
        return Path.of(def.getSource());
    }

    private static String layerOf(ImageDef def) {
        return def.isBuiltIn() ? "built-in" : layerOfPath(sourceOf(def));
    }

    /** {@code user} for a file of isx's own configuration directory, else {@code search-path}. */
    static String layerOfPath(Path source) {
        return source.toAbsolutePath().normalize().startsWith(SpawnConfig.configDir().toAbsolutePath().normalize())
                ? "user" : "search-path";
    }

    private static String requireName(DefinitionKind kind, String name) {
        var stripped = name.strip();
        try {
            DestinationPolicy.validateName(kind, stripped);
        } catch (IllegalArgumentException e) {
            throw new ToolError(ToolError.Code.INVALID_ARGUMENT, OutputFormat.oneLine(e.getMessage()));
        }
        return stripped;
    }

    private ToolError notFound(DefinitionKind kind, String name, Host host) {
        var staged = host.manifest().findEntry(kind, name).isPresent();
        return new ToolError(ToolError.Code.NOT_FOUND, "The host defines no " + kind.wireName() + " '" + name + "'"
                + (staged ? "; this session has staged it, which list_staged shows." : ". list_" + kind.wireName() + "s lists them."));
    }

    /** The built-in {@code name} as isx ships it, which an override replaces: "" for a tool isx defines in Java. */
    private static String builtinBase(DefinitionKind kind, String name) {
        if (kind == DefinitionKind.TEMPLATE) return builtinResource(ImageDef.RESOURCE_DIR + ImageDef.builtinFilenameFor(name));
        var file = ToolDefLoader.builtinToolFilename(name);
        return file == null ? "" : builtinResource(ToolDefLoader.RESOURCE_DIR + file);
    }

    /** The description of the YAML built-in tool {@code name} as isx ships it, or "" when it has none. */
    private static String builtinToolDescription(String name) {
        var yaml = builtinResource(ToolDefLoader.RESOURCE_DIR + ToolDefLoader.builtinToolFilename(name));
        try {
            var def = ToolDef.loadFromStream(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
            return def == null ? "" : Objects.requireNonNullElse(def.getDescription(), "");
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }

    private static String builtinResource(String path) {
        try (var in = WorkshopTools.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) throw new ToolError(ToolError.Code.INTERNAL, "isx is missing its built-in " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ToolError(ToolError.Code.INTERNAL, "isx could not read its built-in " + path);
        }
    }

    private void audit(String tool, String detail, String outcome) {
        McpAuditLog.record(binding.label(), tool, binding.instance(), detail, 0, outcome);
    }

    /** Every tool, with the session's stamp checked again before each call. */
    static List<McpTool> bound(List<McpTool> tools, WorkshopBinding binding) {
        return tools.stream().map(t -> new McpTool(t.name(), t.description(), t.inputSchema(), t.outputSchema(),
                t.annotations(), (args, ctx) -> {
                    binding.requireCurrent();
                    return t.handler().call(args, ctx);
                })).toList();
    }

    /** For a test: the tools, keyed by name. */
    Map<String, McpTool> byName() {
        var map = new LinkedHashMap<String, McpTool>();
        all().forEach(t -> map.put(t.name(), t));
        return map;
    }
}
