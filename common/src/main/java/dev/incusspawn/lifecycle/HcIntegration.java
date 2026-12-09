package dev.incusspawn.lifecycle;

import dev.incusspawn.config.Jjq;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.OutputFormat;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.BiPredicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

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
 * build, a machine of that name the user has) or could not, or {@link #RETRY} after a first failed
 * add, which the next start tries once more. hc's id is the remote core's, which a copy of the
 * instance's home shares, so a machine is isx's only when it carries the recorded id and targets
 * the instance's name. A destroy removes only that machine, by the name it has now (the user may
 * have renamed it), never one the user added for a real host of the same name, and a destroy with
 * no record runs nothing. A destroy while hc is not on the {@code PATH} keeps the id in
 * {@code .orphaned/}, and a later start or destroy with hc removes it.
 */
public final class HcIntegration implements HostIntegration {

    /** The tool whose presence in the build turns this on: the templates' name for it. */
    static final String TOOL = "herdr";
    /** The host program: herdr's core, whose installer links {@code hc} to {@code herdr-core}. */
    static final String HC = "hc";
    /** Recorded when isx added no machine for the instance, so it neither retries nor removes one. */
    static final String NOT_ADDED = "-";
    /**
     * Recorded after a first failed add (a timeout, a refused connection): the next start tries once
     * more, and a second failure is {@link #NOT_ADDED} (Sanne's decision on #1823).
     */
    static final String RETRY = "retry";
    /**
     * Its first connection starts hc's core in the instance, and {@code --install} may first copy the
     * host's hc there, or fetch the release for the instance's platform when the host's differs.
     */
    static final Duration ADD_TIMEOUT = Duration.ofSeconds(90);
    static final Duration QUICK = Duration.ofSeconds(10);
    private static final Pattern HC_ID = Pattern.compile("[0-9a-f]{32}");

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
    public void started(IncusClient incus, String name, JqValue instance, Output out) {
        if (!host.onPath(HC)) return;
        var shown = OutputFormat.oneLine(name);
        // Decided before any hc runs, so a start that adds nothing yet costs no host command
        if (!HostIntegration.trusted(instance)) {
            out.step("Not adding " + shown + " to hc: its template is project-local or untrusted.");
            recordQuietly(name, NOT_ADDED, shown, out);
            return;
        }
        // Nothing recorded, so a later start, once the Host block is in place, adds it
        if (!reachable.test(name, instance.path("config").pathText(Metadata.STATIC_IP, ""))) {
            out.step("Not adding " + shown + " to hc yet: ssh " + shown + " does not reach it through isx's SSH config.");
            return;
        }
        removeOrphans(out);
        // One first start at a time: a branch and an orchestrator's start must not both add it
        try (var lock = HostLock.acquire(records.get().resolve(".lock"), "adding " + shown + " to hc", out::step)) {
            if (done(name)) return;
            var retrying = RETRY.equals(firstLine(name));
            var added = host.run(ADD_TIMEOUT, List.of(HC, "machine", "add", name, "--name", name, "--install", "--json"));
            var answer = lastJson(added.output());
            var id = added.ok() && answer != null ? answer.pathText("id", "") : "";
            if (HC_ID.matcher(id).matches()) {
                record(name, id);
                out.step("Added " + shown + " to hc.");
                return;
            }
            if (added.ok()) {
                // hc saved a machine but did not say which: never removed by isx, so said once
                out.warn("Added " + shown + " to hc, but could not read the id hc gave it.",
                        "isx does not remove it when the instance is destroyed: hc machine rm " + shown);
                record(name, NOT_ADDED);
                return;
            }
            if ("name_taken".equals(errorKind(answer))) {
                // A first add that timed out after hc saved the machine: isx's own, at the instance's name
                var earlier = retrying ? listedIdOrNull(name) : null;
                if (earlier != null) {
                    record(name, earlier);
                    out.step("Added " + shown + " to hc.");
                    return;
                }
                // The user's own machine of that name, which isx never replaces or removes
                out.step("Not adding " + shown + " to hc: it already has a machine of that name.");
                record(name, NOT_ADDED);
                return;
            }
            var why = failure(added, answer);
            if (!retrying) {
                // Once more on the next start: the guest's sshd may not have been up yet
                out.step("Could not add " + shown + " to hc yet (" + why + "); isx tries again on its next start.");
                record(name, RETRY);
                return;
            }
            out.warn("Could not add " + shown + " to hc: " + why,
                    "Add it yourself: hc machine add " + shown + " --name " + shown);
            record(name, NOT_ADDED);
        } catch (IOException | RuntimeException e) {
            out.warn("Could not add " + shown + " to hc: " + e.getMessage());
        }
    }

    @Override
    public boolean destroyed(String name, Output out) {
        Path record;
        try {
            record = record(name);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (!Files.exists(record)) return false;
        var shown = OutputFormat.oneLine(name);
        var removedMachine = false;
        try {
            var id = recordedId(name);
            if (id != null && !host.onPath(HC)) {
                // Kept so a later isx with hc removes it, but not under the name: a new instance
                // of that name must not be taken as already added (review of #1823)
                var orphan = orphans().resolve(id);
                Files.createDirectories(orphan.getParent());
                Files.writeString(orphan, name + "\n");
                Files.deleteIfExists(record);
                out.warn("Could not remove " + shown + " from hc: hc is not on the PATH.",
                        "Remove it yourself: hc machine rm " + shown);
                return false;
            }
            if (host.onPath(HC)) removeOrphans(out);
            if (id != null) {
                var current = listedName(listed(), id, name);
                if (current != null) {
                    var removed = host.run(QUICK, List.of(HC, "machine", "rm", current, "--json"));
                    if (!removed.ok()) {
                        out.warn("Could not remove " + shown + " from hc: " + failure(removed, lastJson(removed.output())),
                                "Remove it yourself: hc machine rm " + OutputFormat.oneLine(current));
                        return false;
                    }
                    removedMachine = true;
                }
            }
            Files.deleteIfExists(record);
            return removedMachine;
        } catch (IOException | RuntimeException e) {
            if (removedMachine) {
                // The tool no longer lists it, so asking the user to remove it there would be wrong;
                // the record left behind would keep a new instance of the name from being added
                out.warn("Removed " + shown + " from hc, but could not delete isx's record of it: " + e.getMessage(),
                        "Delete it yourself, or a new instance named " + shown + " is not added to hc: " + record);
                return true;
            }
            out.warn("Could not remove " + shown + " from hc: " + e.getMessage());
            return false;
        }
    }

    /**
     * Machines isx added for instances destroyed while hc was not on the PATH, one file per machine
     * id holding the instance's name. A dot name, which no instance can have, so it never shadows an
     * instance's record.
     */
    private Path orphans() {
        return records.get().resolve(".orphaned");
    }

    /** Remove from hc the machines {@link #orphans} holds, and forget them; one still failing stays. */
    private void removeOrphans(Output out) {
        var dir = orphans();
        if (!Files.isDirectory(dir)) return;
        try (var files = Files.list(dir)) {
            var orphaned = files.filter(f -> HC_ID.matcher(f.getFileName().toString()).matches()).toList();
            if (orphaned.isEmpty()) return;
            var machines = listed();
            for (var orphan : orphaned) {
                var target = Files.readString(orphan).strip();
                var current = listedName(machines, orphan.getFileName().toString(), target);
                if (current != null && !host.run(QUICK, List.of(HC, "machine", "rm", current, "--json")).ok()) continue;
                Files.deleteIfExists(orphan);
            }
        } catch (IOException | RuntimeException e) {
            out.warn("Could not remove earlier instances' machines from hc: " + e.getMessage());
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
            return listed().stream()
                    .filter(m -> name.equals(m.pathText("name", "")) && name.equals(m.pathText("target", "")))
                    .map(m -> m.pathText("id", "")).filter(id -> HC_ID.matcher(id).matches())
                    .findFirst().orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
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
                return null;
            }
        }
        return null;
    }

    /** The {@code kind} of hc's {@code {"error": ...}} answer, or "" for none. */
    private static String errorKind(JqValue answer) {
        return answer == null ? "" : answer.path("error").pathText("kind", "");
    }

    /** What to say about a command that failed: hc's error message, or its output's last line. */
    private static String failure(HostCommands.Result result, JqValue answer) {
        var message = answer == null ? "" : answer.path("error").pathText("message", "");
        if (!message.isEmpty()) return OutputFormat.oneLine(message);
        if (result.exit() < 0) return "hc did not answer in time";
        return lastLine(result.output());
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
    private void recordQuietly(String name, String value, String shown, Output out) {
        try {
            record(name, value);
        } catch (IOException | IllegalArgumentException e) {
            out.warn("Could not record that " + shown + " is not added to hc: " + e.getMessage());
        }
    }

    private void record(String name, String value) throws IOException {
        var file = record(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, value + "\n");
    }

    private static String lastLine(String output) {
        var lines = output.strip().lines().toList();
        return lines.isEmpty() ? "(no output)" : OutputFormat.oneLine(lines.getLast());
    }
}
