package dev.incusspawn.command;

import dev.incusspawn.RuntimeServices;
import dev.incusspawn.config.Drivers;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SpawnConfig;
import io.hyperfoil.tools.jjq.value.JqValue;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.HostIntegration;
import dev.incusspawn.lifecycle.InstanceDestroyer;
import dev.incusspawn.tui.InstanceLockManager;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.workshop.StagingStore;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Argument;
import org.aesh.command.option.Option;

import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.literal;

@CommandDefinition(
        name = "destroy",
        description = "Destroy an instance or a template",
        generateHelp = true
)
public class DestroyCommand extends BaseCommand {

    @Argument(completer = Completers.Source.class, description = "Name of the instance or template to destroy")
    String name;

    @Option(name = "all-templates", hasValue = false,
            description = "Destroy every built template, each before the template it was built from")
    boolean allTemplates;

    @Option(name = "all-instances", hasValue = false,
            description = "Destroy every instance, but not the templates")
    boolean allInstances;

    @Option(name = "skip-confirmation", hasValue = false,
            description = "Destroy without asking first")
    boolean skipConfirmation;

    @Option(name = "owner", description = "Destroy the instance only if this external tool owns it (set by isx branch"
            + " --owner) and the 'drivers:' section of config.yaml lets that tool destroy. Succeeds if the instance is already gone.")
    String owner;

    @Option(name = "owner-id", description = "With --owner: destroy it only if the owner's handle for it is this one")
    String ownerId;

    @Override
    protected CommandResult doExecute() throws Exception {
        if (allTemplates && allInstances) {
            BuildOutput.error("give --all-templates or --all-instances, not both.");
            return CommandResult.valueOf(1);
        }
        if ((allTemplates || allInstances) && name != null && !name.isBlank()) {
            BuildOutput.error("give a name or --all-templates / --all-instances, not both.");
            return CommandResult.valueOf(1);
        }
        if ((owner != null || ownerId != null) && (allTemplates || allInstances)) {
            BuildOutput.error("--owner and --owner-id destroy one named instance, not --all-templates / --all-instances.");
            return CommandResult.valueOf(1);
        }
        if (allTemplates) return destroyAllTemplates();
        if (allInstances) return destroyAllInstances();

        if (name == null || name.isBlank()) {
            BuildOutput.error("give the name of what to destroy, or --all-templates / --all-instances.");
            return CommandResult.valueOf(1);
        }
        if (owner != null || ownerId != null) {
            // The arguments before config.yaml, whose own problems would otherwise hide theirs
            var problem = Metadata.ownerProblem(owner, ownerId);
            if (problem != null) {
                BuildOutput.error(line(problem));
                return CommandResult.valueOf(1);
            }
            return destroyOwned(RuntimeServices.incus(), RuntimeServices.lockManager(), SpawnConfig.load().drivers(), name);
        }
        return destroySingle(RuntimeServices.incus(), RuntimeServices.lockManager(), name);
    }

    /**
     * {@code isx destroy <name> --owner <tool>} (#1720): the delete an orchestrator runs when it is
     * done with an instance it made. Fails closed: only for a tool {@code drivers:} lets destroy, and
     * only while the instance still carries that owner (and {@code --owner-id}'s handle). One read
     * decides, and the delete checks again under the deleting mark ({@link InstanceDestroyer#deleteHeldIf}),
     * so an instance the user branched from it, or took over meanwhile, is never the tool's to delete.
     * One already gone is success, since a tool repeats a destroy that failed after the delete.
     * Never asks: the grant in config.yaml is the user's answer.
     */
    CommandResult destroyOwned(IncusClient incus, InstanceLockManager lockManager, Drivers drivers, String target) {
        var problem = Metadata.ownerProblem(owner, ownerId);
        if (problem != null) {
            BuildOutput.error(line(problem));
            return CommandResult.valueOf(1);
        }
        // The grant first, before anything is asked of Incus
        var driver = drivers.find(owner, warning -> BuildOutput.warn(TerminalText.lines(warning)));
        if (driver == null || !driver.destroy()) {
            BuildOutput.error(format("config.yaml does not let %s destroy its instances.", line(owner)),
                    format("To let it, add to %s:", line(SpawnConfig.file())),
                    literal("drivers:"), format("  %s:", line(owner)), literal("    destroy: true"));
            return CommandResult.valueOf(1);
        }
        var shown = line(target);
        // One read: gone, not the tool's, or the tool's. One that cannot be read fails, never "gone"
        var instance = incus.instanceMetadataOrThrow(target);
        if (instance == null) {
            BuildOutput.ok(format("%s is already gone", shown));
            return CommandResult.SUCCESS;
        }
        if (!ownedByTheTool(instance)) return notTheTools(shown);
        InstanceLockManager.LockHandle acquired;
        switch (tryAcquireLock(lockManager, target, true)) {
            case LockAttempt.Failed() -> { return CommandResult.valueOf(1); }
            case LockAttempt.Busy() -> {
                reportBusy(shown);
                return CommandResult.valueOf(1);
            }
            case LockAttempt.Acquired(var handle) -> acquired = handle;
        }
        try (var lock = acquired; var block = BuildOutput.header(format("Destroying %s", shown))) {
            // Read again under the mark: whether it was there to judge, and whether it still is the tool's
            var judged = new boolean[1];
            Optional<List<String>> deleted;
            try {
                deleted = InstanceDestroyer.deleteHeldIf(incus, InstanceName.of(target), current -> {
                    judged[0] = true;
                    return ownedByTheTool(current);
                });
            } catch (RuntimeException e) {
                // Gone meanwhile (another destroy, a retry of this one), or deleted with its host
                // cleanup failing: either way the instance is not there, and its address is freed
                if (incus.instanceMetadataOrThrow(target) != null) throw e;
                InstanceDestroyer.refreshProxy();
                if (judged[0]) BuildOutput.warn(format("Destroyed %s, but: %s", shown, TerminalText.lines(failure(e))));
                block.success(format(judged[0] ? "Destroyed %s" : "%s is already gone", shown));
                return CommandResult.SUCCESS;
            }
            if (deleted.isPresent()) {
                InstanceDestroyer.refreshProxy();
                InstanceDestroyer.saidRemoved(deleted.get(), BuildOutput.bound());
                HostIntegration.removeDeletedAll(incus, List.of(target), BuildOutput.bound());
                block.success(format("Destroyed %s", shown));
                return CommandResult.SUCCESS;
            }
            if (!judged[0]) {
                block.success(format("%s is already gone", shown));
                return CommandResult.SUCCESS;
            }
            return notTheTools(shown);
        }
    }

    private boolean ownedByTheTool(JqValue instance) {
        var config = instance.path("config");
        return owner.equals(config.pathText(Metadata.OWNER, ""))
                && (ownerId == null || ownerId.equals(config.pathText(Metadata.OWNER_ID, "")));
    }

    private CommandResult notTheTools(TerminalText shown) {
        BuildOutput.error(ownerId == null
                ? format("did not destroy '%s': %s does not own it.", shown, line(owner))
                : format("did not destroy '%s': %s does not own it under the id %s.", shown, line(owner), line(ownerId)));
        return CommandResult.valueOf(1);
    }

    CommandResult destroySingle(IncusClient incus, InstanceLockManager lockManager, String target) {

        var shown = line(target);
        // One read for whether it exists, its type and its owner
        var instance = incus.instanceMetadataOrThrow(target);
        if (instance == null) {
            BuildOutput.error(format("no instance or template named '%s' found.", shown),
                    literal("Run 'isx list' to see available instances, or 'isx templates' to see templates."));
            return CommandResult.valueOf(1);
        }
        // An orchestrator's instance (#1720): deleting it under the tool would break the tool's
        // view of it, so a person is asked, and a script must say --skip-confirmation
        var ownedBy = instance.path("config").pathText(Metadata.OWNER, "");
        if (!ownedBy.isEmpty() && !confirmDestructive(OutputFormat.oneLine(ownedBy) + " controls '" + shown.text()
                + "' and still expects it. Destroy it anyway?", skipConfirmation, "--skip-confirmation")) {
            return CommandResult.SUCCESS;
        }
        // A workshop's instance (#3476): its agent's conversation goes with it, and its session stays
        var workshop = WorkshopLaunch.sessionOf(instance);
        var session = workshop == null ? null : readWorkshop(workshop);
        if (workshop != null && !confirmWorkshopDestroy(shown, workshop, session)) return CommandResult.SUCCESS;

        InstanceLockManager.LockHandle acquired;
        switch (tryAcquireLock(lockManager, target, true)) {
            case LockAttempt.Failed() -> { return CommandResult.valueOf(1); }
            case LockAttempt.Busy() -> {
                reportBusy(shown);
                return CommandResult.valueOf(1);
            }
            case LockAttempt.Acquired(var handle) -> acquired = handle;
        }

        try (var lock = acquired; var block = BuildOutput.header(format("Destroying %s", shown))) {
            var type = instance.path("config").pathText(Metadata.TYPE, "");
            var isTemplate = Metadata.TYPE_BASE.equals(type) || Metadata.TYPE_PROJECT.equals(type);
            if (isTemplate) {
                BuildOutput.note(format("'%s' is a template: 'isx branch' cannot copy it again until it is rebuilt.", shown));
                BuildOutput.note("The instances already branched from it keep working.");
            }

            BuildOutput.stepStart(isTemplate ? "Deleting template" : "Deleting instance");
            var removedFrom = InstanceDestroyer.deleteHeld(incus, InstanceName.of(target));
            InstanceDestroyer.refreshProxy();
            BuildOutput.stepDone();
            InstanceDestroyer.saidRemoved(removedFrom, BuildOutput.bound());
            HostIntegration.removeDeletedAll(incus, List.of(target), BuildOutput.bound());

            block.success(format("Destroyed %s", shown));
        }
        // Read again: the agent may have staged more while the question waited
        if (workshop != null) leftSession(workshop, readWorkshop(workshop));
        return CommandResult.SUCCESS;
    }

    /** What the host holds of a workshop session: its manifest, gone, or not read. */
    private sealed interface WorkshopSession {
        record Held(dev.incusspawn.workshop.WorkshopManifest manifest) implements WorkshopSession {}
        record Gone() implements WorkshopSession {}
        record Unread() implements WorkshopSession {}
    }

    private WorkshopSession readWorkshop(String session) {
        try {
            return workshopStore().load(session).<WorkshopSession>map(WorkshopSession.Held::new).orElseGet(WorkshopSession.Gone::new);
        } catch (java.io.IOException | RuntimeException e) {
            return new WorkshopSession.Unread();
        }
    }

    /**
     * Asks before the instance of workshop session {@code id} goes, naming what the session holds
     * and the command that ends it whole: an agent may be working in it right now.
     */
    private boolean confirmWorkshopDestroy(TerminalText shown, String id, WorkshopSession session) {
        switch (session) {
            case WorkshopSession.Held(var manifest) -> {
                BuildOutput.step(format("%s runs workshop session %s, which holds %s and %s.", shown, line(StagingStore.shortId(id)),
                        count(manifest.stagedEntries().size(), "proposal"), count(manifest.pendingReadRequests().size(), "read request")));
                BuildOutput.step(format("'isx workshop review --discard %s' ends the session with its instance.", line(StagingStore.shortId(id))));
            }
            case WorkshopSession.Gone() ->
                    BuildOutput.step(format("%s ran workshop session %s, which has ended.", shown, line(StagingStore.shortId(id))));
            case WorkshopSession.Unread() ->
                    BuildOutput.step(format("%s runs workshop session %s, which could not be read.", shown, line(StagingStore.shortId(id))));
        }
        return confirmDestructive("Destroy '" + shown.text() + "' and its agent's conversation anyway?",
                skipConfirmation, "--skip-confirmation");
    }

    /** Says what is left of session {@code id} once its instance is gone, and how to end it. */
    private static void leftSession(String id, WorkshopSession session) {
        switch (session) {
            case WorkshopSession.Held(var manifest) when manifest.hasPendingWork() -> {
                BuildOutput.step(format("Workshop session %s stays, with what it holds. These review it, or discard it:", line(StagingStore.shortId(id))));
                BuildOutput.step(format("isx workshop review %s", line(StagingStore.shortId(id))));
                BuildOutput.step(format("isx workshop review --discard %s", line(StagingStore.shortId(id))));
            }
            case WorkshopSession.Held ignored -> {
                BuildOutput.step(format("Workshop session %s holds nothing to review. This removes it:", line(StagingStore.shortId(id))));
                BuildOutput.step(format("isx workshop review --discard %s", line(StagingStore.shortId(id))));
            }
            case WorkshopSession.Gone() -> { }
            case WorkshopSession.Unread() -> {
                BuildOutput.step(format("Workshop session %s could not be read. This ends it:", line(StagingStore.shortId(id))));
                BuildOutput.step(format("isx workshop review --discard %s", line(StagingStore.shortId(id))));
            }
        }
    }

    /** The staging store workshop sessions are in; a test's seam. */
    StagingStore workshopStore() {
        return new StagingStore();
    }

    private CommandResult destroyAllTemplates() throws Exception {
        var incus = RuntimeServices.incus();
        var built = listBuiltTemplates(incus);
        return destroyAll(built, "template");
    }

    private CommandResult destroyAllInstances() throws Exception {
        var instances = clones(RuntimeServices.incus());
        // Say which belong to a tool (#1720): deleting them under it breaks the tool's view of them
        var shown = instances.stream().map(i -> OutputFormat.oneLine(i.name())
                + (i.owner() == null ? "" : " (owned by " + OutputFormat.oneLine(i.owner()) + ")")
                + (i.workshopSession() == null ? "" : " (workshop session " + OutputFormat.oneLine(i.workshopSession()) + ")")).toList();
        return destroyAll(instances.stream().map(InstanceListing.InstanceInfo::name).toList(), shown, "instance");
    }

    private CommandResult destroyAll(List<String> names, String kind) throws Exception {
        return destroyAll(names, names, kind);
    }

    private CommandResult destroyAll(List<String> names, List<String> shown, String kind) throws Exception {
        if (names.isEmpty()) {
            BuildOutput.step(format("There are no %ss to destroy.", line(kind)));
            return CommandResult.SUCCESS;
        }

        groupOfSteps("Will destroy " + count(names.size(), kind).text(), shown);

        if (!confirmDestructive("Destroy all listed " + kind + "s?", skipConfirmation, "--skip-confirmation")) return CommandResult.SUCCESS;

        var incus = RuntimeServices.incus();
        try (var block = BuildOutput.header(format("Destroying %s", count(names.size(), kind)))) {
            return summarize(block, destroyNames(incus, names), kind);
        }
    }

    /**
     * How a bulk destroy ended: a success only when everything went, else an error, since one
     * left behind, locked or failed, fails the command.
     */
    static CommandResult summarize(Output.Block block, DestroyResult result, String kind) {
        if (result.skipped == 0 && result.failed == 0) {
            block.success(format("Destroyed %s", count(result.destroyed, kind)));
            return CommandResult.SUCCESS;
        }
        var total = result.destroyed + result.skipped + result.failed;
        var skipped = format("%s in use by another isx process", TerminalText.number(result.skipped));
        var failed = format("%s failed, as shown above", TerminalText.number(result.failed));
        var why = result.skipped == 0 ? failed : result.failed == 0 ? skipped : format("%s, %s", skipped, failed);
        BuildOutput.error(format("could not destroy %s of %s: %s.",
                        TerminalText.number(result.skipped + result.failed), count(total, kind), why),
                result.skipped > 0 ? new TerminalText[] {literal(InstanceStart.BUSY_ADVICE)} : new TerminalText[0]);
        return CommandResult.valueOf(1);
    }

    /** {@code 1 instance}, {@code 2 instances}. */
    static TerminalText count(int n, String kind) {
        return format(n == 1 ? "%s %s" : "%s %ss", TerminalText.number(n), line(kind));
    }

    /** That another isx process holds {@code shown}'s lock, and what to do. */
    private static void reportBusy(TerminalText shown) {
        BuildOutput.error(format("'%s' is in use by another isx process.", shown), literal(InstanceStart.BUSY_ADVICE));
    }

    static List<String> listClones(IncusClient incus) {
        return clones(incus).stream().map(InstanceListing.InstanceInfo::name).toList();
    }

    /** The instances (not templates), from one listing rather than a read of each one's type. */
    static List<InstanceListing.InstanceInfo> clones(IncusClient incus) {
        return InstanceListing.collectEntries(incus.listJsonConfig()).stream()
                .filter(i -> Metadata.TYPE_CLONE.equals(i.type()))
                .toList();
    }

    static List<String> listBuiltTemplates(IncusClient incus) {
        var definedNames = new ArrayList<>(ImageDef.loadAll().keySet());
        Collections.reverse(definedNames);

        var allInstances = incus.list();
        var existingNames = new HashSet<String>();
        for (var inst : allInstances) {
            existingNames.add(inst.get("name"));
        }

        var result = new ArrayList<String>();
        for (var name : definedNames) {
            if (existingNames.contains(name)) {
                result.add(name);
            }
        }

        // Include templates that still exist in Incus but whose definitions were removed.
        // Exclude -rebuilding temporaries (BuildCommand creates these during rebuilds).
        // Sort orphans derived-first using parent metadata so destroyNames deletes children
        // before parents.
        var definedSet = new HashSet<>(definedNames);
        var orphans = new ArrayList<String>();
        var parentOf = new java.util.HashMap<String, String>();
        for (var inst : allInstances) {
            var name = inst.get("name");
            if (definedSet.contains(name)) continue;
            if (name.endsWith(BuildCommand.REBUILDING_SUFFIX)) continue;
            var type = inst.get("isx-type"); // the listing carries type and parent: no request per instance
            if (Metadata.TYPE_BASE.equals(type) || Metadata.TYPE_PROJECT.equals(type)) {
                orphans.add(name);
                var parent = inst.getOrDefault("isx-parent", "");
                if (!parent.isEmpty()) parentOf.put(name, parent);
            }
        }
        if (orphans.size() > 1) {
            orphans.sort((a, b) -> {
                if (a.equals(parentOf.get(b))) return 1;  // a is parent of b → b first
                if (b.equals(parentOf.get(a))) return -1;  // b is parent of a → a first
                return a.compareTo(b);
            });
        }
        result.addAll(orphans);

        return result;
    }

    record DestroyResult(int destroyed, int skipped, int failed) {}

    static DestroyResult destroyNames(IncusClient incus, List<String> names) {
        return destroyNames(incus, RuntimeServices.lockManager(), names);
    }

    static DestroyResult destroyNames(IncusClient incus, InstanceLockManager lockManager, List<String> names) {
        var destroyed = new ArrayList<String>();
        int skipped = 0;
        int failures = 0;
        // One settle of the pool's accounting at the end, not one per instance (#2061)
        try (var batch = incus.deleteBatch()) {
            for (var n : names) {
                InstanceLockManager.LockHandle acquired;
                switch (tryAcquireLock(lockManager, n, false)) {
                    case LockAttempt.Failed() -> {
                        failures++;
                        continue;
                    }
                    case LockAttempt.Busy() -> {
                        BuildOutput.stepStart(format("Destroying %s", line(n)));
                        BuildOutput.stepFail("in use by another isx process");
                        skipped++;
                        continue;
                    }
                    case LockAttempt.Acquired(var handle) -> acquired = handle;
                }
                try (var lock = acquired) {
                    BuildOutput.stepStart(format("Destroying %s", line(n)));
                    try {
                        var removedFrom = InstanceDestroyer.deleteHeld(incus, InstanceName.of(n));
                        BuildOutput.stepDone();
                        InstanceDestroyer.saidRemovedUnderStep(removedFrom, BuildOutput.bound());
                        destroyed.add(n);
                    } catch (Exception e) {
                        BuildOutput.stepFail(TerminalText.lines(failure(e)));
                        failures++;
                    }
                }
            }
        }
        if (!destroyed.isEmpty()) {
            InstanceDestroyer.refreshProxy();
            HostIntegration.removeDeletedAll(incus, destroyed, BuildOutput.bound());
        }
        return new DestroyResult(destroyed.size(), skipped, failures);
    }

    private sealed interface LockAttempt {
        record Acquired(InstanceLockManager.LockHandle handle) implements LockAttempt {}
        record Busy() implements LockAttempt {}
        record Failed() implements LockAttempt {}
    }

    /**
     * Attempts to lock {@code name}: {@link LockAttempt.Acquired}, {@link LockAttempt.Busy} when
     * another process holds it, or {@link LockAttempt.Failed} after reporting why it could not be
     * taken (an error when that fails the command, else a warning).
     */
    private static LockAttempt tryAcquireLock(InstanceLockManager lockManager, String name, boolean fails) {
        try {
            return lockManager.tryAcquire(name, Metadata.OP_DELETING)
                    .<LockAttempt>map(LockAttempt.Acquired::new)
                    .orElseGet(LockAttempt.Busy::new);
        } catch (UncheckedIOException e) {
            var why = format("could not lock %s: %s", line(name), TerminalText.lines(failure(e.getCause())));
            if (fails) BuildOutput.error(why);
            else BuildOutput.warn(why);
            return new LockAttempt.Failed();
        }
    }
}
