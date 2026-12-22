package dev.incusspawn.proxy;

import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The guest half of #1182: the script every secret delivery runs registers {@code isx mcp} in
 * Claude Code when the host says the instance holds the grant, removes it when it does not, and
 * runs Claude Code only when that changes. Run in a real shell, with a recording {@code claude},
 * the guest's paths (its {@code /usr/local/bin} included, so a host's own {@code claude} or
 * {@code pi} stays out of it) moved under a temporary root, {@code runuser} (which needs root)
 * replaced by a recorder of what would run as the agent, and {@code timeout} (not on macOS)
 * left out.
 */
class McpClientRegistrationTest {

    @TempDir Path root;
    private Path home;
    private Path marker;
    private Path log;
    private Path asAgent;
    private Path agentRuns;

    @BeforeEach
    void guest() throws Exception {
        home = root.resolve("home/agentuser");
        marker = root.resolve("var/lib/isx/mcp-client-registered");
        log = home.resolve("claude.log");
        Files.createDirectories(home);
        // Stands in for runuser: records each command the script runs as the agent
        agentRuns = root.resolve("agent-runs.log");
        asAgent = root.resolve("as-agent");
        Files.writeString(asAgent, "#!/bin/sh\nprintf '%s\\n' \"$*\" >> " + agentRuns + "\nexec \"$@\"\n");
        Files.setPosixFilePermissions(asAgent, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    /** Every command the script ran as the agent, as {@code env -i ... <command>}. */
    private List<String> agentRuns() throws Exception {
        return Files.exists(agentRuns) ? Files.readAllLines(agentRuns) : List.of();
    }

    /** A {@code claude} that records its arguments and keeps one user-scope entry, as the real one does. */
    private void installClaude() throws Exception {
        var bin = Files.createDirectories(home.resolve(".local/bin"));
        var claude = bin.resolve("claude");
        Files.writeString(claude, """
                #!/bin/sh
                printf '%s|%s\\n' "$*" "$(env | grep -c '^ISX_')" >> "$HOME/claude.log"
                case "$2" in
                  remove) [ -e "$HOME/registered" ] || exit 1; rm "$HOME/registered"; printf '{}' > "$HOME/.claude.json" ;;
                  add-json) [ -e "$HOME/registered" ] && exit 1; printf '%s' "$6" > "$HOME/registered"
                            printf '{"mcpServers":{"%s":%s}}' "$5" "$6" > "$HOME/.claude.json" ;;
                esac
                """);
        Files.setPosixFilePermissions(claude, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    /**
     * A {@code pi} that records its arguments and keeps one entry in its user-level
     * {@code mcp.json}, as the real one does: {@code add} replaces, {@code remove} fails on none.
     */
    private void installPi() throws Exception {
        var bin = Files.createDirectories(home.resolve(".local/bin"));
        var pi = bin.resolve("pi");
        Files.writeString(pi, """
                #!/bin/sh
                printf '%s|%s\\n' "$*" "$(env | grep -c '^ISX_')" >> "$HOME/pi.log"
                mkdir -p "$HOME/.pi/agent"
                case "$2" in
                  remove) grep -q '"url"' "$HOME/.pi/agent/mcp.json" 2>/dev/null || exit 1
                          printf '{"mcpServers":{}}' > "$HOME/.pi/agent/mcp.json" ;;
                  add) printf '{"mcpServers":{"%s":{"url": "%s"}}}' "$3" "$5" > "$HOME/.pi/agent/mcp.json" ;;
                esac
                """);
        Files.setPosixFilePermissions(pi, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private List<String> piCalls() throws Exception {
        var piLog = home.resolve("pi.log");
        return Files.exists(piLog) ? Files.readAllLines(piLog) : List.of();
    }

    /** Pi's {@code pi mcp add} as the guest runs it, whose secret lives under {@link #root}. */
    private String piAdd() {
        return "mcp add isx " + String.join(" ", McpClientRegistration.PI_ADD_ARGS).replace("/run/isx", root + "/run/isx") + "|0";
    }

    /** When set, the guest has no {@code node} in {@code /usr/bin} or {@code /bin}, whatever this host has. */
    private boolean hideSystemNode;

    private String script() throws Exception {
        var script = guestScript();
        return hideSystemNode ? script.replace("[ -x /usr/bin/node ]", "[ -x " + root + "/usr/bin/node ]")
                .replace("[ -x /bin/node ]", "[ -x " + root + "/bin/node ]") : script;
    }

    private String guestScript() throws Exception {
        return InstanceSecretTest.guestScriptUnder(root, "tmpfs /run tmpfs rw 0 0\n")
                .replace("/home/agentuser", home.toString())
                .replace("/var/lib/isx", root + "/var/lib/isx")
                .replace("/usr/local/bin", root + "/usr/local/bin")
                .replace("/usr/local/lib/isx", root + "/usr/local/lib/isx")
                .replace("runuser -u agentuser -- ", asAgent + " ");
    }

    /** Whether this host has the guest's {@code timeout} (GNU coreutils; macOS has none). */
    static final boolean HAS_TIMEOUT = java.util.stream.Stream.of(System.getenv("PATH").split(":"))
            .anyMatch(d -> Files.isExecutable(Path.of(d, "timeout")));

    /**
     * The PATH a guest script runs with here: the host's, behind an {@code awk} that fails as a
     * missing command does, since the Fedora base image has none (#3396), plus, where the host
     * has no {@code timeout}, one that runs its command unbounded -- tests that need the bound
     * itself assume {@link #HAS_TIMEOUT}.
     */
    static String guestPath(Path dir) throws Exception {
        missingAwk(Files.createDirectories(dir));
        if (HAS_TIMEOUT) return dir + ":" + System.getenv("PATH");
        var shim = dir.resolve("timeout");
        // Drops timeout's options and duration, then runs the command
        Files.writeString(shim, "#!/bin/sh\nwhile [ $# -gt 0 ]; do case $1 in -k) shift 2 ;; -*) shift ;;"
                + " *) shift; break ;; esac; done\nexec \"$@\"\n");
        Files.setPosixFilePermissions(shim, PosixFilePermissions.fromString("rwxr-xr-x"));
        return dir + ":" + System.getenv("PATH");
    }

    /** An {@code awk} in {@code dir} that fails as a missing command does. */
    static void missingAwk(Path dir) throws Exception {
        var awk = dir.resolve("awk");
        Files.writeString(awk, "#!/bin/sh\necho 'awk: not in the base image' >&2\nexit 127\n");
        Files.setPosixFilePermissions(awk, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    /** Run the delivery as an isx start would, telling the guest {@code grant}; null sends none. */
    private void start(String grant) throws Exception {
        start(grant, null);
    }

    /** {@link #start(String)}, also telling the guest whether it holds a workshop session ({@code workshop}; null sends none). */
    private void start(String grant, String workshop) throws Exception {
        var env = new HashMap<String, String>();
        if (grant != null) env.put(McpClientRegistration.ENV, grant);
        if (workshop != null) env.put(McpClientRegistration.WORKSHOP_ENV, workshop);
        var pb = new ProcessBuilder("sh", "-c", script() + "\necho \"ready${" + McpClientRegistration.ENV + "}${isx_mcp}${"
                + McpClientRegistration.WORKSHOP_ENV + "}${isx_ws}\"")
                .redirectErrorStream(true);
        pb.environment().putAll(env);
        pb.environment().put("PATH", guestPath(root.resolve("shim")));
        var run = pb.start();
        assertEquals("ready", new String(run.getInputStream().readAllBytes()).strip(),
                "the script answers, and leaves nothing of the grant behind");
        assertEquals(0, run.waitFor());
    }

    /** The entry as registered in this guest, whose secret lives under {@link #root}. */
    private String serverJson() {
        return McpClientRegistration.SERVER_JSON.replace("/run/isx", root + "/run/isx");
    }

    private List<String> calls() throws Exception {
        return Files.exists(log) ? Files.readAllLines(log) : List.of();
    }

    private Path claudeConfig() {
        return home.resolve(".claude.json");
    }

    /** {@code ~/.claude.json} as the build writes it, laid out as Claude Code writes it too. */
    private void writeBuiltClaudeConfig() throws Exception {
        Files.writeString(claudeConfig(), JqValues.toPrettyJsonString(JqObject.builder(3)
                .put("hasCompletedOnboarding", true)
                .put("mcpServers", JqObject.builder(1).put("tool", JqObject.builder(1).put("command", "x").build()).build())
                .put("projects", JqObject.EMPTY).build()) + "\n");
    }

    /** The server's entry in Claude Code's config, or null without one. */
    private JqValue claudeEntry() throws Exception {
        if (!Files.exists(claudeConfig())) return null;
        var entry = JqValues.parse(Files.readString(claudeConfig())).path("mcpServers").path("isx");
        return entry.isMissingNode() ? null : entry;
    }

    @Test
    void aCoordinatorsFirstStartRegistersTheServerWithoutStartingClaudeCode() throws Exception {
        installClaude();
        writeBuiltClaudeConfig();
        start("1");

        assertEquals(List.of(), calls(), "the entry is written into the config, never by starting Claude Code (#3380)");
        assertEquals(JqValues.parse(serverJson()), claudeEntry());
        var config = JqValues.parse(Files.readString(claudeConfig()));
        assertEquals("x", config.path("mcpServers").path("tool").path("command").asText(), "another server is kept");
        assertTrue(config.path("hasCompletedOnboarding").asBoolean(false), "the rest of the config is kept");
        assertTrue(Files.exists(marker));
    }

    @Test
    void aSteadyStateStartRunsNoClaudeCode() throws Exception {
        installClaude();
        writeBuiltClaudeConfig();
        start("1");
        Files.deleteIfExists(agentRuns);

        start("1");
        assertEquals(List.of(), agentRuns(), "a start that changes nothing costs one file test");
    }

    @Test
    void aCopysFirstStartRemovesTheRegistration() throws Exception {
        installClaude();
        writeBuiltClaudeConfig();
        start("1");

        // The copy's rootfs: registration and marker included, grant not
        start("0");
        assertEquals(List.of(), calls());
        assertNull(claudeEntry());
        assertEquals("x", JqValues.parse(Files.readString(claudeConfig())).path("mcpServers").path("tool").path("command").asText());
        assertFalse(Files.exists(marker));

        Files.deleteIfExists(agentRuns);
        start("0");
        assertEquals(List.of(), agentRuns());
    }

    /** The programs a stock base image is sure to have that the edit may run: no awk, sed or grep (#3380). */
    private static final List<String> EDIT_PROGRAMS = List.of("bash", "readlink", "cp", "mv", "rm", "mkdir", "rmdir", "sleep");

    /**
     * Run {@link McpClientRegistration#CLAUDE_EDIT} as the agent would, with {@code op}, on a PATH
     * holding only {@link #EDIT_PROGRAMS}: the Fedora base image has no awk, and an edit that
     * needed one fell back to Claude Code's commands on every coordinator. Its exit status.
     */
    private int claudeEdit(String op) throws Exception {
        var bin = root.resolve("edit-bin");
        if (!Files.isDirectory(bin)) {
            Files.createDirectories(bin);
            for (var program : EDIT_PROGRAMS) {
                var found = java.util.stream.Stream.of(System.getenv("PATH").split(":"))
                        .map(d -> Path.of(d, program)).filter(Files::isExecutable).findFirst().orElseThrow();
                Files.createSymbolicLink(bin.resolve(program), found.toRealPath());
            }
            // As macOS's readlink -f does, fail on a path that is not there, which GNU's resolves
            var gnuReadlink = Files.readSymbolicLink(bin.resolve("readlink"));
            Files.delete(bin.resolve("readlink"));
            Files.writeString(bin.resolve("readlink"), "#!" + bin.resolve("bash") + "\n"
                    + "[ -e \"$2\" ] || [ -L \"$2\" ] || exit 1\nexec " + gnuReadlink + " \"$@\"\n");
            Files.setPosixFilePermissions(bin.resolve("readlink"), PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        var edit = McpClientRegistration.CLAUDE_EDIT.replace(McpClientRegistration.CLAUDE_CONFIG, claudeConfig().toString());
        edit = edit.replace("sleep 0.1 ", "sleep 0.01 "); // as many tries for the lock, sooner
        var pb = new ProcessBuilder(bin.resolve("bash").toString(), "-c", edit, "bash", op).redirectErrorStream(true);
        pb.environment().clear();
        pb.environment().put("PATH", bin.toString());
        var run = pb.start();
        var output = new String(run.getInputStream().readAllBytes());
        var status = run.waitFor();
        assertFalse(output.contains("command not found"), output);
        return status;
    }

    /** Each layout the edit may meet, as Claude Code and the build write it. */
    private static final List<JqObject> CLAUDE_CONFIGS = List.of(
            JqObject.EMPTY,
            JqObject.builder(1).put("a", 1).build(),
            JqObject.builder(1).put("mcpServers", JqObject.EMPTY).build(),
            JqObject.builder(2).put("mcpServers", JqObject.EMPTY).put("b", 2).build(),
            JqObject.builder(3).put("a", 1)
                    .put("mcpServers", JqObject.builder(1).put("x", JqObject.builder(1).put("args",
                            io.hyperfoil.tools.jjq.value.JqArray.arrayBuilder().add("isx").build()).build()).build())
                    .put("projects", JqObject.builder(1).put("/w", JqObject.builder(1).put("mcpServers",
                            JqObject.builder(1).put("isx", JqObject.builder(1).put("url", "kept").build()).build()).build()).build())
                    .build(),
            JqObject.builder(1).put("mcpServers", JqObject.builder(2)
                    .put("isx", JqObject.builder(1).put("url", "old").build())
                    .put("y", JqObject.builder(1).put("args", io.hyperfoil.tools.jjq.value.JqArray.arrayBuilder().add("1").build()).build())
                    .build()).build(),
            JqObject.builder(2).put("mcpServers", JqObject.builder(2)
                    .put("y", JqObject.builder(1).put("url", "y").build())
                    .put("isx", JqObject.builder(1).put("url", "old").build())
                    .build()).put("z", true).build(),
            JqObject.builder(2).put("a", "\"mcpServers\": {").put("mcpServers", JqObject.builder(1)
                    .put("isx", "a string").build()).build());

    private static JqObject servers(JqObject config) {
        return config.get("mcpServers") instanceof JqObject servers ? servers : JqObject.EMPTY;
    }

    @Test
    void theClaudeConfigEditKeepsEveryOtherKeyInEveryLayout() throws Exception {
        var entry = JqValues.parse(McpClientRegistration.SERVER_JSON);
        for (var config : CLAUDE_CONFIGS) {
            for (var trailingNewline : new String[] {"", "\n"}) {
                Files.writeString(claudeConfig(), JqValues.toPrettyJsonString(config) + trailingNewline);
                assertEquals(0, claudeEdit("add"), config.toJsonString());
                var added = JqValues.parse(Files.readString(claudeConfig()));
                assertEquals(config.with("mcpServers", servers(config).with("isx", entry)), added, config.toJsonString());

                assertEquals(0, claudeEdit("add"), "again: " + config.toJsonString());
                assertEquals(added, JqValues.parse(Files.readString(claudeConfig())), "an add is idempotent");

                assertEquals(0, claudeEdit("remove"), config.toJsonString());
                assertEquals(config.with("mcpServers", servers(config).without("isx")),
                        JqValues.parse(Files.readString(claudeConfig())), config.toJsonString());
            }
        }
    }

    @Test
    void theClaudeConfigEditKeepsTheLoginScriptsApproval() throws Exception {
        // ClaudeSetup's login script replaces the last line with the key it approves
        var built = JqValues.toPrettyJsonString(JqObject.builder(1).put("a", 1).build());
        Files.writeString(claudeConfig(), built.substring(0, built.lastIndexOf('}'))
                + ",\"customApiKeyResponses\":{\"approved\":[\"tail\"],\"rejected\":[]}}");
        assertEquals(0, claudeEdit("add"));
        var added = JqValues.parse(Files.readString(claudeConfig()));
        assertEquals("[\"tail\"]", added.path("customApiKeyResponses").path("approved").toJsonString());
        assertEquals(JqValues.parse(McpClientRegistration.SERVER_JSON), added.path("mcpServers").path("isx"));
    }

    @Test
    void theClaudeConfigEditRefusesAnyOtherLayoutAndLeavesItAlone() throws Exception {
        for (var text : List.of("{\"mcpServers\":{}}",
                "{\n    \"a\": 1,\n    \"mcpServers\": {\n        \"y\": {}\n    }\n}",
                "{\n  \"mcpServers\":{\n    \"y\": {}\n  }\n}",
                "{\n\t\"mcpServers\": {}\n}", "{\n  \"mcpServers\": {\"y\": 1}\n}", "{\n  \"mcpServers\": {\n    \"isx\": {\n", "[]", "")) {
            Files.writeString(claudeConfig(), text);
            assertNotEquals(0, claudeEdit("add"), text);
            assertEquals(text, Files.readString(claudeConfig()), "left as it was: " + text);
            try (var left = Files.list(home)) {
                assertTrue(left.noneMatch(f -> f.getFileName().toString().contains(".isx-")), "no temporary file left");
            }
        }
    }

    @Test
    void theClaudeConfigEditTakesClaudeCodesLock() throws Exception {
        // Claude Code saves its config under a lock directory beside it, reading the file again
        // under it; an edit outside the lock could be undone by a running Claude Code
        var built = JqValues.toPrettyJsonString(JqObject.builder(1).put("a", 1).build());
        Files.writeString(claudeConfig(), built);
        var lock = Files.createDirectory(home.resolve(".claude.json.lock"));
        assertNotEquals(0, claudeEdit("add"), "a lock held throughout is left to Claude Code's commands");
        assertEquals(built, Files.readString(claudeConfig()));
        assertTrue(Files.isDirectory(lock), "another's lock is not taken away");

        Files.delete(lock);
        assertEquals(0, claudeEdit("add"));
        assertFalse(Files.exists(lock), "its own lock is given back");
        assertEquals(JqValues.parse(McpClientRegistration.SERVER_JSON), claudeEntry());
    }

    @Test
    void theClaudeConfigEditMakesAMissingConfigAndRemovesNothingFromNone() throws Exception {
        assertEquals(0, claudeEdit("remove"));
        assertFalse(Files.exists(claudeConfig()));
        assertEquals(0, claudeEdit("add"));
        assertEquals(JqValues.parse(McpClientRegistration.SERVER_JSON), claudeEntry());
    }

    @Test
    void theClaudeConfigEditKeepsALinkAndTheFilesMode() throws Exception {
        var target = Files.createDirectories(root.resolve("dotfiles")).resolve("claude.json");
        Files.writeString(target, JqValues.toPrettyJsonString(JqObject.builder(1).put("a", 1).build()));
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
        Files.createSymbolicLink(claudeConfig(), target);

        assertEquals(0, claudeEdit("add"));
        assertTrue(Files.isSymbolicLink(claudeConfig()));
        assertEquals(JqValues.parse(McpClientRegistration.SERVER_JSON), claudeEntry());
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(target)));
    }

    @Test
    void theClaudeConfigEditTakesClaudeCodesLockBesideALinkNotItsTarget() throws Exception {
        // Claude Code locks ~/.claude.json.lock even when ~/.claude.json is a link, and renames
        // into the target: the edit must wait on that same lock
        var target = Files.createDirectories(root.resolve("dotfiles")).resolve("claude.json");
        var before = JqValues.toPrettyJsonString(JqObject.builder(1).put("a", 1).build());
        Files.writeString(target, before);
        Files.createSymbolicLink(claudeConfig(), target);
        var lock = Files.createDirectory(home.resolve(".claude.json.lock"));

        assertNotEquals(0, claudeEdit("add"), "a lock held throughout is left to Claude Code's commands");
        assertEquals(before, Files.readString(target));
        assertTrue(Files.isDirectory(lock), "another's lock is not taken away");
        assertFalse(Files.exists(root.resolve("dotfiles/claude.json.lock")), "no lock beside the target");
    }

    @Test
    void aConfigLaidOutOtherwiseIsLeftToClaudeCodesOwnCommands() throws Exception {
        // One line, as no Claude Code writes it: the edit refuses it, and the commands run instead
        installClaude();
        Files.writeString(claudeConfig(), "{\"projects\":{}}");
        start("1");

        assertEquals(List.of("mcp remove --scope user isx|0",
                        "mcp add-json --scope user isx " + serverJson() + "|0"),
                calls(), "the official commands, as the agent, with nothing of isx's in their environment");
        assertEquals(serverJson(), Files.readString(home.resolve("registered")));
        assertTrue(Files.exists(marker));

        Files.delete(log);
        start("0");
        assertEquals(List.of("mcp remove --scope user isx|0"), calls());
        assertFalse(Files.exists(marker));
    }

    @Test
    void onlyTheExactGrantSwitchesItOn() throws Exception {
        installClaude();
        for (var told : new String[] {null, "", "0", "true", "yes", "1 ", " 1", "11"}) {
            start(told);
        }
        assertEquals(List.of(), calls());
        assertFalse(Files.exists(marker));
    }

    @Test
    void aRegistrationMadeByHandIsReplacedByTheStandardOne() throws Exception {
        // The README's earlier recipe, which named the secret through the login profile
        installClaude();
        Files.writeString(claudeConfig(), JqValues.toPrettyJsonString(JqObject.builder(1).put("mcpServers",
                JqObject.builder(1).put("isx", JqObject.builder(2).put("type", "http").put("url", "old").build()).build()).build()));

        start("1");
        assertEquals(JqValues.parse(serverJson()), claudeEntry());
        assertTrue(Files.exists(marker));
    }

    @Test
    void anInstanceWithoutClaudeCodeIsLeftToTryAgain() throws Exception {
        assumeTrue(List.of("/usr/bin", "/bin").stream()
                .noneMatch(d -> Files.exists(Path.of(d, "claude"))), "a claude on the system PATH");
        start("1");
        assertFalse(Files.exists(marker), "nothing registered, so the next start tries again");

        installClaude();
        start("1");
        assertTrue(Files.exists(marker));
    }

    @Test
    void aFailedRegistrationIsTriedAgain() throws Exception {
        installClaude();
        Files.writeString(home.resolve(".local/bin/claude"), "#!/bin/sh\nexit 1\n");
        Files.writeString(claudeConfig(), "{\"projects\":{}}");
        start("1");
        assertFalse(Files.exists(marker));
    }

    @Test
    void claudeCodeRunsAsTheAgentInACleanEnvironment() {
        // The harness above leaves runuser out (it needs root), so the guest's own form is
        // pinned here: root never runs the agent's claude, which the agent can replace
        var asAgent = "runuser -u agentuser -- env -i HOME=/home/agentuser ";
        assertTrue(McpClientRegistration.AS_AGENT.contains(asAgent), McpClientRegistration.AS_AGENT);
        var script = InstanceSecret.GUEST_SCRIPT;
        var withoutHelper = script.replace(McpClientRegistration.AS_AGENT, "");
        assertEquals(1, script.split(java.util.regex.Pattern.quote(McpClientRegistration.AS_AGENT), -1).length - 1,
                "one definition of isx_as_agent");
        // Every place claude is named is a call through isx_as_agent, or root's file test of a
        // path to it
        var named = java.util.regex.Pattern.compile("claude\\b(?!\\.json|-code|-calls)").matcher(withoutHelper);
        var calls = 0;
        while (named.find()) {
            var before = withoutHelper.substring(0, named.start());
            assertTrue(before.endsWith("isx_as_agent ") || before.matches("(?s).*\\[ -x /[^ ]*/$"),
                    "claude named outside isx_as_agent at: ..." + before.substring(Math.max(0, before.length() - 60)));
            calls++;
        }
        assertTrue(calls >= 3, "the script calls claude: " + calls);
        assertFalse(McpClientRegistration.GUEST_SCRIPT.contains("command -v"), "whether an agent is there is root's file test, not a process");
    }

    @Test
    void anEntryRemovedFromClaudeCodesConfigIsRegisteredAgain() throws Exception {
        // The marker says isx registered it; Claude Code's config, which is what it loads, says
        // it is gone -- the agent removed it, or something rewrote the file
        installClaude();
        writeBuiltClaudeConfig();
        start("1");
        writeBuiltClaudeConfig();

        start("1");
        assertEquals(List.of(), calls());
        assertEquals(JqValues.parse(serverJson()), claudeEntry());
    }

    /** Run {@link McpClientRegistration#configHasEntry(String)}, reading {@code read} where it tests {@code tested}. */
    private boolean configHasEntry(Path tested, Path read) throws Exception {
        return configHasEntry(tested, read, String.valueOf(McpClientRegistration.CONFIG_READ_SECONDS));
    }

    /** As above, the read cut after {@code seconds}, which a read that never ends has no use for the real length of. */
    private boolean configHasEntry(Path tested, Path read, String seconds) throws Exception {
        var test = McpClientRegistration.configHasEntry(McpClientRegistration.CLAUDE_CONFIG);
        var config = McpClientRegistration.CLAUDE_CONFIG;
        var at = test.indexOf(config);
        var script = test.substring(0, at) + tested + test.substring(at + config.length()).replace(config, read.toString())
                .replace("timeout -k 1 " + McpClientRegistration.CONFIG_READ_SECONDS + " ", "timeout -k 1 " + seconds + " ");
        var pb = new ProcessBuilder("sh", "-c", script + " && echo yes || echo no").redirectErrorStream(true);
        pb.environment().put("PATH", guestPath(root.resolve("shim")));
        var run = pb.start();
        try {
            assertTrue(run.waitFor(McpClientRegistration.CONFIG_READ_SECONDS + 5, java.util.concurrent.TimeUnit.SECONDS),
                    "root's read of the agent's file must not hang the start");
            return new String(run.getInputStream().readAllBytes()).strip().equals("yes");
        } finally {
            run.descendants().forEach(ProcessHandle::destroyForcibly);
            run.destroyForcibly();
        }
    }

    @Test
    void theConfigIsReadOnlyAsMuchAndAsLongAsItMayBe() throws Exception {
        assumeTrue(HAS_TIMEOUT, "the bound is the guest's timeout");
        var config = home.resolve(".claude.json");
        Files.writeString(config, "{\"mcpServers\":{\"isx\":" + McpClientRegistration.SERVER_JSON + "}}");
        assertTrue(configHasEntry(config, config));

        // The agent swaps a FIFO in between the regular-file test and the read
        var fifo = root.resolve("fifo");
        new ProcessBuilder("mkfifo", fifo.toString()).start().waitFor();
        assertFalse(configHasEntry(config, fifo, "0.2"));

        // Or a file larger than worth reading, the entry past the cap: read quickly, so it is
        // the size bound and not the time bound that answers
        var large = root.resolve("large.json");
        try (var out = Files.newOutputStream(large)) {
            var block = new byte[1 << 20];
            java.util.Arrays.fill(block, (byte) ' ');
            for (int i = 0; i <= McpClientRegistration.CONFIG_READ_BYTES >> 20; i++) out.write(block);
            out.write(("\"url\":\"https://" + ProxyConfig.MCP_DOMAIN + "/mcp\"").getBytes());
        }
        var began = System.nanoTime();
        assertFalse(configHasEntry(large, large));
        assertTrue(System.nanoTime() - began < java.util.concurrent.TimeUnit.SECONDS.toNanos(McpClientRegistration.CONFIG_READ_SECONDS),
                "answered by the size cap, not the timeout");
    }

    @Test
    void aCopyGetsOneRemovalAttempt() throws Exception {
        // One that fails (an entry claude cannot remove, a removal that timed out) must not
        // cost every later start; what is left reaches nothing, as the copy has no stamp
        installClaude();
        start("1");
        Files.writeString(home.resolve(".local/bin/claude"), "#!/bin/sh\necho \"$*\" >> \"$HOME/claude.log\"\nexit 1\n");
        Files.writeString(claudeConfig(), "{\"projects\":{}}");
        Files.deleteIfExists(log);

        start("0");
        assertFalse(Files.exists(marker));
        start("0");
        assertEquals(List.of("mcp remove --scope user isx"), calls(), "one remove, on the first start only");
    }

    @Test
    void aChangedEntryIsRegisteredAgain() throws Exception {
        // A coordinator registered by an isx whose entry differed holds that version's marker
        installClaude();
        Files.createDirectories(marker.getParent());
        Files.writeString(marker, "0123456789abcdef\n");
        Files.writeString(claudeConfig(), JqValues.toPrettyJsonString(JqObject.builder(1).put("mcpServers",
                JqObject.builder(1).put("isx", JqObject.builder(2).put("type", "http").put("url", "https://" + ProxyConfig.MCP_DOMAIN + "/mcp\"").build()).build()).build()));

        start("1");
        assertEquals(JqValues.parse(serverJson()), claudeEntry());
        assertEquals(McpClientRegistration.ENTRY_VERSION + "\n", Files.readString(marker));
    }

    @Test
    void theHeadersHelperReadsTheSecretByItsPath() throws Exception {
        // Under a systemd unit there is no login profile, so no $ISX_INSTANCE_SECRET_FILE
        var secret = InstanceSecret.generate();
        var file = Files.createDirectories(root.resolve("run/isx")).resolve("instance-secret");
        Files.writeString(file, secret + "\n");
        var helper = McpClientRegistration.HEADERS_HELPER.replace(InstanceSecret.GUEST_PATH, file.toString());

        var pb = new ProcessBuilder("env", "-i", "sh", "-c", helper);
        var run = pb.start();
        var headers = JqValues.parse(new String(run.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(0, run.waitFor());
        assertEquals(secret, headers.path(InstanceSecret.HEADER).asText());
    }

    @Test
    void theServerIsTheProxysEndpoint() throws Exception {
        var entry = JqValues.parse(McpClientRegistration.SERVER_JSON);
        assertEquals("http", entry.path("type").asText());
        assertEquals("https://" + ProxyConfig.MCP_DOMAIN + "/mcp", entry.path("url").asText());
        assertEquals(McpClientRegistration.HEADERS_HELPER, entry.path("headersHelper").asText());
    }

    @Test
    void aCoordinatorsFirstStartRegistersTheServerInPi() throws Exception {
        // A Pi coordinator, with no Claude Code in the instance
        installPi();
        start("1");

        assertEquals(List.of(piAdd()), piCalls(),
                "Pi's own command, as the agent, with nothing of isx's in its environment");
        assertTrue(Files.readString(home.resolve(".pi/agent/mcp.json")).contains(ProxyConfig.MCP_DOMAIN + "/mcp\""));
        assertEquals(McpClientRegistration.PI_ENTRY_VERSION + "\n", Files.readString(piMarker()));
        assertFalse(Files.exists(marker), "Claude Code's marker is Claude Code's");

        Files.delete(home.resolve("pi.log"));
        start("1");
        assertEquals(List.of(), piCalls(), "a start that changes nothing costs one file test");
    }

    @Test
    void aCopysFirstStartRemovesThePiRegistration() throws Exception {
        installPi();
        start("1");
        Files.delete(home.resolve("pi.log"));

        start("0");
        assertEquals(List.of("mcp remove isx|0"), piCalls());
        assertFalse(Files.exists(piMarker()));

        Files.delete(home.resolve("pi.log"));
        start("0");
        assertEquals(List.of(), piCalls());
    }

    @Test
    void anEntryRemovedFromPisConfigIsRegisteredAgain() throws Exception {
        installPi();
        start("1");
        Files.writeString(home.resolve(".pi/agent/mcp.json"), "{\"mcpServers\":{}}");
        Files.delete(home.resolve("pi.log"));

        start("1");
        assertEquals(List.of(piAdd()), piCalls());
    }

    @Test
    void anInstanceWithBothAgentsRegistersTheServerInEach() throws Exception {
        installClaude();
        installPi();
        start("1");

        assertEquals(JqValues.parse(serverJson()), claudeEntry());
        assertEquals(List.of(piAdd()), piCalls());
        assertTrue(Files.exists(marker));
        assertTrue(Files.exists(piMarker()));
    }

    @Test
    void piRunsAsTheAgentInACleanEnvironment() {
        // As claude does: every place the script names pi is a call through isx_as_agent
        var withoutHelper = InstanceSecret.GUEST_SCRIPT.replace(McpClientRegistration.AS_AGENT, "");
        var named = java.util.regex.Pattern.compile("(?<![-/.\\w])pi\\b(?![-./])").matcher(withoutHelper);
        var calls = 0;
        while (named.find()) {
            var before = withoutHelper.substring(0, named.start());
            assertTrue(before.endsWith("isx_as_agent ") || before.matches("(?s).*\\[ -x /[^ ]*/$"),
                    "pi named outside isx_as_agent at: ..." + before.substring(Math.max(0, before.length() - 60)));
            calls++;
        }
        assertTrue(calls >= 2, "the script calls pi: " + calls);
    }

    @Test
    void aSteadyStateStartRunsNothingAsTheAgentWhicheverAgentsThereAre() throws Exception {
        // A coordinator with only Claude Code: Pi's marker never exists, so each start asks
        // whether Pi is there, which must not cost a process (runuser) on every start
        installClaude();
        start("1");
        Files.deleteIfExists(agentRuns);
        start("1");
        assertEquals(List.of(), agentRuns(), "Claude Code only");

        // Then with Pi too, once both are registered
        installPi();
        start("1");
        assertTrue(Files.exists(piMarker()));
        Files.deleteIfExists(agentRuns);
        start("1");
        assertEquals(List.of(), agentRuns(), "both agents");
    }

    @Test
    void anInstanceWithNeitherAgentRunsNothingAsTheAgent() throws Exception {
        assumeTrue(List.of("/usr/bin", "/bin").stream()
                .noneMatch(d -> Files.exists(Path.of(d, "claude")) || Files.exists(Path.of(d, "pi"))),
                "a claude or pi on the system PATH");
        start("1");
        start("1");
        start("0");
        assertEquals(List.of(), agentRuns(), "a coordinator or not, without an agent");
        assertFalse(Files.exists(marker));
        assertFalse(Files.exists(piMarker()));
    }

    @Test
    void piOnTheSystemPathIsFound() throws Exception {
        // Where the pi tool's npm install puts it, rather than the agent's own directory
        var bin = Files.createDirectories(root.resolve("usr/local/bin"));
        installPi();
        Files.move(home.resolve(".local/bin/pi"), bin.resolve("pi"));
        start("1");
        assertEquals(List.of(piAdd()), piCalls());
        assertTrue(Files.exists(piMarker()));
    }

    private Path piMarker() {
        return root.resolve("var/lib/isx/mcp-client-registered-pi");
    }

    /** Whether the guest's Node is on the system part of the agent's PATH here, which the opencode edit runs. */
    private static final boolean HAS_NODE = Files.isExecutable(Path.of("/usr/bin/node")) || Files.isExecutable(Path.of("/bin/node"));

    private Path opencodeMarker() {
        return root.resolve("var/lib/isx/mcp-client-registered-opencode");
    }

    private Path opencodeConfig() {
        return home.resolve(".config/opencode/opencode.json");
    }

    /** An {@code opencode} on the agent's PATH (never run: Node edits its config), and the config its build wrote. */
    private void installOpencode() throws Exception {
        assumeTrue(HAS_NODE, "no node in /usr/bin or /bin");
        var bin = Files.createDirectories(home.resolve(".local/bin"));
        var opencode = bin.resolve("opencode");
        Files.writeString(opencode, "#!/bin/sh\nexit 1\n");
        Files.setPosixFilePermissions(opencode, PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.createDirectories(opencodeConfig().getParent());
        Files.writeString(opencodeConfig(), "{\"model\": \"anthropic/claude-sonnet-5-5\", \"mcp\": {\"mine\": {\"type\": \"local\"}}}\n");
    }

    @Test
    void aCoordinatorsFirstStartRegistersTheServerInOpencode() throws Exception {
        installOpencode();
        start("1");

        var config = JqValues.parse(Files.readString(opencodeConfig()));
        var entry = config.path("mcp").path("isx");
        assertEquals("remote", entry.path("type").asText());
        assertEquals("https://" + ProxyConfig.MCP_DOMAIN + "/mcp", entry.path("url").asText());
        assertEquals("{file:" + root + "/run/isx/instance-secret}",
                entry.path("headers").path(InstanceSecret.HEADER).asText(), "the secret, read by its path");
        assertFalse(entry.path("oauth").asBoolean(true));
        assertEquals("anthropic/claude-sonnet-5-5", config.path("model").asText(), "the rest of the config is kept");
        assertEquals("local", config.path("mcp").path("mine").path("type").asText(), "and the person's own servers");
        assertEquals(McpClientRegistration.OPENCODE_ENTRY_VERSION + "\n", Files.readString(opencodeMarker()));
        assertEquals(1, agentRuns().size(), "one edit, as the agent");

        start("1");
        assertEquals(1, agentRuns().size(), "a start that changes nothing runs nothing as the agent");
    }

    @Test
    void aCopysFirstStartRemovesTheOpencodeRegistration() throws Exception {
        installOpencode();
        start("1");

        start("0");
        var config = JqValues.parse(Files.readString(opencodeConfig()));
        assertTrue(config.path("mcp").path("isx").isMissingNode() || config.path("mcp").path("isx").isNull(),
                Files.readString(opencodeConfig()));
        assertEquals("local", config.path("mcp").path("mine").path("type").asText());
        assertFalse(Files.exists(opencodeMarker()));

        var runs = agentRuns().size();
        start("0");
        assertEquals(runs, agentRuns().size(), "one removal attempt, then nothing");
    }

    @Test
    void anOpencodeConfigThatIsNotJsonIsLeftAsItIs() throws Exception {
        installOpencode();
        var commented = "{\n  // a person's note\n  \"model\": \"openai/gpt-4.1\"\n}\n";
        Files.writeString(opencodeConfig(), commented);
        start("1");

        assertEquals(commented, Files.readString(opencodeConfig()));
        assertFalse(Files.exists(opencodeMarker()), "so the next start tries again");
    }

    @Test
    void anOpencodeWithoutNodeIsLeftToTryAgain() throws Exception {
        var bin = Files.createDirectories(home.resolve(".local/bin"));
        Files.writeString(bin.resolve("opencode"), "#!/bin/sh\nexit 1\n");
        Files.setPosixFilePermissions(bin.resolve("opencode"), PosixFilePermissions.fromString("rwxr-xr-x"));
        hideSystemNode = true;
        start("1");
        assertEquals(List.of(), agentRuns(), "the edit is Node's: nothing runs without it");
        assertFalse(Files.exists(opencodeMarker()));
    }

    @Test
    void aLinkedOpencodeConfigKeepsItsLink() throws Exception {
        installOpencode();
        // A dotfiles resource links the config elsewhere: the edit goes to the target, and the link stays
        var target = Files.writeString(home.resolve("dotfiles-opencode.json"), Files.readString(opencodeConfig()));
        Files.delete(opencodeConfig());
        Files.createSymbolicLink(opencodeConfig(), target);
        start("1");

        assertTrue(Files.isSymbolicLink(opencodeConfig()));
        assertTrue(Files.readString(target).contains(ProxyConfig.MCP_DOMAIN + "/mcp\""), Files.readString(target));
    }

    @Test
    void anEntryRemovedFromOpencodesConfigIsRegisteredAgain() throws Exception {
        installOpencode();
        start("1");
        // A rebuild's reconfigure writes the config whole, without the entry
        Files.writeString(opencodeConfig(), "{\"model\": \"anthropic/claude-sonnet-5-5\"}\n");

        start("1");
        assertTrue(Files.readString(opencodeConfig()).contains(ProxyConfig.MCP_DOMAIN + "/mcp\""));
    }

    private Path agyMarker() {
        return root.resolve("var/lib/isx/mcp-client-registered-antigravity");
    }

    private Path agyConfig() {
        return home.resolve(".gemini/config/mcp_config.json");
    }

    /** An {@code agy} on the agent's PATH (never run: Node edits its config), the bridge the build installed, and a config holding a person's server. */
    private void installAgy(boolean withBridge) throws Exception {
        assumeTrue(HAS_NODE, "no node in /usr/bin or /bin");
        var bin = Files.createDirectories(home.resolve(".local/bin"));
        var agy = bin.resolve("agy");
        Files.writeString(agy, "#!/bin/sh\nexit 1\n");
        Files.setPosixFilePermissions(agy, PosixFilePermissions.fromString("rwxr-xr-x"));
        if (withBridge) {
            Files.createDirectories(root.resolve("usr/local/lib/isx"));
            Files.writeString(root.resolve("usr/local/lib/isx/mcp-bridge.cjs"), "// bridge\n");
        }
        Files.createDirectories(agyConfig().getParent());
        Files.writeString(agyConfig(), "{\"mcpServers\": {\"mine\": {\"command\": \"m\"}}}\n");
    }

    /**
     * A {@code codex} that keeps one {@code isx} table at the end of its {@code config.toml}, as
     * the real one does: {@code add} writes it afresh, without {@code tool_timeout_sec}, and
     * {@code remove} takes the whole table out. Both write the file in place, never beside it.
     * The agent's PATH has an {@code awk} that fails, as the base image has none.
     */
    private Path installCodex() throws Exception {
        var bin = Files.createDirectories(home.resolve(".local/bin"));
        var codex = bin.resolve("codex");
        Files.writeString(codex, """
                #!/bin/sh
                config="$HOME/.codex/config.toml"
                if grep -q '^\\[mcp_servers.isx\\]' "$config"; then
                  kept=$(sed '/^\\[mcp_servers.isx\\]/,$d' "$config"); printf '%s\\n' "$kept" > "$config"
                fi
                case "$2" in
                  add) printf '[mcp_servers.%s]\\nargs = ["%s"]\\n' "$3" "${9}" >> "$config" ;;
                esac
                """);
        Files.setPosixFilePermissions(codex, PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.setPosixFilePermissions(Files.createFile(bin.resolve("node")), PosixFilePermissions.fromString("rwxr-xr-x"));
        // First on the agent's PATH, as guestPath's is on root's: the base image has no awk (#3396)
        missingAwk(bin);
        return Files.createDirectories(home.resolve(".codex")).resolve("config.toml");
    }

    private static final String CODEX_CUSTOM = "[mcp_servers.custom]\nurl = \"https://mcp.isx.internal/mcp\"\n";
    private static final String CODEX_TIMEOUT = "tool_timeout_sec = " + McpClientRegistration.CALL_TIMEOUT_SECONDS + "\n";

    @Test
    void codexRegistersRepairsAndRemovesOnlyTheCoordinatorEntry() throws Exception {
        var config = installCodex();
        Files.writeString(config, CODEX_CUSTOM);
        start("1");
        assertTrue(agentRuns().isEmpty(), "an old image waits for its bridge");
        var bridge = Files.createDirectories(root.resolve("usr/local/lib/isx")).resolve("mcp-bridge.cjs");
        Files.createFile(bridge);

        start("1");
        assertTrue(agentRuns().getFirst().endsWith("codex mcp add isx -- node --use-openssl-ca " + bridge
                + " --url https://mcp.isx.internal/mcp --header X-Isx-Instance-Secret --header-file "
                + root + "/run/isx/instance-secret"));
        assertTrue(agentRuns().get(1).contains("sh -c "), agentRuns()::toString);
        var registered = CODEX_CUSTOM + "[mcp_servers.isx]\n" + CODEX_TIMEOUT + "args = [\"https://mcp.isx.internal/mcp\"]\n";
        assertEquals(registered, Files.readString(config), "the timeout lands inside the isx table, the custom one untouched");
        start("1");
        assertEquals(2, agentRuns().size(), "an unchanged start runs no agent");

        Files.writeString(config, CODEX_CUSTOM);
        start("1");
        assertEquals(4, agentRuns().size(), "the custom server cannot mask a missing coordinator entry");
        assertEquals(registered, Files.readString(config));

        Files.writeString(config, CODEX_CUSTOM + "[mcp_servers.isx]\nargs = [\"https://mcp.isx.internal/mcp\"]\n");
        start("1");
        assertEquals(6, agentRuns().size(), "an entry whose timeout was lost, by a hand-run add, is repaired");
        assertEquals(registered, Files.readString(config));

        Files.writeString(config, CODEX_CUSTOM + "[mcp_servers.isx]\n" + CODEX_TIMEOUT + "args = [\"https://mcp.isx.internal/mcp2\"]\n");
        start("1");
        assertEquals(8, agentRuns().size(), "an endpoint with a matching prefix needs repair");
        assertEquals(registered, Files.readString(config));

        start("0");
        assertTrue(agentRuns().getLast().endsWith("codex mcp remove isx"));
        assertEquals(CODEX_CUSTOM, Files.readString(config), "the removal leaves nothing of the entry or its timeout");
        start("0");
        assertEquals(9, agentRuns().size());
    }

    /** A timeout that could not be written leaves the marker as it was, so the next start registers again. */
    @Test
    void aCodexTimeoutThatFailsIsTriedAgainOnTheNextStart() throws Exception {
        // Root writes into a read-only directory, so the edit would not fail
        org.junit.jupiter.api.Assumptions.assumeFalse("root".equals(System.getProperty("user.name")), "root ignores the directory's mode");
        var config = installCodex();
        Files.writeString(config, CODEX_CUSTOM);
        Files.createDirectories(root.resolve("usr/local/lib/isx")).resolve("mcp-bridge.cjs").toFile().createNewFile();
        var codexDir = config.getParent();
        // The file stays writable, so the add succeeds; the edit's copy beside it cannot be made
        Files.setPosixFilePermissions(codexDir, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            start("1");
        } finally {
            Files.setPosixFilePermissions(codexDir, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        assertEquals(2, agentRuns().size(), agentRuns()::toString);
        assertFalse(Files.exists(root.resolve("var/lib/isx/mcp-client-registered-codex")));
        assertFalse(Files.readString(config).contains("tool_timeout_sec"));

        start("1");
        assertEquals(4, agentRuns().size());
        assertTrue(Files.readString(config).contains("[mcp_servers.isx]\n" + CODEX_TIMEOUT), Files.readString(config));
        assertTrue(Files.exists(root.resolve("var/lib/isx/mcp-client-registered-codex")));
    }

    @Test
    void aCoordinatorsFirstStartRegistersTheBridgeInAntigravity() throws Exception {
        installAgy(true);
        start("1");

        var text = Files.readString(agyConfig());
        var config = JqValues.parse(text);
        var entry = config.path("mcpServers").path("isx");
        assertEquals("node", entry.path("command").asText());
        assertEquals("[\"" + root + "/usr/local/lib/isx/mcp-bridge.cjs\",\"--url\",\"https://" + ProxyConfig.MCP_DOMAIN + "/mcp\","
                + "\"--header\",\"" + InstanceSecret.HEADER + "\",\"--header-file\",\"" + root + "/run/isx/instance-secret\"]",
                entry.path("args").toJsonString(),
                "the secret is named by its file, never held in the config");
        assertEquals("m", config.path("mcpServers").path("mine").path("command").asText(), "a person's own server stays");
        assertEquals(McpClientRegistration.ANTIGRAVITY_ENTRY_VERSION + "\n", Files.readString(agyMarker()));
        assertEquals(1, agentRuns().size());

        start("1");
        assertEquals(1, agentRuns().size(), "a start that changes nothing runs nothing as the agent");
    }

    @Test
    void aCopysFirstStartRemovesTheAntigravityRegistration() throws Exception {
        installAgy(true);
        start("1");

        start("0");
        var config = JqValues.parse(Files.readString(agyConfig()));
        assertTrue(config.path("mcpServers").path("isx").isMissingNode() || config.path("mcpServers").path("isx").isNull(),
                Files.readString(agyConfig()));
        assertEquals("m", config.path("mcpServers").path("mine").path("command").asText());
        assertFalse(Files.exists(agyMarker()));
    }

    @Test
    void anAntigravityConfigThatIsNotJsonIsLeftAsItIs() throws Exception {
        installAgy(true);
        var commented = "{\n  // a person's note\n  \"mcpServers\": {}\n}\n";
        Files.writeString(agyConfig(), commented);
        start("1");

        assertEquals(commented, Files.readString(agyConfig()));
        assertFalse(Files.exists(agyMarker()), "so the next start tries again");
    }

    @Test
    void anImageWithoutTheBridgeWaitsForARebuild() throws Exception {
        installAgy(false);
        start("1");

        assertEquals(List.of(), agentRuns());
        assertFalse(Files.exists(agyMarker()));
        assertFalse(Files.readString(agyConfig()).contains(ProxyConfig.MCP_DOMAIN));
    }

    /** The workshop server's entry in Claude Code's config, or null without one (#3339). */
    private JqValue claudeWorkshopEntry() throws Exception {
        if (!Files.exists(claudeConfig())) return null;
        var entry = JqValues.parse(Files.readString(claudeConfig())).path("mcpServers").path(McpClientRegistration.WORKSHOP_SERVER_NAME);
        return entry.isMissingNode() ? null : entry;
    }

    @Test
    void aWorkshopInstancesStartRegistersTheWorkshopServerAndNotTheCoordinators() throws Exception {
        installClaude();
        writeBuiltClaudeConfig();
        start("0", "1");

        var entry = claudeWorkshopEntry();
        assertNotNull(entry, Files.readString(claudeConfig()));
        assertEquals("https://" + ProxyConfig.MCP_DOMAIN + "/workshop", entry.path("url").asText());
        assertNull(claudeEntry(), "a workshop instance never gets the coordinator's server");
        assertEquals("x", JqValues.parse(Files.readString(claudeConfig())).path("mcpServers").path("tool").path("command").asText());
        assertTrue(Files.exists(root.resolve("var/lib/isx/mcp-workshop-registered")));
        assertFalse(Files.exists(marker), "nor its marker");

        Files.deleteIfExists(agentRuns);
        start("0", "1");
        assertEquals(List.of(), agentRuns(), "a start that changes nothing costs file tests alone");
    }

    @Test
    void aCopyOfAWorkshopInstanceLosesTheWorkshopServerOnItsFirstStart() throws Exception {
        installClaude();
        writeBuiltClaudeConfig();
        start("0", "1");

        // No copy carries the stamp, so the host says 0, or an older caller says nothing
        start("0", null);
        assertNull(claudeWorkshopEntry(), Files.readString(claudeConfig()));
        assertFalse(Files.exists(root.resolve("var/lib/isx/mcp-workshop-registered")));
        assertEquals("x", JqValues.parse(Files.readString(claudeConfig())).path("mcpServers").path("tool").path("command").asText());
    }

    @Test
    void theTwoServersAreReconciledApart() throws Exception {
        installClaude();
        writeBuiltClaudeConfig();
        start("1", "0");
        assertNotNull(claudeEntry());

        // A coordinator's start that says it holds no workshop leaves the coordinator's entry alone
        start("1", "0");
        assertNotNull(claudeEntry());
        assertNull(claudeWorkshopEntry());
        assertEquals(List.of(), calls());
    }

    @Test
    void aWorkshopInstanceRegistersTheWorkshopServerInPiAndOpencode() throws Exception {
        installPi();
        installOpencode();
        start("0", "1");

        assertTrue(piCalls().stream().anyMatch(c -> c.startsWith("mcp add " + McpClientRegistration.WORKSHOP_SERVER_NAME
                + " --url https://" + ProxyConfig.MCP_DOMAIN + "/workshop ")), piCalls().toString());
        var config = JqValues.parse(Files.readString(opencodeConfig()));
        var entry = config.path("mcp").path(McpClientRegistration.WORKSHOP_SERVER_NAME);
        assertEquals("https://" + ProxyConfig.MCP_DOMAIN + "/workshop", entry.path("url").asText(), Files.readString(opencodeConfig()));
        assertTrue(config.path("mcp").path("isx").isMissingNode());

        start("0", "0");
        config = JqValues.parse(Files.readString(opencodeConfig()));
        assertTrue(config.path("mcp").path(McpClientRegistration.WORKSHOP_SERVER_NAME).isMissingNode(), Files.readString(opencodeConfig()));
        assertEquals("local", config.path("mcp").path("mine").path("type").asText());
        assertTrue(piCalls().contains("mcp remove " + McpClientRegistration.WORKSHOP_SERVER_NAME + "|0"), piCalls().toString());
    }

    @Test
    void antigravityWaitsForALongCallToEitherServer() throws Exception {
        installAgy(true);
        for (var grant : List.of(List.of("1", "0", McpClientRegistration.SERVER_NAME),
                List.of("0", "1", McpClientRegistration.WORKSHOP_SERVER_NAME))) {
            start(grant.get(0), grant.get(1));
            var entry = JqValues.parse(Files.readString(agyConfig())).path("mcpServers").path(grant.get(2));
            assertEquals(McpClientRegistration.CALL_TIMEOUT_SECONDS, entry.path("timeoutSeconds").asInt(-1), entry.toString());
        }
    }
}
