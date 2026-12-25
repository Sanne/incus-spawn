package dev.incusspawn.command;

import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.InstanceLifecycle;
import dev.incusspawn.lifecycle.TemplateLock;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.TerminalText;

import java.util.Map;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;

/**
 * Updating a template as a build replaces one (#1760): {@code isx update-all} and
 * {@code isx project update} run in a copy of the template, made under the build's temporary name
 * and untrusted from its copy request on, and put it in place of the template only once every
 * step succeeded. A step that fails, or anything thrown, deletes the copy and leaves the template
 * as it was, so a branch never copies a half-updated template, and one made meanwhile copies the
 * consistent one the update started from. An isx that exits meanwhile removes the copy too
 * ({@link WorkingCopy}).
 */
final class TemplateUpdate {

    private TemplateUpdate() {}

    /** The update's steps, run in {@code copy}, a stopped copy of the template. */
    interface Steps {
        /** Whether every step succeeded and {@code copy} is stopped again: only then is it swapped in. */
        boolean run(String copy);
    }

    /** How an update ended. */
    enum Result {
        /** The copy replaced the template. */
        UPDATED,
        /** A step failed, or the swap found the template or the copy changed: a re-run may succeed. */
        DISCARDED,
        /** Refused before anything was copied, for a reason a re-run meets again until it is dealt with. */
        REFUSED
    }

    /** What an update's copy is named: the build's temporary name, which listings already hide. */
    static String copyName(String template) {
        return template + BuildCommand.REBUILDING_SUFFIX;
    }

    /**
     * Copy {@code template}, which {@code read} describes and must be a stopped template, run
     * {@code steps} in the copy and swap it in when they succeed.
     *
     * <p>No other isx process builds or updates the same template meanwhile: they share the copy's
     * name, and each deletes what it finds there ({@link TemplateLock#building}). As a backstop the
     * copy is known by its {@code created_at} as well: the update deletes only the copy it made, and
     * swaps it in only while both the template and the copy are the instances it started with.
     *
     * @return how the update ended; when not {@link Result#UPDATED}, each failure was reported, a
     * template that is not a stopped template's included
     * @throws RuntimeException whatever a step threw, once the copy is deleted
     */
    static Result run(IncusClient incus, InstanceName template, IncusClient.InstanceRead read, Steps steps) {
        // Refused, not thrown: update-all goes on to its other templates
        try {
            InstanceLifecycle.requireStoppedTemplate(template.value(), read);
        } catch (RuntimeException e) {
            BuildOutput.stepFail(lines(e.getMessage()));
            return Result.REFUSED;
        }
        var copy = copyName(template.value());
        if (!InstanceName.isValid(copy)) {
            BuildOutput.stepFail(format("'%s' is too long to update: it is updated as '%s', and Incus allows %s characters."
                    + " Rebuild it under a shorter name.", template, line(copy), TerminalText.number(InstanceName.MAX_LENGTH)));
            return Result.REFUSED;
        }
        if (BuildCommand.reportStrandedStorage(incus, template, copy)) return Result.REFUSED;
        var building = TemplateLock.building(template.value());
        if (building.isEmpty()) {
            BuildOutput.stepFail(format("Another isx is building or updating %s; update it once that is done.", template));
            return Result.REFUSED;
        }
        try (var held = building.get()) {
            return runHeld(incus, template, InstanceName.of(copy), read, steps);
        }
    }

    /** {@link #run} once this process alone works under {@code copy}'s name ({@link TemplateLock#building}). */
    private static Result runHeld(IncusClient incus, InstanceName template, InstanceName copy, IncusClient.InstanceRead read,
                                  Steps steps) {
        var config = read.metadata().path("config");
        var lineage = config.pathText(Metadata.UNTRUSTED_LINEAGE, "");
        // A project template is untrusted for good (#936), one made before that stamp included:
        // what its setup ran is never its parent template, so its update never trusts it
        if (lineage.isEmpty() && Metadata.TYPE_PROJECT.equals(config.pathText(Metadata.TYPE, ""))) {
            lineage = Metadata.TYPE_PROJECT;
        }

        // What a build or update that died before its swap left behind, as a build deletes it; an
        // instance none made there is not (#3224)
        var leftover = BuildCommand.holderOf(incus, copy.value());
        if (BuildCommand.reportNameHeld(template, copy, leftover)) return Result.REFUSED;
        if (leftover != null) incus.delete(copy.value(), true, leftover);
        // An update runs dnf and the template's steps in a copy, writing as a build does (#2555).
        // After that delete: an update killed once it filled the pool would otherwise refuse every retry
        if (BuildCommand.reportPoolTooFull(incus, "update", template)) return Result.REFUSED;
        try (var working = WorkingCopy.of(incus, template, copy)) {
            return runIn(working, incus, template, copy, read, lineage, steps);
        }
    }

    /** {@link #runHeld} once an exit removes the copy, which {@code working} makes. */
    private static Result runIn(WorkingCopy working, IncusClient incus, InstanceName template, InstanceName copy,
                                IncusClient.InstanceRead read, String lineage, Steps steps) {
        boolean trustOnSwap = lineage.isEmpty();
        // Which instance the update started from: a rebuild swapped in meanwhile is not replaced
        var copiedFrom = read.metadata().pathText("created_at", "");
        // Null until this update's copy request returned. With the hold degraded, or an isx from
        // before it building, another may work under the name: what it made is not deleted or swapped in.
        String copyCreated = null;
        boolean updated;
        try {
            // Held until the copy is made, so a rebuild cannot swap the template away meanwhile (#1212)
            try (var held = TemplateLock.reading(template.value(), BuildOutput.bound())) {
                // Untrusted from the copy on, as a build is, until it is in place; one that already
                // was keeps its reason. Its size is measured again once it is updated.
                copyCreated = working.make(() -> incus.copy(template.value(), copy.value(), incus.planCopy(read.metadata()), Map.of(
                        Metadata.UNTRUSTED_LINEAGE, trustOnSwap ? Metadata.UNTRUSTED_BUILDING : lineage,
                        Metadata.BUILD_NAME, copy.value(),
                        Metadata.DISK_REFERENCED, "")));
            }
            updated = steps.run(copy.value());
        } catch (RuntimeException e) {
            try {
                if (copyCreated != null && copyCreated.equals(WorkingCopy.createdAt(incus, copy.value()))) incus.delete(copy.value(), true);
            } catch (RuntimeException deleteFailed) {
                e.addSuppressed(deleteFailed);
            }
            throw e;
        }
        if (!updated) {
            discard(incus, copy, copyCreated, format("%s is unchanged", template));
            return Result.DISCARDED;
        }
        var made = copyCreated;
        // Measured before the swap deletes the template's subvolume, as a build's is
        var referenced = BuildCommand.probeReferencedSize(incus, copy.value());
        boolean swapped = TemplateLock.replaceIf(incus, copy.value(), template.value(), BuildOutput.bound(),
                () -> {
                    if (!isStill(incus, template.value(), copiedFrom) || !isStill(incus, copy.value(), made)) return false;
                    // Last: from here on an exit leaves the copy to the swap
                    working.release();
                    return true;
                },
                () -> {
                    if (trustOnSwap) BuildCommand.trustBuilt(incus, template);
                });
        if (!swapped) {
            BuildOutput.stepFail(format("%s or its update's copy was rebuilt, updated or removed by another isx while this update ran.",
                    template));
            discard(incus, copy, copyCreated, TerminalText.literal("what is in its place is kept"));
            return Result.DISCARDED;
        }
        BuildCommand.stampReferencedSize(incus, template.value(), referenced);
        return Result.UPDATED;
    }

    /**
     * Whether the instance now named {@code name} is the one created at {@code createdAt}; a read
     * that fails says no, and the update is discarded rather than swapped in blind.
     */
    private static boolean isStill(IncusClient incus, String name, String createdAt) {
        try {
            return createdAt.equals(WorkingCopy.createdAt(incus, name));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Delete the update's copy, created at {@code copyCreated}, saying what was kept; one left
     * behind is deleted by the next update, and one another isx made in its place is left to it.
     */
    private static void discard(IncusClient incus, InstanceName copy, String copyCreated, TerminalText kept) {
        BuildOutput.stepStart(format("Discarding the update; %s", kept));
        try {
            // A failed read is reported as one, not taken for another isx's copy and left in silence
            if (copyCreated != null && copyCreated.equals(WorkingCopy.createdAt(incus, copy.value()))) incus.delete(copy.value(), true);
            BuildOutput.stepDone();
        } catch (RuntimeException e) {
            BuildOutput.stepFail(format("Could not delete %s: %s", copy, lines(e.getMessage())));
            BuildOutput.warn(format("%s is left behind.", copy),
                    format("The next update deletes it, or run 'incus delete --force %s'.", copy));
        }
    }
}
