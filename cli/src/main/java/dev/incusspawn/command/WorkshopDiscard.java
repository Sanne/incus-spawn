package dev.incusspawn.command;

import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.workshop.StagingStore;
import dev.incusspawn.workshop.WorkshopManifest;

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
        var session = requested;
        if (session == null) {
            var all = store.listSessions();
            if (all.isEmpty()) {
                BuildOutput.step("There is no workshop session to discard.");
                return 0;
            }
            if (all.size() > 1) {
                var details = new ArrayList<TerminalText>();
                details.add(literal("Name the one to discard:"));
                all.forEach(id -> details.add(format("isx workshop review --discard %s", line(id))));
                BuildOutput.error(literal("there are several workshop sessions."), details.toArray(TerminalText[]::new));
                return 1;
            }
            session = all.getFirst();
        }
        WorkshopManifest manifest;
        try {
            manifest = store.load(session).orElse(null);
        } catch (IllegalArgumentException invalid) {
            manifest = null;
        }
        if (manifest == null) {
            BuildOutput.error(format("there is no workshop session named '%s'.", line(session)));
            return 1;
        }
        var instance = manifest.metadata().instanceName();
        var destroying = instance != null && !instance.isBlank() && holdsSession(incus, instance, session);
        var staged = manifest.stagedEntries().size();
        var reads = manifest.pendingReadRequests().size();
        var question = "Discard workshop session " + line(session).text() + " (" + staged + (staged == 1 ? " proposal, " : " proposals, ")
                + reads + (reads == 1 ? " read request)" : " read requests)")
                + (destroying ? " and destroy its instance " + line(instance).text() + "?" : "?");
        if (!confirm.test(question)) return 0;
        if (destroying) {
            var result = DestroyCommand.destroyNames(incus, List.of(instance));
            if (result.failed() > 0 || result.skipped() > 0) {
                BuildOutput.error(format("%s was not destroyed, so the session is kept.", line(instance)),
                        format("Run 'isx workshop review --discard %s' again once nothing uses it.", line(session)));
                return 1;
            }
        }
        store.discardSession(session);
        BuildOutput.ok(format("Discarded workshop session %s", line(session)));
        return 0;
    }

    /** Whether {@code instance} exists and holds {@code session}'s stamp. */
    static boolean holdsSession(IncusClient incus, String instance, String session) {
        var read = incus.instanceMetadataOrThrow(instance);
        return read != null && session.equals(WorkshopLaunch.sessionOf(read));
    }
}
