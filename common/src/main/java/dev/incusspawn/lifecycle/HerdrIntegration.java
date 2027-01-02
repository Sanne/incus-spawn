package dev.incusspawn.lifecycle;

import dev.incusspawn.util.HostFile;
import dev.incusspawn.config.Jjq;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.ssh.SshKeyManager;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;

/**
 * The {@code herdr} half of the {@code herdr} tool (#1720): an instance whose template installs herdr is
 * added to the host's herdr terminal app as an SSH machine on its first start, and removed when it is
 * destroyed, so the user never runs {@code herdr machine add} and herdr never installs itself
 * over SSH (the tool did). Only when the host has {@code herdr} on its {@code PATH};
 * {@link HcIntegration} does the same for herdr's core, {@code hc}, which the herdr desktop app runs on.
 *
 * <p>The machine's SSH target is the instance's {@link SshKeyManager#startAlias}, whose Host block in
 * isx's managed SSH config starts a stopped instance (#2038): herdr keeps its machines across a stop
 * and reconnects to them by itself, which the instance's own block never answers. What isx did is
 * recorded on the host, one file per instance name in {@code records}: the id of the machine it
 * added and, on a second line, its target, or {@link #NOT_ADDED} when it decided not to
 * (an untrusted build) or could not (a failed add, whose warning says how to add it by hand).
 * {@link #RETRY} is recorded before each add, so when isx exits before herdr answers (#3458), the
 * next start or destroy finds the machine by its target, which only isx gives a machine. So a
 * later start reads one file and runs nothing, a copy or a renamed instance (another name) gets
 * its own, and a destroy removes only the machine isx added: never one the user added for a real
 * host that happens to share the instance's name. A destroy with no record runs nothing. A record
 * with no target is a machine an older isx added for the instance's name, which never starts it:
 * the next start replaces it once. {@link #FULL} is recorded when herdr's list had no room.
 *
 * <p>herdr reconnects to a machine it lost by itself, through the start alias, so an open herdr
 * would start a stopped instance again within two minutes (#2041). So before isx stops an instance
 * it {@code herdr machine disable}s its machine, which herdr then draws dimmed and leaves alone,
 * and records {@link #DISABLED} as a third line; the next start isx makes enables it again, and so
 * does the user enabling it in herdr, whose connection then starts the instance. A stop isx does
 * not make, a guest's poweroff or the host's reboot, leaves the machine enabled.
 */
public final class HerdrIntegration implements HostIntegration {

    static final String TOOL = "herdr";
    /** Recorded when isx added no machine for the instance, so it neither retries nor removes one. */
    static final String NOT_ADDED = "-";
    /**
     * Recorded before an add and kept after a first one that failed or never answered (a timeout, a
     * refused connection, isx exiting): herdr may have saved the machine. The next start looks for
     * it, then tries once more, and a second failure is {@link #NOT_ADDED} (Sanne's decision on #1823).
     */
    static final String RETRY = "retry";
    /**
     * Recorded after herdr refused an add because its list is full, which was warned about once:
     * every later start tries again, silently while the list is still full, so the instance is added
     * once there is room. herdr checks for room before it connects, so a refused try is cheap.
     * A machine the user added at the instance's start alias meanwhile is taken as isx's own, as
     * after {@link #RETRY}: a second one would take another place in the list.
     */
    static final String FULL = "full";
    /** What herdr prints when it holds as many machines as it can; the number before it is herdr's. */
    private static final String FULL_MESSAGE = "SSH endpoints can be saved";
    /** Recorded as a third line after isx disabled the machine for a stop; the next start enables it. */
    static final String DISABLED = "disabled";
    /** Its first connection starts herdr's server in the instance, about a second when it works. */
    static final Duration ADD_TIMEOUT = Duration.ofSeconds(30);
    static final Duration QUICK = Duration.ofSeconds(10);
    private static final String HERDR_ID = "[0-9a-f]{32}";
    private static final Pattern HERDR_ID_PATTERN = Pattern.compile(HERDR_ID);
    private static final Pattern ADDED_ID = Pattern.compile("\\b(" + HERDR_ID + ")\\b");

    private final HostCommands host;
    private final Supplier<Path> records;
    private final SshAlias alias;

    /**
     * Whether {@code ssh <name>} on this host reaches the instance: the managed config holds its Host
     * block for its static address, and ~/.ssh/config includes that config. Without both, herdr
     * would resolve the name as any host, possibly a real machine of that name, and install and
     * start its server there. And its host key is pinned (#1863): herdr forces
     * {@code StrictHostKeyChecking=yes}, so without the pin it saves a machine it never reaches.
     */
    public interface SshAlias {
        boolean resolves(String name, String staticIp);

        /**
         * The target herdr is given, which starts the instance when it is stopped, or null when its
         * Host block could not be written (reported).
         */
        default String startTarget(String name) {
            return SshKeyManager.startAlias(name);
        }

        SshAlias MANAGED = new SshAlias() {
            @Override
            public boolean resolves(String name, String staticIp) {
                return SshKeyManager.hasSshConfigInclude() && SshKeyManager.hasHostEntry(name, staticIp)
                        && SshKeyManager.hasHostKeys(name);
            }

            @Override
            public String startTarget(String name) {
                var isx = SshKeyManager.isxPath();
                return SshKeyManager.hasStartEntry(name, isx) || SshKeyManager.addStartEntry(name, isx)
                        ? SshKeyManager.startAlias(name) : null;
            }
        };
    }

    public HerdrIntegration(HostCommands host, Supplier<Path> records) {
        this(host, records, SshAlias.MANAGED);
    }

    HerdrIntegration(HostCommands host, Supplier<Path> records, SshAlias alias) {
        this.host = host;
        this.records = records;
        this.alias = alias;
    }

    @Override
    public String tool() {
        return TOOL;
    }

    @Override
    public String shownName() {
        return "herdr";
    }

    @Override
    public boolean done(String name) {
        try {
            var record = record(name);
            if (!Files.exists(record)) return false;
            var lines = Files.readString(record).strip().lines().toList();
            var first = lines.isEmpty() ? "" : lines.getFirst();
            // A machine an older isx added has no target, and is replaced once
            return !RETRY.equals(first) && !FULL.equals(first) && !(HERDR_ID_PATTERN.matcher(first).matches() && lines.size() < 2)
                    && !disabled(lines);
        } catch (IOException | RuntimeException e) {
            return true;
        }
    }

    /** A recorded machine id: not {@link #NOT_ADDED}, {@link #RETRY} or {@link #FULL}. */
    @Override
    public boolean registered(String name) {
        return recordedId(name) != null;
    }

    /** The machine isx added targets the instance's start alias. */
    @Override
    public boolean usesStartAlias(String name) {
        return usesStartAlias(name, lines(name));
    }

    private static boolean usesStartAlias(String name, List<String> lines) {
        return lines.size() > 1 && lines.get(1).equals(SshKeyManager.startAlias(name));
    }

    /** Whether {@code lines}, a record, says isx disabled the machine for a stop. */
    private static boolean disabled(List<String> lines) {
        return lines.size() > 2 && DISABLED.equals(lines.get(2));
    }

    /** The record's lines, none when there is no record. */
    private List<String> lines(String name) {
        try {
            return Files.readString(record(name)).strip().lines().toList();
        } catch (IOException | IllegalArgumentException e) {
            return List.of();
        }
    }

    /**
     * Disable the machine isx added, so herdr does not start the instance again: only one that
     * targets its start alias, which is the one herdr would start it through.
     */
    @Override
    public void stopping(InstanceName name, Output out) {
        var shown = name.shown();
        try {
            var lines = lines(name.value());
            var id = recordedId(lines);
            if (id == null || disabled(lines) || !usesStartAlias(name.value(), lines) || !host.onPath(TOOL)) return;
            var disabled = host.run(QUICK, List.of(TOOL, "machine", "disable", id));
            if (!disabled.ok()) {
                out.warn(format("Could not disable %s in herdr: %s", shown, disabled.lastLine()),
                        format("An open herdr may start it again; disable it yourself: herdr machine disable %s", line(id)));
                return;
            }
            try {
                record(name.value(), lines.get(0) + "\n" + lines.get(1) + "\n" + DISABLED);
            } catch (IOException e) {
                IntegrationRecord.warn(out, e, format("Could not record that %s is disabled in herdr", shown),
                        format("Enable it again after starting it: herdr machine enable %s", line(id)));
            }
        } catch (RuntimeException e) {
            out.warn(format("Could not disable %s in herdr: %s", shown, TerminalText.lines(e.getMessage())));
        }
    }

    @Override
    public void stopFailed(InstanceName name, Output out) {
        try {
            var lines = lines(name.value());
            if (disabled(lines)) enable(name, lines, out);
        } catch (RuntimeException e) {
            out.warn(format("Could not enable %s in herdr: %s", name, TerminalText.lines(e.getMessage())));
        }
    }

    /**
     * Enable the machine isx {@link #stopping disabled}, and forget that it did: once, so a machine
     * the user removed in the meantime is not asked for on every start.
     */
    private void enable(InstanceName name, List<String> lines, Output out) {
        var id = recordedId(lines);
        var shown = name.shown();
        try {
            record(name.value(), lines.get(0) + "\n" + lines.get(1));
        } catch (IOException | RuntimeException e) {
            IntegrationRecord.warn(out, e, format("Could not record that %s is enabled in herdr", shown));
            return;
        }
        try {
            var enabled = host.run(QUICK, List.of(TOOL, "machine", "enable", id));
            if (!enabled.ok()) {
                out.warn(format("Could not enable %s in herdr: %s", shown, enabled.lastLine()),
                        format("Enable it yourself: herdr machine enable %s", line(id)));
            }
        } catch (RuntimeException e) {
            out.warn(format("Could not enable %s in herdr: %s", shown, TerminalText.lines(e.getMessage())),
                    format("Enable it yourself: herdr machine enable %s", line(id)));
        }
    }

    /** The id of the machine isx added for {@code name}, or null when it added none. */
    private String recordedId(String name) {
        return recordedId(lines(name));
    }

    /** The machine id {@code lines}, a record, holds, or null. */
    private static String recordedId(List<String> lines) {
        return !lines.isEmpty() && HERDR_ID_PATTERN.matcher(lines.getFirst()).matches() ? lines.getFirst() : null;
    }

    @Override
    public void started(IncusClient incus, InstanceName name, JqValue instance, Output out) {
        var shown = name.shown();
        try {
            if (!host.onPath(TOOL)) return;
            var lines = lines(name.value());
            if (disabled(lines)) {
                enable(name, lines, out);
                return;
            }
            removeOrphans(out);
            // One first start at a time: a branch and an orchestrator's start must not both add it
            try (var lock = HostLock.acquire(records.get().resolve(".lock"), "adding " + shown + " to herdr", waiting -> out.step(line(waiting)))) {
                if (done(name.value())) return;
                if (!HostIntegration.trusted(instance)) {
                    out.step(format("Not adding %s to herdr: its template is project-local or untrusted.", shown));
                    record(name.value(), NOT_ADDED);
                    return;
                }
                // Nothing recorded, so a later start, once the alias is in place, adds it
                if (!alias.resolves(name.value(), instance.path("config").pathText(Metadata.STATIC_IP, ""))) {
                    out.step(format("Not adding %s to herdr yet: ssh %s does not reach it through isx's SSH config.", shown, shown));
                    return;
                }
                var target = alias.startTarget(name.value());
                if (target == null) {
                    out.step(format("Not adding %s to herdr yet: isx could not write its SSH alias.", shown));
                    return;
                }
                var previous = recordedId(name.value());
                if (previous != null) {
                    var listed = listedOrNull(previous);
                    if (listed == null) {
                        // Asked again on the next start, as a first failed add is
                        out.step(format("Could not replace %s in herdr yet (herdr machine list failed); isx tries again on its next start.", shown));
                        return;
                    }
                    if (listed && !removed(previous, shown, out)) {
                        // Kept as it is, and not tried again: its record now says what it reaches
                        record(name.value(), previous + "\n" + name);
                        return;
                    }
                }
                var retrying = recordIs(name.value(), RETRY);
                var wasFull = recordIs(name.value(), FULL);
                if (retrying || wasFull) {
                    // The earlier add may have saved the machine without isx learning its id
                    String earlier;
                    try {
                        earlier = listedAt(target);
                    } catch (RuntimeException e) {
                        // Adding now could make a second machine
                        out.step(format("Could not add %s to herdr yet (herdr machine list failed); isx tries again on its next start.", shown));
                        return;
                    }
                    if (earlier != null) {
                        record(name.value(), earlier + "\n" + target);
                        out.step(format("Added %s to herdr.", shown));
                        return;
                    }
                } else {
                    // Before the add, so one isx does not live to see the end of is looked for (#3458)
                    record(name.value(), RETRY);
                }
                var added = add(name, target);
                // Only the first time: a later start does not look again, since every destroy does
                if (isFull(added) && !wasFull && madeRoom(incus, out)) added = add(name, target);
                if (isFull(added)) {
                    if (wasFull) return;
                    record(name.value(), FULL);
                    out.warn(format("Could not add %s to herdr, whose list of machines is full: %s", shown, added.lastLine()),
                            line("Stopped instances count too. Make room by destroying instances you no longer need,"
                                    + " or with herdr machine list and herdr machine remove <id>."),
                            format("isx adds %s on its next start once there is room.", shown));
                    return;
                }
                var id = added.ok() ? addedId(added.output()) : null;
                if (id == null) {
                    if (!retrying) {
                        // Once more on the next start: the guest's sshd may not have been up yet
                        if (wasFull) record(name.value(), RETRY);
                        out.step(format("Could not add %s to herdr yet (%s); isx tries again on its next start.", shown, added.lastLine()));
                        return;
                    }
                    out.warn(format("Could not add %s to herdr: %s", shown, added.lastLine()),
                            format("Add it yourself: herdr machine add %s --label %s", line(target), shown));
                    record(name.value(), NOT_ADDED);
                    return;
                }
                record(name.value(), id + "\n" + target);
                out.step(format("Added %s to herdr.", shown));
            }
        } catch (IOException | RuntimeException e) {
            IntegrationRecord.warn(out, e, format("Could not add %s to herdr", shown));
        }
    }

    /** Whether removing the machines of deleted instances made room; the caller holds the lock. */
    private boolean madeRoom(IncusClient incus, Output out) {
        try {
            return HostIntegration.removeDeleted(this, incus, incus.instanceNames(), out);
        } catch (IOException | RuntimeException e) {
            out.warn(format("Could not look for instances that no longer exist: %s", TerminalText.lines(e.getMessage())));
            return false;
        }
    }

    private HostCommands.Result add(InstanceName name, String target) {
        return host.run(ADD_TIMEOUT, List.of(TOOL, "machine", "add", target, "--label", name.value()));
    }

    /** Whether herdr refused an add because it holds as many machines as it can. */
    private static boolean isFull(HostCommands.Result added) {
        return !added.ok() && added.output().contains(FULL_MESSAGE);
    }

    /**
     * Remove {@code id}, a machine an older isx added for the instance's name, whose connection never
     * starts it, so the instance can be added again under its {@link SshKeyManager#startAlias}.
     * herdr cannot change a machine's target. Whether it is gone; why not is warned.
     */
    private boolean removed(String id, TerminalText shown, Output out) {
        var removed = host.run(QUICK, List.of(TOOL, "machine", "remove", id));
        if (removed.ok()) return true;
        out.warn(format("Could not replace %s in herdr: %s", shown, removed.lastLine()),
                format("While it is stopped, herdr cannot reach it: start it with isx start %s", shown));
        return false;
    }

    /** {@link #listed}, or null when herdr could not say. */
    private Boolean listedOrNull(String id) {
        try {
            return listed(id);
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public Path records() {
        return records.get();
    }

    @Override
    public Removal removal(InstanceName name, Output out) {
        return IntegrationRecord.removing(records.get(), name, shownName(), out, () -> remove(name, out));
    }

    private Removal remove(InstanceName name, Output out) {
        var shown = name.shown();
        Path record = null;
        var removedMachine = false;
        try {
            record = record(name.value());
            if (!Files.exists(record)) return Removal.NOTHING_TO_REMOVE;
            var id = recordedId(name.value());
            if (id == null && mayHaveMachine(name.value()) && host.onPath(TOOL)) id = listedAt(SshKeyManager.startAlias(name.value()));
            if (id == null) id = "";
            if (HERDR_ID_PATTERN.matcher(id).matches() && !host.onPath(TOOL)) {
                // Kept so a later isx with herdr removes it, but not under the name: a new instance
                // of that name must not be taken as already added (review of #1823)
                var orphan = orphans().resolve(id);
                IntegrationRecord.write(orphan, name + "\n");
                HostFile.delete(record).under(records.get()).ifPresent();
                out.warn(format("Could not remove %s from herdr: herdr is not on the PATH.", shown),
                        format("Remove it yourself: herdr machine remove %s", line(id)));
                return Removal.NOTHING_TO_REMOVE;
            }
            var answered = !host.onPath(TOOL) || removeOrphans(out);
            if (HERDR_ID_PATTERN.matcher(id).matches() && listed(id)) {
                var removed = host.run(QUICK, List.of(TOOL, "machine", "remove", id));
                if (!removed.ok()) {
                    out.warn(format("Could not remove %s from herdr: %s", shown, removed.lastLine()),
                            format("Remove it yourself: herdr machine remove %s", line(id)));
                    return Removal.failed(removed);
                }
                removedMachine = true;
            }
            HostFile.delete(record).under(records.get()).ifPresent();
            if (removedMachine) return Removal.REMOVED;
            return answered ? Removal.NOTHING_TO_REMOVE : Removal.NO_ANSWER;
        } catch (IOException | RuntimeException e) {
            if (removedMachine) {
                // The tool no longer lists it, so asking the user to remove it there would be wrong;
                // the record left behind would keep a new instance of the name from being added
                out.warn(format("Removed %s from herdr, but could not delete isx's record of it: %s", shown, TerminalText.lines(e.getMessage())),
                        format("Delete it yourself, or a new instance named %s is not added to herdr: %s", shown, line(record)));
                return Removal.REMOVED;
            }
            out.warn(format("Could not remove %s from herdr: %s", shown, TerminalText.lines(e.getMessage())));
            return Removal.failed(e);
        }
    }

    /**
     * Machines isx added for instances destroyed while herdr was not on the PATH, one file per
     * machine id. A dot name, which no instance can have, so it never shadows an instance's record.
     */
    private Path orphans() {
        return records.get().resolve(".orphaned");
    }

    /** Remove from herdr the machines {@link #orphans} holds, and forget them; one still failing stays. Returns whether herdr answered. */
    private boolean removeOrphans(Output out) {
        var dir = orphans();
        if (!Files.isDirectory(dir)) return true;
        try (var files = Files.list(dir)) {
            for (var orphan : files.toList()) {
                var id = orphan.getFileName().toString();
                if (!HERDR_ID_PATTERN.matcher(id).matches()) continue;
                if (listed(id)) {
                    var removed = host.run(QUICK, List.of(TOOL, "machine", "remove", id));
                    if (removed.exit() < 0) return false;
                    if (!removed.ok()) continue;
                }
                HostFile.delete(orphan).under(records.get()).ifPresent();
            }
            return true;
        } catch (IOException | RuntimeException e) {
            out.warn(format("Could not remove earlier instances' machines from herdr: %s", TerminalText.lines(e.getMessage())));
            return e instanceof IOException;
        }
    }

    /** The machine id herdr printed for the one it saved: {@code Saved SSH machine <id>.} */
    static String addedId(String output) {
        var matcher = ADDED_ID.matcher(output);
        return matcher.find() ? matcher.group(1) : null;
    }

    /** Whether {@code name}'s record says an add was tried and its machine's id is not known. */
    private boolean mayHaveMachine(String name) {
        return recordIs(name, RETRY) || recordIs(name, FULL);
    }

    /** Whether {@code name}'s record starts with {@code state}. */
    private boolean recordIs(String name, String state) {
        var lines = lines(name);
        return !lines.isEmpty() && state.equals(lines.getFirst());
    }

    /** Whether the host's herdr still has machine {@code id}: the user may have removed it by hand. */
    private boolean listed(String id) {
        return machines().stream().anyMatch(machine -> id.equals(machine.pathText("id", "")));
    }

    /** The id of the machine whose target is {@code target}, or null when herdr has none. */
    private String listedAt(String target) {
        return machines().stream().filter(machine -> target.equals(machine.pathText("target", "")))
                .map(machine -> machine.pathText("id", "")).filter(id -> HERDR_ID_PATTERN.matcher(id).matches())
                .findFirst().orElse(null);
    }

    /** The machines the host's herdr has saved; throws when it could not say. */
    private List<JqValue> machines() {
        var listed = host.run(QUICK, List.of(TOOL, "machine", "list", "--json"));
        if (!listed.ok()) throw new IllegalStateException("herdr machine list: " + listed.lastLine());
        return Jjq.parseForeign(listed.output(), "herdr machine list --json").asList();
    }

    private Path record(String name) {
        var dir = records.get();
        var file = dir.resolve(name).normalize();
        // Incus validates instance names, so this only guards against a caller's mistake
        if (!file.getParent().equals(dir)) throw new IllegalArgumentException("not an instance name: " + name);
        return file;
    }

    private void record(String name, String value) throws IOException {
        IntegrationRecord.write(record(name), value + "\n");
    }
}
