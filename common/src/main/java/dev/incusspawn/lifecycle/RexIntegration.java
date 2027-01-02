package dev.incusspawn.lifecycle;

import dev.incusspawn.util.HostFile;
import dev.incusspawn.config.BuildSource;
import dev.incusspawn.config.Jjq;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tailscale.RexBridgeState;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.link;
import static dev.incusspawn.util.TerminalText.lines;
import static dev.incusspawn.util.TerminalText.literal;

/**
 * The host half of the {@code rex} tool (#2647): an instance whose template installs Rex is added to
 * the host's Rex hosts on its first start, labelled with its name and reached at {@code ssh://<name>},
 * and removed when it is destroyed. So the host's Rex lists the instance and the session the tool
 * starts in it, with no {@code rex hosts add} by hand. Only when the host has {@code rex}: on its
 * {@code PATH}, on Linux and macOS alike, or on a Mac inside the Rex app ({@link #appClis}).
 *
 * <p>The endpoint is the instance's own Host block, never its start alias: a stopped instance stays
 * stopped when Rex tries to reach it, and {@code isx start} or {@code isx shell} starts it. Unlike
 * herdr, Rex has no way to leave a host alone, so a start alias would let any Rex client start
 * every stopped instance it lists.
 *
 * <p>What isx did is recorded on the host, one file per instance name in {@code records}: the id
 * Rex gave the host isx added, or {@link #NOT_ADDED} when it decided not to (an untrusted build, a
 * host of that label the user has) or could not, or {@link #RETRY} from before an add until its
 * outcome is known, and after a first failed one, which the next start tries once more. A destroy
 * removes only the recorded id, or for {@link #RETRY} the host an add left, never one the user
 * added under the same label, and a destroy with no record runs nothing. A destroy without a
 * {@code rex} isx finds keeps the id in {@code .orphaned/}, and a later start or destroy with one
 * removes it.
 *
 * <p>When the proxy's Rex bridge serves the instance at the host's Tailscale address (#3394), the
 * first start that finds it served says the URL, whether or not the host has Rex, and the host
 * that isx adds to Rex is reached at that URL as well as at {@code ssh://<name>}. The record's
 * second line holds the endpoints Rex was given, and a start that finds them differ from what the
 * bridge now serves edits isx's own host, and only it. What the start last saw of the bridge is
 * recorded in {@code .tailscale/}, so a start that finds nothing changed runs nothing.
 */
public final class RexIntegration implements HostIntegration {

    static final String TOOL = "rex";
    /** Recorded when isx added no host for the instance, so it neither retries nor removes one. */
    static final String NOT_ADDED = "-";
    /**
     * Recorded before an add and kept after a first one that failed or never answered (a timeout,
     * isx exiting, #3458): the next start tries once more, as herdr's does.
     */
    static final String RETRY = "retry";
    /** {@code rex hosts add} writes only to the home server, which is usually this machine's own. */
    static final Duration QUICK = Duration.ofSeconds(20);
    private static final String UUID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private static final Pattern HOST_ID = Pattern.compile("host:" + UUID);
    private static final Pattern ORPHAN = Pattern.compile(UUID);
    private static final Pattern SPACES = Pattern.compile(" +");
    private static final Pattern REX_VERSION = Pattern.compile("rex \\S+");
    /** The directory under the records every rex runs in, empty but for what Rex itself writes. */
    static final String WORKING_DIRECTORY = ".cwd";
    private static final Pattern REX_API = Pattern.compile("api: revision \\d+.*");
    /** Where what each start last saw of the Tailscale bridge is recorded, one file per instance name. */
    static final String TAILSCALE = ".tailscale";
    /** The tool parameter that keeps a template's instances off the bridge. */
    static final String TAILSCALE_PARAMETER = "tailscale";
    /** The guest program each bridged connection runs, which only a build of rex.yaml from after #3393 installs. */
    static final String RELAY_PACKAGE = "socat";
    /** Recorded in place of a URL, or of the bridge, when there is none. */
    private static final String NONE = "-";
    /** Recorded in place of the bridge when Rex could not be brought in step with it: no state is ever this. */
    private static final String UNSETTLED = "retry";
    /** The CLI inside the Rex app for macOS, under the directory the app is in: what its Homebrew cask links. */
    static final String APP_CLI = "Rex.app/Contents/Helpers/Rex Server.rex/Contents/MacOS/rex";
    /**
     * The CLI of the server the Rex app installs for its user, under the user's home: the
     * {@code rex} on the {@code PATH} of the terminals the app opens (seen with the app 1.0.x).
     */
    static final String SERVER_CLI =
            "Library/Application Support/com.superlogical.rex/RexServer/Versions/Current/Rex Server.app/Contents/MacOS/rex";

    /**
     * Where a Mac may hold the Rex app's CLI, and nothing on any other host. The app's own
     * installer puts no {@code rex} on the {@code PATH}: only its terminals have one, and only a
     * Homebrew install links it. So without this an isx started from any other terminal finds no
     * Rex on a Mac that has it.
     */
    static List<Path> appClis() {
        if (!dev.incusspawn.Platform.isMacOS()) return List.of();
        var home = dev.incusspawn.Environment.home();
        // First the one the app's own terminals run, which follows the app's updates
        return List.of(home.resolve(SERVER_CLI), Path.of("/Applications").resolve(APP_CLI),
                home.resolve("Applications").resolve(APP_CLI));
    }

    /**
     * How the proxy's Rex bridge treats an instance, from its config alone: the one rule the
     * bridge's listeners and the URL isx shows both follow (#3393, #3394).
     */
    public enum Bridging {
        /** Its build did not install the built-in {@code rex} tool. */
        NOT_REX,
        /** A project-local definition or an untrusted lineage: the host integrations' own gate. */
        UNTRUSTED,
        /** Its template set the tool's {@code tailscale} parameter to false. */
        KEPT_LOCAL,
        /** Built before the tool installed {@code socat}: no listener until it is rebuilt. */
        NO_RELAY,
        /** Served whenever the bridge runs. */
        BRIDGED;

        /** How the bridge treats the instance whose {@code config} this is. */
        public static Bridging of(JqValue config) {
            var json = config.pathText(Metadata.BUILD_SOURCE, "");
            // The cheap test first: most builds never name the tool, and the bind is not free
            if (!json.contains("\"" + TOOL + "\"")) return NOT_REX;
            if (!HostIntegration.trustedConfig(config)) return UNTRUSTED;
            var source = BuildSource.fromJson(json);
            if (source == null) return NOT_REX;
            var rex = source.getTools().get(TOOL);
            if (rex == null) return NOT_REX;
            var parameters = source.getToolInstances().get(TOOL);
            // Only a false keeps it local: a build from before the parameter is bridged, as before
            if (parameters != null && "false".equals(parameters.getParameterValues().get(TAILSCALE_PARAMETER))) return KEPT_LOCAL;
            var packages = rex.getPackages();
            return packages != null && packages.contains(RELAY_PACKAGE) ? BRIDGED : NO_RELAY;
        }
    }

    /**
     * The URL the bridge serves the instance whose {@code config} this is on, from what the proxy
     * published ({@code state}), or empty when it serves none: no Incus request, no Tailscale call.
     */
    public static Optional<String> tailscaleUrl(JqValue config, Optional<RexBridgeState> state) {
        if (state.isEmpty()) return Optional.empty();
        var address = config.pathText(Metadata.STATIC_IP, "");
        if (address.isEmpty() || Bridging.of(config) != Bridging.BRIDGED) return Optional.empty();
        return state.get().url(address);
    }

    /** {@link #tailscaleUrl(JqValue, Optional)} from the state the proxy last published on this host. */
    public static Optional<String> tailscaleUrl(JqValue config) {
        if (!BuildSource.installs(config.pathText(Metadata.BUILD_SOURCE, ""), TOOL)) return Optional.empty();
        return tailscaleUrl(config, RexBridgeState.read());
    }

    /**
     * The {@code rex} an operation runs, looked up once by {@link #find} and passed to every command
     * after it: one installed on the {@code PATH} in between must not run without its own check.
     *
     * @param superlogical {@link #superlogical}'s answer for {@code program}: null when it gave none
     */
    private record Found(String program, Boolean superlogical) {
        boolean usable() {
            return Boolean.TRUE.equals(superlogical);
        }

        /** Whether it said which program it is, so asking it again costs no wait. */
        boolean answered() {
            return superlogical != null;
        }

        /** Another program of that name, never asked anything but its version. */
        boolean another() {
            return Boolean.FALSE.equals(superlogical);
        }
    }

    /** {@link #superlogical}'s answers, by program: each holds for no other. */
    private final Map<String, Boolean> verdicts = new ConcurrentHashMap<>();

    private final HostCommands host;
    private final Supplier<Path> records;
    private final BiPredicate<String, String> reachable;
    private final Supplier<Path> bridgeState;
    private final Supplier<List<Path>> appClis;
    /** Whether this host may have the Rex app, whose list of hosts no command fills. */
    private final boolean mac;

    public RexIntegration(HostCommands host, Supplier<Path> records) {
        this(host, records, HerdrIntegration.SshAlias.MANAGED::resolves, dev.incusspawn.Environment::rexBridgeStateFile,
                RexIntegration::appClis, dev.incusspawn.Platform.isMacOS());
    }

    /**
     * @param reachable whether {@code ssh <name>} reaches the instance at its static address through
     *                  isx's SSH config with its host key pinned, which Rex's {@code BatchMode} ssh needs
     */
    RexIntegration(HostCommands host, Supplier<Path> records, BiPredicate<String, String> reachable) {
        this(host, records, reachable, dev.incusspawn.Environment::rexBridgeStateFile);
    }

    /** @param bridgeState where the proxy publishes what its Rex bridge serves ({@link RexBridgeState}) */
    RexIntegration(HostCommands host, Supplier<Path> records, BiPredicate<String, String> reachable,
                   Supplier<Path> bridgeState) {
        this(host, records, reachable, bridgeState, List::of, false);
    }

    /**
     * @param appClis where the Rex app's CLI may be, asked for only when the {@code PATH} has no {@code rex} of Superlogical's
     * @param mac     whether the host is a Mac, where an add also says how to add the instance to the Rex app
     */
    RexIntegration(HostCommands host, Supplier<Path> records, BiPredicate<String, String> reachable,
                   Supplier<Path> bridgeState, Supplier<List<Path>> appClis, boolean mac) {
        this.mac = mac;
        this.appClis = appClis;
        this.host = host;
        this.records = records;
        this.reachable = reachable;
        this.bridgeState = bridgeState;
    }

    /** Whether the host has any {@code rex}, Superlogical's or not: looked up, never run. */
    private boolean installed() {
        return host.onPath(TOOL) || appClis.get().stream().anyMatch(host::executable);
    }

    /**
     * The {@code rex} to run, or null when the host has none: the one on the {@code PATH}, else the
     * first of {@link #appClis} that is there. One that is another program is passed over, since a
     * Mac may have both the Perl {@code rex} and the Rex app; it is the answer only when every one
     * is. One on the {@code PATH} whose {@code rex version} did not answer is not passed over, since
     * it may be the one the user chose; one of the app's is, for the app's next, and with none left
     * nothing is known yet.
     */
    private Found find() {
        Found other = null;
        if (host.onPath(TOOL)) {
            other = new Found(TOOL, superlogical(TOOL));
            if (!other.another()) return other;
        }
        for (var cli : appClis.get()) {
            if (!host.executable(cli)) continue;
            var found = new Found(cli.toString(), superlogical(cli.toString()));
            if (found.usable()) return found;
            // No answer from one of the app's outweighs another program: a later start asks it again
            if (other == null || other.another() && !found.another()) other = found;
        }
        return other;
    }

    /** How a message names the {@code rex} isx found. */
    private static TerminalText shownRex(Found rex) {
        return literal(rex.program().equals(TOOL) ? "the rex on the PATH" : "the rex in the Rex app");
    }

    /** The {@code rex} a person types in a command isx suggests: the app's by its path, since a bare {@code rex} is not it. */
    private static TerminalText typedRex(Found rex) {
        return rex == null || rex.program().equals(TOOL) ? literal(TOOL) : line(Container.shellQuote(rex.program()));
    }

    /** The endpoint Rex is given: the instance's Host block in isx's SSH config, which sets its user. */
    static String endpoint(String name) {
        return "ssh://" + name;
    }

    @Override
    public String tool() {
        return TOOL;
    }

    @Override
    public String shownName() {
        return "Rex";
    }

    @Override
    public boolean done(String name) {
        var first = firstLine(name);
        // Nothing more to do with Rex, and the bridge serves what the last start saw it serve
        return first != null && !RETRY.equals(first) && bridgeKey(currentState()).equals(seenBridge(name));
    }

    /** What the proxy last published of its bridge. */
    private Optional<RexBridgeState> currentState() {
        return RexBridgeState.read(bridgeState.get());
    }

    /** How a record names the bridge's state, so a start can tell it changed. */
    private static String bridgeKey(Optional<RexBridgeState> state) {
        return state.map(RexBridgeState::key).orElse(NONE);
    }

    /** The endpoints Rex is given for the instance: its Host block, then the bridge's URL when it has one. */
    static List<String> endpoints(String name, Optional<String> url) {
        var endpoints = new ArrayList<String>();
        endpoints.add(endpoint(name));
        url.ifPresent(endpoints::add);
        return List.copyOf(endpoints);
    }

    @Override
    public boolean registered(String name) {
        return recordedId(name) != null;
    }

    @Override
    public void started(IncusClient incus, InstanceName name, JqValue instance, Output out) {
        var state = currentState();
        var url = tailscaleUrl(instance.path("config"), state);
        // Recorded as not settled until Rex is in step: a start that stops before then, killed
        // while rex runs, leaves the next start to try again
        showUrl(name, url, bridgeKey(state), out);
        var wanted = endpoints(name.value(), url);
        withRex(name, instance, url, wanted, out);
        // Settled once no host isx added holds other endpoints than the bridge now serves, or when
        // the rex isx found is not Superlogical's, which isx never asks to edit anything. Not
        // while the host has no rex: a later start with it brings the host in step
        var settled = recordedId(name.value()) == null || recordedEndpoints(name.value()).equals(wanted) || onlyAnotherRex();
        recordSeen(name, url, settled ? bridgeKey(state) : UNSETTLED, out);
    }

    /** Whether the host has a {@code rex}, and none is Superlogical's. */
    private boolean onlyAnotherRex() {
        var rex = find();
        return rex != null && rex.another();
    }

    /** Add the instance to the host's Rex, or keep isx's own host there in step with {@code wanted}. */
    private void withRex(InstanceName name, JqValue instance, Optional<String> url, List<String> wanted, Output out) {
        var shown = name.shown();
        if (!installed()) return;
        var first = firstLine(name.value());
        if (first != null && !RETRY.equals(first)) {
            // Added before, or decided against: only a host isx added is kept in step
            if (HOST_ID.matcher(first).matches()) reconcile(name, first, wanted, out);
            return;
        }
        // Decided before any rex runs, so a start that adds nothing yet costs no host command
        if (!HostIntegration.trusted(instance)) {
            out.step(format("Not adding %s to Rex: its template is project-local or untrusted.", shown));
            recordQuietly(name.value(), NOT_ADDED, shown, out);
            return;
        }
        // Nothing recorded, so a later start, once the Host block is in place, adds it
        if (!reachable.test(name.value(), instance.path("config").pathText(Metadata.STATIC_IP, ""))) {
            out.step(format("Not adding %s to Rex yet: ssh %s does not reach it through isx's SSH config.", shown, shown));
            return;
        }
        var rex = find();
        if (rex == null) return;
        if (rex.superlogical() == null) {
            // rex version timed out or could not run: nothing is decided, so the next start asks again
            out.step(format("Not adding %s to Rex yet: rex version did not answer; isx tries again on its next start.", shown));
            return;
        }
        if (rex.another()) {
            // Another program of that name, such as the Perl deployment tool: never asked anything again
            out.step(format("Not adding %s to Rex: %s is not Superlogical's Rex.", shown, shownRex(rex)));
            recordQuietly(name.value(), NOT_ADDED, shown, out);
            return;
        }
        removeOrphans(rex, out);
        // One first start at a time: a branch and an orchestrator's start must not both add it
        try (var lock = HostLock.acquire(records.get().resolve(".lock"), "adding " + shown + " to Rex", waiting -> out.step(line(waiting)))) {
            var now = firstLine(name.value());
            if (now != null && !RETRY.equals(now)) return;
            var retrying = RETRY.equals(now);
            if (!retrying) {
                // Asked before RETRY is recorded: a host found on a retry is taken as isx's own
                if (earlierAddOrNull(rex, name.value()) != null) {
                    notAddedNameTaken(name.value(), shown, out);
                    return;
                }
                // Before the add, so one isx does not live to see the end of is looked for (#3458)
                record(name.value(), RETRY);
            }
            var add = new ArrayList<>(List.of("hosts", "add", "--", name.value()));
            add.addAll(wanted);
            var added = run(rex, add.toArray(String[]::new));
            if (!added.ok()) {
                if (added.output().contains("already exists")) {
                    // A first add that timed out or was cut off after Rex saved the host: isx's own, at its endpoint
                    var earlier = retrying ? earlierAddOrNull(rex, name.value()) : null;
                    if (earlier != null) {
                        // Saved with the endpoints of its own attempt: the next start brings them in step
                        record(name.value(), earlier.id(), earlier.endpoints());
                        added(name, out);
                        return;
                    }
                    notAddedNameTaken(name.value(), shown, out);
                    return;
                }
                if (!retrying) {
                    out.step(format("Could not add %s to Rex yet (%s); isx tries again on its next start.", shown, added.lastLine()));
                    return;
                }
                out.warn(format("Could not add %s to Rex: %s", shown, added.lastLine()),
                        format("Add it yourself: %s hosts add -- %s %s", typedRex(rex), shown, line(String.join(" ", wanted))));
                record(name.value(), NOT_ADDED);
                return;
            }
            // Rex added it: a list that fails now must not leave it unrecorded, or the next
            // start's add would find the label taken and take isx's own host for the user's
            var id = listedIdOrNull(rex, name.value(), wanted);
            if (id == null) {
                out.warn(format("Added %s to Rex, but could not read the id Rex gave it.", shown),
                        format("isx does not remove it when the instance is destroyed: %s hosts remove %s", typedRex(rex), shown));
                record(name.value(), NOT_ADDED);
                return;
            }
            record(name.value(), id, wanted);
            added(name, out);
        } catch (IOException | RuntimeException e) {
            IntegrationRecord.warn(out, e, format("Could not add %s to Rex", shown));
        }
    }

    /** The user's own host has the label, which isx never replaces or removes. */
    private void notAddedNameTaken(String name, TerminalText shown, Output out) throws IOException {
        out.step(format("Not adding %s to Rex: it already has a host of that name.", shown));
        record(name, NOT_ADDED);
    }

    /**
     * Say that Rex has the instance. {@code rex hosts add} fills the hosts of Rex's CLI alone: the
     * Rex app for macOS lists its own, and its Add Remote Host action takes no address, so on a
     * Mac a second line says what a person enters there (Rex 1.0.2).
     */
    private void added(InstanceName name, Output out) {
        var shown = name.shown();
        out.step(format("Added %s to Rex.", shown));
        if (mac) out.stepNote(format("To see it in the Rex app too, choose Add Remote Host there and enter %s", line(endpoint(name.value()))));
    }

    /**
     * Say the URL the bridge serves the instance on, the first time a start finds it served or
     * finds it moved, with the command that adds it to Rex on another device; and record what this
     * start saw, so {@link #done} can tell when nothing changed.
     */
    private void showUrl(InstanceName name, Optional<String> url, String bridge, Output out) {
        Path file;
        try {
            file = tailscaleRecord(name.value());
        } catch (IllegalArgumentException e) {
            return;
        }
        var seen = seenLines(file);
        // No record reads as nothing shown and no bridge, so a host without one writes nothing
        var shownBefore = seen.isEmpty() ? NONE : seen.getFirst();
        var bridgeBefore = seen.isEmpty() ? NONE : seen.size() > 1 ? seen.get(1) : "";
        var nowShown = url.orElse(NONE);
        // Nothing new, or a change still unsettled from an earlier start: the record already says so
        if (shownBefore.equals(nowShown) && (bridgeBefore.equals(bridge) || bridgeBefore.equals(UNSETTLED))) return;
        var shown = name.shown();
        if (url.isPresent() && !shownBefore.equals(nowShown)) {
            out.step(format("Your other Tailscale devices reach %s's Rex at %s", shown, link(url.get())));
            out.stepNote(format("To add it to Rex on one of them: rex hosts add -- %s %s", shown, line(url.get())));
        }
        // The bridge's key is recorded only once Rex is in step with it (recordSeen)
        try {
            IntegrationRecord.write(file, nowShown + "\n" + UNSETTLED + "\n");
        } catch (IOException e) {
            IntegrationRecord.warn(out, e, format("Could not record the Tailscale URL shown for %s", shown));
        }
    }

    /**
     * Record what this start saw: the URL, and {@code bridge}, the bridge's key once Rex is in
     * step with it or {@link #UNSETTLED}, so {@link #done} is false until a start settles it.
     * Written only when it changed, so a start with nothing new writes nothing.
     */
    private void recordSeen(InstanceName name, Optional<String> url, String bridge, Output out) {
        Path file;
        try {
            file = tailscaleRecord(name.value());
        } catch (IllegalArgumentException e) {
            return;
        }
        var seen = seenLines(file);
        var nowShown = url.orElse(NONE);
        var same = seen.isEmpty() ? nowShown.equals(NONE) && bridge.equals(NONE)
                : seen.getFirst().equals(nowShown) && seen.size() > 1 && seen.get(1).equals(bridge);
        if (same) return;
        try {
            IntegrationRecord.write(file, nowShown + "\n" + bridge + "\n");
        } catch (IOException e) {
            // The record is a shortcut: a start that cannot write it settles nothing, and the next asks again
            IntegrationRecord.warn(out, e, format("Could not record the Tailscale URL shown for %s", name));
        }
    }

    /** What the last start saw of the bridge for {@code name}: the URL it showed, or {@link #NONE}, then the bridge's state. */
    private String seenBridge(String name) {
        try {
            var seen = seenLines(tailscaleRecord(name));
            return seen.isEmpty() ? NONE : seen.size() > 1 ? seen.get(1) : "";
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    private static List<String> seenLines(Path file) {
        try {
            return HostFile.readStringIfPresent(file).map(text -> text.strip().lines().toList()).orElse(List.of());
        } catch (IOException e) {
            return List.of();
        }
    }

    private Path tailscaleRecord(String name) {
        var dir = records.get().resolve(TAILSCALE);
        var file = dir.resolve(name).normalize();
        if (!dir.equals(file.getParent()) || name.startsWith(".")) throw new IllegalArgumentException("not an instance name: " + name);
        return file;
    }

    /**
     * Give isx's own host for the instance the endpoints the bridge now serves, when they differ
     * from those Rex was given. Rex edits a host by its label, so the host listed under the
     * instance's name is edited only while it has the id isx recorded; a host the user put in its
     * place, or the user's removal of it, makes the instance recorded as not added, and isx leaves
     * Rex alone from then on.
     */
    private void reconcile(InstanceName name, String id, List<String> wanted, Output out) {
        if (recordedEndpoints(name.value()).equals(wanted)) return;
        var shown = name.shown();
        var rex = find();
        // No answer: the next start tries again. Another rex: never asked anything
        if (rex == null || !rex.usable()) return;
        try (var lock = HostLock.acquire(records.get().resolve(".lock"), "updating " + shown + " in Rex", waiting -> out.step(line(waiting)))) {
            if (!id.equals(firstLine(name.value())) || recordedEndpoints(name.value()).equals(wanted)) return;
            var hosts = listed(rex);
            var labelled = hosts.stream().filter(h -> name.value().equalsIgnoreCase(h.pathText("label", ""))).findFirst();
            if (labelled.isEmpty() || !id.equals(labelled.get().pathText("id", ""))) {
                out.step(format("Not updating %s in Rex: the host of that name there is not the one isx added.", shown));
                record(name.value(), NOT_ADDED);
                return;
            }
            var label = labelled.get().pathText("label", name.value());
            var edit = new ArrayList<String>(List.of("hosts", "edit"));
            // --endpoint replaces all of them, so the whole list goes every time
            for (var endpoint : wanted) {
                edit.add("--endpoint");
                edit.add(endpoint);
            }
            edit.add("--");
            edit.add(label);
            var edited = run(rex, edit.toArray(String[]::new));
            if (!edited.ok()) {
                out.warn(format("Could not update %s in Rex: %s", shown, edited.lastLine()),
                        format("isx tries again on its next start, or update it yourself: %s hosts edit %s -- %s", typedRex(rex),
                                line(String.join(" ", wanted.stream().map(e -> "--endpoint " + e).toList())), line(label)));
                return;
            }
            record(name.value(), id, wanted);
            out.step(format("Updated how Rex reaches %s.", shown));
        } catch (IOException | RuntimeException e) {
            IntegrationRecord.warn(out, e, format("Could not update %s in Rex", shown));
        }
    }

    /** The endpoints the record says Rex was given: its second line, else what isx gave before #3394. */
    private List<String> recordedEndpoints(String name) {
        try {
            var lines = HostFile.readStringIfPresent(record(name)).map(text -> text.strip().lines().toList()).orElse(List.of());
            if (lines.size() < 2 || lines.get(1).isBlank()) return List.of(endpoint(name));
            return List.of(SPACES.split(lines.get(1).strip()));
        } catch (IOException | IllegalArgumentException e) {
            return List.of(endpoint(name));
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
        try {
            HostFile.delete(tailscaleRecord(name.value())).under(records.get()).ifPresent();
        } catch (IOException | IllegalArgumentException e) {
            // Only what was shown: a new instance of the name shows its URL again or not at all
        }
        if (!Files.exists(record)) return Removal.NOTHING_TO_REMOVE;
        var shown = name.shown();
        var removedHost = false;
        try {
            var id = recordedId(name.value());
            var rex = find();
            var usable = rex != null && rex.usable();
            var answered = rex == null || rex.answered();
            if (id == null && usable && RETRY.equals(firstLine(name.value()))) {
                // An add whose answer isx never saw may have saved the host
                var earlier = earlierAdd(rex, name.value());
                if (earlier != null) id = earlier.id();
            }
            if (id != null && !usable) {
                // Kept so a later isx with Rex removes it, but not under the name: a new instance
                // of that name must not be taken as already added
                var orphan = orphans().resolve(id.substring("host:".length()));
                IntegrationRecord.write(orphan, name + "\n");
                HostFile.delete(record).under(records.get()).ifPresent();
                out.warn(format("Could not remove %s from Rex: %s", shown, rex != null
                                ? format("%s did not answer as Superlogical's Rex.", shownRex(rex)) : literal("Superlogical's rex is not on the PATH.")),
                        format("Remove it yourself: %s hosts remove %s", typedRex(rex), shown));
                return answered ? Removal.NOTHING_TO_REMOVE : Removal.NO_ANSWER;
            }
            if (usable) answered = removeOrphans(rex, out);
            if (id != null) {
                var label = listedLabel(rex, id);
                if (label != null) {
                    var removed = run(rex, "hosts", "remove", "--", label);
                    if (!removed.ok()) {
                        out.warn(format("Could not remove %s from Rex: %s", shown, removed.lastLine()),
                                format("Remove it yourself: %s hosts remove %s", typedRex(rex), line(label)));
                        return Removal.failed(removed);
                    }
                    removedHost = true;
                }
            }
            HostFile.delete(record).under(records.get()).ifPresent();
            if (removedHost) return Removal.REMOVED;
            return answered ? Removal.NOTHING_TO_REMOVE : Removal.NO_ANSWER;
        } catch (IOException | RuntimeException e) {
            if (removedHost) {
                // The tool no longer lists it, so asking the user to remove it there would be wrong;
                // the record left behind would keep a new instance of the name from being added
                out.warn(format("Removed %s from Rex, but could not delete isx's record of it: %s", shown, lines(e.getMessage())),
                        format("Delete it yourself, or a new instance named %s is not added to Rex: %s", shown, line(record)));
                return Removal.REMOVED;
            }
            out.warn(format("Could not remove %s from Rex: %s", shown, lines(e.getMessage())));
            return Removal.failed(e);
        }
    }

    /** Hosts isx added for instances destroyed without a {@code rex} isx finds, one file per host id. */
    private Path orphans() {
        return records.get().resolve(".orphaned");
    }

    /** Remove from Rex the hosts {@link #orphans} holds, and forget them; one still failing stays. Returns whether Rex answered. */
    private boolean removeOrphans(Found rex, Output out) {
        var dir = orphans();
        if (!Files.isDirectory(dir)) return true;
        try (var files = Files.list(dir)) {
            var orphaned = files.filter(f -> ORPHAN.matcher(f.getFileName().toString()).matches()).toList();
            if (orphaned.isEmpty()) return true;
            var hosts = listed(rex);
            for (var orphan : orphaned) {
                var label = labelOf(hosts, "host:" + orphan.getFileName());
                if (label != null) {
                    var removed = run(rex, "hosts", "remove", "--", label);
                    if (removed.exit() < 0) return false;
                    if (!removed.ok()) continue;
                }
                HostFile.delete(orphan).under(records.get()).ifPresent();
            }
            return true;
        } catch (IOException | RuntimeException e) {
            out.warn(format("Could not remove earlier instances' hosts from Rex: %s", lines(e.getMessage())));
            return e instanceof IOException;
        }
    }

    /**
     * Run the {@code rex} {@link #find} found with {@code args} in the records directory, which isx
     * owns: never in the directory isx was started in, which may be a cloned repository's.
     */
    private HostCommands.Result run(Found rex, String... args) {
        return run(rex.program(), args);
    }

    private HostCommands.Result run(String program, String... args) {
        // A dot name of its own, which no record is: a record of an instance named Rexfile is never in it
        var dir = records.get().resolve(WORKING_DIRECTORY);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            return new HostCommands.Result(-1, "could not create " + dir + ": " + e.getMessage());
        }
        var command = new java.util.ArrayList<String>();
        command.add(program);
        command.addAll(List.of(args));
        return host.run(QUICK, command, dir);
    }

    /**
     * Whether {@code program} is Superlogical's Rex: {@code rex version} prints
     * {@code rex <version>} and an {@code api: revision} line. Debian, Ubuntu and CPAN ship an
     * unrelated {@code rex}, a Perl deployment tool that loads {@code ./Rexfile} as code on every
     * command, which isx must not run as if it were Rex. Asked once per process of each
     * program, since one can appear on the {@code PATH} after the app's answered;
     * null when {@code rex version} timed out or could not run, or when the Rex app's own failed, as
     * one half replaced by an update does: at the app's path that does not mean another program.
     */
    private Boolean superlogical(String program) {
        var asked = verdicts.get(program);
        if (asked != null) return asked;
        var version = run(program, "version");
        // Killed for its time or never started: no answer, so not remembered either way
        if (version.exit() < 0 || !version.ok() && !program.equals(TOOL)) return null;
        var lines = version.output().strip().lines().toList();
        var known = version.ok() && !lines.isEmpty() && REX_VERSION.matcher(lines.getFirst()).matches()
                && lines.stream().anyMatch(line -> REX_API.matcher(line).matches());
        verdicts.put(program, known);
        return known;
    }

    /** The hosts {@code rex hosts list --json} lists, each a {@code {host, from, held}} object. */
    private List<JqValue> listed(Found rex) {
        var listed = run(rex, "hosts", "list", "--json");
        if (!listed.ok()) throw new IllegalStateException("rex hosts list: " + listed.lastLine());
        return Jjq.parseForeign(listed.output(), "rex hosts list --json").path("hosts").asList().stream()
                .map(entry -> entry.path("host")).toList();
    }

    /** The id of the host labelled {@code name} that is reached at {@code endpoints} alone, in order, or null. */
    private String listedId(Found rex, String name, List<String> endpoints) {
        return listed(rex).stream()
                .filter(h -> name.equalsIgnoreCase(h.pathText("label", "")))
                .filter(h -> h.path("endpoints").asList().stream().map(e -> e.asText("")).toList().equals(endpoints))
                .map(h -> h.pathText("id", ""))
                .filter(id -> HOST_ID.matcher(id).matches())
                .findFirst().orElse(null);
    }

    /** A host Rex lists, by its id and endpoints. */
    private record Listed(String id, List<String> endpoints) {}

    /**
     * The host an add isx saw no answer of saved, or null: labelled {@code name}, reached at
     * {@code ssh://<name>} first and otherwise at {@code https://} URLs alone, as isx adds it,
     * whatever the bridge served when that add ran.
     */
    private Listed earlierAdd(Found rex, String name) {
        return listed(rex).stream()
                .filter(h -> name.equalsIgnoreCase(h.pathText("label", "")))
                .map(h -> new Listed(h.pathText("id", ""), h.path("endpoints").asList().stream().map(e -> e.asText("")).toList()))
                .filter(h -> HOST_ID.matcher(h.id()).matches())
                .filter(h -> !h.endpoints().isEmpty() && h.endpoints().getFirst().equals(endpoint(name))
                        && h.endpoints().stream().skip(1).allMatch(e -> e.startsWith("https://")))
                .findFirst().orElse(null);
    }

    /** {@link #earlierAdd}, or null when Rex could not list its hosts. */
    private Listed earlierAddOrNull(Found rex, String name) {
        try {
            return earlierAdd(rex, name);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** {@link #listedId}, or null when Rex could not list its hosts. */
    private String listedIdOrNull(Found rex, String name, List<String> endpoints) {
        try {
            return listedId(rex, name, endpoints);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The label of the host Rex lists with {@code id}, or null when it lists none: the user may have removed it. */
    private String listedLabel(Found rex, String id) {
        return labelOf(listed(rex), id);
    }

    /** The label of the host in {@code hosts} with {@code id}, or null. */
    private static String labelOf(List<JqValue> hosts, String id) {
        return hosts.stream().filter(h -> id.equals(h.pathText("id", "")))
                .map(h -> h.pathText("label", "")).filter(label -> !label.isEmpty())
                .findFirst().orElse(null);
    }

    private String recordedId(String name) {
        var first = firstLine(name);
        return first != null && HOST_ID.matcher(first).matches() ? first : null;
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
            IntegrationRecord.warn(out, e, format("Could not record that %s is not added to Rex", shown));
        }
    }

    private void record(String name, String value) throws IOException {
        IntegrationRecord.write(record(name), value + "\n");
    }

    /** Record the id Rex gave isx's host and the endpoints it was given. */
    private void record(String name, String id, List<String> endpoints) throws IOException {
        IntegrationRecord.write(record(name), id + "\n" + String.join(" ", endpoints) + "\n");
    }
}
