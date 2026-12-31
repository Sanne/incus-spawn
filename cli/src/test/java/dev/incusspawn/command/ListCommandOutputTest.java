package dev.incusspawn.command;

import io.hyperfoil.tools.jjq.value.JqObject;
import dev.incusspawn.tui.InstanceDetailView;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/**
 * {@code isx list} from the CLI (#1036): what each format prints, which instances it lists, and
 * what it costs. {@code plain} and {@code json} are a contract with scripts, so these are golden
 * outputs: a field may be added, never renamed, removed or reordered.
 */
@org.junit.jupiter.api.extension.ExtendWith(IsolatedHome.class)
class ListCommandOutputTest {

    private static final ZoneOffset ZONE = ZoneOffset.ofHours(2);

    /**
     * A template, two instances branched from it, a branch whose name only looks like a template,
     * and an Incus instance isx did not create.
     */
    private final FakeIncusDaemon daemon = new FakeIncusDaemon()
            .container("tpl-java", Map.of(
                    Metadata.TYPE, Metadata.TYPE_BASE,
                    Metadata.CREATED, "2026-10-01T09:00:00"))
            .instance("dev-1", "container", "Running", Map.of(
                    Metadata.TYPE, Metadata.TYPE_CLONE,
                    Metadata.PARENT, "tpl-java",
                    Metadata.STATIC_IP, "10.166.11.20",
                    Metadata.CREATED, "2026-10-05T10:15:30",
                    BaseImageAge.TAG, "fedora-44-20261001"))
            .instance("dev-2", "virtual-machine", "Stopped", Map.of(
                    Metadata.TYPE, Metadata.TYPE_CLONE,
                    Metadata.PARENT, "tpl-java",
                    Metadata.CREATED, "2026-09-01"))
            .container("tpl-scratch", Map.of(
                    Metadata.TYPE, Metadata.TYPE_CLONE,
                    Metadata.PARENT, "dev-1",
                    Metadata.CREATED, "2026-10-05T11:00:00"))
            .container("not-ours", Map.of());

    private String list(ListCommand cmd) {
        return list(cmd, daemon);
    }

    private static String list(ListCommand cmd, FakeIncusDaemon incus) {
        var bytes = new ByteArrayOutputStream();
        try (var out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            cmd.printListing(incus.client(), out, ZONE);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private static ListCommand cmd(String format) {
        var cmd = new ListCommand();
        cmd.dataDiskResetOn = () -> null;
        cmd.format = format;
        return cmd;
    }

    private static ListCommand quiet() {
        var cmd = new ListCommand();
        cmd.dataDiskResetOn = () -> null;
        cmd.quiet = true;
        return cmd;
    }

    @Test
    void plainIsOneTabSeparatedRecordPerInstance() {
        assertEquals("""
                dev-1\trunning\t10.166.11.20\ttpl-java\tcontainer\t2026-10-05T10:15:30+02:00\t-\t-\tfedora-44-20261001\t-\t-\tfalse\t-\t-\t-\t-\t-
                dev-2\tstopped\t-\ttpl-java\tvirtual-machine\t2026-09-01\t-\t-\t-\t-\t-\tfalse\t-\t-\t-\t-\t-
                tpl-scratch\tstopped\t-\tdev-1\tcontainer\t2026-10-05T11:00:00+02:00\t-\t-\t-\t-\t-\tfalse\t-\t-\t-\t-\t-
                """, list(cmd("plain")));
    }

    @Test
    void thePlainFlagIsPlainFormat() {
        var cmd = new ListCommand();
        cmd.plain = true;
        assertEquals(list(cmd("plain")), list(cmd));
    }

    @Test
    void jsonIsAnArrayOfObjectsWithStableFields() throws Exception {
        var listing = io.hyperfoil.tools.jjq.value.JqValues.parse(list(cmd("json")));
        assertEquals(3, listing.arrayValue().size());
        var first = (io.hyperfoil.tools.jjq.value.JqObject) listing.arrayValue().get(0);
        assertEquals(List.of("name", "status", "ipv4", "parent", "runtime", "created", "mcp_state", "mcp_purpose",
                        "base_image", "owner", "owner_id", "mcp_client", "purpose", "workshop_session", "rex_tailscale_url",
                        "mcp_holder", "mcp_holder_client"),
                List.copyOf(first.keys()));
        assertEquals(Arrays.asList("dev-1", "running", "10.166.11.20", "tpl-java", "container",
                "2026-10-05T10:15:30+02:00", null, null, "fedora-44-20261001", null, null, "false", null, null, null, null, null),
                new ArrayList<>(first.keys().stream().map(key -> {
                    var v = first.get(key);
                    return v == null || v.isNull() ? null : v.asText();
                }).toList()));
        var second = (io.hyperfoil.tools.jjq.value.JqObject) listing.arrayValue().get(1);
        assertTrue(second.has("ipv4"));
        var ipv4 = second.get("ipv4");
        assertTrue(ipv4 == null || ipv4.isNull(), "an absent value is null, never \"-\"");
    }

    @Test
    void quietPrintsNamesOnly() {
        assertEquals("dev-1\ndev-2\ntpl-scratch\n", list(quiet()));
    }

    @Test
    void templatesAreExcludedByTypeNeverByName() {
        var names = list(quiet()).lines().toList();
        assertFalse(names.contains("tpl-java"), "a template is not an instance");
        assertTrue(names.contains("tpl-scratch"), "a branch named tpl-* is still an instance");
        assertFalse(names.contains("not-ours"), "an instance isx did not create is not listed");
    }

    @Test
    void statusFiltersByState() {
        var cmd = quiet();
        cmd.status = "running";
        assertEquals("dev-1\n", list(cmd));
        cmd.status = "Stopped";
        assertEquals("dev-2\ntpl-scratch\n", list(cmd));
    }

    @Test
    void theRunningFilterKeepsAReadyInstance() {
        var clone = Map.of(Metadata.TYPE, Metadata.TYPE_CLONE);
        var daemon = new FakeIncusDaemon()
                .instance("ready", "container", "Ready", clone)
                .instance("paused", "container", "Frozen", clone)
                .instance("off", "container", "Stopped", clone);
        var cmd = quiet();
        cmd.status = "running";
        assertEquals("ready\n", list(cmd, daemon));
    }

    @Test
    void anUnknownStatusOrFormatIsAnError() {
        var badStatus = new ListCommand();
        badStatus.status = "frozen";
        assertThrows(IllegalArgumentException.class, () -> list(badStatus));
        assertThrows(IllegalArgumentException.class, () -> list(cmd("yaml")));
    }

    @Test
    void quietAndPlainOrJsonDoNotCombine() {
        var cmd = cmd("json");
        cmd.quiet = true;
        assertThrows(IllegalArgumentException.class, () -> list(cmd));
        var both = cmd("json");
        both.plain = true;
        assertThrows(IllegalArgumentException.class, () -> list(both));
    }

    @Test
    void noInstancesIsEmptyOutputInPlainAndAnEmptyArrayInJson() {
        var empty = new FakeIncusDaemon();
        assertEquals("", list(cmd("plain"), empty));
        assertEquals("[ ]\n", list(cmd("json"), empty));
        assertEquals("", list(quiet(), empty));
    }

    @Test
    void anEmptyTableAfterAVmResetSaysTheDiskWasReset() {
        // #1393: after 'isx vm reset' the first-run hint alone reads as if nothing had been there.
        var cmd = cmd(null);
        cmd.dataDiskResetOn = () -> java.time.LocalDate.of(2026, 10, 12);
        var output = list(cmd, new FakeIncusDaemon());
        assertTrue(output.startsWith("The VM's data disk was reset on 2026-10-12; it holds no instances or templates.\n"),
                output);
        assertTrue(output.contains("isx build --all"), output);

        assertTrue(list(cmd(null), new FakeIncusDaemon()).startsWith("No isx instances or templates found."));
    }

    @Test
    void listingStartsAStoppedVmButCompletionDoesNot() throws Exception {
        // #1393: 'isx list' on a stopped macOS VM boots it rather than failing to list; --quiet
        // answers shell completion on every TAB, which must never boot a VM.
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        var cmd = cmd(null);
        cmd.incusHost = () -> { asked.incrementAndGet(); return false; };
        assertEquals(1, cmd.doExecute().getResultValue(), "a VM that does not start is a failure");
        assertEquals(1, asked.get());

        var quiet = quiet();
        quiet.incusHost = () -> { throw new AssertionError("--quiet must not start the VM"); };
        assertTrue(quiet.incusHostReady());

        var badStatus = cmd(null);
        badStatus.status = "bogus";
        badStatus.incusHost = () -> { throw new AssertionError("a bad option must not start the VM"); };
        assertThrows(IllegalArgumentException.class, badStatus::doExecute);
    }

    @Test
    void aListingThatCannotBeReadIsAnErrorNeverAnEmptyList() {
        // [] with exit 0 would tell a script there are no instances. The CLI reports an
        // IncusException as "Error: ..." on stderr with exit 1, and the TUI shows it.
        for (var listing : new String[] {"<html>bad gateway</html>", "{\"instances\": []}", ""}) {
            var e = assertThrows(IncusException.class,
                    () -> InstanceListing.collectEntries(listing), listing);
            assertTrue(e.getMessage().startsWith("Cannot read the instance listing"), e.getMessage());
        }
        assertEquals(List.of(), InstanceListing.collectEntries("[]"), "an empty array is no instances");
    }

    @Test
    void aListingAnswerWithoutAnArrayFailsEveryFormat() {
        var broken = new FakeIncusDaemon().listingAnswers(JqObject.of("oops", 1L));
        for (var cmd : List.of(cmd(null), cmd("plain"), cmd("json"), quiet())) {
            var e = assertThrows(IncusException.class, () -> list(cmd, broken));
            assertTrue(e.getMessage().startsWith("Cannot read the instance listing"), e.getMessage());
        }
    }

    @Test
    void aCreatedStampThatCannotBeReadIsNull() throws Exception {
        var daemon = new FakeIncusDaemon().container("odd", Map.of(
                Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.CREATED, "sometime"));
        assertEquals("odd\tstopped\t-\t-\tcontainer\t-\t-\t-\t-\t-\t-\tfalse\t-\t-\t-\t-\t-\n", list(cmd("plain"), daemon));
        var created = io.hyperfoil.tools.jjq.value.JqValues.parse(list(cmd("json"), daemon));
        var createdAt = ((io.hyperfoil.tools.jjq.value.JqObject) created.arrayValue().get(0)).get("created");
        assertTrue(createdAt == null || createdAt.isNull());
    }

    /** #3894: a branch cut off before it was configured has no stamp of its own; a template's is its build time. */
    @Test
    void aBranchWithoutACreatedStampShowsWhenIncusMadeIt() {
        var made = java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC).minusHours(3).minusSeconds(5);
        var daemon = new FakeIncusDaemon()
                .container("cut-off", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.PARENT, "tpl-java"))
                .container("tpl-java", Map.of(Metadata.TYPE, Metadata.TYPE_BASE))
                .createdAt("cut-off", made.toString()).createdAt("tpl-java", made.toString());

        var table = list(cmd("table"), daemon);
        assertTrue(table.contains("3h ago"), table);
        // The command reads a stamp in the zone it is given, which here is not the one stamps are written in
        var shown = made.atZoneSameInstant(java.time.ZoneId.systemDefault()).toLocalDateTime()
                .truncatedTo(java.time.temporal.ChronoUnit.SECONDS).atZone(ZONE)
                .format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        var json = list(cmd("json"), daemon);
        assertTrue(json.contains(shown), json);
        var template = InstanceListing.collectEntries(daemon.client().listJsonConfig()).stream()
                .filter(e -> e.name().equals("tpl-java")).findFirst().orElseThrow();
        assertEquals("", template.created());
    }

    @Test
    void tableKeepsTheHumanListing() {
        var table = list(cmd(null));
        assertTrue(table.contains("NAME"), table);
        assertTrue(table.contains("dev-1"), table);
        assertTrue(table.lines().noneMatch(l -> l.strip().startsWith("tpl-java ")), "no row for the template:\n" + table);
    }

    /**
     * Instances an {@code isx mcp} session made (#1053), held by a coordinator instance's session
     * so that liveness is decided from the listing alone: one held (its coordinator exists with
     * the grant), one whose coordinator is gone, one its holder released, and one kept.
     */
    private static FakeIncusDaemon mcpDaemon() {
        var grant = "0123456789abcdef0123456789abcdef";
        var held = "instance:coord:" + grant;
        var gone = "instance:old-coord:" + grant;
        return new FakeIncusDaemon()
                .container("coord", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.PARENT, "tpl-java",
                        Metadata.MCP_CALLER, grant))
                .container("worker", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.PARENT, "tpl-java",
                        Metadata.MCP_OWNER, "alice", Metadata.MCP_SESSION, held,
                        Metadata.MCP_PURPOSE, "#870 implement"))
                .container("stray", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.PARENT, "tpl-java",
                        Metadata.MCP_OWNER, "alice", Metadata.MCP_SESSION, gone))
                .container("released", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.PARENT, "tpl-java",
                        Metadata.MCP_OWNER, "alice", Metadata.MCP_SESSION, held,
                        Metadata.MCP_ORPHANED, "2026-10-05T08:00:00Z " + held, Metadata.MCP_PURPOSE, "review\t#12"))
                .container("mine-now", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.PARENT, "tpl-java",
                        Metadata.MCP_OWNER, "alice", Metadata.MCP_SESSION, held,
                        Metadata.MCP_KEPT, "2026-10-05T09:00:00Z", Metadata.MCP_PURPOSE, "spike"));
    }

    @Test
    void plainAndJsonSayWhichInstancesAnMcpSessionMadeAndWhatFor() throws Exception {
        var mcp = mcpDaemon();
        // Fields at the end only: what a script reads by position stays where it was.
        assertEquals("""
                coord\tstopped\t-\ttpl-java\tcontainer\t-\t-\t-\t-\t-\t-\ttrue\t-\t-\t-\t-\t-
                worker\tstopped\t-\ttpl-java\tcontainer\t-\theld\t#870 implement\t-\t-\t-\tfalse\t-\t-\t-\tisx instance coord\t-
                stray\tstopped\t-\ttpl-java\tcontainer\t-\torphaned\t-\t-\t-\t-\tfalse\t-\t-\t-\tisx instance old-coord\t-
                released\tstopped\t-\ttpl-java\tcontainer\t-\torphaned\treview #12\t-\t-\t-\tfalse\t-\t-\t-\tisx instance coord\t-
                mine-now\tstopped\t-\ttpl-java\tcontainer\t-\tkept\tspike\t-\t-\t-\tfalse\t-\t-\t-\tisx instance coord\t-
                """, list(cmd("plain"), mcp));
        var stated = io.hyperfoil.tools.jjq.value.JqValues.parse(list(cmd("json"), mcp));
        var first = (io.hyperfoil.tools.jjq.value.JqObject) stated.arrayValue().get(0);
        var statedState = first.get("mcp_state");
        assertTrue(statedState == null || statedState.isNull(), "an instance no isx mcp session made");
        var second = (io.hyperfoil.tools.jjq.value.JqObject) stated.arrayValue().get(1);
        assertEquals("held", second.pathText("mcp_state", ""));
        assertEquals("#870 implement", second.pathText("mcp_purpose", ""));
        var third = (io.hyperfoil.tools.jjq.value.JqObject) stated.arrayValue().get(2);
        assertTrue(third.has("mcp_purpose"));
        var purpose3 = third.get("mcp_purpose");
        assertTrue(purpose3 == null || purpose3.isNull(), "no purpose given is null, never \"-\"");
        var fourth = (io.hyperfoil.tools.jjq.value.JqObject) stated.arrayValue().get(3);
        var fifth = (io.hyperfoil.tools.jjq.value.JqObject) stated.arrayValue().get(4);
        assertEquals("orphaned", fourth.pathText("mcp_state", ""));
        assertEquals("review\t#12", fourth.pathText("mcp_purpose", ""), "json keeps the value as stamped");
        assertEquals("kept", fifth.pathText("mcp_state", ""));
    }

    @Test
    void theTableShowsAnOwnerColumnOnlyWhenAnInstanceHasOne() {
        var table = list(cmd(null), mcpDaemon());
        var header = table.lines().filter(l -> l.contains("NAME")).findFirst().orElseThrow();
        assertTrue(header.contains("OWNER") && header.strip().endsWith("PURPOSE"), table);
        assertRow(table, "worker", "coord (held)", "#870 implement");
        assertRow(table, "stray", "nobody (was old-coord)", "-");
        assertRow(table, "released", "nobody (was coord)", "review #12");
        assertRow(table, "mine-now", "you (kept by coord)", "spike");
        assertFalse(list(cmd(null)).contains("OWNER"), "nobody with an owned instance sees no column for it");
    }

    private static void assertRow(String table, String name, String owner, String purpose) {
        var row = table.lines().filter(l -> l.strip().startsWith(name + " ")).findFirst().orElseThrow(() -> new AssertionError(table));
        assertTrue(row.strip().endsWith(purpose) && row.substring(0, row.lastIndexOf(purpose)).strip().endsWith("  " + owner), table);
    }

    /**
     * A session on this computer (#3895): an agent of the same name may run in an instance, so the
     * cell says where this one runs, and whose pid it shows.
     */
    @Test
    void aSessionOnThisComputerIsNamedByItsClientAndWhereItRuns() {
        var alive = dev.incusspawn.mcp.McpSessions.current();
        var pid = ProcessHandle.current().pid();
        var daemon = new FakeIncusDaemon()
                .container("held", session(alive, Metadata.MCP_CLIENT, "claude-code", Metadata.MCP_PURPOSE, "#3 fix"))
                .container("bare", session(alive))
                .container("left", session("1-1", Metadata.MCP_CLIENT, "claude-code"))
                .container("kept", session("1-1", Metadata.MCP_CLIENT, "codex", Metadata.MCP_KEPT, "2026-10-05T09:00:00Z"))
                .container("garbled", session("not-a-session", Metadata.MCP_CLIENT, "claude-code"))
                .container("long", session(alive, Metadata.MCP_CLIENT, "\u001b" + "x".repeat(100)))
                .container("both", session("1-1", Metadata.MCP_PURPOSE, "the agent's", Metadata.PURPOSE, "a person's"));
        var table = dev.incusspawn.Platform.wordedAs(false, () -> list(cmd(null), daemon));
        assertRow(table, "held", "claude-code on this computer, isx mcp pid " + pid + " (held)", "#3 fix");
        assertRow(table, "bare", "isx mcp pid " + pid + " on this computer (held)", "-");
        assertRow(table, "left", "nobody (was claude-code on this computer)", "-");
        assertRow(table, "kept", "you (kept by codex on this computer)", "-");
        assertRow(table, "garbled", "unknown (held)", "-");
        assertRow(table, "long", "x".repeat(28) + "… on this computer, isx mcp pid " + pid + " (held)", "-");
        assertRow(table, "both", "nobody (was isx mcp on this computer)", "a person's");
        assertTrue(dev.incusspawn.Platform.wordedAs(true, () -> list(cmd(null), daemon)).contains("claude-code on this Mac, isx mcp"));

        var listing = io.hyperfoil.tools.jjq.value.JqValues.parse(list(cmd("json"), daemon)).arrayValue();
        var held = (JqObject) listing.get(0);
        assertEquals("isx mcp pid " + pid, held.pathText("mcp_holder", ""));
        assertEquals("claude-code", held.pathText("mcp_holder_client", ""));
        assertTrue(((JqObject) listing.get(4)).get("mcp_holder").isNull(), "an unreadable stamp names nobody");
    }

    private static Map<String, String> session(String session, String... extra) {
        var config = new java.util.HashMap<>(Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.PARENT, "tpl-java",
                Metadata.MCP_OWNER, "alice", Metadata.MCP_SESSION, session));
        for (int i = 0; i < extra.length; i += 2) config.put(extra[i], extra[i + 1]);
        return config;
    }

    /** The grant names the coordinator's session to isx; whoever reads a listing has no use for it. */
    @Test
    void noFormatPrintsACoordinatorsGrant() {
        for (var format : new String[] {null, "plain", "json"}) {
            var listed = list(cmd(format), mcpDaemon());
            assertTrue(listed.contains("coord"), listed);
            assertFalse(listed.contains("0123456789abcdef"), listed);
        }
    }

    /** An isx workshop instance (#3337): "workshop" in the OWNER column, and its session in the formats. */
    @Test
    void aWorkshopInstanceIsShownInTheOwnerColumnAndItsSessionInTheFormats() throws Exception {
        var session = Metadata.newWorkshopSession();
        var daemon = new FakeIncusDaemon()
                .container("workshop-1", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.PARENT, "tpl-agent",
                        Metadata.WORKSHOP_SESSION, session))
                .container("forged", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.PARENT, "tpl-agent",
                        Metadata.WORKSHOP_SESSION, "not-a-session"));
        var table = list(cmd(null), daemon);
        assertTrue(table.lines().anyMatch(l -> l.contains("workshop-1") && l.strip().endsWith("workshop")), table);
        assertTrue(table.lines().anyMatch(l -> l.contains("forged") && l.strip().endsWith("-")),
                "a stamp the proxy would not admit is no workshop: " + table);
        var parsed = io.hyperfoil.tools.jjq.value.JqValues.parse(list(cmd("json"), daemon));
        var first = (io.hyperfoil.tools.jjq.value.JqObject) parsed.arrayValue().get(0);
        assertEquals(session, first.pathText("workshop_session", ""));
        var second = (io.hyperfoil.tools.jjq.value.JqObject) parsed.arrayValue().get(1);
        assertTrue(second.get("workshop_session") == null || second.get("workshop_session").isNull(), second.toString());
    }

    /** An instance an external tool made (#1720): its name in the column, and both stamps in the formats. */
    @Test
    void anExternalOwnerIsShownInTheColumnAndTheFormats() throws Exception {
        var daemon = new FakeIncusDaemon()
                .container("ws", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.PARENT, "tpl-orca",
                        Metadata.OWNER, "orca", Metadata.OWNER_ID, "rt-1"))
                .container("mine", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.PARENT, "tpl-orca"));
        assertEquals("""
                ws\tstopped\t-\ttpl-orca\tcontainer\t-\t-\t-\t-\torca\trt-1\tfalse\t-\t-\t-\t-\t-
                mine\tstopped\t-\ttpl-orca\tcontainer\t-\t-\t-\t-\t-\t-\tfalse\t-\t-\t-\t-\t-
                """, list(cmd("plain"), daemon));
        var table = list(cmd(null), daemon);
        assertTrue(table.lines().anyMatch(l -> l.contains("ws") && l.endsWith("orca")), table);
        assertTrue(table.lines().anyMatch(l -> l.contains("mine") && l.strip().endsWith("-")), table);
        var parsed = io.hyperfoil.tools.jjq.value.JqValues.parse(list(cmd("json"), daemon));
        var first = (io.hyperfoil.tools.jjq.value.JqObject) parsed.arrayValue().get(0);
        assertEquals("orca", first.pathText("owner", ""));
        assertEquals("rt-1", first.pathText("owner_id", ""));
        var entry = InstanceListing.collectEntries(daemon.client().listJson()).getFirst();
        assertEquals(List.of("Owner:|orca (rt-1)",
                        "null|that tool made it; 'drivers:' in config.yaml says whether it may destroy it",
                        "null|a branch of it is yours, not the tool's"),
                rows(InstanceDetailView.ownerDetailRows(entry.owner(), entry.ownerId())));
    }

    @Test
    void theDetailPaneSaysWhatACoordinatorMayControl() {
        // #1812: what isx mcp would let it control, and what its definition lists in vain
        var def = new dev.incusspawn.config.ImageDef();
        def.setName("tpl-java");
        var mcpClient = new dev.incusspawn.config.ImageDef.Coordinator();
        mcpClient.setControlOver(List.of("tpl-a", "tpl-b"));
        def.setCoordinator(mcpClient);
        var scope = dev.incusspawn.config.McpScope.coordinator("tpl-java", null, Map.of("tpl-java", def), List.of("tpl-a"));
        assertEquals(List.of("MCP control:|tpl-a; tpl-b not approved in mcp.yaml"),
                rows(InstanceDetailView.mcpControlRows(true, scope)));
        assertEquals(List.of(), InstanceDetailView.mcpControlRows(false, null));
    }

    @Test
    void theTableShowsAHandSetParentWithoutItsEscapeSequence() {
        // #1118: parent is a stamp too, and the table's PARENT column printed it raw.
        var daemon = new FakeIncusDaemon().container("w", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE,
                Metadata.PARENT, "tpl\u001b[2J\u009b2J"));
        var table = list(cmd(null), daemon);
        assertFalse(table.contains("\u001b") || table.contains("\u009b"), table);
        assertTrue(table.contains("tpl [2J 2J"), table);
    }

    @Test
    void noFormatPassesAnEscapeSequenceInAStampToTheTerminal() throws Exception {
        // #1118: 7-bit (ESC [) and 8-bit (U+009B) CSI alike, in plain, the table and the details.
        var purpose = "\u001b[2J\u009b2Jhi";
        var daemon = new FakeIncusDaemon().container("w", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE,
                Metadata.MCP_OWNER, "alice", Metadata.MCP_SESSION, "garbled", Metadata.MCP_PURPOSE, purpose));
        assertEquals("w\tstopped\t-\t-\tcontainer\t-\theld\t [2J 2Jhi\t-\t-\t-\tfalse\t-\t-\t-\t-\t-\n", list(cmd("plain"), daemon));
        var table = list(cmd(null), daemon);
        assertFalse(table.contains("\u009b"), table);
        assertTrue(table.contains("unknown (held)") && table.contains(" [2J 2Jhi"), table);
        var entry = InstanceListing.collectEntries(daemon.client().listJson()).getFirst();
        assertEquals("  Purpose:| [2J 2Jhi", rows(InstanceDetailView.mcpDetailRows(entry.mcp())).getLast());
        var json = list(cmd("json"), daemon);
        assertFalse(json.contains("\u001b") || json.contains("\u009b"), json);
        var parsed = io.hyperfoil.tools.jjq.value.JqValues.parse(json);
        assertEquals(purpose, ((io.hyperfoil.tools.jjq.value.JqObject) parsed.arrayValue().get(0)).pathText("mcp_purpose", ""),
                "json keeps the value as stamped");
    }

    @Test
    void theDetailPaneSaysWhoHoldsItWhatForAndWhatHappensToAnOrphan() {
        assertEquals(List.of(), InstanceDetailView.mcpDetailRows(null));
        var held = InstanceListing.collectEntries(mcpDaemon().client().listJson());
        var rows = held.stream().filter(i -> i.name().equals("worker")).findFirst().orElseThrow();
        assertEquals(List.of("MCP:|held by instance coord", "  Purpose:|#870 implement"),
                rows(InstanceDetailView.mcpDetailRows(rows.mcp())));
        var released = held.stream().filter(i -> i.name().equals("released")).findFirst().orElseThrow();
        var text = rows(InstanceDetailView.mcpDetailRows(released.mcp()));
        assertEquals(List.of("MCP:|orphaned since 2026-10-05T08:00:00Z", "null|last held by instance coord"), text.subList(0, 2));
        assertTrue(text.stream().anyMatch(r -> r.contains("'orphan-grace-hours' in mcp.yaml")), text.toString());
        assertEquals("  Purpose:|review #12", text.getLast());
        var kept = held.stream().filter(i -> i.name().equals("mine-now")).findFirst().orElseThrow();
        assertEquals("MCP:|kept by instance coord", rows(InstanceDetailView.mcpDetailRows(kept.mcp())).getFirst());
    }

    @Test
    void theDetailPaneSaysWhenAnOrphanWasStoppedAsDormantAndWhatComesNext() {
        // #1028: past its grace an orphan kept only for an idle delegate is stopped, not destroyed.
        var dead = "instance:gone:0123456789abcdef0123456789abcdef";
        var daemon = new FakeIncusDaemon().container("idle", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE,
                Metadata.MCP_OWNER, "alice", Metadata.MCP_SESSION, dead,
                Metadata.MCP_ORPHANED, "2026-10-04T08:00:00Z " + dead,
                Metadata.MCP_DORMANT, "2026-10-05T09:00:00Z " + dead));
        var idle = InstanceListing.collectEntries(daemon.client().listJson()).getFirst();
        var text = rows(InstanceDetailView.mcpDetailRows(idle.mcp()));
        assertEquals("MCP:|orphaned since 2026-10-04T08:00:00Z, stopped as dormant since 2026-10-05T09:00:00Z", text.get(0));
        assertTrue(text.stream().anyMatch(r -> r.contains("'dormant-grace-hours' in mcp.yaml")), text.toString());
        assertTrue(text.stream().noneMatch(r -> r.contains("'orphan-grace-hours' in mcp.yaml")), "its orphan grace is over: " + text);
    }

    private static List<String> rows(List<InstanceDetailView.DetailRow> rows) {
        return rows.stream().map(r -> r.label() + "|" + r.value()).toList();
    }

    @Test
    void listingMcpInstancesStillReadsIncusOnce() {
        // Whether a coordinator instance still holds its workers is read from the same listing.
        var mcp = mcpDaemon();
        list(cmd("json"), mcp);
        assertEquals(List.of("GET /1.0/instances?recursion=1"), mcp.requests());
    }

    @Test
    void listingFromTheCliReadsIncusOnce() {
        // The listing a script may poll: one read, no pool probes, no per-instance reads, and at
        // recursion=1, since recursion=2 has Incus gather every running instance's live state.
        // More is a latency regression; fewer is an improvement -- lower the budget.
        for (var format : new String[] {null, "plain", "json"}) {
            daemon.clearRequests();
            list(cmd(format));
            assertEquals(List.of("GET /1.0/instances?recursion=1"), daemon.requests(), String.valueOf(format));
        }
        daemon.clearRequests();
        list(quiet());
        assertEquals(List.of("GET /1.0/instances?recursion=1"), daemon.requests());
    }

    @Test
    void onlyARunningInstanceWithoutAnAddressStampIsAskedForItsAddress() {
        var clone = Map.of(Metadata.TYPE, Metadata.TYPE_CLONE);
        var daemon = new FakeIncusDaemon()
                .instance("old", "container", "Running", clone).dhcpAnswers("old", "10.166.11.77")
                .instance("paused", "container", "Frozen", clone).dhcpAnswers("paused", "10.166.11.78")
                .instance("ready", "container", "Ready", clone).dhcpAnswers("ready", "10.166.11.79")
                .instance("off", "container", "Stopped", clone)
                .instance("sealed", "container", "Running", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE,
                        Metadata.NETWORK_MODE, NetworkMode.AIRGAP.name()))
                .instance("stamped", "container", "Running", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE,
                        Metadata.STATIC_IP, "10.166.11.20"));
        assertEquals(List.of("old 10.166.11.77", "paused 10.166.11.78",
                "ready 10.166.11.79", "off -", "sealed -", "stamped 10.166.11.20"),
                list(cmd("plain"), daemon).lines().map(l -> l.split("\t")).map(f -> f[0] + " " + f[2]).toList());
        assertEquals(List.of("GET /1.0/instances?recursion=1", "GET /1.0/instances/old/state",
                "GET /1.0/instances/paused/state", "GET /1.0/instances/ready/state"), daemon.requests());

        // Names show no address, and an instance filtered out is not shown at all
        daemon.clearRequests();
        list(quiet(), daemon);
        var stopped = cmd("plain");
        stopped.status = "stopped";
        list(stopped, daemon);
        assertEquals(List.of("GET /1.0/instances?recursion=1", "GET /1.0/instances?recursion=1"), daemon.requests());
    }

    @Test
    void anInstanceThatDoesNotAnswerForItsAddressIsListedWithoutOne() {
        // A state request past its time limit throws, unlike one Incus answers with an error
        var clone = Map.of(Metadata.TYPE, Metadata.TYPE_CLONE);
        var incus = spy(new FakeIncusDaemon()
                .instance("answers", "container", "Running", clone).dhcpAnswers("answers", "10.166.11.77")
                .instance("hangs", "container", "Running", clone).client());
        doThrow(new IncusException("timed out")).when(incus).getContainerIpv4("hangs");
        var bytes = new ByteArrayOutputStream();
        var output = RecordingOutput.during(() -> {
            try (var out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
                cmd("plain").printListing(incus, out, ZONE);
            }
        });
        assertEquals(List.of("answers 10.166.11.77", "hangs -"), bytes.toString(StandardCharsets.UTF_8).lines()
                .map(l -> l.split("\t")).map(f -> f[0] + " " + f[2]).toList());
        // Aside, since a plain warning's closing blank line goes to stdout, among the records
        assertEquals(List.of(), output.events(RecordingOutput.Kind.WARN));
        var warnings = output.events(RecordingOutput.Kind.WARN_ASIDE);
        assertEquals(1, warnings.size());
        assertTrue(warnings.getFirst().msg().contains("hangs"), warnings.getFirst().msg());
        assertTrue(warnings.getFirst().msg().contains("timed out"), warnings.getFirst().msg());
    }

    /** The TUI lists at recursion=2, whose live state holds a guest's own bridges too, in name order. */
    @Test
    void anInstanceRunningDockerIsListedAtItsOwnAddress() {
        var live = """
                "state": {"network": {
                  "docker0": {"addresses": [{"family": "inet", "scope": "global", "address": "172.17.0.1"}]},
                  "eth0": {"addresses": [{"family": "inet", "scope": "global", "address": "10.166.11.20"}]}}}""";
        var entries = InstanceListing.collectEntries("""
                [{"name": "docker", "status": "Running", "config": {"%s": "clone", "%s": "10.166.11.20"}, %s}]"""
                .formatted(Metadata.TYPE, Metadata.STATIC_IP, live));
        assertEquals("10.166.11.20", entries.getFirst().ipv4());
    }

    /** A rex instance's URL over Tailscale (#3394), from what the proxy published: none without it. */
    @Test
    void aRexInstanceListsTheUrlItsBridgeServesItOn() throws Exception {
        var tools = new java.util.LinkedHashMap<String, dev.incusspawn.tool.ToolDef>();
        var rex = new dev.incusspawn.tool.ToolDef();
        rex.setName("rex");
        rex.setPackages(List.of("socat"));
        tools.put("rex", rex);
        var build = new dev.incusspawn.config.BuildSource(Map.of(), tools, null, null).toJson();
        var daemon = new FakeIncusDaemon()
                .container("rex-1", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.PARENT, "tpl-rex",
                        Metadata.STATIC_IP, "10.51.254.2", Metadata.BUILD_SOURCE, build))
                .container("plain-1", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.PARENT, "tpl-java",
                        Metadata.STATIC_IP, "10.51.254.3"));
        assertTrue(list(cmd("plain"), daemon).lines().allMatch(l -> l.endsWith("\t-")), "no bridge, no URL");

        new dev.incusspawn.tailscale.RexBridgeState("host.tail1234.ts.net",
                dev.incusspawn.incus.CidrUtils.parseCidr("10.51.254.0/24"), dev.incusspawn.config.RexConfig.DEFAULT_PORT_RANGE)
                .write(dev.incusspawn.Environment.rexBridgeStateFile());
        var parsed = io.hyperfoil.tools.jjq.value.JqValues.parse(list(cmd("json"), daemon));
        var first = (JqObject) parsed.arrayValue().get(0);
        assertEquals("https://host.tail1234.ts.net:41002", first.pathText("rex_tailscale_url", ""));
        var second = (JqObject) parsed.arrayValue().get(1);
        assertTrue(second.get("rex_tailscale_url") == null || second.get("rex_tailscale_url").isNull(), second.toString());
    }
}
