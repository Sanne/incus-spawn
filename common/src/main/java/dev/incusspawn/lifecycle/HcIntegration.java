package dev.incusspawn.lifecycle;

import dev.incusspawn.util.HostFile;
import dev.incusspawn.config.Jjq;
import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.BiPredicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;
import static dev.incusspawn.util.TerminalText.literal;

/**
 * The {@code hc} half of the {@code herdr} tool (#1720): an instance whose template installs herdr
 * is added to the host's herdr core, {@code hc}, as an SSH machine on its first start, named and
 * reached by its own name, and removed when it is destroyed. So the host's herdr app and
 * {@code hc ls} list the instance's terminals, with no {@code hc machine add} by hand. Only when the
 * host has {@code hc} on its {@code PATH}; {@link HerdrIntegration} does the same for the
 * {@code herdr} terminal app, and a host with both programs gets the instance in both.
 *
 * <p>The target is the instance's own Host block, never its start alias: hc's core keeps
 * reconnecting to a lost machine in the background and has no way to leave one alone, so a start
 * alias would start every stopped instance again within seconds. A stopped instance stays stopped,
 * and hc reconnects by itself once {@code isx start} or {@code isx shell} starts it.
 *
 * <p>What isx did is recorded on the host, one file per instance name in {@code records}: the id hc
 * reported for the machine isx added, or {@link #NOT_ADDED} when it decided not to (an untrusted
 * build, a machine of that name the user has) or could not, or {@link #RETRY} from before an add
 * until its outcome is known, and after a first failed one, which the next start tries once more.
 * hc's id is the remote core's, which a copy of the instance's home shares, so a
 * machine is isx's only when it carries the recorded id and targets
 * the instance's name. A destroy removes only that machine, by the name it has now (the user may
 * have renamed it), never one the user added for a real host of the same name, and a destroy with
 * no record runs nothing. A destroy while hc is not on the {@code PATH} keeps the id in
 * {@code .orphaned/}, and a later start or destroy with hc removes it.
 *
 * <p>A copy of an instance hc reached, by {@code isx branch --from}, carries its core's id, and hc
 * answers its add with {@code already_added}. When that id is the one isx recorded for the instance
 * it was copied from, isx stops the copy's core and deletes its {@code core.json} over ssh, as hc's
 * own hint says, and adds it again; any other machine hc matched is left alone.
 */
public final class HcIntegration implements HostIntegration {

    /** The tool whose presence in the build turns this on: the templates' name for it. */
    static final String TOOL = "herdr";
    /** The host program: herdr's core, whose installer links {@code hc} to {@code herdr-core}. */
    static final String HC = "hc";
    /** Recorded when isx added no machine for the instance, so it neither retries nor removes one. */
    static final String NOT_ADDED = "-";
    /**
     * Recorded before an add and kept after a first one that failed or never answered (a timeout, a
     * refused connection, isx exiting, #3458): hc may have saved the machine. The next start tries
     * once more, and a second failure is {@link #NOT_ADDED} (Sanne's decision on #1823).
     */
    static final String RETRY = "retry";
    /**
     * Its first connection starts hc's core in the instance, and {@code --install} may first copy the
     * host's hc there, or fetch the release for the instance's platform when the host's differs.
     */
    static final Duration ADD_TIMEOUT = Duration.ofSeconds(90);
    static final Duration QUICK = Duration.ofSeconds(10);
    private static final Pattern HC_ID = Pattern.compile("[0-9a-f]{32}");
    /** An orphan's file: the machine's id and the instance's name, since copies share the id. */
    private static final Pattern ORPHAN = Pattern.compile("([0-9a-f]{32})\\.(.+)");
    /** The id of the guest's hc core, in its default session, which is the one isx adds. */
    private static final Pattern CORE_ID = Pattern.compile("\"id\"\\s*:\\s*\"([0-9a-f]{32})\"");
    static final String CORE_JSON = "${XDG_STATE_HOME:-$HOME/.local/state}/herdr-core/default/core.json";

    private final HostCommands host;
    private final Supplier<Path> records;
    private final BiPredicate<String, String> reachable;

    public HcIntegration(HostCommands host, Supplier<Path> records) {
        this(host, records, HerdrIntegration.SshAlias.MANAGED::resolves);
    }

    /**
     * @param reachable whether {@code ssh <name>} reaches the instance at its static address through
     *                  isx's SSH config with its host key pinned, which hc's {@code BatchMode} ssh needs
     */
    HcIntegration(HostCommands host, Supplier<Path> records, BiPredicate<String, String> reachable) {
        this.host = host;
        this.records = records;
        this.reachable = reachable;
    }

    @Override
    public String tool() {
        return TOOL;
    }

    @Override
    public String shownName() {
        return "hc";
    }

    /** "hc", not the tool's "herdr", which {@link HerdrIntegration} answers for the herdr app. */
    @Override
    public String registeredAs() {
        return HC;
    }

    @Override
    public boolean done(String name) {
        var first = firstLine(name);
        return first != null && !RETRY.equals(first);
    }

    /** A recorded machine id: not {@link #NOT_ADDED}, not {@link #RETRY}. */
    @Override
    public boolean registered(String name) {
        return recordedId(name) != null;
    }

    @Override
    public void started(IncusClient incus, InstanceName name, JqValue instance, Output out) {
        var shown = name.shown();
        // Never throws: an error here is a warning, never a failed branch or start
        try {
            if (!host.onPath(HC)) return;
            // Decided before any hc runs, so a start that adds nothing yet costs no host command
            if (!HostIntegration.trusted(instance)) {
                out.step(format("Not adding %s to hc: its template is project-local or untrusted.", shown));
                recordQuietly(name.value(), NOT_ADDED, shown, out);
                return;
            }
            // Nothing recorded, so a later start, once the Host block is in place, adds it
            if (!reachable.test(name.value(), instance.path("config").pathText(Metadata.STATIC_IP, ""))) {
                out.step(format("Not adding %s to hc yet: ssh %s does not reach it through isx's SSH config.", shown, shown));
                return;
            }
            removeOrphans(out);
            // One first start at a time: a branch and an orchestrator's start must not both add it
            try (var lock = HostLock.acquire(records.get().resolve(".lock"), "adding " + shown + " to hc", waiting -> out.step(line(waiting)))) {
                if (done(name.value())) return;
                var retrying = RETRY.equals(firstLine(name.value()));
                if (!retrying) {
                    // Asked before RETRY is recorded: a machine found on a retry is taken as isx's own
                    if (listedIdOrNull(name.value()) != null) {
                        notAddedNameTaken(name.value(), shown, out);
                        return;
                    }
                    // Before the add, so one isx does not live to see the end of is looked for (#3458)
                    record(name.value(), RETRY);
                }
                var added = add(name.value());
                var answer = lastJson(added.output());
                if ("already_added".equals(errorKind(answer))) {
                    // A copy of an instance isx added answers with that instance's core id: its own core
                    // then gets a new id, as hc's hint says, and is added once more
                    var source = copiedFrom(name.value());
                    if (source != null && resetCopiedCore(name.value(), source.id())) {
                        out.step(format("Giving %s its own id in hc: it is a copy of %s.", shown, line(source.name())));
                        added = add(name.value());
                        answer = lastJson(added.output());
                    }
                }
                var id = added.ok() && answer != null ? answer.pathText("id", "") : "";
                if (HC_ID.matcher(id).matches()) {
                    record(name.value(), id);
                    out.step(format("Added %s to hc.", shown));
                    return;
                }
                if (added.ok()) {
                    // hc saved a machine but did not say which: never removed by isx, so said once
                    out.warn(format("Added %s to hc, but could not read the id hc gave it.", shown),
                            format("isx does not remove it when the instance is destroyed: hc machine rm %s", shown));
                    record(name.value(), NOT_ADDED);
                    return;
                }
                if ("name_taken".equals(errorKind(answer))) {
                    // A first add that timed out or was cut off after hc saved the machine: isx's own, at the instance's name
                    var earlier = retrying ? listedIdOrNull(name.value()) : null;
                    if (earlier != null) {
                        record(name.value(), earlier);
                        out.step(format("Added %s to hc.", shown));
                        return;
                    }
                    notAddedNameTaken(name.value(), shown, out);
                    return;
                }
                var why = failure(added, answer);
                if (!retrying) {
                    // Once more on the next start: the guest's sshd may not have been up yet
                    out.step(format("Could not add %s to hc yet (%s); isx tries again on its next start.", shown, why));
                    return;
                }
                out.warn(format("Could not add %s to hc: %s", shown, why), advice(answer, shown));
                record(name.value(), NOT_ADDED);
            }
        } catch (IOException | RuntimeException e) {
            IntegrationRecord.warn(out, e, format("Could not add %s to hc", shown));
        }
    }

    /** The user's own machine has the name, which isx never replaces or removes. */
    private void notAddedNameTaken(String name, TerminalText shown, Output out) throws IOException {
        out.step(format("Not adding %s to hc: it already has a machine of that name.", shown));
        record(name, NOT_ADDED);
    }

    private HostCommands.Result add(String name) {
        return host.run(ADD_TIMEOUT, List.of(HC, "machine", "add", name, "--name", name, "--install", "--json"));
    }

    /** A machine isx added for another instance: its name, which is also its target, and its id. */
    record Source(String name, String id) {
    }

    /**
     * The machine isx added for another instance whose core id the instance {@code name} carries, or
     * null: its id is read in the guest, over the instance's own Host block, since hc's
     * {@code already_added} does not name it. A machine the user added is never one.
     */
    private Source copiedFrom(String name) {
        try {
            var read = host.run(QUICK, ssh(name, "cat \"" + CORE_JSON + "\""));
            var found = CORE_ID.matcher(read.output());
            if (!read.ok() || !found.find()) return null;
            var id = found.group(1);
            return listed().stream()
                    .map(m -> new Source(m.pathText("target", ""), m.pathText("id", "")))
                    .filter(m -> id.equals(m.id()) && !m.name().equals(name) && id.equals(recordedIdOrNull(m.name())))
                    .findFirst().orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Stop the copy's core and delete its {@code core.json}, as hc's {@code already_added} hint says,
     * so the core makes itself a new id on its next start; its terminals are kept. Only while the
     * file still holds {@code id}, the id of the machine isx added for the instance it was copied from.
     */
    private boolean resetCopiedCore(String name, String id) {
        var script = "f=\"" + CORE_JSON + "\"; "
                + "grep -Eq '\"id\"[[:space:]]*:[[:space:]]*\"" + id + "\"' \"$f\" || exit 3; "
                + "if command -v hc >/dev/null 2>&1; then hc server stop >/dev/null || exit 4; fi; "
                + "rm -f \"$f\"";
        return host.run(QUICK, ssh(name, script)).ok();
    }

    /** {@code ssh <name> <script>}, never asking anything, so it fails rather than waits. */
    private static List<String> ssh(String name, String script) {
        return List.of("ssh", "-o", "BatchMode=yes", name, script);
    }

    /** What to do about an add that failed for good: hc's own hint for a copy, else the command. */
    private static TerminalText advice(JqValue answer, TerminalText shown) {
        var add = format("hc machine add %s --name %s", shown, shown);
        var hint = answer == null ? "" : answer.path("error").pathText("hint", "");
        if ("already_added".equals(errorKind(answer)) && !hint.isEmpty())
            return format("hc says: %s: %s", line(SecretRedactor.scrubGuest(hint)), add);
        return format("Add it yourself: %s", add);
    }

    private String recordedIdOrNull(String name) {
        try {
            return recordedId(name);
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
        Path record;
        try {
            record = record(name.value());
        } catch (IllegalArgumentException e) {
            return Removal.NOTHING_TO_REMOVE;
        }
        if (!Files.exists(record)) return Removal.NOTHING_TO_REMOVE;
        var shown = name.shown();
        var removedMachine = false;
        try {
            var id = recordedId(name.value());
            // An add whose answer isx never saw may have saved the machine
            if (id == null && RETRY.equals(firstLine(name.value())) && host.onPath(HC)) id = listedId(name.value());
            if (id != null && !host.onPath(HC)) {
                // Kept so a later isx with hc removes it, but not under the name: a new instance
                // of that name must not be taken as already added (review of #1823)
                var orphan = orphans().resolve(id + "." + name);
                IntegrationRecord.write(orphan, "");
                HostFile.delete(record).under(records.get()).ifPresent();
                out.warn(format("Could not remove %s from hc: hc is not on the PATH.", shown),
                        format("Remove it yourself: hc machine rm %s", shown));
                return Removal.NOTHING_TO_REMOVE;
            }
            var answered = !host.onPath(HC) || removeOrphans(out);
            if (id != null) {
                var current = listedName(listed(), id, name.value());
                if (current != null) {
                    var removed = host.run(QUICK, List.of(HC, "machine", "rm", current, "--json"));
                    if (!removed.ok()) {
                        out.warn(format("Could not remove %s from hc: %s", shown, failure(removed, lastJson(removed.output()))),
                                format("Remove it yourself: hc machine rm %s", line(current)));
                        return Removal.failed(removed);
                    }
                    removedMachine = true;
                }
            }
            HostFile.delete(record).under(records.get()).ifPresent();
            if (removedMachine) return Removal.REMOVED;
            return answered ? Removal.NOTHING_TO_REMOVE : Removal.NO_ANSWER;
        } catch (IOException | RuntimeException e) {
            if (removedMachine) {
                // The tool no longer lists it, so asking the user to remove it there would be wrong;
                // the record left behind would keep a new instance of the name from being added
                out.warn(format("Removed %s from hc, but could not delete isx's record of it: %s", shown, lines(e.getMessage())),
                        format("Delete it yourself, or a new instance named %s is not added to hc: %s", shown, line(record)));
                return Removal.REMOVED;
            }
            out.warn(format("Could not remove %s from hc: %s", shown, lines(e.getMessage())));
            return Removal.failed(e);
        }
    }

    /**
     * Machines isx added for instances destroyed while hc was not on the PATH, one empty file per
     * machine named {@code <id>.<instance>}: a copy shares the id, so two destroyed copies keep two
     * files. A dot name, which no instance can have, so it never shadows an instance's record.
     */
    private Path orphans() {
        return records.get().resolve(".orphaned");
    }

    /** Remove from hc the machines {@link #orphans} holds, and forget them; one still failing stays. Returns whether hc answered. */
    private boolean removeOrphans(Output out) {
        var dir = orphans();
        if (!Files.isDirectory(dir)) return true;
        try (var files = Files.list(dir)) {
            var orphaned = files.filter(f -> ORPHAN.matcher(f.getFileName().toString()).matches()).toList();
            if (orphaned.isEmpty()) return true;
            var machines = listed();
            for (var orphan : orphaned) {
                var parts = ORPHAN.matcher(orphan.getFileName().toString());
                if (!parts.matches()) continue;
                var current = listedName(machines, parts.group(1), parts.group(2));
                if (current != null) {
                    var removed = host.run(QUICK, List.of(HC, "machine", "rm", current, "--json"));
                    if (removed.exit() < 0) return false;
                    if (!removed.ok()) continue;
                }
                HostFile.delete(orphan).under(records.get()).ifPresent();
            }
            return true;
        } catch (IOException | RuntimeException e) {
            out.warn(format("Could not remove earlier instances' machines from hc: %s", lines(e.getMessage())));
            return e instanceof IOException;
        }
    }

    /** The machines {@code hc machine ls --json} lists, each a {@code {id, name, target, ...}} object. */
    private List<JqValue> listed() {
        var listed = host.run(QUICK, List.of(HC, "machine", "ls", "--json"));
        var answer = lastJson(listed.output());
        if (!listed.ok() || answer == null) throw new IllegalStateException("hc machine ls: " + failure(listed, answer));
        return answer.path("machines").asList();
    }

    /**
     * The name hc now gives the machine with {@code id} that targets {@code target}, or null when it
     * lists none: the user may have removed it.
     */
    private static String listedName(List<JqValue> machines, String id, String target) {
        return machines.stream()
                .filter(m -> id.equals(m.pathText("id", "")) && target.equals(m.pathText("target", "")))
                .map(m -> m.pathText("name", "")).filter(n -> !n.isEmpty())
                .findFirst().orElse(null);
    }

    /** The id of the machine named and targeting {@code name}, or null, also when hc could not list them. */
    private String listedIdOrNull(String name) {
        try {
            return listedId(name);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The id of the machine named and targeting {@code name}, or null when hc lists none. */
    private String listedId(String name) {
        return listed().stream()
                .filter(m -> name.equals(m.pathText("name", "")) && name.equals(m.pathText("target", "")))
                .map(m -> m.pathText("id", "")).filter(id -> HC_ID.matcher(id).matches())
                .findFirst().orElse(null);
    }

    /**
     * The last line of {@code output} that is a JSON object, or null: with {@code --json}, hc answers
     * one line on stdout, or its error on stderr, which {@link HostCommands} hands back together.
     */
    static JqValue lastJson(String output) {
        var lines = output.strip().lines().toList();
        for (var i = lines.size() - 1; i >= 0; i--) {
            var line = lines.get(i).strip();
            if (!line.startsWith("{")) continue;
            try {
                return Jjq.parseForeign(line, "hc --json");
            } catch (RuntimeException e) {
                // Not hc's answer: an earlier line may be
            }
        }
        return null;
    }

    /** The {@code kind} of hc's {@code {"error": ...}} answer, or "" for none. */
    private static String errorKind(JqValue answer) {
        return answer == null ? "" : answer.path("error").pathText("kind", "");
    }

    /** What to say about a command that failed: hc's error message, or its output's last line. */
    private static TerminalText failure(HostCommands.Result result, JqValue answer) {
        var message = answer == null ? "" : answer.path("error").pathText("message", "");
        // Scrubbed as lastLine() is: hc can quote a URL with its password
        if (!message.isEmpty()) return line(SecretRedactor.scrubGuest(message));
        if (result.exit() < 0) return literal("hc did not answer in time");
        return result.lastLine();
    }

    private String recordedId(String name) {
        var first = firstLine(name);
        return first != null && HC_ID.matcher(first).matches() ? first : null;
    }

    /** The record's first line, or null when there is no record. */
    private String firstLine(String name) {
        try {
            var file = record(name);
            if (!Files.exists(file)) return null;
            var lines = Files.readString(file).strip().lines().toList();
            return lines.isEmpty() ? "" : lines.getFirst();
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    private Path record(String name) {
        var dir = records.get();
        var file = dir.resolve(name).normalize();
        // Incus validates instance names, so this only guards against a caller's mistake
        if (!dir.equals(file.getParent()) || name.startsWith(".")) throw new IllegalArgumentException("not an instance name: " + name);
        return file;
    }

    /** {@link #record(String, String)}, a failure warned. */
    private void recordQuietly(String name, String value, TerminalText shown, Output out) {
        try {
            record(name, value);
        } catch (IOException | IllegalArgumentException e) {
            IntegrationRecord.warn(out, e, format("Could not record that %s is not added to hc", shown));
        }
    }

    private void record(String name, String value) throws IOException {
        IntegrationRecord.write(record(name), value + "\n");
    }
}
