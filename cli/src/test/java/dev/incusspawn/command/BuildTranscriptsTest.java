package dev.incusspawn.command;

import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.util.RecordingOutput.Event;
import dev.incusspawn.util.RecordingOutput.Kind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/**
 * What a whole build prints, recorded from a real {@link BuildCommand#buildInto} against
 * {@link FakeIncusDaemon}, whose guest runs every command and prints nothing (#1935).
 * One build starts from its parent; the other sets up a chain of two layers in one instance.
 * Each transcript is held to the rules every line of a build keeps: the lines directly under the
 * build are exactly the build's own steps, every other line sits in the section it is about, a
 * tool is named as a tool once in its section, and a verified tool's line says what it found.
 * {@code SectionOutputGateTest} keeps the code from printing a section's line any other way; this
 * catches what types cannot, such as a line printed between two sections.
 */
@ExtendWith(IsolatedHome.class)
class BuildTranscriptsTest {

    private static final String BUILD = "tpl-child-rebuilding";

    /** A user's tool that requires sshd, as orca does, so the build adds sshd for both of them. */
    private static final String RELAY_TOOL = """
            name: relay
            description: A relay that reaches its peers over SSH
            requires:
              - sshd
            run:
              - echo relay
            """;

    private final FakeIncusDaemon daemon = new FakeIncusDaemon().servesExecs()
            // The build's package installs skip their flushes, as on a base image that has the library
            .execOutput("rpm -q --quiet " + GuestFlushes.PACKAGE, "present");
    private final BuildCommand cmd = new BuildCommand();

    @BeforeEach
    void build() throws IOException {
        var tools = ToolDefLoader.userToolsDir();
        Files.createDirectories(tools);
        Files.writeString(tools.resolve("relay.yaml"), RELAY_TOOL);
        cmd.incus = spy(daemon.client());
        cmd.toolDefLoader = new ToolDefLoader();
        // The fake guest has no agent to report ready
        doReturn("").when(cmd.incus).waitForReady(anyString(), any(), any(), any());
    }

    private static ImageDef template(String name, String parent, String type, String... tools) {
        var def = new ImageDef();
        def.setName(name);
        def.setParent(parent);
        def.setType(type);
        def.setTools(java.util.Arrays.stream(tools).map(ToolDef.ToolRef::new).toList());
        return def;
    }

    private List<Event> transcript(ImageDef target, Map<String, ImageDef> defs) {
        cmd.activeBuild = new BuildCommand.ActiveBuild(BUILD, target.getName(), MachineType.CONTAINER, List::of);
        return RecordingOutput.during(() -> cmd.buildInto(target, defs, InstanceName.of(BUILD))).events();
    }

    @Test
    void aBuildFromItsParent() {
        daemon.container("tpl-parent", Map.of());
        var parent = template("tpl-parent", null, null);
        var child = template("tpl-child", "tpl-parent", null, "orca", "relay");

        var events = transcript(child, Map.of("tpl-parent", parent, "tpl-child", child));

        holdsTheRules(events);
        assertEquals(List.of(
                "STEP_START Starting from tpl-parent", "STEP_DONE",
                "STEP_START Waiting for network", "STEP_DONE",
                "STEP_START Creating the isx proxy's certificate", "STEP_DONE",
                "STEP Refreshed trust anchors.",
                "STEP_START Waiting for the Fedora mirror", "STEP_DONE",
                "GROUP Packages", "GROUP Tools", "GROUP Verifying",
                "STEP_START Cleaning up caches", "STEP_DONE",
                "STEP_START Flushing the build to disk", "STEP_DONE",
                "STEP_START Stopping the build", "STEP_DONE"), topLevel(events),
                "the build's own steps, and its sections, are all that is printed directly under it");
        assertEquals(List.of(
                "Installing the sshd tool, which the orca and relay tools require",
                "Installing the orca tool",
                "Installing the relay tool"), steps(events, "Tools"));
    }

    @Test
    void aChainSetUpInOneInstance() {
        // A container built on a VM template sets up the whole chain itself
        var base = template("tpl-base", null, "vm", "tmux");
        base.setImage("images:fedora/44");
        var child = template("tpl-child", "tpl-base", "container", "orca", "relay");

        var events = transcript(child, Map.of("tpl-base", base, "tpl-child", child));

        holdsTheRules(events);
        assertEquals(List.of(
                "STEP_START Launching images:fedora/44", "STEP_DONE",
                "STEP_START Installing trust anchors",
                "STEP_START Creating the isx proxy's certificate", "STEP_DONE", "STEP_DONE",
                "STEP_START Waiting for network", "STEP_DONE",
                "STEP_START Configuring DNS", "STEP_DONE",
                "STEP_START Waiting for the Fedora mirror", "STEP_DONE",
                "STEP_START Preparing package installs", "STEP_DONE",
                "STEP_START Updating system packages", "STEP_DONE",
                "STEP_START Finalizing DNS configuration", "STEP_DONE",
                "STEP_START Creating agentuser", "STEP_DONE",
                "STEP_START Installing base packages", "STEP_DONE",
                "GROUP Layer tpl-base", "GROUP Layer tpl-child", "GROUP Verifying all layers",
                "STEP_START Cleaning up caches", "STEP_DONE",
                "STEP_START Flushing the build to disk", "STEP_DONE",
                "STEP_START Stopping the build", "STEP_DONE"), topLevel(events),
                "every line about a layer sits in that layer's group");
        assertEquals(List.of("Packages", "Tools"), groupsIn(events, "Layer tpl-base"));
        assertEquals(List.of("Packages", "Tools"), groupsIn(events, "Layer tpl-child"));
        assertEquals(List.of(
                "Installing the sshd tool, which the orca and relay tools require",
                "Installing the orca tool",
                "Installing the relay tool"), steps(eventsIn(events, "Layer tpl-child"), "Tools"));
        assertEquals(List.of("tmux", "sshd", "orca"), steps(events, "Verifying all layers"),
                "the one Verifying group covers every layer's tools that declare a check");
    }

    /** The removal before the upgrade comes too early for a package that a parent's layer installs. */
    @Test
    void aChildSettingUpTheWholeChainRemovesAPackageItsParentInstalled() {
        var base = template("tpl-base", null, "vm");
        base.setImage("images:fedora/44");
        base.setPackages(List.of("nano"));
        var child = template("tpl-child", "tpl-base", "container");
        child.setRemovePackages(List.of("nano"));

        transcript(child, Map.of("tpl-base", base, "tpl-child", child));

        var commands = daemon.execs().stream().map(e -> String.join(" ", e.command())).toList();
        var installed = lastIndex(commands, "dnf.* install .*\\bnano\\b.*");
        var removed = lastIndex(commands, "dnf remove .*\\bnano\\b.*");
        assertTrue(installed >= 0, () -> "the parent's layer installs nano: " + commands);
        assertTrue(removed > installed, () -> "nano is removed after it was installed: " + commands);
    }

    /** Masking a unit does not stop it, and fails, unseen, once a tool has written the unit's file. */
    @Test
    void aStockBaseImageHasItsUnitsMaskedBeforeItsPackagesAreInstalled() {
        var base = template("tpl-base", null, null);
        base.setImage("images:fedora/44");
        base.setPackages(List.of("nano"));
        base.setMaskServices(List.of("tmp.mount"));

        transcript(base, Map.of("tpl-base", base));

        var commands = daemon.execs().stream().map(e -> String.join(" ", e.command())).toList();
        var installed = lastIndex(commands, "dnf.* install .*\\bnano\\b.*");
        assertTrue(installed >= 0, () -> "the layer installs nano: " + commands);
        assertTrue(lastIndex(commands.subList(0, installed), "systemctl mask -- 'tmp\\.mount'") >= 0,
                () -> "tmp.mount is masked before nano is installed: " + commands);
    }

    private static int lastIndex(List<String> commands, String regex) {
        // regex at run time: each call looks for another command
        var pattern = Pattern.compile(regex, Pattern.DOTALL);
        for (int i = commands.size() - 1; i >= 0; i--) {
            if (pattern.matcher(commands.get(i)).find()) return i;
        }
        return -1;
    }

    // --- the rules every transcript keeps ---

    /** A Tools line: the tool as a tool, and why it is there when the template does not list it. */
    private static final Pattern TOOL_LINE = Pattern.compile(
            "(?:Installing the (\\S+) tool(?:, which the .+ tools? requires?)?"
                    + "|Configuring the (\\S+) tool \\(installed by \\S+\\)(?:, which the .+ tools? requires?)?)");

    private static void holdsTheRules(List<Event> events) {
        var depth = 0;
        var live = 0;
        for (var event : events) {
            switch (event.kind()) {
                case GROUP -> {
                    assertEquals(0, live, "a group opens while no step is live: " + events);
                    depth++;
                }
                case GROUP_END -> {
                    assertEquals(0, live, "a group closes with its steps done: " + events);
                    depth--;
                }
                case STEP_START -> live++;
                case STEP_DONE, STEP_BREAK -> live--;
                case NOTE -> assertTrue(depth > 0, "a note sits in the section it is about: " + event);
                case WARN, ERROR, STEP_WARN, STEP_FAIL, WARN_BANNER -> throw new AssertionError("the build warned: " + event);
                default -> { }
            }
            assertTrue(depth >= 0 && live >= 0, "groups and steps end as often as they start: " + events);
        }
        assertEquals(0, depth, "every group is closed: " + events);
        assertEquals(0, live, "every step is done: " + events);

        for (var tools : groupsNamed(events, "Tools")) {
            var heading = List.of(tools.getFirst().details().getFirst().split(", "));
            var named = new ArrayList<String>();
            for (var line : direct(tools)) {
                // A setup reports its progress on its step, and nothing else
                if (line.kind() == Kind.STEP_PROGRESS) continue;
                assertTrue(line.kind() == Kind.STEP_START || line.kind() == Kind.STEP_DONE,
                        "the Tools group holds one step per tool and nothing else: " + line);
                if (line.kind() != Kind.STEP_START) continue;
                var m = TOOL_LINE.matcher(line.msg());
                assertTrue(m.matches(), "a Tools line names its tool as a tool: " + line.msg());
                named.add(m.group(1) != null ? m.group(1) : m.group(2));
            }
            assertEquals(heading, named, "every tool the heading lists gets one line, in the heading's order");
        }

        for (var verifying : groupsNamed(events, "Verifying")) {
            var lines = direct(verifying);
            for (int i = 0; i < lines.size(); i++) {
                var line = lines.get(i);
                if (line.kind() == Kind.STEP_PROGRESS) continue;
                if (line.kind() == Kind.STEP_START) {
                    assertTrue(line.msg().matches("\\S+"), "a Verifying line is the tool's name: " + line.msg());
                } else {
                    assertEquals(Kind.STEP_DONE, line.kind(), "the Verifying group holds one check per tool: " + line);
                    assertTrue(line.msg() != null && !line.msg().isBlank(),
                            "a check says what it found, a version or that the tool works: " + lines);
                }
            }
        }
    }

    // --- reading a transcript ---

    /** The events directly under the build, a group shown by its title and detail. */
    private static List<String> topLevel(List<Event> events) {
        var shown = new ArrayList<String>();
        var depth = 0;
        for (var event : events) {
            if (event.kind() == Kind.GROUP_END) {
                depth--;
                continue;
            }
            if (depth == 0 && event.kind() != Kind.STEP_PROGRESS) shown.add(describe(event));
            if (event.kind() == Kind.GROUP) depth++;
        }
        return shown;
    }

    private static String describe(Event event) {
        if (event.kind() == Kind.GROUP) {
            var title = "GROUP " + event.msg();
            return event.msg().equals("Layer") ? title + " " + event.details().getFirst() : title;
        }
        return event.msg() == null ? event.kind().name() : event.kind() + " " + event.msg();
    }

    /** Each group titled {@code title} ({@code "Verifying"} matches every Verifying title), from its GROUP to its GROUP_END. */
    private static List<List<Event>> groupsNamed(List<Event> events, String title) {
        var found = new ArrayList<List<Event>>();
        for (int i = 0; i < events.size(); i++) {
            var event = events.get(i);
            if (event.kind() == Kind.GROUP && (describe(event).equals("GROUP " + title) || event.msg().startsWith(title + " ")
                    || event.msg().equals(title))) {
                found.add(events.subList(i, closing(events, i) + 1));
            }
        }
        return found;
    }

    private static int closing(List<Event> events, int open) {
        var depth = 0;
        for (int i = open; i < events.size(); i++) {
            if (events.get(i).kind() == Kind.GROUP) depth++;
            if (events.get(i).kind() == Kind.GROUP_END && --depth == 0) return i;
        }
        throw new AssertionError("group never closed: " + events.get(open));
    }

    /** The events of a group itself, not of the groups nested in it. */
    private static List<Event> direct(List<Event> group) {
        var lines = new ArrayList<Event>();
        var depth = 0;
        for (var event : group.subList(1, group.size() - 1)) {
            if (event.kind() == Kind.GROUP) depth++;
            else if (event.kind() == Kind.GROUP_END) depth--;
            else if (depth == 0) lines.add(event);
        }
        return lines;
    }

    /** The events inside the one group {@code describe} shows as {@code "GROUP " + title}. */
    private static List<Event> eventsIn(List<Event> events, String title) {
        var map = new HashMap<String, List<Event>>();
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i).kind() == Kind.GROUP) map.putIfAbsent(describe(events.get(i)), events.subList(i, closing(events, i) + 1));
        }
        var group = map.get("GROUP " + title);
        assertTrue(group != null, "no group " + title + ": " + events);
        return group;
    }

    /** The titles of the groups directly inside {@code title}'s group. */
    private static List<String> groupsIn(List<Event> events, String title) {
        var group = eventsIn(events, title);
        var titles = new ArrayList<String>();
        var depth = 0;
        for (var event : group.subList(1, group.size() - 1)) {
            if (event.kind() == Kind.GROUP && depth++ == 0) titles.add(event.msg());
            else if (event.kind() == Kind.GROUP_END) depth--;
        }
        return titles;
    }

    /** The live steps started directly in the first group titled {@code title}. */
    private static List<String> steps(List<Event> events, String title) {
        var groups = groupsNamed(events, title);
        assertTrue(!groups.isEmpty(), "no group " + title + ": " + events);
        return direct(groups.getFirst()).stream().filter(e -> e.kind() == Kind.STEP_START).map(Event::msg).toList();
    }
}
