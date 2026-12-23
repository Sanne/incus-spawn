package dev.incusspawn.workshop;

import dev.incusspawn.Environment;
import dev.incusspawn.OwnDirectory;
import dev.incusspawn.config.SchemaModeline;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.workshop.WorkshopManifest.AllowedRead;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import dev.incusspawn.workshop.WorkshopManifest.Operation;
import dev.incusspawn.workshop.WorkshopManifest.PendingReadRequest;
import dev.incusspawn.workshop.WorkshopManifest.ReadTier;
import dev.incusspawn.workshop.WorkshopManifest.StagedEntry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Host-side staging store for {@code isx workshop} sessions (#3335): persists each session's
 * manifest under {@code ~/.local/state/incus-spawn/staging/<session-id>/manifest.json} strictly
 * through {@link HostFile}.
 *
 * <p>Never writes to {@code ~/.config/incus-spawn/}, {@code searchPaths}, {@code config.yaml} or
 * {@code mcp.yaml}. Enforces per-file byte size caps, staged entry count caps, session ID
 * confinement and definition name validation.
 */
public final class StagingStore {

    /** Default maximum UTF-8 byte size for any single staged YAML file (256 KiB). */
    public static final int DEFAULT_MAX_ENTRY_BYTES = 256 * 1024;

    /** Default maximum number of staged entries per workshop session. */
    public static final int DEFAULT_MAX_ENTRIES = 32;

    /** Maximum UTF-8 byte size for an agent-supplied summary string (4 KiB). */
    public static final int DEFAULT_MAX_SUMMARY_BYTES = 4 * 1024;

    /** Maximum number of pending read requests kept per workshop session. */
    public static final int DEFAULT_MAX_PENDING_READS = 64;

    /** Maximum number of definitions on a session's read allowlist. */
    public static final int DEFAULT_MAX_ALLOWED_READS = 256;

    /** Maximum UTF-8 byte size of an agent-supplied read request's reason (4 KiB). */
    public static final int MAX_REASON_BYTES = 4 * 1024;

    /** Maximum UTF-8 byte size of a read request's or allowlist entry's path. */
    public static final int MAX_PATH_BYTES = 4 * 1024;

    /** Maximum UTF-8 byte size of a read request's definition name or layer. */
    public static final int MAX_LABEL_BYTES = 256;

    /** Directory under the staging root holding one lock file per session. */
    static final String LOCKS_DIRNAME = ".locks";

    static final String MANIFEST_FILENAME = "manifest.json";

    /**
     * The lock every apply holds, whatever its session: its name starts with a dot, which no
     * session ID does ({@link Environment#STAGING_SESSION_ID}), so it is never a session's.
     */
    static final String APPLY_LOCK_FILENAME = ".apply.lock";

    /** Thrown when a staged proposal exceeds configured per-file or per-session caps. */
    public static final class StagingLimitException extends IllegalArgumentException {
        public StagingLimitException(String message) {
            super(message);
        }
    }

    /** The prefix of every workshop instance's name, followed by {@link #shortId} of its session. */
    public static final String INSTANCE_PREFIX = "workshop-";

    /** How much of a session's ID its instance's name holds. */
    static final int SHORT_ID = 8;

    /** The least of a session's ID that names it: one character typed by mistake never does. */
    static final int MIN_NAMED = 4;

    /** How long {@link #open} waits, long enough to outlast someone's {@link #isOpen}. */
    private static final Duration OPEN_WAIT = Duration.ofSeconds(1);

    private final Path stagingRoot;
    private final int maxEntryBytes;
    private final int maxEntries;
    private final Clock clock;

    public StagingStore() {
        this(Environment.stagingDir(), DEFAULT_MAX_ENTRY_BYTES, DEFAULT_MAX_ENTRIES, Clock.systemUTC());
    }

    public StagingStore(Path stagingRoot) {
        this(stagingRoot, DEFAULT_MAX_ENTRY_BYTES, DEFAULT_MAX_ENTRIES, Clock.systemUTC());
    }

    public StagingStore(Path stagingRoot, int maxEntryBytes, int maxEntries) {
        this(stagingRoot, maxEntryBytes, maxEntries, Clock.systemUTC());
    }

    StagingStore(Path stagingRoot, int maxEntryBytes, int maxEntries, Clock clock) {
        this.stagingRoot = Objects.requireNonNull(stagingRoot, "stagingRoot").toAbsolutePath().normalize();
        if (maxEntryBytes <= 0) throw new IllegalArgumentException("maxEntryBytes must be positive");
        if (maxEntries <= 0) throw new IllegalArgumentException("maxEntries must be positive");
        this.maxEntryBytes = maxEntryBytes;
        this.maxEntries = maxEntries;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public Path stagingRoot() {
        return stagingRoot;
    }

    public int maxEntryBytes() {
        return maxEntryBytes;
    }

    public int maxEntries() {
        return maxEntries;
    }

    /** Resolve and validate the confined directory for {@code sessionId}. */
    public Path sessionDir(String sessionId) {
        validateSessionId(sessionId);
        var dir = stagingRoot.resolve(sessionId).normalize();
        if (!dir.startsWith(stagingRoot) || !stagingRoot.equals(dir.getParent())) {
            throw new IllegalArgumentException("Session ID escapes staging directory: "
                    + OutputFormat.oneLine(sessionId));
        }
        return dir;
    }

    /** Validate a session ID before resolving any filesystem path under the staging root. */
    public static void validateSessionId(String sessionId) {
        if (sessionId == null || !Environment.STAGING_SESSION_ID.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("Invalid workshop session ID: "
                    + OutputFormat.oneLine(String.valueOf(sessionId)));
        }
    }

    /**
     * Create a new workshop session manifest. Fails if a manifest already exists for
     * {@code sessionId}.
     */
    public WorkshopManifest createSession(String sessionId, ReadTier readTier, String instanceName,
                                          String baseTemplate, String workspaceRepo) throws IOException {
        return createSession(sessionId, readTier, instanceName, baseTemplate, workspaceRepo, null, null);
    }

    /** {@link #createSession(String, ReadTier, String, String, String)}, with the agent and the directory a resume needs. */
    public WorkshopManifest createSession(String sessionId, ReadTier readTier, String instanceName, String baseTemplate,
                                          String workspaceRepo, String agent, String workspaceDir) throws IOException {
        Objects.requireNonNull(readTier, "readTier");
        var dir = sessionDir(sessionId);
        var manifest = WorkshopManifest.create(sessionId, readTier, instanceName, baseTemplate,
                workspaceRepo, agent, workspaceDir, clock.instant());
        OwnDirectory.createPrivate(dir);
        var file = dir.resolve(MANIFEST_FILENAME);
        var created = HostFile.at(file).durable().notFollowingLinks().ownerOnly().createOnce(manifest.toJson());
        if (!created) {
            throw new IllegalStateException("Workshop session already exists: " + sessionId);
        }
        return manifest;
    }

    /** Read the session manifest if present; empty when the session does not exist. */
    public Optional<WorkshopManifest> load(String sessionId) throws IOException {
        var file = sessionDir(sessionId).resolve(MANIFEST_FILENAME);
        var json = HostFile.readStringIfPresent(file);
        if (json.isEmpty()) return Optional.empty();
        var manifest = WorkshopManifest.fromJson(json.get());
        if (!sessionId.equals(manifest.metadata().sessionId())) {
            throw new IOException("Manifest sessionId '" + manifest.metadata().sessionId()
                    + "' does not match directory '" + sessionId + "'");
        }
        return Optional.of(manifest);
    }

    /**
     * The sessions {@code named} names, sorted: the one of that whole ID, else every one whose ID
     * starts with it, with or without the {@link #INSTANCE_PREFIX} a workshop instance's name puts
     * before it (#3477). Empty for text that names none, or is shorter than {@link #MIN_NAMED}.
     */
    public List<String> find(String named) throws IOException {
        if (named == null) return List.of();
        var all = listSessions();
        if (all.contains(named)) return List.of(named);
        var start = named.startsWith(INSTANCE_PREFIX) ? named.substring(INSTANCE_PREFIX.length()) : named;
        if (start.length() < MIN_NAMED) return List.of();
        return all.stream().filter(id -> id.startsWith(start)).toList();
    }

    /** The start of {@code sessionId} its instance's name holds, which names the session in every command. */
    public static String shortId(String sessionId) {
        return sessionId.length() <= SHORT_ID ? sessionId : sessionId.substring(0, SHORT_ID);
    }

    /**
     * Marks the session as open in this process, which gives its agent a terminal, until the lock
     * is closed or the process ends however it ends, a closed terminal included (#3478). Held by
     * one process at a time, so two never drive one conversation; a
     * {@link HostLock.HostLockException} when another holds it.
     */
    public HostLock open(String sessionId) throws IOException {
        OwnDirectory.createPrivate(stagingRoot.resolve(LOCKS_DIRNAME));
        return HostLock.acquire(openLockFile(sessionId), "running workshop session " + sessionId, waiting -> {}, OPEN_WAIT);
    }

    /**
     * Whether a process holds {@link #open}. One that cannot be asked counts as open, so nothing
     * is offered for cleaning up on a guess. So does one that another process asks about at the
     * same moment, until the next call: {@link HostLock#acquireShared} would let both ask, but it
     * says that it degraded only once per file and process, and then takes the file for free.
     */
    public boolean isOpen(String sessionId) {
        return isOpen(sessionId, Duration.ZERO);
    }

    /** {@link #isOpen(String)}, waiting up to {@code wait} for a holder that only asks, as another call of this does. */
    public boolean isOpen(String sessionId, Duration wait) {
        var file = openLockFile(sessionId);
        if (!Files.exists(file)) return false;
        // Never the degrading form, which takes a file that cannot be locked for a free one
        try (var free = HostLock.acquire(file, "asking after workshop session " + sessionId, waiting -> {}, wait)) {
            return false;
        } catch (HostLock.HostLockException | IllegalStateException held) {
            return true;
        }
    }

    private Path openLockFile(String sessionId) {
        validateSessionId(sessionId);
        // No session ID holds a dot, so this is never another session's own lock
        return stagingRoot.resolve(LOCKS_DIRNAME).resolve(sessionId + ".open.lock");
    }

    /** Read an existing session manifest, throwing {@link NoSuchFileException} if absent. */
    public WorkshopManifest loadRequired(String sessionId) throws IOException {
        return load(sessionId).orElseThrow(() -> new NoSuchFileException(
                sessionDir(sessionId).resolve(MANIFEST_FILENAME).toString()));
    }

    /** All persisted session IDs under {@link #stagingRoot()}, sorted. */
    public List<String> listSessions() throws IOException {
        if (!Files.isDirectory(stagingRoot)) return List.of();
        try (var stream = Files.list(stagingRoot)) {
            return stream
                    .filter(Files::isDirectory)
                    .filter(dir -> Files.isRegularFile(dir.resolve(MANIFEST_FILENAME)))
                    .map(dir -> dir.getFileName().toString())
                    .filter(name -> Environment.STAGING_SESSION_ID.matcher(name).matches())
                    .sorted()
                    .toList();
        }
    }

    /** Stage a new definition creation, applying the schema modeline and enforcing size/count caps. */
    public StagedEntry stageCreate(String sessionId, DefinitionKind kind, String name,
                                   DestinationPolicy.ResolvedTarget target, String candidateYaml,
                                   String summary) throws IOException {
        Objects.requireNonNull(target, "target");
        DestinationPolicy.validateName(kind, name);
        if (target.overridesBuiltIn() || target.baseSha256() != null) {
            throw new IllegalArgumentException("A staged create must target a new file with no base SHA-256");
        }
        var yaml = applyModeline(kind, requireNonNullYaml(candidateYaml));
        checkEntryBytes(yaml, name);
        checkSummaryBytes(summary);

        return locked(sessionId, () -> {
            var manifest = loadRequired(sessionId);
            var id = StagedEntry.idFor(kind, name);
            checkEntryCount(manifest, id);
            var now = clock.instant();
            var entry = new StagedEntry(id, Operation.CREATE, kind, name, target.targetPath(),
                    false, null, yaml, summary, now);
            requireDistinctTarget(manifest, entry);
            writeManifest(manifest.withStagedEntry(entry, now));
            return entry;
        });
    }

    /** Stage an edit of an existing definition (or a user override of a built-in). */
    public StagedEntry stageEdit(String sessionId, DefinitionKind kind, String name,
                                 DestinationPolicy.ResolvedTarget target, String candidateYaml,
                                 String summary) throws IOException {
        Objects.requireNonNull(target, "target");
        DestinationPolicy.validateName(kind, name);
        if (!target.overridesBuiltIn() && target.baseSha256() == null) {
            throw new IllegalArgumentException("A staged edit of an existing file requires its base SHA-256");
        }
        var yaml = target.overridesBuiltIn()
                ? applyModeline(kind, requireNonNullYaml(candidateYaml))
                : requireNonNullYaml(candidateYaml);
        checkEntryBytes(yaml, name);
        checkSummaryBytes(summary);

        return locked(sessionId, () -> {
            var manifest = loadRequired(sessionId);
            var id = StagedEntry.idFor(kind, name);
            checkEntryCount(manifest, id);
            var now = clock.instant();
            var entry = new StagedEntry(id, Operation.EDIT, kind, name, target.targetPath(),
                    target.overridesBuiltIn(), target.baseSha256(), yaml, summary, now);
            requireDistinctTarget(manifest, entry);
            writeManifest(manifest.withStagedEntry(entry, now));
            return entry;
        });
    }

    /** Stage deletion of an existing non-built-in definition. */
    public StagedEntry stageDelete(String sessionId, DefinitionKind kind, String name,
                                   DestinationPolicy.ResolvedTarget target, String summary) throws IOException {
        Objects.requireNonNull(target, "target");
        DestinationPolicy.validateName(kind, name);
        if (target.overridesBuiltIn() || target.baseSha256() == null) {
            throw new IllegalArgumentException("A staged delete requires an existing non-built-in file with base SHA-256");
        }
        checkSummaryBytes(summary);

        return locked(sessionId, () -> {
            var manifest = loadRequired(sessionId);
            var id = StagedEntry.idFor(kind, name);
            checkEntryCount(manifest, id);
            var now = clock.instant();
            var entry = new StagedEntry(id, Operation.DELETE, kind, name, target.targetPath(),
                    false, target.baseSha256(), null, summary, now);
            requireDistinctTarget(manifest, entry);
            writeManifest(manifest.withStagedEntry(entry, now));
            return entry;
        });
    }

    /** Replace the candidate YAML of an existing staged create or edit (for host review {@code $EDITOR} edits). */
    public StagedEntry updateCandidateYaml(String sessionId, String entryId, String newYaml) throws IOException {
        return updateCandidateYaml(sessionId, entryId, null, newYaml);
    }

    /**
     * {@link #updateCandidateYaml(String, String, String)} of the entry a person edited, {@code shown}:
     * refused when the agent staged it again or withdrew it since, so a person's edit never
     * replaces a version they did not see.
     */
    public StagedEntry updateCandidateYaml(String sessionId, StagedEntry shown, String newYaml) throws IOException {
        Objects.requireNonNull(shown, "shown");
        return updateCandidateYaml(sessionId, shown.id(), shown, newYaml);
    }

    private StagedEntry updateCandidateYaml(String sessionId, String entryId, StagedEntry shown, String newYaml)
            throws IOException {
        return locked(sessionId, () -> {
            var manifest = loadRequired(sessionId);
            var existing = manifest.findEntry(entryId)
                    .orElseThrow(() -> new IllegalArgumentException("No staged entry with ID: " + entryId));
            if (shown != null && !existing.equals(shown)) {
                throw new IllegalArgumentException("The agent changed this proposal after it was shown");
            }
            if (existing.operation() == Operation.DELETE) {
                throw new IllegalArgumentException("Cannot edit YAML of a staged delete: " + entryId);
            }
            var yaml = requireNonNullYaml(newYaml);
            checkEntryBytes(yaml, existing.name());
            var now = clock.instant();
            var updated = new StagedEntry(existing.id(), existing.operation(), existing.kind(), existing.name(),
                    existing.targetPath(), existing.overridesBuiltIn(), existing.baseSha256(),
                    yaml, existing.summary(), now);
            writeManifest(manifest.withStagedEntry(updated, now));
            return updated;
        });
    }

    /** Remove one staged entry by ID. Returns true if an entry was removed. */
    public boolean unstage(String sessionId, String entryId) throws IOException {
        return locked(sessionId, () -> {
            var manifest = loadRequired(sessionId);
            if (manifest.findEntry(entryId).isEmpty()) return false;
            writeManifest(manifest.withoutStagedEntry(entryId, clock.instant()));
            return true;
        });
    }

    /**
     * Remove the staged entries {@code shown}, as a person discarding the proposals they were
     * shown: an entry staged since they were shown stays, a new version of one of them included.
     */
    public WorkshopManifest unstageAll(String sessionId, Collection<StagedEntry> shown) throws IOException {
        return locked(sessionId, () -> {
            var manifest = loadRequired(sessionId);
            var unchanged = shown.stream()
                    .filter(entry -> manifest.findEntry(entry.id()).filter(entry::equals).isPresent())
                    .map(StagedEntry::id)
                    .toList();
            return removeAppliedEntriesLocked(sessionId, unchanged);
        });
    }

    /** Remove entries that have already been applied to disk. */
    public WorkshopManifest removeAppliedEntries(String sessionId, Collection<String> appliedIds) throws IOException {
        return locked(sessionId, () -> removeAppliedEntriesLocked(sessionId, appliedIds));
    }

    /** {@link #removeAppliedEntries} for a caller already holding {@link #lock}. */
    WorkshopManifest removeAppliedEntriesLocked(String sessionId, Collection<String> appliedIds) throws IOException {
        var manifest = loadRequired(sessionId);
        var updated = manifest.withoutStagedEntries(appliedIds, clock.instant());
        writeManifest(updated);
        return updated;
    }

    /** Record a pending read request when the agent requests a definition outside its grant. */
    public WorkshopManifest recordPendingRead(String sessionId, PendingReadRequest request) throws IOException {
        Objects.requireNonNull(request, "request");
        checkBytes("read request name", request.name(), MAX_LABEL_BYTES);
        checkBytes("read request layer", request.layer(), MAX_LABEL_BYTES);
        checkBytes("read request path", request.path(), MAX_PATH_BYTES);
        checkBytes("read request reason", request.reason(), MAX_REASON_BYTES);
        return locked(sessionId, () -> {
            var manifest = loadRequired(sessionId);
            var replacing = manifest.pendingReadRequests().stream()
                    .anyMatch(p -> p.kind() == request.kind() && p.name().equals(request.name()));
            if (!replacing && manifest.pendingReadRequests().size() >= DEFAULT_MAX_PENDING_READS) {
                throw new StagingLimitException("Pending read request limit reached (" + DEFAULT_MAX_PENDING_READS + ")");
            }
            var updated = manifest.withPendingReadRequest(request, clock.instant());
            writeManifest(updated);
            return updated;
        });
    }

    /** Approve reading one definition and add it to the session's per-file allowlist. */
    public WorkshopManifest approveRead(String sessionId, DefinitionKind kind, String name, String path) throws IOException {
        return approveReads(sessionId, List.of(new AllowedRead(kind, name, path)));
    }

    /** Adds {@code reads} to the session's allowlist in one write: all of them, or none past a limit. */
    public WorkshopManifest approveReads(String sessionId, List<AllowedRead> reads) throws IOException {
        for (var read : reads) {
            checkBytes("allowed read name", read.name(), MAX_LABEL_BYTES);
            checkBytes("allowed read path", read.path(), MAX_PATH_BYTES);
        }
        return locked(sessionId, () -> {
            var updated = loadRequired(sessionId);
            for (var read : reads) updated = updated.withAllowedRead(read, clock.instant());
            if (updated.readAllowlist().size() > DEFAULT_MAX_ALLOWED_READS) {
                throw new StagingLimitException("Read allowlist limit reached (" + DEFAULT_MAX_ALLOWED_READS + ")");
            }
            writeManifest(updated);
            return updated;
        });
    }

    /** Deny and remove a pending read request. */
    public WorkshopManifest denyRead(String sessionId, DefinitionKind kind, String name) throws IOException {
        return locked(sessionId, () -> {
            var manifest = loadRequired(sessionId);
            var updated = manifest.withoutPendingReadRequest(kind, name, clock.instant());
            writeManifest(updated);
            return updated;
        });
    }

    /** Update the session's read permission tier. */
    public WorkshopManifest setReadTier(String sessionId, ReadTier tier) throws IOException {
        Objects.requireNonNull(tier, "tier");
        return locked(sessionId, () -> {
            var manifest = loadRequired(sessionId);
            var updated = manifest.withReadTier(tier, clock.instant());
            writeManifest(updated);
            return updated;
        });
    }

    /**
     * Records which instance is the session's: its name, since the workshop server serves only the
     * instance the manifest names, and Incus's id of it, which tells it from a copy after a rename.
     */
    public WorkshopManifest recordInstance(String sessionId, String instance, String instanceId) throws IOException {
        Objects.requireNonNull(instance, "instance");
        return locked(sessionId, () -> {
            var updated = loadRequired(sessionId).withInstance(instance, instanceId, clock.instant());
            writeManifest(updated);
            return updated;
        });
    }

    /** Delete the entire session staging directory and its manifest through {@link HostFile#delete}. */
    public void discardSession(String sessionId) throws IOException {
        var dir = sessionDir(sessionId);
        try (var ignored = lock(sessionId)) {
            HostFile.delete(dir).under(stagingRoot).tree();
        }
    }

    /** One load, change and write of a session's manifest, run while {@link #lock} is held. */
    @FunctionalInterface
    interface ManifestChange<T> {
        T run() throws IOException;
    }

    /**
     * Take the session's lock, held across one load, change and write of its manifest, so the
     * workshop MCP server staging and the host reviewer applying or approving never each write
     * their own next version over the other's. Not reentrant: a holder calls only the
     * {@code ...Locked} forms.
     */
    HostLock lock(String sessionId) throws IOException {
        validateSessionId(sessionId);
        var locks = OwnDirectory.createPrivate(stagingRoot.resolve(LOCKS_DIRNAME));
        return HostLock.acquire(locks.resolve(sessionId + ".lock"),
                "changing workshop session " + sessionId, waiting -> {});
    }

    /**
     * Take the lock that one apply at a time holds, across every session, from reading the host's
     * live definitions to recording what it wrote: two sessions creating the same name in two
     * destinations would otherwise both pass their freshness checks and both land. Taken before a
     * session's own {@link #lock}, never while holding one. {@link StagingApplier#applyReviewed}
     * takes it.
     */
    HostLock applyLock() throws IOException {
        var locks = OwnDirectory.createPrivate(stagingRoot.resolve(LOCKS_DIRNAME));
        return HostLock.acquire(locks.resolve(APPLY_LOCK_FILENAME), "applying workshop proposals", waiting -> {});
    }

    private <T> T locked(String sessionId, ManifestChange<T> change) throws IOException {
        try (var ignored = lock(sessionId)) {
            return change.run();
        }
    }

    private void writeManifest(WorkshopManifest manifest) throws IOException {
        var dir = sessionDir(manifest.metadata().sessionId());
        OwnDirectory.createPrivate(dir);
        var file = dir.resolve(MANIFEST_FILENAME);
        HostFile.at(file).durable().notFollowingLinks().ownerOnly().replace(manifest.toJson());
    }

    private static String requireNonNullYaml(String yaml) {
        if (yaml == null || yaml.isBlank()) {
            throw new IllegalArgumentException("Candidate YAML must not be blank");
        }
        return yaml;
    }

    private static String applyModeline(DefinitionKind kind, String yaml) {
        return switch (kind) {
            case TEMPLATE -> SchemaModeline.TEMPLATE.applyTo(yaml);
            case TOOL -> SchemaModeline.TOOL.applyTo(yaml);
        };
    }

    private void checkEntryBytes(String yaml, String name) {
        int bytes = yaml.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > maxEntryBytes) {
            throw new StagingLimitException("Staged YAML for '" + name + "' is " + bytes
                    + " bytes, exceeding the " + maxEntryBytes + "-byte limit");
        }
    }

    private static void checkSummaryBytes(String summary) {
        checkBytes("Staged summary", summary, DEFAULT_MAX_SUMMARY_BYTES);
    }

    private static void checkBytes(String what, String value, int max) {
        if (value == null) return;
        int bytes = value.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > max) {
            throw new StagingLimitException(what + " is " + bytes + " bytes, exceeding the " + max + "-byte limit");
        }
    }

    /** Refuse an entry whose target file another staged entry already writes or deletes. */
    private static void requireDistinctTarget(WorkshopManifest manifest, StagedEntry entry) {
        var others = new java.util.ArrayList<StagedEntry>(manifest.stagedEntries().size() + 1);
        for (var other : manifest.stagedEntries()) {
            if (!other.id().equals(entry.id())) others.add(other);
        }
        others.add(entry);
        DestinationPolicy.requireDistinctTargets(others);
    }

    private void checkEntryCount(WorkshopManifest manifest, String entryId) {
        if (manifest.findEntry(entryId).isPresent()) return;
        if (manifest.stagedEntries().size() >= maxEntries) {
            throw new StagingLimitException("Session already has " + manifest.stagedEntries().size()
                    + " staged entries, reaching the " + maxEntries + "-entry limit");
        }
    }
}
