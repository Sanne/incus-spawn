package dev.incusspawn.command;

import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Report;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.workshop.StagingStore;
import dev.incusspawn.workshop.WorkshopManifest;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.io.IOException;
import java.io.PrintStream;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.literal;

/**
 * The workshop sessions on this host and how each stands (#3477, #3478), for {@code isx workshop
 * list}, the review and {@code isx clean pool}, and the one place a session a person names is found.
 */
final class WorkshopSessions {

    private WorkshopSessions() {}

    /** How a session stands. */
    enum State {
        /** An isx process gives its agent a terminal. */
        OPEN("open"),
        /** Its instance is there and no terminal has its agent: kept when asked, or its terminal closed. */
        KEPT("kept"),
        /** Its instance is gone: what it proposed can still be reviewed. */
        GONE("instance gone"),
        /** Incus did not say whether its instance is there, or isx cannot tell which one is it. */
        UNKNOWN("unknown");

        final String label;

        State(String label) {
            this.label = label;
        }
    }

    /** One session; {@code status} is its instance's, as Incus says it in lower case, or null. */
    record Session(String id, String instance, State state, String status, WorkshopManifest manifest) {
        int proposals() {
            return manifest.stagedEntries().size();
        }

        int readRequests() {
            return manifest.pendingReadRequests().size();
        }

        /** {@code 2 proposals, 1 read request}. */
        String holds() {
            return Report.count(proposals(), "proposal") + ", " + Report.count(readRequests(), "read request");
        }
    }

    /**
     * Every session, judged against {@code listing}, Incus's instances, or null when they could not
     * be read. A session that cannot be read is warned of and left out.
     */
    static List<Session> list(StagingStore store, JqValue listing) throws IOException {
        var sessions = new ArrayList<Session>();
        for (var id : store.listSessions()) {
            WorkshopManifest manifest;
            try {
                manifest = store.load(id).orElse(null);
            } catch (IOException | RuntimeException e) {
                BuildOutput.warn(format("Workshop session %s could not be read: %s", line(StagingStore.shortId(id)),
                        TerminalText.lines(WorkshopReview.messageOf(e))));
                continue;
            }
            if (manifest == null) continue;
            var match = match(listing, manifest.metadata());
            var node = match.node();
            var state = store.isOpen(id) ? State.OPEN
                    : listing == null || match.unsure() ? State.UNKNOWN
                    : node == null ? State.GONE : State.KEPT;
            var name = node == null ? manifest.metadata().instanceName() : node.pathText("name", null);
            sessions.add(new Session(id, name, state,
                    node == null ? null : node.pathText("status", "").toLowerCase(Locale.ROOT), manifest));
        }
        return sessions;
    }

    /**
     * What a listing shows of a session's instance: {@code node} is it, or null when it is gone.
     * {@code others} are the other instances stamped with the session, by name. {@code unsure} when
     * one of them may be it, renamed, and nothing recorded tells.
     */
    record Match(JqValue node, List<String> others, boolean unsure) {
        /** The instance's name; null without one. */
        String name() {
            return node == null ? null : node.pathText("name", null);
        }

        /** The id Incus gave the instance; null without one. */
        String id() {
            return idOf(node);
        }
    }

    /** The id Incus gave {@code instance}, or null. */
    static String idOf(JqValue instance) {
        return instance == null ? null : instance.path("config").pathText(IncusClient.ShellPrep.INSTANCE_ID, null);
    }

    /**
     * The instance of the session of {@code recorded} in {@code listing}, Incus's instances. A raw
     * {@code incus copy} carries the session's stamp too, and may be the person's backup, so only
     * the recorded id says which one is the workshop's, whatever the names are by now. A session
     * that recorded no id has its name alone: one renamed since is never guessed at.
     * An export imported beside the original keeps its id: of several with it, the recorded name decides.
     */
    static Match match(JqValue listing, WorkshopManifest.SessionMetadata recorded) {
        return match(listing != null && listing.isArray() ? listing.asList() : List.<JqValue>of(), recorded);
    }

    /** {@link #match(JqValue, WorkshopManifest.SessionMetadata)} in {@code instances}, as Incus lists each. */
    static Match match(List<JqValue> instances, WorkshopManifest.SessionMetadata recorded) {
        var name = recorded.instanceName() == null || recorded.instanceName().isBlank()
                ? StagingStore.INSTANCE_PREFIX + StagingStore.shortId(recorded.sessionId()) : recorded.instanceName();
        var candidates = new ArrayList<JqValue>();
        var others = new ArrayList<String>();
        for (var node : instances) {
            if (!recorded.sessionId().equals(WorkshopLaunch.sessionOf(node))) continue;
            if (recorded.instanceId() != null ? recorded.instanceId().equals(idOf(node)) : name.equals(node.pathText("name", null))) {
                candidates.add(node);
            } else {
                others.add(node.pathText("name", ""));
            }
        }
        var own = candidates.size() == 1 ? candidates.getFirst()
                : candidates.stream().filter(node -> name.equals(node.pathText("name", null))).findFirst().orElse(null);
        for (var node : candidates) {
            if (node != own) others.add(node.pathText("name", ""));
        }
        return new Match(own, others, own == null && !others.isEmpty()
                && (recorded.instanceId() == null || !candidates.isEmpty()));
    }

    /** That isx cannot tell which of a match's instances is the workshop's; {@link #unsureDetails} say more. */
    static final TerminalText UNSURE = literal("isx cannot tell which instance is this workshop's.");

    /** What the instances of the unsure {@code match} may be, and how a person says which is the workshop of {@code recorded}. */
    static TerminalText[] unsureDetails(Match match, WorkshopManifest.SessionMetadata recorded) {
        var name = recorded.instanceName() == null ? StagingStore.INSTANCE_PREFIX + StagingStore.shortId(recorded.sessionId())
                : recorded.instanceName();
        var details = new ArrayList<TerminalText>();
        details.add(literal("It was renamed or destroyed, and each of these may be a copy:"));
        match.others().forEach(other -> details.add(line(other)));
        details.add(literal("If one of them is the workshop, give it its old name again:"));
        details.add(line(name));
        return details.toArray(TerminalText[]::new);
    }

    /**
     * Says that the workshop instance of {@code manifest} is gone and only {@code match}'s copies of
     * it are left, and what still acts on the session. The session stays: a copy may be all the
     * person has left of the workshop, and its stamp names that session.
     */
    static void sayOnlyCopies(Match match, WorkshopManifest manifest) {
        var id = line(StagingStore.shortId(manifest.metadata().sessionId()));
        var details = new ArrayList<TerminalText>();
        details.add(literal("Each of these is a copy of it:"));
        match.others().forEach(copy -> details.add(line(copy)));
        if (!manifest.stagedEntries().isEmpty()) {
            details.add(literal("This reviews the proposals that wait:"));
            details.add(format("isx workshop review %s", id));
        }
        details.add(literal("This ends the session, and the copies stay:"));
        details.add(format("isx workshop review --discard %s", id));
        BuildOutput.error(literal("the workshop's own instance is gone, and its agent with it."), details.toArray(TerminalText[]::new));
    }

    /**
     * The id of the session {@code named} names, whole, by its start or by its instance's name;
     * null once the error is said, naming {@code command} for each when several match.
     * An instance of exactly that name in {@code listing}, Incus's instances, comes before the start
     * of an id: one renamed to {@code cafe} is never taken for the session whose id starts so.
     * So does the name a manifest recorded, which still names a session whose instance is gone.
     * Any other instance of that name is refused, never taken for the start of an id.
     * A copy of a workshop's instance is refused, since the command would act on the original.
     */
    static String resolve(StagingStore store, String named, String command, Supplier<JqValue> listing) throws IOException {
        var sessions = store.listSessions();
        List<String> found = List.of();
        // A whole id needs no listing
        if (!sessions.isEmpty() && !sessions.contains(named)) {
            var instances = instances(listing);
            var live = ofInstance(instances, sessions, named);
            if (live != null) {
                var manifest = store.load(live).orElse(null);
                // Ended meanwhile, or one that may be it: the command says so where it needs the instance
                if (manifest == null) return live;
                var match = match(instances, manifest.metadata());
                if (match.unsure() || named.equals(match.name())) return live;
                if (match.name() == null) {
                    sayOnlyCopies(match, manifest);
                } else {
                    BuildOutput.error(format("%s is a copy of %s.", line(named), line(match.name())),
                            literal("This acts on the workshop itself:"), format("%s %s", line(command), line(match.name())));
                }
                return null;
            }
            found = sessions.stream().filter(id -> named.equals(recordedInstance(store, id))).toList();
            if (found.isEmpty() && holdsInstance(instances, named)) {
                BuildOutput.error(format("%s is not a workshop's instance.", line(named)),
                        literal("'isx workshop list' shows the sessions there are."));
                return null;
            }
        }
        if (found.isEmpty()) found = store.find(named);
        if (found.size() == 1) return found.getFirst();
        if (found.isEmpty()) {
            BuildOutput.error(format("there is no workshop session named '%s'.", line(named)),
                    literal("'isx workshop list' shows the sessions there are."));
            return null;
        }
        var distinct = found.stream().map(StagingStore::shortId).distinct().count() == found.size();
        var details = new ArrayList<TerminalText>();
        details.add(literal("Name one of them:"));
        found.forEach(id -> details.add(format("%s %s", line(command), line(distinct ? StagingStore.shortId(id) : id))));
        BuildOutput.error(format("several workshop sessions start with '%s'.", line(named)), details.toArray(TerminalText[]::new));
        return null;
    }

    /** Incus's instances, or null when it does not answer. */
    private static JqValue instances(Supplier<JqValue> listing) {
        try {
            var instances = listing.get();
            return instances != null && instances.isArray() ? instances : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Whether {@code instances} has one now named {@code named}. */
    private static boolean holdsInstance(JqValue instances, String named) {
        return instances != null && instances.asList().stream().anyMatch(node -> named.equals(node.pathText("name", null)));
    }

    /** The one of {@code sessions} that the instance now named {@code named} is stamped with; null for none. */
    private static String ofInstance(JqValue instances, List<String> sessions, String named) {
        if (instances == null) return null;
        return instances.asList().stream().filter(node -> named.equals(node.pathText("name", null)))
                .map(WorkshopLaunch::sessionOf).filter(id -> id != null && sessions.contains(id)).findFirst().orElse(null);
    }

    /** The instance name the manifest of {@code session} records; null for none, or when it cannot be read. */
    private static String recordedInstance(StagingStore store, String session) {
        try {
            return store.load(session).map(m -> m.metadata().instanceName()).orElse(null);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** The {@code table} format. */
    static void printTable(PrintStream out, List<Session> sessions) {
        var table = Report.table("INSTANCE", "STATE", "PROPOSALS", "READ REQUESTS", "CHANGED")
                .right("PROPOSALS", "READ REQUESTS");
        for (var session : sessions) {
            var tone = switch (session.state()) {
                case OPEN -> Report.Tone.GOOD;
                case KEPT, UNKNOWN -> Report.Tone.TEXT;
                case GONE -> Report.Tone.QUIET;
            };
            var state = session.state().label
                    + (session.state() == State.KEPT && session.status() != null ? ", " + session.status() : "");
            table.row(session.instance() == null ? StagingStore.shortId(session.id()) : session.instance(),
                    Report.cell(state, tone), session.proposals(), session.readRequests(),
                    Metadata.ageDescription(LocalDateTime.ofInstant(
                            session.manifest().metadata().updatedAt(), ZoneId.systemDefault()).toString()));
        }
        table.print(out);
    }

    /** What to do with the sessions a table showed, as far as it applies to them. */
    static void sayNext(List<Session> sessions) {
        if (sessions.stream().anyMatch(s -> s.state() == State.KEPT)) {
            BuildOutput.note("'isx workshop --resume <instance>' goes back to a kept one.");
        }
        if (sessions.stream().anyMatch(s -> s.state() != State.OPEN)) {
            BuildOutput.note("'isx workshop review --discard <instance>' ends one.");
        }
    }

    /** {@code instant} as every query command prints a time: to the second, with the host's offset. */
    private static String time(Instant instant) {
        return instant.truncatedTo(ChronoUnit.SECONDS).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    /** The fields of {@code isx workshop list --format=plain|json}, in order: add to the end, never rename. */
    static List<Map<String, Object>> records(List<Session> sessions) {
        var records = new ArrayList<Map<String, Object>>();
        for (var session : sessions) {
            var record = new LinkedHashMap<String, Object>();
            record.put("session", session.id());
            record.put("instance", session.instance());
            record.put("state", session.state().name().toLowerCase(Locale.ROOT));
            record.put("instance_status", session.status());
            record.put("proposals", session.proposals());
            record.put("read_requests", session.readRequests());
            record.put("created", time(session.manifest().metadata().createdAt()));
            record.put("updated", time(session.manifest().metadata().updatedAt()));
            records.add(record);
        }
        return records;
    }
}
