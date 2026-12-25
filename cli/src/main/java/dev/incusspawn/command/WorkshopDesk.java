package dev.incusspawn.command;

import dev.incusspawn.config.TemplateReach;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.workshop.DestinationPolicy;
import dev.incusspawn.workshop.OverlayValidator;
import dev.incusspawn.workshop.OverlayValidator.ReachDelta;
import dev.incusspawn.workshop.StagingApplier;
import dev.incusspawn.workshop.StagingApplier.ApplyResult;
import dev.incusspawn.workshop.StagingStore;
import dev.incusspawn.workshop.WorkshopManifest;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import dev.incusspawn.workshop.WorkshopManifest.Operation;
import dev.incusspawn.workshop.WorkshopManifest.PendingReadRequest;
import dev.incusspawn.workshop.WorkshopManifest.ReadTier;
import dev.incusspawn.workshop.WorkshopManifest.StagedEntry;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * The review of a workshop session without a terminal, for the TUI's workshop dialog (#3340): the
 * same reads, checks and writes as {@link WorkshopReview}, whose seams it uses, returned as values
 * rather than printed and asked.
 *
 * <p>Every method reads or writes host files, so the TUI calls each off its UI thread. Everything
 * a session holds was written by the agent: a caller shows its text as untrusted. A save writes only
 * the files the caller was shown ({@link StagingApplier#applyReviewed}), so a proposal the agent
 * staged again since is refused, never written unseen.
 */
public final class WorkshopDesk {

    /**
     * One session with something waiting, as the TUI's indicator counts it. {@code kept} says that no
     * terminal has its agent though its instance is there: such a session is listed with nothing waiting too.
     */
    public record Waiting(String sessionId, String instance, Instant updatedAt, int proposals, int readRequests,
                          boolean kept) {
        /** Whether the agent proposed or asked for something: false for a session listed only because it is kept. */
        public boolean hasWork() {
            return proposals > 0 || readRequests > 0;
        }
    }

    /** Every session with something waiting or kept; the sessions that could not be read are named with why. */
    public record Summary(List<Waiting> sessions, List<String> unreadable) {
        public static final Summary EMPTY = new Summary(List.of(), List.of());

        public int proposals() {
            return sessions.stream().mapToInt(Waiting::proposals).sum();
        }

        public int readRequests() {
            return sessions.stream().mapToInt(Waiting::readRequests).sum();
        }

        /** How many workshops are kept: their instances stay until a person resumes or ends them. */
        public int kept() {
            return (int) sessions.stream().filter(Waiting::kept).count();
        }

        public boolean isEmpty() {
            return sessions.isEmpty();
        }

        /** The session named {@code id}, or null when it has nothing waiting and is not kept. */
        public Waiting find(String id) {
            return sessions.stream().filter(w -> w.sessionId().equals(id)).findFirst().orElse(null);
        }
    }

    /** One line of a file or a diff: {@code +}, {@code -}, {@code @} for a hunk's place, or a space. */
    public record Line(char mark, String text) {}

    /**
     * One staged file as the review shows it.
     *
     * @param file      the file it writes, from {@code ~} under the home
     * @param place     where that is, or why the policy refuses it when {@code refused}
     * @param lead      what the content below shows, or what to look at when {@code leadIsFinding}
     * @param note      what follows the lead, or null
     * @param reach     what the template reaches on the host after the change
     * @param findings  the check's errors, warnings and missing accounts, each a sentence
     * @param proxy     what a tool tells the host's proxy that it did not before, or null
     */
    public record Proposal(StagedEntry entry, String file, String place, boolean refused, String lead,
                           boolean leadIsFinding, String note, List<Line> lines, ReachDelta reach,
                           List<String> errors, List<String> findings, OverlayValidator.ProxyChange proxy) {

        /** {@code NEW}, {@code EDIT} or {@code DELETE}. */
        public String operation() {
            return switch (entry.operation()) {
                case CREATE -> "NEW";
                case EDIT -> "EDIT";
                case DELETE -> "DELETE";
            };
        }
    }

    /**
     * A session as one read found it: its read requests, then its files in the order they are
     * written. {@code instanceId} is the id Incus gave the instance, null when none was recorded.
     */
    public record Session(String id, String instance, String instanceId, ReadTier tier, Instant updatedAt,
                          List<PendingReadRequest> reads, List<Proposal> proposals,
                          List<String> errors, List<String> warnings, List<String> widening, boolean hasErrors,
                          WorkshopReview.Round round) {

        /** The tools among the proposals that change what the host's proxy is told: each needs its own yes. */
        public List<OverlayValidator.ProxyChange> proxyChanges() {
            return proposals.stream().map(Proposal::proxy).filter(Objects::nonNull).toList();
        }

        /** This session, with {@code name} for its instance: the manifest keeps the old one after a rename. */
        public Session onInstance(String name) {
            return new Session(id, name, instanceId, tier, updatedAt, reads, proposals, errors, warnings, widening, hasErrors, round);
        }

        /** What the save writes: exactly what was shown. */
        List<StagedEntry> shown() {
            return round == null ? List.of() : round.ordered();
        }
    }

    /** How a save ended. */
    public sealed interface Saved permits Written, Refused {}

    /**
     * The files were written. {@code build} names the templates to build when a build was asked
     * for; {@code templates} and {@code tools} are those written, whether or not a build was asked
     * for; {@code shadowed} is not empty when the working directory's project would replace one of
     * the templates in a build run there, which is then not to run.
     */
    public record Written(List<String> wrote, List<String> deleted, String warning, List<String> checkouts,
                          List<String> templates, List<String> tools, List<String> build,
                          List<String> shadowed) implements Saved {}

    /** Nothing was written: why, and the details. */
    public record Refused(String why, List<String> details) implements Saved {}

    private final StagingStore store;
    private final WorkshopReview review;

    public WorkshopDesk(StagingStore store) {
        this(store, new WorkshopReview(store, null, false));
    }

    /** With {@code review}'s seams: a test's. */
    WorkshopDesk(StagingStore store, WorkshopReview review) {
        this.store = store;
        this.review = review;
    }

    /**
     * Every session holding proposals or read requests, and every kept one; never throws, naming what
     * it could not read. {@code instances} are the instances stamped with a session, as Incus lists
     * them: only a session whose own instance is among them, never a copy of it alone, can be kept,
     * so only its lock is asked about. Those with work come first, since an agent may wait on it, and
     * each has its instance's name as it is now.
     */
    public static Summary waiting(StagingStore store, List<JqValue> instances) {
        List<String> ids;
        try {
            ids = store.listSessions();
        } catch (IOException | RuntimeException e) {
            return new Summary(List.of(), List.of("the workshop sessions could not be listed: " + WorkshopReview.messageOf(e)));
        }
        var waiting = new ArrayList<Waiting>();
        var unreadable = new ArrayList<String>();
        for (var id : ids) {
            try {
                var manifest = store.load(id).orElse(null);
                if (manifest == null) continue;
                var name = WorkshopSessions.match(instances, manifest.metadata()).name();
                boolean kept = name != null && !store.isOpen(id);
                if (!kept && !manifest.hasPendingWork()) continue;
                waiting.add(new Waiting(id, name != null ? name : manifest.metadata().instanceName(), manifest.metadata().updatedAt(),
                        manifest.stagedEntries().size(), manifest.pendingReadRequests().size(), kept));
            } catch (IOException | RuntimeException e) {
                unreadable.add("workshop session " + StagingStore.shortId(id) + " could not be read: " + WorkshopReview.messageOf(e));
            }
        }
        waiting.sort(Comparator.comparing(Waiting::hasWork).reversed());
        return new Summary(List.copyOf(waiting), List.copyOf(unreadable));
    }

    /** Reads session {@code id} and checks its files against the host's definitions as they are now. */
    public Session read(String id) throws IOException {
        var manifest = store.loadRequired(id);
        var meta = manifest.metadata();
        if (manifest.stagedEntries().isEmpty()) {
            return new Session(id, meta.instanceName(), meta.instanceId(), manifest.readTier(), meta.updatedAt(),
                    manifest.pendingReadRequests(), List.of(), List.of(), List.of(), List.of(), false, null);
        }
        var round = review.round(manifest);
        var validation = round.validation();
        var proposals = new ArrayList<Proposal>();
        var widening = new ArrayList<String>();
        for (var entry : round.ordered()) {
            var destination = round.destinations().get(entry.id());
            var outside = round.outside().get(entry.id());
            var place = destination == null ? "Applying it is refused: " + outside : WorkshopReview.place(entry, destination);
            var content = WorkshopReview.content(entry, validation);
            var lines = content.lines().stream().map(l -> new Line(l.mark(), l.text())).toList();
            var checked = validation.forEntry(entry.id()).orElse(null);
            var errors = new ArrayList<String>();
            var findings = new ArrayList<String>();
            ReachDelta reach = ReachDelta.between(List.of(), List.of());
            if (checked != null) {
                reach = checked.reachDelta();
                if (reach.hasNewReach()) widening.add(entry.name());
                checked.errors().forEach(f -> errors.add(f.message()));
                checked.warnings().forEach(f -> findings.add(f.message()));
                checked.missingCredentials().forEach(m -> findings.add("It needs the " + m.credential()
                        + " account, which is not set up: '" + m.command() + "' sets it up."));
            }
            var proxy = checked == null ? null : checked.proxyChange();
            if (proxy != null) findings.add(WorkshopReview.PROXY_NOTE);
            proposals.add(new Proposal(entry, WorkshopReview.shown(entry.targetPath()).text(), place, destination == null,
                    content.lead(), content.leadIsFinding(), content.note(), lines, reach,
                    List.copyOf(errors), List.copyOf(findings), proxy));
        }
        var errors = new ArrayList<String>();
        var warnings = new ArrayList<String>();
        for (var finding : validation.globalFindings()) (finding.isError() ? errors : warnings).add(finding.message());
        return new Session(id, meta.instanceName(), meta.instanceId(), manifest.readTier(), meta.updatedAt(), manifest.pendingReadRequests(),
                List.copyOf(proposals), List.copyOf(errors), List.copyOf(warnings), List.copyOf(widening),
                validation.hasErrors(), round);
    }

    /** Session {@code id} once it was removed: nothing waits in it. */
    public static Session removed(String id) {
        return new Session(id, null, null, ReadTier.METADATA, Instant.EPOCH, List.of(), List.of(), List.of(), List.of(),
                List.of(), false, null);
    }

    /** The path a read request names as a person reads it: under the home, from {@code ~}. */
    public static String shownPath(String path) {
        return WorkshopReview.shownRequested(path).text();
    }

    /** One reach as the review words it: its field, then what it reaches. */
    public static String describe(TemplateReach reach) {
        return reach.field() + ": " + reach.detail();
    }

    /** Lets the agent read the file {@code request} names; an {@link IllegalArgumentException} says why it may not. */
    public void allow(String id, PendingReadRequest request) throws IOException {
        store.approveRead(id, request.kind(), request.name(), request.path());
    }

    /** Lets the agent read every template and tool file in the session, {@code request} as asked. */
    public void allowEvery(String id, PendingReadRequest request) throws IOException {
        WorkshopReview.allowEvery(store, id, request);
    }

    public void deny(String id, PendingReadRequest request) throws IOException {
        store.denyRead(id, request.kind(), request.name());
    }

    /**
     * Writes the files {@code session} showed, exactly as shown; with {@code thenBuild}, names the
     * templates to build, as {@code isx workshop review}'s apply does. {@code proxyConfirmed} says
     * the person confirmed, on its own, each of {@link Session#proxyChanges()} as shown; without
     * it a session holding one is refused and nothing is written.
     */
    public Saved save(Session session, boolean thenBuild, boolean proxyConfirmed) {
        var confirmed = proxyConfirmed
                ? session.proxyChanges().stream().map(OverlayValidator.ProxyChange::key).collect(Collectors.toSet())
                : java.util.Set.<String>of();
        ApplyResult result;
        try {
            result = review.applyShown(session.id(), session.shown(), confirmed);
        } catch (StagingApplier.PartialApplyException e) {
            return new Refused(WorkshopReview.messageOf(e), List.of());
        } catch (IOException | HostLock.HostLockException | IllegalArgumentException e) {
            return new Refused("The files were not written: " + WorkshopReview.messageOf(e), List.of());
        }
        return switch (result) {
            case ApplyResult.ValidationFailed failed -> {
                var details = new ArrayList<String>();
                failed.validation().allErrors().forEach(f -> details.add(f.message()));
                details.add("Every file is as it was.");
                yield new Refused("The proposals did not pass the check.", details);
            }
            case ApplyResult.ProxyUnconfirmed unconfirmed -> {
                var details = new ArrayList<String>();
                unconfirmed.changes().forEach(c -> details.add(c.entry().name() + ": " + String.join(", ", c.after().domains())));
                details.add("Every file is as it was.");
                yield new Refused("A tool's proxy rules were not confirmed as they are now.", details);
            }
            case ApplyResult.Conflict conflict -> {
                var details = new ArrayList<String>();
                for (var c : conflict.conflicts()) details.add(c.entry().name() + ": " + c.reason());
                details.add("Every file is as it was. The session is shown again as it is now; ask the agent to stage a file again if its file changed.");
                yield new Refused("A file or a proposal changed since it was shown.", details);
            }
            case ApplyResult.Applied applied -> {
                var wrote = new ArrayList<String>();
                var deleted = new ArrayList<String>();
                var checkouts = new LinkedHashSet<String>();
                for (var change : applied.changes()) {
                    (change.operation() == Operation.DELETE ? deleted : wrote).add(change.entry().name());
                    var destination = session.round().destinations().get(change.entry().id());
                    if (destination != null && destination.layer() == DestinationPolicy.Layer.SEARCH_PATH) {
                        Path root = WorkshopReview.gitRoot(change.targetPath().getParent());
                        if (root != null) checkouts.add(WorkshopReview.shown(root).text());
                    }
                }
                var templates = List.copyOf(WorkshopReview.builtAfter(applied));
                var tools = applied.changes().stream()
                        .filter(c -> c.operation() != Operation.DELETE && c.entry().kind() == DefinitionKind.TOOL)
                        .map(c -> c.entry().name()).toList();
                var shadowed = templates.isEmpty() ? List.<String>of() : review.shadowedHere(templates);
                yield new Written(List.copyOf(wrote), List.copyOf(deleted), applied.warning(),
                        List.copyOf(checkouts), templates, tools, thenBuild ? templates : List.of(), shadowed);
            }
        };
    }

    /** What a person calls the workshop: its instance, else the start of its session's id. */
    public static String label(String instance, String sessionId) {
        if (instance != null && !instance.isBlank()) return instance;
        return StagingStore.shortId(sessionId);
    }

    /** The command that makes an instance of {@code template}, as the review's build ends with it. */
    public static String branchCommand(String template) {
        return "isx branch " + WorkshopReview.branchName(template) + " --from " + template;
    }

    /**
     * Whether {@code instance} exists, still holds session {@code id}'s stamp and has the id
     * recorded for it, when one was, so ending the workshop destroys it and never an instance that
     * took its name, a copy of it included. Throws when Incus cannot say: nothing is destroyed on a guess.
     */
    public static boolean holdsSessionOrThrow(IncusClient incus, String instance, String id, String recordedId) {
        return instance != null && !instance.isBlank() && WorkshopDiscard.holdsSession(incus, instance, id, recordedId);
    }

    /**
     * The name that the instance of session {@code id} has now: {@code instance}, or its new name after
     * a rename, which only the id recorded for it shows. Null when it is gone. An export imported beside
     * the original keeps its id, so with several of them, none of that name, this throws: either may be a backup.
     * A single one may be a backup too, once the original is gone: a caller that destroys it under another name says so.
     */
    public static String instanceNowOrThrow(IncusClient incus, String instance, String id, String recordedId) {
        if (holdsSessionOrThrow(incus, instance, id, recordedId)) return instance;
        if (recordedId == null) return null;
        var found = incus.listJsonConfig().asList().stream()
                .filter(node -> WorkshopDiscard.isSessions(node, id, recordedId))
                .map(node -> node.pathText("name", null)).toList();
        if (found.size() > 1) {
            throw new IllegalStateException("several instances may be this workshop's: " + String.join(", ", found));
        }
        return found.isEmpty() ? null : found.getFirst();
    }

    /**
     * {@link #instanceNowOrThrow}, where a read that fails counts as {@code instance} still there, as in
     * the launcher: a session is never ended on a guess.
     */
    public static String instanceNow(IncusClient incus, String instance, String id, String recordedId) {
        try {
            return instanceNowOrThrow(incus, instance, id, recordedId);
        } catch (RuntimeException | Error e) {
            return instance;
        }
    }

    /** Whether session {@code id} holds a proposal or a read request; false once it is gone. */
    public static boolean hasWaiting(StagingStore store, String id) throws IOException {
        return store.load(id).map(WorkshopManifest::hasPendingWork).orElse(false);
    }

    /** How long {@link #isOpen} waits, to outlast a poll of {@link #waiting} that asks at the same moment. */
    private static final Duration ASKING_WAIT = Duration.ofMillis(200);

    /**
     * Whether a terminal has the agent of session {@code id}, so {@code isx workshop --resume} refuses
     * it. Waits a moment when one has, so never on the UI thread.
     */
    public boolean isOpen(String id) {
        return store.isOpen(id, ASKING_WAIT);
    }

    /** {@link #endSession(StagingStore, String)} on this desk's store. */
    public boolean end(String id) throws IOException {
        return endSession(store, id);
    }

    /** Removes the session of a workshop whose instance is gone, unless the agent staged more just before; whether it was removed. */
    public static boolean endSession(StagingStore store, String id) throws IOException {
        if (hasWaiting(store, id)) return false;
        store.discardSession(id);
        return true;
    }

    /** Removes the proposals {@code session} showed; the names the agent staged again since, which stay. */
    public List<String> discard(Session session) throws IOException {
        var left = store.unstageAll(session.id(), session.shown());
        var shownIds = session.shown().stream().map(StagedEntry::id).collect(Collectors.toSet());
        return left.stagedEntries().stream()
                .filter(e -> shownIds.contains(e.id()))
                .map(StagedEntry::name)
                .filter(Objects::nonNull)
                .toList();
    }
}
