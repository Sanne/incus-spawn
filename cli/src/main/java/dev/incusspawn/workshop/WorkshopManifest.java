package dev.incusspawn.workshop;

import dev.incusspawn.config.Jjq;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Persisted manifest of one {@code isx workshop} session (#3335): session metadata, read
 * permission tier, per-file read allowlist, pending read requests and staged create/edit/delete
 * entries.
 *
 * <p>Serialized strictly as JSON through jjq's value tree ({@link JqObject}, {@link JqArray},
 * {@link JqValues#parseStrict}), requiring no reflection in GraalVM native images.
 */
public record WorkshopManifest(
        int version,
        SessionMetadata metadata,
        ReadTier readTier,
        List<AllowedRead> readAllowlist,
        List<PendingReadRequest> pendingReadRequests,
        List<StagedEntry> stagedEntries
) {
    /** Current on-disk manifest schema version. */
    public static final int CURRENT_VERSION = 1;

    public WorkshopManifest {
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(readTier, "readTier");
        readAllowlist = List.copyOf(readAllowlist);
        pendingReadRequests = List.copyOf(pendingReadRequests);
        stagedEntries = List.copyOf(stagedEntries);
    }

    /** Host read-permission tier granted to a workshop session. */
    public enum ReadTier {
        /** Level 0: bundled docs, schemas, built-in templates/tools and account names only. */
        BUILTIN("builtin"),
        /** Level 1: adds metadata (names, parents, descriptions, tool lists) for user/searchPaths definitions. */
        METADATA("metadata"),
        /** Level 2: full scrubbed YAML of user and searchPaths definitions. */
        FULL("full");

        private final String wireName;

        ReadTier(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static ReadTier fromWire(String value) {
            if (value == null) throw new IllegalArgumentException("Missing read tier");
            var normalized = value.strip().toLowerCase(Locale.ROOT);
            for (var tier : values()) {
                if (tier.wireName.equals(normalized)) return tier;
            }
            throw new IllegalArgumentException("Unknown read tier: " + value);
        }
    }

    /** Kind of host definition staged by a workshop session (extensible to tools in stage 7). */
    public enum DefinitionKind {
        TEMPLATE("template"),
        TOOL("tool");

        private final String wireName;

        DefinitionKind(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static DefinitionKind fromWire(String value) {
            if (value == null) throw new IllegalArgumentException("Missing definition kind");
            var normalized = value.strip().toLowerCase(Locale.ROOT);
            for (var kind : values()) {
                if (kind.wireName.equals(normalized)) return kind;
            }
            throw new IllegalArgumentException("Unknown definition kind: " + value);
        }
    }

    /** Staged mutation operation. */
    public enum Operation {
        CREATE("create"),
        EDIT("edit"),
        DELETE("delete");

        private final String wireName;

        Operation(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static Operation fromWire(String value) {
            if (value == null) throw new IllegalArgumentException("Missing operation");
            var normalized = value.strip().toLowerCase(Locale.ROOT);
            for (var op : values()) {
                if (op.wireName.equals(normalized)) return op;
            }
            throw new IllegalArgumentException("Unknown operation: " + value);
        }
    }

    /**
     * Session metadata stored in the manifest header.
     *
     * @param agent        the tool name of the agent the workshop runs, so a later resume starts
     *                     the one that holds the conversation; null when not recorded
     * @param workspaceDir the directory in the instance's {@code ~/workspace} the repository was to
     *                     be cloned into, where the agent runs when it is there; null for none
     * @param instanceId   the id Incus gave the instance ({@code volatile.uuid}): a rename keeps it
     *                     and a copy gets its own, so it alone tells the two apart; null when not recorded
     */
    public record SessionMetadata(
            String sessionId,
            Instant createdAt,
            Instant updatedAt,
            String instanceName,
            String baseTemplate,
            String workspaceRepo,
            String agent,
            String workspaceDir,
            String instanceId
    ) {
        public SessionMetadata {
            Objects.requireNonNull(sessionId, "sessionId");
            Objects.requireNonNull(createdAt, "createdAt");
            Objects.requireNonNull(updatedAt, "updatedAt");
        }

        public SessionMetadata withUpdatedAt(Instant now) {
            return new SessionMetadata(sessionId, createdAt, now, instanceName, baseTemplate, workspaceRepo,
                    agent, workspaceDir, instanceId);
        }
    }

    /**
     * One explicitly approved definition on the session's per-file read allowlist: its whole file,
     * or with {@link ReadTier#METADATA} only what that tier shows of a definition.
     */
    public record AllowedRead(DefinitionKind kind, String name, String path, ReadTier tier) {
        public AllowedRead {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(name, "name");
            if (tier != ReadTier.FULL && tier != ReadTier.METADATA) {
                throw new IllegalArgumentException("An allowed read is full or metadata, not " + tier);
            }
        }

        public AllowedRead(DefinitionKind kind, String name, String path) {
            this(kind, name, path, ReadTier.FULL);
        }
    }

    /** A mid-session read request recorded when the agent asked for a definition outside its grant. */
    public record PendingReadRequest(
            DefinitionKind kind,
            String name,
            String layer,
            String path,
            String reason,
            Instant requestedAt
    ) {
        public PendingReadRequest {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(layer, "layer");
            Objects.requireNonNull(requestedAt, "requestedAt");
            reason = reason == null ? "" : reason;
        }
    }

    /**
     * One staged definition change inside a session.
     *
     * @param id               stable entry identifier within the session ({@code <kind>:<name>})
     * @param operation        {@code create}, {@code edit} or {@code delete}
     * @param kind             {@code template} (extensible to {@code tool})
     * @param name             validated definition name
     * @param targetPath       host target path resolved strictly by {@link DestinationPolicy}
     * @param overridesBuiltIn true when editing a built-in definition creates a user override
     * @param baseSha256       hex SHA-256 of the base file at staging time for edits of existing
     *                         files and deletes; null for creates and new built-in overrides
     * @param candidateYaml    proposed YAML content for creates and edits; null for deletes
     * @param summary          short agent-authored summary of the change
     * @param stagedAt         when this proposal was last staged
     */
    public record StagedEntry(
            String id,
            Operation operation,
            DefinitionKind kind,
            String name,
            Path targetPath,
            boolean overridesBuiltIn,
            String baseSha256,
            String candidateYaml,
            String summary,
            Instant stagedAt
    ) {
        public StagedEntry {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(operation, "operation");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(targetPath, "targetPath");
            Objects.requireNonNull(stagedAt, "stagedAt");
            summary = summary == null ? "" : summary;
        }

        /** Canonical entry ID for a definition kind and name. */
        public static String idFor(DefinitionKind kind, String name) {
            return kind.wireName() + ":" + name;
        }
    }

    /** Create an empty initial manifest for a newly opened workshop session. */
    public static WorkshopManifest create(String sessionId, ReadTier readTier, String instanceName,
                                          String baseTemplate, String workspaceRepo, Instant now) {
        return create(sessionId, readTier, instanceName, baseTemplate, workspaceRepo, null, null, now);
    }

    /** {@link #create(String, ReadTier, String, String, String, Instant)}, with what a resume needs. */
    public static WorkshopManifest create(String sessionId, ReadTier readTier, String instanceName, String baseTemplate,
                                          String workspaceRepo, String agent, String workspaceDir, Instant now) {
        var meta = new SessionMetadata(sessionId, now, now, instanceName, baseTemplate, workspaceRepo, agent, workspaceDir, null);
        return new WorkshopManifest(CURRENT_VERSION, meta, readTier, List.of(), List.of(), List.of());
    }

    /** Find a staged entry by its ID ({@code template:<name>}). */
    public Optional<StagedEntry> findEntry(String id) {
        return stagedEntries.stream().filter(e -> e.id().equals(id)).findFirst();
    }

    /** Find a staged entry by definition kind and name. */
    public Optional<StagedEntry> findEntry(DefinitionKind kind, String name) {
        return stagedEntries.stream().filter(e -> e.kind() == kind && e.name().equals(name)).findFirst();
    }

    /** Whether the session has staged changes or pending read requests waiting for human review. */
    public boolean hasPendingWork() {
        return !stagedEntries.isEmpty() || !pendingReadRequests.isEmpty();
    }

    public WorkshopManifest withReadTier(ReadTier tier, Instant now) {
        return new WorkshopManifest(version, metadata.withUpdatedAt(now), tier,
                readAllowlist, pendingReadRequests, stagedEntries);
    }

    /** The manifest of a session whose instance is named {@code instance} and has Incus's id {@code instanceId}. */
    public WorkshopManifest withInstance(String instance, String instanceId, Instant now) {
        var meta = new SessionMetadata(metadata.sessionId(), metadata.createdAt(), now, instance, metadata.baseTemplate(),
                metadata.workspaceRepo(), metadata.agent(), metadata.workspaceDir(), instanceId);
        return new WorkshopManifest(version, meta, readTier, readAllowlist, pendingReadRequests, stagedEntries);
    }

    public WorkshopManifest withAllowedRead(AllowedRead allowed, Instant now) {
        var list = new ArrayList<AllowedRead>(readAllowlist.size() + 1);
        for (var existing : readAllowlist) {
            if (existing.kind() == allowed.kind() && existing.name().equals(allowed.name())) continue;
            list.add(existing);
        }
        list.add(allowed);
        var pending = pendingReadRequests.stream()
                .filter(p -> !(p.kind() == allowed.kind() && p.name().equals(allowed.name())))
                .toList();
        return new WorkshopManifest(version, metadata.withUpdatedAt(now), readTier,
                list, pending, stagedEntries);
    }

    public WorkshopManifest withPendingReadRequest(PendingReadRequest request, Instant now) {
        var pending = new ArrayList<PendingReadRequest>(pendingReadRequests.size() + 1);
        for (var existing : pendingReadRequests) {
            if (existing.kind() == request.kind() && existing.name().equals(request.name())) continue;
            pending.add(existing);
        }
        pending.add(request);
        return new WorkshopManifest(version, metadata.withUpdatedAt(now), readTier,
                readAllowlist, pending, stagedEntries);
    }

    public WorkshopManifest withoutPendingReadRequest(DefinitionKind kind, String name, Instant now) {
        var pending = pendingReadRequests.stream()
                .filter(p -> !(p.kind() == kind && p.name().equals(name)))
                .toList();
        return new WorkshopManifest(version, metadata.withUpdatedAt(now), readTier,
                readAllowlist, pending, stagedEntries);
    }

    /**
     * Add or replace the staged entry for {@code (entry.kind(), entry.name())}, preserving the
     * order of existing entries when replacing in place.
     */
    public WorkshopManifest withStagedEntry(StagedEntry entry, Instant now) {
        var byId = new LinkedHashMap<String, StagedEntry>();
        for (var existing : stagedEntries) {
            byId.put(existing.id(), existing);
        }
        byId.put(entry.id(), entry);
        return new WorkshopManifest(version, metadata.withUpdatedAt(now), readTier,
                readAllowlist, pendingReadRequests, List.copyOf(byId.values()));
    }

    public WorkshopManifest withoutStagedEntry(String id, Instant now) {
        var remaining = stagedEntries.stream().filter(e -> !e.id().equals(id)).toList();
        return new WorkshopManifest(version, metadata.withUpdatedAt(now), readTier,
                readAllowlist, pendingReadRequests, remaining);
    }

    public WorkshopManifest withoutStagedEntries(Collection<String> ids, Instant now) {
        var drop = Set.copyOf(ids);
        var remaining = stagedEntries.stream().filter(e -> !drop.contains(e.id())).toList();
        return new WorkshopManifest(version, metadata.withUpdatedAt(now), readTier,
                readAllowlist, pendingReadRequests, remaining);
    }

    // ---- Strict JSON serialization and deserialization ----

    public String toJson() {
        var meta = JqObject.builder(9)
                .put("sessionId", metadata.sessionId())
                .put("createdAt", metadata.createdAt().toString())
                .put("updatedAt", metadata.updatedAt().toString());
        if (metadata.instanceName() != null) meta.put("instanceName", metadata.instanceName());
        if (metadata.baseTemplate() != null) meta.put("baseTemplate", metadata.baseTemplate());
        if (metadata.workspaceRepo() != null) meta.put("workspaceRepo", metadata.workspaceRepo());
        if (metadata.agent() != null) meta.put("agent", metadata.agent());
        if (metadata.workspaceDir() != null) meta.put("workspaceDir", metadata.workspaceDir());
        if (metadata.instanceId() != null) meta.put("instanceId", metadata.instanceId());

        var allowlist = JqArray.arrayBuilder();
        var metadataAllowlist = JqArray.arrayBuilder();
        for (var allowed : readAllowlist) {
            var item = JqObject.builder(3)
                    .put("kind", allowed.kind().wireName())
                    .put("name", allowed.name());
            if (allowed.path() != null) item.put("path", allowed.path());
            // Under a key of their own: an older isx takes every readAllowlist entry for a whole file
            (allowed.tier() == ReadTier.FULL ? allowlist : metadataAllowlist).add(item.build());
        }

        var pending = JqArray.arrayBuilder();
        for (var req : pendingReadRequests) {
            var item = JqObject.builder(6)
                    .put("kind", req.kind().wireName())
                    .put("name", req.name())
                    .put("layer", req.layer())
                    .put("reason", req.reason())
                    .put("requestedAt", req.requestedAt().toString());
            if (req.path() != null) item.put("path", req.path());
            pending.add(item.build());
        }

        var entries = JqArray.arrayBuilder();
        for (var entry : stagedEntries) {
            var item = JqObject.builder(10)
                    .put("id", entry.id())
                    .put("operation", entry.operation().wireName())
                    .put("kind", entry.kind().wireName())
                    .put("name", entry.name())
                    .put("targetPath", entry.targetPath().toString())
                    .put("overridesBuiltIn", entry.overridesBuiltIn())
                    .put("summary", entry.summary())
                    .put("stagedAt", entry.stagedAt().toString());
            if (entry.baseSha256() != null) item.put("baseSha256", entry.baseSha256());
            if (entry.candidateYaml() != null) item.put("candidateYaml", entry.candidateYaml());
            entries.add(item.build());
        }

        return JqObject.builder(7)
                .put("version", version)
                .put("metadata", meta.build())
                .put("readTier", readTier.wireName())
                .put("readAllowlist", allowlist.build())
                .put("metadataAllowlist", metadataAllowlist.build())
                .put("pendingReadRequests", pending.build())
                .put("stagedEntries", entries.build())
                .build()
                .toJsonString();
    }

    public static WorkshopManifest fromJson(String json) throws IOException {
        JqValue root;
        try {
            root = JqValues.parseStrict(json);
        } catch (IllegalArgumentException e) {
            throw Jjq.tracedAs(e, new IOException("Workshop manifest is not valid JSON: " + Jjq.brief(e)));
        }
        if (!(root instanceof JqObject obj)) {
            throw new IOException("Workshop manifest root must be a JSON object");
        }
        try {
            var version = Jjq.exactInt(obj.getField("version"));
            if (version == null || version != CURRENT_VERSION) {
                throw new IOException("Unsupported workshop manifest version: " + obj.getField("version"));
            }
            var metaObj = requireObject(obj, "metadata");
            var metadata = new SessionMetadata(
                    requireString(metaObj, "sessionId"),
                    requireInstant(metaObj, "createdAt"),
                    requireInstant(metaObj, "updatedAt"),
                    optionalString(metaObj, "instanceName"),
                    optionalString(metaObj, "baseTemplate"),
                    optionalString(metaObj, "workspaceRepo"),
                    optionalString(metaObj, "agent"),
                    optionalString(metaObj, "workspaceDir"),
                    optionalString(metaObj, "instanceId")
            );
            var readTier = ReadTier.fromWire(requireString(obj, "readTier"));

            var allowlist = new ArrayList<AllowedRead>();
            for (var item : requireArray(obj, "readAllowlist")) allowlist.add(allowedRead(item, ReadTier.FULL));
            // Absent from a manifest an older isx wrote
            if (obj.getField("metadataAllowlist") instanceof JqArray listed) {
                for (var item : listed.asList()) allowlist.add(allowedRead(item, ReadTier.METADATA));
            }

            var pending = new ArrayList<PendingReadRequest>();
            for (var item : requireArray(obj, "pendingReadRequests")) {
                var p = asObject(item, "pendingReadRequests[]");
                pending.add(new PendingReadRequest(
                        DefinitionKind.fromWire(requireString(p, "kind")),
                        requireString(p, "name"),
                        requireString(p, "layer"),
                        optionalString(p, "path"),
                        optionalString(p, "reason"),
                        requireInstant(p, "requestedAt")
                ));
            }

            var entries = new ArrayList<StagedEntry>();
            for (var item : requireArray(obj, "stagedEntries")) {
                var e = asObject(item, "stagedEntries[]");
                var kind = DefinitionKind.fromWire(requireString(e, "kind"));
                var name = requireString(e, "name");
                var id = requireString(e, "id");
                var operation = Operation.fromWire(requireString(e, "operation"));
                var targetPath = Path.of(requireString(e, "targetPath"));
                var overridesBuiltIn = optionalBoolean(e, "overridesBuiltIn");
                var baseSha256 = optionalString(e, "baseSha256");
                var candidateYaml = optionalString(e, "candidateYaml");
                var summary = optionalString(e, "summary");
                var stagedAt = requireInstant(e, "stagedAt");
                entries.add(new StagedEntry(id, operation, kind, name, targetPath,
                        overridesBuiltIn, baseSha256, candidateYaml, summary, stagedAt));
            }

            return new WorkshopManifest(version, metadata, readTier, allowlist, pending, entries);
        } catch (IllegalArgumentException | DateTimeParseException e) {
            throw new IOException("Invalid workshop manifest: " + e.getMessage(), e);
        }
    }

    private static JqObject requireObject(JqObject parent, String key) {
        var value = parent.getField(key);
        if (value instanceof JqObject obj) return obj;
        throw new IllegalArgumentException("Expected object for '" + key + "'");
    }

    private static JqObject asObject(JqValue value, String context) {
        if (value instanceof JqObject obj) return obj;
        throw new IllegalArgumentException("Expected object for " + context);
    }

    private static AllowedRead allowedRead(JqValue item, ReadTier tier) {
        var a = asObject(item, "readAllowlist[]");
        return new AllowedRead(DefinitionKind.fromWire(requireString(a, "kind")), requireString(a, "name"),
                optionalString(a, "path"), tier);
    }

    private static List<JqValue> requireArray(JqObject parent, String key) {
        var value = parent.getField(key);
        if (value instanceof JqArray arr) return arr.asList();
        throw new IllegalArgumentException("Expected array for '" + key + "'");
    }

    private static String requireString(JqObject obj, String key) {
        var value = obj.getField(key);
        if (value != null && value.isString()) return value.asText();
        throw new IllegalArgumentException("Expected string for '" + key + "'");
    }

    private static String optionalString(JqObject obj, String key) {
        var value = obj.getField(key);
        if (value == null || value.isNull()) return null;
        if (value.isString()) return value.asText();
        throw new IllegalArgumentException("Expected string for '" + key + "'");
    }

    private static boolean optionalBoolean(JqObject obj, String key) {
        var value = obj.getField(key);
        if (value == null || value.isNull()) return false;
        if (value.isBoolean()) return value.asBoolean(false);
        throw new IllegalArgumentException("Expected boolean for '" + key + "'");
    }

    private static Instant requireInstant(JqObject obj, String key) {
        return Instant.parse(requireString(obj, key));
    }
}
