package dev.incusspawn.command;

import io.hyperfoil.tools.jjq.value.JqString;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Doctor's check for an MCP client whose {@code isx} entry runs an isx that is gone (#3563), on made-up homes. */
class McpEntryProbeTest {

    @TempDir
    Path home;

    private final Map<String, String> env = new HashMap<>();
    private Path isx;

    @BeforeEach
    void clientsAndAnInstalledIsx() throws IOException {
        for (var command : List.of("claude", "codex", "opencode")) executable("bin/" + command);
        isx = executable("new place/isx");
    }

    private Path executable(String relative) throws IOException {
        var file = write(relative, "#!/bin/sh\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
        return file;
    }

    private Path write(String relative, String content) throws IOException {
        var file = home.resolve(relative);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, content);
    }

    private String gone() {
        return home.resolve("it's gone/isx").toString();
    }

    private List<DoctorCommand.Finding> findings() {
        return DoctorCommand.mcpEntryFindings(McpEntryProbe.gone(
                new HostAgentProbe.Host(home, env, List.of(home.resolve("bin"))), home.resolve("project")));
    }

    private static String json(String text) {
        return JqString.of(text).toJsonString();
    }

    /** Claude Code's settings with an {@code isx} entry that runs {@code launch}. */
    static String claudeEntry(List<String> launch) {
        return "{\"mcpServers\": {\"isx\": {\"type\": \"stdio\", \"command\": " + json(launch.getFirst())
                + ", \"args\": [" + String.join(", ", launch.stream().skip(1).map(McpEntryProbeTest::json).toList()) + "]}}}";
    }

    private void assertReported(String agent, String file, String command) {
        var found = findings();
        assertEquals(1, found.size(), found.toString());
        var finding = found.getFirst();
        assertEquals(DoctorCommand.Status.WARN, finding.status());
        assertTrue(finding.detail().contains(file) && finding.detail().contains(gone()), finding.detail());
        assertTrue(finding.label().endsWith(agent), finding.label());
        assertTrue(finding.remediation().description().contains("'" + command + "'"), finding.remediation().description());
        assertNull(finding.remediation().action(), "doctor only reports");
    }

    @Test
    void claudeCodesEntryIsReportedInBothFormsAndNotWhenItsIsxIsThere() throws IOException {
        for (var form : McpLaunch.Form.values()) {
            write(".claude.json", claudeEntry(McpLaunch.command(gone(), form)));
            assertReported("Claude Code", "~/.claude.json", "isx mcp register claude");
            write(".claude.json", claudeEntry(McpLaunch.command(isx.toString(), form)));
            assertEquals(List.of(), findings(), form::toString);
        }
    }

    @Test
    void theLocalScopeOfTheDirectoryIsRead() throws IOException {
        write(".claude.json", "{\"projects\": {" + json(home.resolve("project").toString()) + ": "
                + claudeEntry(List.of(gone(), "mcp")) + "}}");
        assertReported("Claude Code", "~/.claude.json", "isx mcp register claude");
    }

    /** An entry a person wrote is theirs, as long as what it runs is there or cannot be told. */
    @Test
    void anEntryWrittenByHandIsLeftAlone() throws IOException {
        var wrapper = executable("my-wrapper").toString();
        for (var launch : List.of(List.of(wrapper, "mcp"), List.of("isx", "mcp"), List.of("/${ISX_HOME}/isx", "mcp"),
                List.of("sg", "incus-admin", "-c", "cd /nowhere && isx mcp"))) {
            write(".claude.json", claudeEntry(launch));
            assertEquals(List.of(), findings(), launch::toString);
        }
        write(".claude.json", "{\"mcpServers\": {\"isx\": {\"type\": \"http\", \"url\": \"https://mcp.isx.internal/mcp\"}}}");
        assertEquals(List.of(), findings());
    }

    @Test
    void codexsEntryIsReportedInBothForms() throws IOException {
        env.put("CODEX_HOME", home.resolve("codex-home").toString());
        for (var form : McpLaunch.Form.values()) {
            for (var path : List.of(gone(), isx.toString())) {
                var launch = McpLaunch.command(path, form);
                write("codex-home/config.toml", "model = \"m\"\n\n[mcp_servers.other]\ncommand = \"/nowhere/other\"\n\n"
                        + "[mcp_servers.isx]\ncommand = " + json(launch.getFirst()) + "\nargs = ["
                        + String.join(", ", launch.stream().skip(1).map(McpEntryProbeTest::json).toList())
                        + "]\ntool_timeout_sec = 86400\n\n[mcp_servers.last]\ncommand = \"/nowhere/last\"\n");
                if (path.equals(gone())) assertReported("Codex", "~/codex-home/config.toml", "isx mcp register codex");
                else assertEquals(List.of(), findings(), form::toString);
            }
        }
    }

    /** With Windows line endings too, isx's table ends where the next one starts. */
    @Test
    void anotherCodexServersCommandIsNotTakenForIsxs() throws IOException {
        write(".codex/config.toml", "[mcp_servers.isx]\r\nurl = \"https://mcp.isx.internal/mcp\"\r\n\r\n"
                + "[mcp_servers.last]\r\ncommand = \"/nowhere/last\"\r\n");
        assertEquals(List.of(), findings());
    }

    /** What Codex's own {@code mcp add} writes for an argument with both kinds of quote. */
    @Test
    void codexsTripleQuotedArgumentIsRead() throws IOException {
        write(".codex/config.toml", "[mcp_servers.isx]\ncommand = \"sg\"\nargs = [\"incus-admin\", \"-c\", \"\"\""
                + McpLaunch.command(gone(), McpLaunch.Form.SG).getLast() + "\"\"\"]\n");
        assertReported("Codex", "~/.codex/config.toml", "isx mcp register codex");
    }

    /** opencode's {@code mcp add} writes opencode.json, which an entry in opencode.jsonc overrides. */
    @Test
    void anOpencodeEntryThatRegisteringWouldNotReplaceIsToBeRemovedFirst() throws IOException {
        write(".config/opencode/opencode.json", "{\"mcp\": {\"isx\": {\"command\": [" + json(isx.toString()) + ", \"mcp\"]}}}");
        write(".config/opencode/opencode.jsonc", "{\"mcp\": {\"isx\": {\"command\": [" + json(gone()) + ", \"mcp\"]}}}");
        assertReported("opencode", "~/.config/opencode/opencode.jsonc", "isx mcp register opencode");
        assertTrue(findings().getFirst().remediation().description()
                .startsWith("Remove the 'isx' entry from ~/.config/opencode/opencode.jsonc, then run "));

        // The other way round, the entry opencode uses works, or is turned off
        write(".config/opencode/opencode.json", "{\"mcp\": {\"isx\": {\"command\": [" + json(gone()) + ", \"mcp\"]}}}");
        for (var used : List.of("\"command\": [" + json(isx.toString()) + ", \"mcp\"]", "\"enabled\": false")) {
            write(".config/opencode/opencode.jsonc", "{\"mcp\": {\"isx\": {" + used + "}}}");
            assertEquals(List.of(), findings(), used);
        }
    }

    @Test
    void aLongArgumentInCodexsEntryIsRead() throws IOException {
        write(".codex/config.toml", "[mcp_servers.isx]\ncommand = " + json(gone()) + "\nargs = [\"mcp\", \""
                + "x".repeat(100_000) + "\"]\n");
        assertReported("Codex", "~/.codex/config.toml", "isx mcp register codex");
    }

    @Test
    void opencodesEntryIsReportedFromSettingsWithComments() throws IOException {
        for (var form : McpLaunch.Form.values()) {
            for (var path : List.of(gone(), isx.toString())) {
                write(".config/opencode/opencode.jsonc", "{\n  // mine\n  \"$schema\": \"https://opencode.ai/config.json\", /* a\n b */\n"
                        + "  \"mcp\": {\"isx\": {\"type\": \"local\", \"command\": ["
                        + String.join(", ", McpLaunch.command(path, form).stream().map(McpEntryProbeTest::json).toList())
                        + "],}},\n}\n");
                if (path.equals(gone())) {
                    assertReported("opencode", "~/.config/opencode/opencode.jsonc", "isx mcp register opencode");
                } else {
                    assertEquals(List.of(), findings(), form::toString);
                }
            }
        }
    }

    /** {@code isx mcp register} needs the client's command, so advising it for one that is not installed helps nobody. */
    @Test
    void aClientNotInstalledOrUnreadableIsNotReported() throws IOException {
        write(".claude.json", claudeEntry(List.of(gone(), "mcp")));
        Files.delete(home.resolve("bin/claude"));
        write(".config/opencode/opencode.json", "{not json");
        assertEquals(List.of(), findings());
    }
}
