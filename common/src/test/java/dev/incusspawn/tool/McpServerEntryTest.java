package dev.incusspawn.tool;

import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** A tool's {@code mcp:} entries (#2206): how they are read, refused, and rendered for each agent. */
class McpServerEntryTest {

    private static ToolDef def(String yaml) throws Exception {
        return ToolDef.loadFromStream(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    }

    private static final McpServer STDIO = new McpServer("jasolo", "Java sources",
            List.of("java", "-jar", "/opt/jasolo/jasolo.jar"), Map.of("JASOLO_GIT_ROOTS", "/home/agentuser/q"), null, null);
    private static final McpServer HTTP = new McpServer("atlassian", null, List.of(), Map.of(),
            "https://mcp.atlassian.com/v2/mcp", "ATLASSIAN_MCP_AUTH");

    @Test
    void anEntryIsReadWithItsParametersSubstituted() throws Exception {
        var tool = def("""
                name: t
                parameters:
                  roots: { type: string, default: "${isx_repo_paths}" }
                mcp:
                  - name: s
                    command: [srv, --root, "${param_roots}", "--all=${isx_repo_paths}"]
                    env: { ROOTS: "${param_roots}", EMPTY: "" }
                """);
        assertEquals(List.of(), tool.unknownKeyWarnings());
        var setup = new YamlToolSetup(tool);
        var resolved = ParameterResolver.resolve(setup.parameters(), Map.of()).resolvedValues();
        var server = setup.mcpServers(resolved).getFirst().expandRepos(List.of("/home/agentuser/a", "/home/agentuser/b"));
        // An argument that is the placeholder alone becomes one argument per path; within one, the paths are comma-separated
        assertEquals(List.of("srv", "--root", "/home/agentuser/a", "/home/agentuser/b", "--all=/home/agentuser/a,/home/agentuser/b"),
                server.command());
        // An empty value is a variable not set
        assertEquals(Map.of("ROOTS", "/home/agentuser/a,/home/agentuser/b"), server.env());
    }

    @Test
    void aWholeArgumentOfNoRepositoriesIsDropped() throws Exception {
        var tool = def("""
                name: t
                mcp:
                  - name: s
                    command: [srv, "${isx_repo_paths}"]
                    env: { ROOTS: "${isx_repo_paths}" }
                """);
        var server = new YamlToolSetup(tool).mcpServers(Map.of()).getFirst().expandRepos(List.of());
        assertEquals(List.of("srv"), server.command());
        assertEquals(Map.of(), server.env());
    }

    @Test
    void theProgramIsNeverSplitIntoPaths() throws Exception {
        var tool = def("name: t\nmcp:\n  - name: s\n    command: [\"${isx_repo_paths}\"]\n");
        var server = new YamlToolSetup(tool).mcpServers(Map.of()).getFirst().expandRepos(List.of());
        assertEquals(List.of(""), server.command());
    }

    @Test
    void theEntriesAreInTheFingerprint() throws Exception {
        var one = def("name: t\nmcp:\n  - name: s\n    command: [a]\n");
        var other = def("name: t\nmcp:\n  - name: s\n    command: [b]\n");
        assertNotEquals(one.contentFingerprint(), other.contentFingerprint());
    }

    @Test
    void anEntryThatCannotBeRegisteredRefusesTheTool() throws Exception {
        for (var entry : List.of(
                "  - name: Bad Name\n    command: [a]",
                "  - name: isx\n    command: [a]",
                "  - name: s",
                "  - name: s\n    command: [a]\n    url: https://x",
                "  - name: s\n    url: http://x",
                "  - name: s\n    url: https://x\n    env: { A: b }",
                "  - name: s\n    command: [a]\n    bearer-token-env: T",
                "  - name: s\n    url: https://x\n    bearer-token-env: 'not a name'",
                "  - name: s\n    command: [a]\n    env: { 'A B': c }",
                "  - name: s\n    command: [a]\n    env: { API_TOKEN: c }",
                "  - name: s\n    command: [a]\n  - name: s\n    command: [b]")) {
            var tool = def("name: t\nmcp:\n" + entry + "\n");
            assertNotNull(ToolDefValidator.refusal(tool), entry);
        }
        assertNull(ToolDefValidator.refusal(def("name: t\nmcp:\n  - name: s\n    command: [a]\n    env: { ROOTS: x }\n")));
    }

    @Test
    void aBearerTokenComesOnlyFromTheToolsOwnProofPlaceholder() throws Exception {
        var proxied = """
                name: t
                env:
                  - name: T_AUTH
                    value: t-placeholder
                proxy:
                  config-namespace: t
                  placeholders:
                    - env: T_AUTH
                      prefix: t-
                  configuration:
                    token: { config-path: token, description: d, secret: true }
                  auth:
                    - domains: [mcp.example.com]
                      type: bearer
                      token: "${token}"
                mcp:
                  - name: s
                    url: https://mcp.example.com/mcp
                    bearer-token-env: %s
                """;
        assertNull(ToolDefValidator.refusal(def(proxied.formatted("T_AUTH"))));
        // A variable no start fills with a proof: an agent would send whatever it holds, unchecked
        var refused = ToolDefValidator.refusal(def(proxied.formatted("OTHER_TOKEN")));
        assertNotNull(refused);
        assertTrue(refused.contains("is not one of the tool's proxy.placeholders"), refused);
        assertNotNull(ToolDefValidator.refusal(def("name: t\nmcp:\n  - name: s\n    url: https://x\n    bearer-token-env: T\n")),
                "a tool with no proxy entry has no placeholder to name");
        // A proof sent to a host the proxy does not inject for is never checked
        var elsewhere = ToolDefValidator.refusal(def(proxied.formatted("T_AUTH")
                .replace("url: https://mcp.example.com/mcp", "url: https://other.example.net/mcp")));
        assertNotNull(elsewhere);
        assertTrue(elsewhere.contains("none of the tool's proxy.auth domains"), elsewhere);
        // A declared placeholder the tool does not export is never filled with a proof
        assertNotNull(ToolDefValidator.refusal(def(proxied.formatted("T_AUTH")
                .replace("env:\n  - name: T_AUTH\n    value: t-placeholder\n", ""))));
    }

    @Test
    void theBuiltInsDeclareServersEveryAgentCanTake() throws Exception {
        for (var name : List.of("jasolo", "atlassian-mcp")) {
            try (var is = getClass().getClassLoader().getResourceAsStream("tools/" + name + ".yaml")) {
                var tool = ToolDef.loadFromStream(is);
                assertNull(ToolDefValidator.refusal(tool), name);
                assertFalse(tool.getMcp().isEmpty(), name);
            }
        }
    }

    /** A tool that may put a command on the PATH stays among the installed tools (#2373). */
    @Test
    void onlyAToolWithNoCommandIsServersAlone() throws Exception {
        for (var name : List.of("jasolo", "atlassian-mcp")) {
            try (var is = getClass().getClassLoader().getResourceAsStream("tools/" + name + ".yaml")) {
                assertTrue(new YamlToolSetup(ToolDef.loadFromStream(is)).onlyMcpServers(), name);
            }
        }
        var server = "mcp:\n  - name: s\n    command: [s]\n";
        for (var installs : List.of("packages: [s]\n", "run: [npm install -g s]\n",
                "files:\n  - path: /usr/local/bin/s\n    content: x\n",
                "downloads:\n  - url: https://x/s\n    destination_file: /usr/local/bin/s\n",
                "downloads:\n  - url: https://x/s.tgz\n    extract: /opt\n    links: { /opt/s/s: /usr/local/bin/s }\n",
                "downloads:\n  - url: https://x/s.tgz\n    extract: /opt/s\n"
                        + "env:\n  - name: PATH\n    value: /opt/s/bin\n    strategy: prepend\n    separator: \":\"\n")) {
            assertFalse(new YamlToolSetup(def("name: t\n" + installs + server)).onlyMcpServers(), installs);
        }
        assertFalse(new YamlToolSetup(def("name: t\n")).onlyMcpServers(), "a tool with no server");
    }

    @Test
    void claudeGetsItsAddJsonEntryAfterARemoval() {
        var json = (JqObject) JqValues.parseStrict(McpClients.claudeJson(STDIO));
        assertEquals("""
                {"type":"stdio","command":"java","args":["-jar","/opt/jasolo/jasolo.jar"],"env":{"JASOLO_GIT_ROOTS":"/home/agentuser/q"}}""",
                json.toJsonString());
        // The token is read from the variable before each request, never written into the entry
        assertEquals("""
                {"type":"http","url":"https://mcp.atlassian.com/v2/mcp","headersHelper":"printf '{\\"Authorization\\":\\"Bearer %s\\"}' \\"$ATLASSIAN_MCP_AUTH\\""}""",
                McpClients.claudeJson(HTTP));
        var script = McpClients.CLAUDE.addScript(STDIO);
        assertTrue(script.startsWith("{ claude mcp remove --scope user 'jasolo' >/dev/null 2>&1 || true; } && claude mcp add-json --scope user 'jasolo' "),
                script);
    }

    @Test
    void codexAndPiGetTheirOwnAddArguments() {
        assertEquals("'codex' 'mcp' 'add' 'jasolo' '--env' 'JASOLO_GIT_ROOTS=/home/agentuser/q' '--' 'java' '-jar' '/opt/jasolo/jasolo.jar' >/dev/null",
                McpClients.CODEX.addScript(STDIO));
        assertEquals("'codex' 'mcp' 'add' 'atlassian' '--url' 'https://mcp.atlassian.com/v2/mcp' '--bearer-token-env-var' 'ATLASSIAN_MCP_AUTH' >/dev/null",
                McpClients.CODEX.addScript(HTTP));
        // Direct, as Claude Code declares the tools to the model
        assertEquals("'pi' 'mcp' 'add' 'jasolo' '--env' 'JASOLO_GIT_ROOTS=/home/agentuser/q' '--exposure' 'direct' '--description' 'Java sources' '--' 'java' '-jar' '/opt/jasolo/jasolo.jar' >/dev/null",
                McpClients.PI.addScript(STDIO));
        assertEquals("'pi' 'mcp' 'add' 'atlassian' '--url' 'https://mcp.atlassian.com/v2/mcp' '--bearer-token-env-var' 'ATLASSIAN_MCP_AUTH' '--exposure' 'direct' >/dev/null",
                McpClients.PI.addScript(HTTP));
    }

    /** A declared {@code call-timeout} (#3221): read as a duration, refused outside its bounds, part of the fingerprint. */
    @Test
    void aCallTimeoutIsReadRefusedOutsideItsBoundsAndFingerprinted() throws Exception {
        var tool = def("name: t\nmcp:\n  - name: s\n    command: [a]\n    call-timeout: 30m\n");
        assertEquals(List.of(), tool.unknownKeyWarnings());
        assertNull(ToolDefValidator.refusal(tool));
        assertEquals(java.time.Duration.ofMinutes(30), new YamlToolSetup(tool).mcpServers(Map.of()).getFirst().callTimeout());
        assertNull(new YamlToolSetup(def("name: t\nmcp:\n  - name: s\n    command: [a]\n")).mcpServers(Map.of()).getFirst().callTimeout(),
                "without the key each agent keeps its own default");
        assertNotEquals(def("name: t\nmcp:\n  - name: s\n    command: [a]\n").contentFingerprint(), tool.contentFingerprint());
        assertEquals(java.time.Duration.ofDays(1), McpServer.parseCallTimeout("1d"));
        for (var bad : List.of("0", "30", "2d", "25h", "-5m", "1.5h", "soon")) {
            var refused = ToolDefValidator.refusal(def("name: t\nmcp:\n  - name: s\n    command: [a]\n    call-timeout: \"" + bad + "\"\n"));
            assertNotNull(refused, bad);
            assertTrue(refused.contains("call-timeout"), refused);
        }
        // A bare YAML number, which has no unit
        assertNotNull(ToolDefValidator.refusal(def("name: t\nmcp:\n  - name: s\n    command: [a]\n    call-timeout: 60\n")));
    }

    /**
     * Codex ends a call at its own default unless the server's table says otherwise, and
     * {@code codex mcp add} cannot say it (#3221): the add is followed by the edit that writes
     * {@code tool_timeout_sec} into that server's table alone.
     */
    @Test
    void codexGetsTheCallTimeoutInTheServersOwnTable(@org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        var timed = new McpServer(STDIO.name(), STDIO.description(), STDIO.command(), STDIO.env(), null, null,
                java.time.Duration.ofMinutes(30));
        var script = McpClients.CODEX.addScript(timed);
        assertTrue(script.startsWith(McpClients.CODEX.addScript(STDIO) + " && sh -c "), script);
        assertTrue(script.contains("tool_timeout_sec = 1800"), script);

        var config = home.resolve("config.toml");
        var before = "[mcp_servers.other]\ncommand = \"o\"\n\n[mcp_servers.jasolo]\ncommand = \"java\"\n";
        java.nio.file.Files.writeString(config, before);
        var edited = "[mcp_servers.other]\ncommand = \"o\"\n\n[mcp_servers.jasolo]\ntool_timeout_sec = 1800\ncommand = \"java\"\n";
        assertEquals(0, codexEdit(home, "jasolo"));
        assertEquals(edited, java.nio.file.Files.readString(config));
        assertEquals(0, codexEdit(home, "jasolo"), "a table that has the key is left as it is");
        assertEquals(edited, java.nio.file.Files.readString(config));
        // Another table's key, a subtable's included, is not this one's
        var others = "[mcp_servers.other]\ntool_timeout_sec = 5\n[mcp_servers.jasolo]\ncommand = \"java\"\n"
                + "[mcp_servers.jasolo.env]\ntool_timeout_sec = 9\n";
        java.nio.file.Files.writeString(config, others);
        assertEquals(0, codexEdit(home, "jasolo"));
        assertEquals(others.replace("[mcp_servers.jasolo]\n", "[mcp_servers.jasolo]\ntool_timeout_sec = 1800\n"),
                java.nio.file.Files.readString(config));
        assertEquals(1, codexEdit(home, "absent"), "a file without the table fails");
        assertEquals(others.replace("[mcp_servers.jasolo]\n", "[mcp_servers.jasolo]\ntool_timeout_sec = 1800\n"),
                java.nio.file.Files.readString(config), "and changes nothing");
    }

    /**
     * Run Codex's timeout edit of server {@code name} on {@code codexHome}'s config, behind an
     * {@code awk} that fails as a missing command does: the Fedora base image has none (#3396).
     */
    private static int codexEdit(java.nio.file.Path codexHome, String name) throws Exception {
        var bin = java.nio.file.Files.createDirectories(codexHome.resolve("bin"));
        var awk = bin.resolve("awk");
        java.nio.file.Files.writeString(awk, "#!/bin/sh\nexit 127\n");
        java.nio.file.Files.setPosixFilePermissions(awk, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        var edit = new ProcessBuilder("sh", "-c", McpClients.codexToolTimeoutScript(name, 1800));
        edit.environment().put("CODEX_HOME", codexHome.toString());
        edit.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        return edit.start().waitFor();
    }

    /**
     * Every agent has a per-server call timeout of its own (#3221): Claude Code, opencode, Gemini
     * CLI, Bob Shell and Copilot in milliseconds, Antigravity CLI and Pi in seconds. An entry
     * without one carries no key, so each agent keeps its default.
     */
    @Test
    void everyAgentGetsTheCallTimeoutInItsOwnForm() {
        var timeout = java.time.Duration.ofMinutes(30);
        var stdio = new McpServer(STDIO.name(), STDIO.description(), STDIO.command(), STDIO.env(), null, null, timeout);
        var http = new McpServer(HTTP.name(), null, List.of(), Map.of(), HTTP.url(), HTTP.bearerTokenEnv(), timeout);
        java.util.function.Function<JqObject, String> timeoutOf = entry -> String.valueOf(entry.get("timeout"));

        assertEquals("1800000", timeoutOf.apply((JqObject) JqValues.parseStrict(McpClients.claudeJson(stdio))));
        assertEquals("1800000", timeoutOf.apply((JqObject) JqValues.parseStrict(McpClients.claudeJson(http))));
        for (var entry : List.of(McpClients.geminiEntry(stdio), McpClients.geminiEntry(http), McpClients.bobEntry(http),
                McpClients.copilotEntry(stdio), McpClients.copilotEntry(http))) {
            assertEquals("1800000", timeoutOf.apply(entry), entry.toJsonString());
        }
        var opencode = (JqObject) ((JqObject) ((JqObject) JqValues.parseStrict(McpClients.opencodeConfig("{}", List.of(stdio, http), List.of())))
                .get("mcp")).get("atlassian");
        assertEquals("1800000", timeoutOf.apply(opencode));
        // agy takes seconds, the bridge it starts for a token in a variable included
        assertEquals("1800", String.valueOf(McpClients.antigravityEntry(stdio).get("timeoutSeconds")));
        assertEquals("1800", String.valueOf(McpClients.antigravityEntry(http).get("timeoutSeconds")));

        // pi mcp add has no option for it, so it is merged into the entry the add wrote
        var pi = (JqObject) JqValues.parseStrict(McpClients.piTimeouts("""
                {"mcpServers": {"mine": {"command": "m"}, "jasolo": {"command": "java", "exposure": "direct"}}, "other": 1}
                """, List.of(stdio)));
        assertEquals("{\"command\":\"m\"}", ((JqObject) pi.get("mcpServers")).get("mine").toJsonString());
        assertEquals("{\"command\":\"java\",\"exposure\":\"direct\",\"timeout\":1800}",
                ((JqObject) pi.get("mcpServers")).get("jasolo").toJsonString());
        assertEquals("1", pi.get("other").toJsonString());

        // Without the key, no agent's entry names a timeout
        for (var entry : List.of(McpClients.claudeJson(STDIO), McpClients.claudeJson(HTTP), McpClients.geminiEntry(HTTP).toJsonString(),
                McpClients.bobEntry(HTTP).toJsonString(), McpClients.copilotEntry(STDIO).toJsonString(),
                McpClients.antigravityEntry(HTTP).toJsonString(), McpClients.opencodeConfig("{}", List.of(STDIO, HTTP), List.of()),
                McpClients.CODEX.addScript(STDIO))) {
            assertFalse(entry.toLowerCase(java.util.Locale.ROOT).contains("timeout"), entry);
        }
    }

    @Test
    void opencodeKeepsItsConfigAndTheEntriesIsxDidNotMake() {
        var config = """
                {"$schema": "https://opencode.ai/config.json", "autoupdate": false,
                 "mcp": {"mine": {"type": "local", "command": ["x"]}, "gone": {"type": "local", "command": ["y"]}}}
                """;
        var merged = (JqObject) JqValues.parseStrict(McpClients.opencodeConfig(config, List.of(STDIO, HTTP), List.of("gone")));
        assertEquals("false", merged.get("autoupdate").toJsonString());
        var mcp = (JqObject) merged.get("mcp");
        assertEquals(List.of("mine", "jasolo", "atlassian"), new ArrayList<>(mcp.keys()));
        assertEquals("""
                {"type":"local","command":["java","-jar","/opt/jasolo/jasolo.jar"],"environment":{"JASOLO_GIT_ROOTS":"/home/agentuser/q"},"enabled":true}""",
                mcp.get("jasolo").toJsonString());
        assertEquals("""
                {"type":"remote","url":"https://mcp.atlassian.com/v2/mcp","headers":{"Authorization":"Bearer {env:ATLASSIAN_MCP_AUTH}"},"enabled":true}""",
                mcp.get("atlassian").toJsonString());
    }

    @Test
    void theFourBuiltInAgentsTakeServers() {
        assertSame(McpClients.CLAUDE, new ClaudeSetup().mcpClient());
        assertSame(McpClients.CODEX, new CodexSetup().mcpClient());
        assertSame(McpClients.PI, new PiSetup().mcpClient());
        assertSame(McpClients.OPENCODE, new OpencodeSetup().mcpClient());
    }

    @Test
    void geminiCopilotAndBobGetEveryServerInTheirOwnFormWithTheTokenAsAReference() {
        var mine = "{\"theme\": \"x\", \"mcpServers\": {\"mine\": {\"command\": \"m\"}, \"old\": {}}}";
        assertSame(McpClients.GEMINI, new GeminiSetup().mcpClient());
        assertSame(McpClients.COPILOT, new CopilotSetup().mcpClient());
        assertSame(McpClients.BOB, new BobSetup().mcpClient());
        var gemini = JqValues.parse(McpClients.mergeServers(mine, "p", List.of(STDIO, HTTP), List.of("old"),
                McpClients::geminiEntry));
        var servers = (JqObject) ((JqObject) gemini).get("mcpServers");
        assertEquals(java.util.Set.of("mine", "jasolo", "atlassian"), new java.util.HashSet<>(servers.keys()));
        assertTrue(gemini.toJsonString().contains("\"theme\":\"x\""));
        var http = ((JqObject) servers.get("atlassian")).toJsonString();
        assertTrue(http.contains("\"httpUrl\"") && http.contains("Bearer ${ATLASSIAN_MCP_AUTH}"), http);
        // Bob Shell expands only ${env:VAR} and would send a bare ${VAR} as written (#2870)
        var bob = ((JqObject) McpClients.bobEntry(HTTP).get("headers")).get(McpClients.AUTHORIZATION);
        assertEquals("\"Bearer ${env:ATLASSIAN_MCP_AUTH}\"", bob.toJsonString());
        var bobServers = (JqObject) ((JqObject) JqValues.parse(McpClients.mergeServers("{}", "p", List.of(STDIO, HTTP),
                List.of(), McpClients::bobEntry))).get("mcpServers");
        var bobHttp = ((JqObject) bobServers.get("atlassian")).toJsonString();
        assertTrue(bobHttp.contains("\"url\"") && !bobHttp.contains("\"httpUrl\""), bobHttp);
        var copilot = JqValues.parse(McpClients.mergeServers("{}", "p", List.of(STDIO, HTTP), List.of(),
                McpClients::copilotEntry)).toJsonString();
        assertTrue(copilot.contains("\"type\":\"local\"") && copilot.contains("\"type\":\"http\"")
                && copilot.contains("\"tools\":[\"*\"]"), copilot);
    }

    /** Bob Shell reads its servers from {@code ~/.bob/settings/mcp.json} alone, never its {@code settings.json} (#2868). */
    @Test
    void bobGetsItsServersInItsOwnMcpJson() {
        var ok = new IncusClient.ExecResult(0, "", "");
        var incus = Mockito.mock(IncusClient.class, invocation ->
                invocation.getMethod().getReturnType() == IncusClient.ExecResult.class ? ok : null);
        McpClients.BOB.apply(Container.forBuildSteps(incus, "c"), List.of(STDIO), List.of());
        var scripts = new ArrayList<String>();
        for (var call : Mockito.mockingDetails(incus).getInvocations()) {
            for (var argument : call.getArguments()) {
                if (argument instanceof String text) scripts.add(text);
                if (argument instanceof String[] texts) scripts.addAll(List.of(texts));
            }
        }
        assertTrue(scripts.stream().anyMatch(s -> s.contains("cat > '/home/agentuser/.bob/settings/mcp.json'")
                && s.contains("\"jasolo\"")), String.join("\n", scripts));
        assertTrue(scripts.stream().noneMatch(s -> s.contains("settings.json")), String.join("\n", scripts));
    }

    /**
     * Antigravity CLI reads no variable in its MCP config (#2366), so a server whose bearer token
     * is one is registered as the stdio bridge, which reads it per request (#2476): the entry
     * holds the variable's name and never a token. Every other server is written in the form
     * {@code agy mcp add} writes.
     */
    @Test
    void antigravityGetsABridgeForAServerWhoseTokenIsAVariable() {
        assertSame(McpClients.ANTIGRAVITY, new AntigravitySetup().mcpClient());
        var plain = new McpServer("docs", null, List.of(), Map.of(), "https://docs.example.com/mcp", null);
        assertNull(McpClients.ANTIGRAVITY.refuses(HTTP), "none is refused any more");

        var mine = "{\"mcpServers\": {\"mine\": {\"command\": \"m\"}}}";
        var merged = (JqObject) JqValues.parse(McpClients.mergeServers(mine, "p", List.of(STDIO, plain, HTTP),
                List.of(), McpClients::antigravityEntry));
        var servers = (JqObject) merged.get("mcpServers");
        assertEquals(java.util.Set.of("mine", "jasolo", "docs", "atlassian"), new java.util.HashSet<>(servers.keys()));
        assertEquals("{\"command\":\"java\",\"args\":[\"-jar\",\"/opt/jasolo/jasolo.jar\"],\"env\":{\"JASOLO_GIT_ROOTS\":\"/home/agentuser/q\"}}",
                servers.get("jasolo").toJsonString());
        assertEquals("{\"serverUrl\":\"https://docs.example.com/mcp\"}", servers.get("docs").toJsonString());
        var bridged = servers.get("atlassian").toJsonString();
        assertEquals("{\"command\":\"node\",\"args\":[\"" + McpStdioBridge.PATH + "\",\"--url\",\"" + HTTP.url()
                + "\",\"--bearer-env\",\"ATLASSIAN_MCP_AUTH\"],\"env\":{}}", bridged);
    }
}
