package dev.incusspawn.command;

import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code isx mcp register} (#2189): one command registers {@code isx mcp} with Claude Code,
 * Codex or opencode, under {@code sg incus-admin} where that helps, and plain where {@code sg} is missing.
 */
class McpRegisterCommandTest {

    static final String ISX = "/home/u/.local/bin/isx";

    /** The host stubbed: a fixed form, which commands exist, what each run answers. */
    static final class Host extends McpCommand.Registrar {
        final List<List<String>> ran = new ArrayList<>();
        final List<File> directories = new ArrayList<>();
        int removeExit = 1;
        int addExit = 0;
        int timeoutExit = 0;
        boolean installed = true;
        boolean socketDenied = false;

        Host(McpLaunch.Form form) {
            launch = new McpLaunch() {
                @Override
                Form form() {
                    return form;
                }

                @Override
                boolean sessionRefused(Form form) {
                    return form == Form.PLAIN_WITHOUT_SG && socketDenied;
                }
            };
        }

        @Override
        boolean hasCommand(String command) {
            return installed;
        }

        @Override
        Ran run(List<String> command, File directory) {
            ran.add(command);
            directories.add(directory);
            if (command.getFirst().equals("sh")) return new Ran(timeoutExit, "");
            return command.contains("remove") ? new Ran(removeExit, "") : new Ran(addExit, addExit == 0 ? "" : "boom\n");
        }
    }

    @Test
    void claudeIsRegisteredUnderSgWhenTheHostHasIt() {
        var host = new Host(McpLaunch.Form.SG);
        var recorded = RecordingOutput.during(() -> assertEquals(0, host.register("claude", ISX)));
        assertEquals(List.of(
                List.of("claude", "mcp", "remove", "--scope", "user", "isx"),
                List.of("claude", "mcp", "remove", "--scope", "local", "isx"),
                List.of("claude", "mcp", "add", "--scope", "user", "isx", "--", "sg", "incus-admin", "-c", "exec " + ISX + " mcp")),
                host.ran);
        assertTrue(recorded.events(RecordingOutput.Kind.WARN).isEmpty(), recorded::toString);
    }

    /** Codex's add cannot set its call timeout, so the instance's edit of its config.toml follows it. */
    @Test
    void codexGetsTheSameLaunchThroughItsOwnCliAndThenItsTimeout() {
        var host = new Host(McpLaunch.Form.SG);
        var recorded = RecordingOutput.during(() -> assertEquals(0, host.register("codex", ISX)));
        assertEquals(List.of(
                List.of("codex", "mcp", "remove", "isx"),
                List.of("codex", "mcp", "add", "isx", "--", "sg", "incus-admin", "-c", "exec " + ISX + " mcp"),
                List.of("sh", "-c", dev.incusspawn.proxy.McpClientRegistration.CODEX_TOOL_TIMEOUT_SCRIPT)),
                host.ran);
        assertTrue(recorded.events(RecordingOutput.Kind.WARN).isEmpty(), recorded::toString);
    }

    @Test
    void aCodexTimeoutThatCouldNotBeSetIsSaidPlainly() {
        var host = new Host(McpLaunch.Form.SG);
        host.timeoutExit = 1;
        var recorded = RecordingOutput.during(() -> assertEquals(0, host.register("codex", ISX)));
        var warnings = recorded.events(RecordingOutput.Kind.WARN);
        assertEquals(1, warnings.size(), recorded::toString);
        assertTrue(warnings.toString().contains("tool_timeout_sec = 86400"), warnings::toString);
    }

    @Test
    void onlyCodexGetsATimeoutStep() {
        for (var agent : new String[] {"claude", "opencode"}) {
            var host = new Host(McpLaunch.Form.SG);
            RecordingOutput.during(() -> assertEquals(0, host.register(agent, ISX)));
            assertTrue(host.ran.stream().noneMatch(c -> c.getFirst().equals("sh")), host.ran::toString);
        }
    }

    /** The edit, run here against a config.toml in Codex's layout, as Codex finds it through CODEX_HOME. */
    @Test
    void theTimeoutEditLandsInTheIsxTableOnce(@org.junit.jupiter.api.io.TempDir java.nio.file.Path codexHome,
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path dotfiles) throws Exception {
        // A symlink, as a dotfiles manager keeps it: the edit writes through it and leaves it a link
        var config = java.nio.file.Files.createSymbolicLink(codexHome.resolve("config.toml"), dotfiles.resolve("codex.toml"));
        var table = "[mcp_servers.isx]\ncommand = \"node\"\n";
        java.nio.file.Files.writeString(config, "[mcp_servers.custom]\nurl = \"u\"\n\n" + table);
        // A config that may hold a token is kept private: the copy renamed over it has its mode
        var owner = java.nio.file.attribute.PosixFilePermissions.fromString("rw-------");
        java.nio.file.Files.setPosixFilePermissions(config, owner);
        for (int i = 0; i < 2; i++) {
            var pb = new ProcessBuilder("sh", "-c", dev.incusspawn.proxy.McpClientRegistration.CODEX_TOOL_TIMEOUT_SCRIPT);
            pb.environment().put("CODEX_HOME", codexHome.toString());
            assertEquals(0, pb.inheritIO().start().waitFor());
        }
        assertEquals("[mcp_servers.custom]\nurl = \"u\"\n\n[mcp_servers.isx]\ntool_timeout_sec = 86400\ncommand = \"node\"\n",
                java.nio.file.Files.readString(config));
        assertEquals(owner, java.nio.file.Files.getPosixFilePermissions(config), "the mode is kept");
        java.nio.file.Files.writeString(config, "[mcp_servers.custom]\n");
        var pb = new ProcessBuilder("sh", "-c", dev.incusspawn.proxy.McpClientRegistration.CODEX_TOOL_TIMEOUT_SCRIPT);
        pb.environment().put("CODEX_HOME", codexHome.toString());
        assertNotEquals(0, pb.inheritIO().start().waitFor(), "a config without the table fails");
        assertEquals("[mcp_servers.custom]\n", java.nio.file.Files.readString(config));
        assertTrue(java.nio.file.Files.isSymbolicLink(config), "the link is kept");
        try (var left = java.nio.file.Files.list(codexHome)) {
            assertEquals(List.of(config), left.toList(), "no temporary file is left behind");
        }
        try (var left = java.nio.file.Files.list(dotfiles)) {
            assertEquals(List.of(dotfiles.resolve("codex.toml")), left.toList(), "no temporary file is left beside the target");
        }
    }

    /**
     * opencode's add replaces an existing entry, so nothing is removed first (#2214), and it runs
     * from the home directory, since it rewrites the opencode.json of the directory it runs in.
     */
    @Test
    void opencodeGetsTheSameLaunchThroughItsOwnCli() {
        var host = new Host(McpLaunch.Form.SG);
        RecordingOutput.during(() -> assertEquals(0, host.register("opencode", ISX)));
        assertEquals(List.of(
                List.of("opencode", "mcp", "add", "isx", "--", "sg", "incus-admin", "-c", "exec " + ISX + " mcp")),
                host.ran);
        assertEquals(List.of(dev.incusspawn.Environment.home().toFile()), host.directories);
    }

    /** Sanne on #2189: sg is a safeguard, never a requirement. */
    @Test
    void withoutSgTheRegistrationIsPlainAndStillSucceeds() {
        var host = new Host(McpLaunch.Form.PLAIN_WITHOUT_SG);
        var recorded = RecordingOutput.during(() -> assertEquals(0, host.register("claude", ISX)));
        assertEquals(List.of("claude", "mcp", "add", "--scope", "user", "isx", "--", ISX, "mcp"), host.ran.getLast());
        assertTrue(recorded.events(RecordingOutput.Kind.WARN).isEmpty(), "a session that has the group needs no new login");
    }

    @Test
    void withoutSgASessionTheSocketRefusesIsToldToLogInAgain() {
        var host = new Host(McpLaunch.Form.PLAIN_WITHOUT_SG);
        host.socketDenied = true;
        var recorded = RecordingOutput.during(() -> assertEquals(0, host.register("claude", ISX)));
        assertEquals(1, recorded.events(RecordingOutput.Kind.WARN).size(), recorded::toString);
    }

    @Test
    void aFailedAddFailsAndNamesTheCommandToRunByHand() {
        var host = new Host(McpLaunch.Form.SG);
        host.addExit = 1;
        var recorded = RecordingOutput.during(() -> assertEquals(1, host.register("claude", ISX)));
        var error = recorded.events(RecordingOutput.Kind.ERROR);
        assertEquals(1, error.size());
        assertTrue(error.getFirst().toString().contains("claude mcp add --scope user isx -- sg incus-admin -c 'exec " + ISX + " mcp'"),
                error.toString());
    }

    @Test
    void anAgentIsxCannotRegisterWithRunsNothingAndPointsAtTheEntry() {
        for (var agent : new String[] {null, "gemini-cli"}) {
            var host = new Host(McpLaunch.Form.SG);
            var recorded = RecordingOutput.during(() -> assertEquals(1, host.register(agent, ISX)));
            assertEquals(List.of(), host.ran);
            assertTrue(recorded.events(RecordingOutput.Kind.ERROR).toString().contains("isx mcp config"), recorded::toString);
        }
    }

    @Test
    void aMissingClientOrIsxRunsNothing() {
        var host = new Host(McpLaunch.Form.SG);
        host.installed = false;
        RecordingOutput.during(() -> assertEquals(1, host.register("codex", ISX)));
        var noIsx = new Host(McpLaunch.Form.SG);
        RecordingOutput.during(() -> assertEquals(1, noIsx.register("claude", null)));
        assertEquals(List.of(), host.ran);
        assertEquals(List.of(), noIsx.ran);
    }

    /** Init's registration, its advice and its plan name the command register runs (#2189). */
    @Test
    void initNamesTheSameClaudeCommand() {
        var launch = McpLaunch.command(ISX, McpLaunch.Form.SG);
        assertEquals(McpCommand.Client.CLAUDE.addCommand(launch), InitCommand.claudeMcpAddCommand(launch));
        assertEquals("claude mcp add --scope user isx -- sg incus-admin -c 'exec " + ISX + " mcp'",
                McpLaunch.display(InitCommand.claudeMcpAddCommand(launch)));
    }

    @Test
    void aPathTheShellWouldSplitIsQuotedInsideSgsCommand() {
        assertEquals(List.of("sg", "incus-admin", "-c", "exec '/opt/my isx/isx' mcp"),
                McpLaunch.command("/opt/my isx/isx", McpLaunch.Form.SG));
        assertEquals("sg incus-admin -c 'exec <path to isx> mcp'",
                McpLaunch.display(McpLaunch.command(McpLaunch.PLACEHOLDER, McpLaunch.Form.SG)));
    }

    @Test
    void theFormFollowsTheGroupAndSg() {
        if (!dev.incusspawn.Platform.isLinux()) {
            assertEquals(McpLaunch.Form.PLAIN, launch(true, true).form());
            return;
        }
        assertEquals(McpLaunch.Form.SG, launch(true, true).form());
        assertEquals(McpLaunch.Form.PLAIN_WITHOUT_SG, launch(true, false).form());
        assertEquals(McpLaunch.Form.PLAIN, launch(false, true).form());
    }

    private static McpLaunch launch(boolean inGroup, boolean hasSg) {
        return new McpLaunch() {
            @Override
            boolean inGroup() {
                return inGroup;
            }

            @Override
            boolean hasSg() {
                return hasSg;
            }
        };
    }
}
