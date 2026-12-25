package dev.incusspawn.tui;

import dev.incusspawn.lifecycle.TemplateLock;
import java.util.ArrayList;
import java.util.Map;

/**
 * Measures templates again whose {@link dev.incusspawn.incus.Metadata#DISK_REFERENCED} stamps are
 * suspect, and saves each size that differs. It is held to a build's conditions, as
 * {@link ReferencedBackfill} is: each template is held in place from before the read until its
 * stamp is written, so the size saved is of the template then under that name (#3627), the
 * accounting is checked consistent just before and after the read, and the read forces a commit.
 *
 * <p>It runs off the TUI's UI thread. A template a swap holds right now is left out: the one
 * swapped in brings its own stamp, or a gap the backfill fills.
 */
final class StampRevalidation {

    enum Outcome {
        /** No stamp was changed. */
        UNCHANGED,
        /** At least one stamp was corrected, so the listing on screen is out of date. */
        CORRECTED,
        /** The accounting is inconsistent, so nothing was saved and the stamps are still suspect. */
        UNTRUSTED,
        /** A size that differs could not be written, so its stamp is still suspect; others may be corrected. */
        UNSAVED
    }

    private StampRevalidation() {}

    /** @param stamped the suspect stamps, by template name */
    static Outcome run(Map<String, Long> stamped, ReferencedBackfill.Pool pool) {
        var held = new ArrayList<TemplateLock.Held>();
        var names = new ArrayList<String>();
        try {
            for (var name : stamped.keySet()) {
                pool.tryHold(name).ifPresent(hold -> {
                    held.add(hold);
                    names.add(name);
                });
            }
            if (names.isEmpty()) return Outcome.UNCHANGED;
            if (pool.repairIfInconsistent()) return Outcome.UNTRUSTED;
            var live = pool.probe(true);
            if (live.isEmpty()) return Outcome.UNCHANGED;
            if (pool.untrusted()) return Outcome.UNTRUSTED;
            var outcome = Outcome.UNCHANGED;
            for (var name : names) {
                var size = live.get(name);
                if (size == null || size <= 0 || size.equals(stamped.get(name))) continue;
                if (!pool.stamp(name, size)) outcome = Outcome.UNSAVED;
                else if (outcome == Outcome.UNCHANGED) outcome = Outcome.CORRECTED;
            }
            return outcome;
        } finally {
            held.forEach(TemplateLock.Held::close);
        }
    }
}
