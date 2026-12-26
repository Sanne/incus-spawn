package dev.incusspawn.command;

import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.workshop.StagingStore;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.literal;

/**
 * {@code isx workshop review --discard}: ends a workshop session the person left, with its
 * proposals, its read requests and its instance (#3339). The instance is destroyed only while it
 * still holds this very session's stamp, so a name another instance took since is left alone.
 */
final class WorkshopDiscard {

    private WorkshopDiscard() {}

    /** Discards {@code requested}, or the one session there is; the exit code. {@code confirm} asks before anything goes. */
    static int discard(StagingStore store, IncusClient incus, String requested, Predicate<String> confirm) throws IOException {
        String session;
        if (requested == null) {
            var all = store.listSessions();
            if (all.isEmpty()) {
                BuildOutput.step("There is no workshop session to discard.");
                return 0;
            }
            if (all.size() > 1) {
                var details = new ArrayList<TerminalText>();
                details.add(literal("Name the one to discard:"));
                all.forEach(id -> details.add(format("isx workshop review --discard %s", line(StagingStore.shortId(id)))));
                BuildOutput.error(literal("there are several workshop sessions."), details.toArray(TerminalText[]::new));
                return 1;
            }
            session = all.getFirst();
        } else {
            session = WorkshopSessions.resolve(store, requested, "isx workshop review --discard", incus::listJsonConfig);
            if (session == null) return 1;
        }
        var shown = line(StagingStore.shortId(session));
        var manifest = store.load(session).orElse(null);
        if (manifest == null) {
            BuildOutput.error(format("workshop session %s has ended.", shown));
            return 1;
        }
        var match = WorkshopSessions.match(incus.listJsonConfig(), manifest.metadata());
        if (match.unsure()) {
            // None of them may be it, so the session can still end, alone
            BuildOutput.warn(WorkshopSessions.UNSURE, WorkshopSessions.unsureDetails(match, manifest.metadata()));
        }
        var instance = match.name();
        var destroying = instance != null;
        if (!match.unsure()) match.others().forEach(copy -> BuildOutput.note(format("%s is a copy of the workshop instance, so it stays.", line(copy))));
        var staged = manifest.stagedEntries().size();
        var reads = manifest.pendingReadRequests().size();
        var question = "Discard workshop session " + shown.text() + " (" + staged + (staged == 1 ? " proposal, " : " proposals, ")
                + reads + (reads == 1 ? " read request)" : " read requests)")
                + (destroying ? " and destroy its instance " + line(instance).text() + "?"
                        : match.unsure() ? " and leave every instance in place?" : "?");
        if (!confirm.test(question)) return 0;
        if (destroying) {
            // The question may have been open for long, and another instance may have the name by now
            if (!holdsSession(incus, instance, session, match.id())) {
                BuildOutput.error(format("%s was renamed or destroyed meanwhile, so nothing was discarded.", line(instance)),
                        format("Run 'isx workshop review --discard %s' again to see what is left.", shown));
                return 1;
            }
            var result = DestroyCommand.destroyNames(incus, List.of(instance));
            if (result.failed() > 0 || result.skipped() > 0) {
                BuildOutput.error(format("%s was not destroyed, so the session is kept.", line(instance)),
                        format("Run 'isx workshop review --discard %s' again once nothing uses it.", shown));
                return 1;
            }
        }
        store.discardSession(session);
        BuildOutput.ok(format("Discarded workshop session %s", shown));
        return 0;
    }

    /** Whether {@code instance} exists, holds {@code session}'s stamp and has the id recorded for it, when one was. */
    static boolean holdsSession(IncusClient incus, String instance, String session, String recordedId) {
        return isSessions(incus.instanceMetadataOrThrow(instance), session, recordedId);
    }

    /** {@link #holdsSession} of the instance {@code read}, null for none. */
    static boolean isSessions(JqValue read, String session, String recordedId) {
        return read != null && session.equals(WorkshopLaunch.sessionOf(read))
                && (recordedId == null || recordedId.equals(WorkshopSessions.idOf(read)));
    }
}
