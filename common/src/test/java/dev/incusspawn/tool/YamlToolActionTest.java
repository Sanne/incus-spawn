package dev.incusspawn.tool;

import dev.incusspawn.incus.MachineType;
import dev.incusspawn.tool.ToolDef.ActionEntry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class YamlToolActionTest {

    @Test
    void aCopiedWslSelectionMustBelongToThisDistributionAndAccount() {
        var root = "C:\\LocalAppData\\incus-spawn\\Fedora";
        var profile = root + "\\accounts\\user-74657374\\vscode";
        assertTrue(VscodeProfile.belongsTo(profile, "Fedora", "test"));
        assertFalse(VscodeProfile.belongsTo(profile, "Fedora-copy", "test"));
        assertFalse(VscodeProfile.belongsTo(profile, "Fedora", "Test"));
        assertFalse(VscodeProfile.belongsTo(root + "\\vscode", "Fedora", "test"));
    }

    @Test
    void windowsLauncherSelectsItsOwnVersionOfTheCli(@org.junit.jupiter.api.io.TempDir java.nio.file.Path install)
            throws java.io.IOException {
        var cmd = java.nio.file.Files.createDirectories(install.resolve("bin")).resolve("code.cmd");
        for (String version : List.of("", "5333c1dd67")) {
            var prefix = version.isEmpty() ? "" : version + "\\";
            java.nio.file.Files.writeString(cmd, "\"%~dp0..\\Code.exe\" \"%~dp0..\\" + prefix + "resources\\app\\out\\cli.js\" %*\r\n");
            assertEquals(install.resolve(version).resolve("resources/app/out/cli.js"), VscodeProfile.windowsScript(cmd));
        }
    }

    @Test
    void failedWindowsCliReportsTheProcessError() {
        var failure = assertThrows(java.io.IOException.class, () -> YamlToolAction.isVscodeExtensionInstalled(
                List.of("sh", "-c", "echo 'Code.exe: Exec format error' >&2; exit 126"), "profile", "extension"));
        assertTrue(failure.getMessage().contains("exit code 126"));
        assertTrue(failure.getMessage().contains("Code.exe: Exec format error"));
    }

    @Test
    void successfulExtensionProbeReadsOnlyStandardOutput() throws Exception {
        assertFalse(YamlToolAction.isVscodeExtensionInstalled(List.of("sh", "-c", "echo extension >&2"), "profile", "extension"));
        assertTrue(YamlToolAction.isVscodeExtensionInstalled(List.of("sh", "-c", "echo extension"), "profile", "extension"));
    }

    @Test
    void dedicatedWslLaunchAndExtensionProbeUseTheWindowsCliWithTheSameProfile() {
        var exe = java.nio.file.Path.of("/mnt/c/Program Files/VS Code/Code.exe");
        var script = "C:\\Program Files\\VS Code\\resources\\app\\out\\cli.js";
        var profile = "C:\\Users\\Test User\\vscode";
        var cli = VscodeProfile.windowsCli(exe, script, "MY_ENV/u");
        assertEquals(List.of("/usr/bin/env", "ELECTRON_RUN_AS_NODE=1", "WSLENV=ELECTRON_RUN_AS_NODE/w:MY_ENV/u",
                exe.toString(), script), cli);
        var probe = VscodeProfile.command(cli, profile, "--list-extensions");
        var open = VscodeProfile.command(cli, profile, "--folder-uri", "vscode-remote://ssh-remote+dev/home");
        assertEquals(probe.subList(0, probe.size() - 1), open.subList(0, open.size() - 2));
        assertEquals(profile, probe.get(probe.size() - 2));
    }

    @Test
    void editorReceivesTheSelectedProfileAsOneArgument() {
        var path = "C:\\Users\\Test User\\isx";
        assertEquals(List.of("code", "--user-data-dir", path, "--folder-uri", "uri"),
                VscodeProfile.command(List.of("code"), path, "--folder-uri", "uri"));
        assertEquals(List.of("code", "--folder-uri", "uri"),
                VscodeProfile.command(List.of("code"), "", "--folder-uri", "uri"));
    }

    @Test
    void testLabelInterpolation() {
        var entry = new ActionEntry();
        entry.setLabel("Open ${repo_name} in Gateway");
        entry.setType("url");

        var repo = new ActionContext.RepoInfo("my-project", "/home/agentuser/my-project", "https://github.com/user/my-project");
        var action = new YamlToolAction("idea-backend", entry, repo);

        assertEquals("Open my-project in Gateway", action.label());
    }

    @Test
    void testUrlInterpolation() {
        var entry = new ActionEntry();
        entry.setLabel("Gateway");
        entry.setType("url");
        entry.setUrl("jetbrains-gateway://connect#host=${ip}&port=22&user=agentuser&projectPath=${repo_path}");

        var repo = new ActionContext.RepoInfo("my-project", "/home/agentuser/my-project", "https://github.com/user/my-project");
        var action = new YamlToolAction("idea-backend", entry, repo);

        var context = new ActionContext("test-instance", MachineType.CONTAINER,
                Set.of("idea-backend"), List.of(repo),
                new ActionContext.InstanceState("10.0.0.1", "RUNNING", "tpl-dev", "host"));

        var resolvedUrl = action.resolveUrl(context);
        assertTrue(resolvedUrl.contains("10.0.0.1"));
        assertTrue(resolvedUrl.contains("/home/agentuser/my-project"));
    }

    @Test
    void absentRepoUrlInterpolatesAsEmptyAndReturnsMissingUrlError() {
        var entry = new ActionEntry();
        entry.setLabel("Upstream for ${repo_name}: ${repo_url}");
        entry.setType("url");
        entry.setUrl("${repo_url}");
        var repo = new ActionContext.RepoInfo("local", "/home/agentuser/local", null);
        var action = new YamlToolAction("test-tool", entry, repo);
        var context = new ActionContext("work", MachineType.CONTAINER);

        assertEquals("Upstream for local: ", action.label());
        assertEquals("", action.resolveUrl(context));
        var result = action.execute(context);
        assertFalse(result.success());
        assertTrue(result.message().contains("does not set a URL"));
    }

    @Test
    void testCommandNeedsDeferredExecution() {
        var entry = new ActionEntry();
        entry.setLabel("Run script");
        entry.setType("command");
        entry.setCommand("echo hello");

        var action = new YamlToolAction("test-tool", entry);

        assertTrue(action.needsDeferredExecution());
    }

    @Test
    void testUrlDoesNotNeedDeferredExecution() {
        var entry = new ActionEntry();
        entry.setLabel("Open URL");
        entry.setType("url");
        entry.setUrl("http://example.com");

        var action = new YamlToolAction("test-tool", entry);

        assertFalse(action.needsDeferredExecution());
    }

    @Test
    void testAutoReturnDefault() {
        var entry = new ActionEntry();
        entry.setLabel("Test");
        entry.setType("command");
        entry.setCommand("echo test");

        var action = new YamlToolAction("test-tool", entry);

        assertFalse(action.shouldAutoReturn());
    }

    @Test
    void testAutoReturnExplicit() {
        var entry = new ActionEntry();
        entry.setLabel("Test");
        entry.setType("command");
        entry.setCommand("echo test");
        entry.setAutoReturn(true);

        var action = new YamlToolAction("test-tool", entry);

        assertTrue(action.shouldAutoReturn());
    }

    @Test
    void testMissingUrlReturnsError() {
        var entry = new ActionEntry();
        entry.setLabel("Open URL");
        entry.setType("url");
        // No URL set

        var action = new YamlToolAction("test-tool", entry);
        var context = new ActionContext("test", MachineType.CONTAINER,
                Set.of(), List.of(),
                new ActionContext.InstanceState("10.0.0.1", "RUNNING", "tpl-dev", "host"));

        var result = action.execute(context);

        assertFalse(result.success());
        assertTrue(result.message().contains("does not set a URL"));
    }

    @Test
    void testMissingCommandReturnsError() {
        var entry = new ActionEntry();
        entry.setLabel("Run command");
        entry.setType("command");
        // No command set

        var action = new YamlToolAction("test-tool", entry);
        var context = new ActionContext("test", MachineType.CONTAINER,
                Set.of(), List.of(),
                new ActionContext.InstanceState("10.0.0.1", "RUNNING", "tpl-dev", "host"));

        var result = action.execute(context);

        assertFalse(result.success());
        assertTrue(result.message().contains("does not set a command"));
    }

    @Test
    void testMissingTextReturnsError() {
        var entry = new ActionEntry();
        entry.setLabel("Copy text");
        entry.setType("copy-to-clipboard");
        // No text set

        var action = new YamlToolAction("test-tool", entry);
        var context = new ActionContext("test", MachineType.CONTAINER,
                Set.of(), List.of(),
                new ActionContext.InstanceState("10.0.0.1", "RUNNING", "tpl-dev", "host"));

        var result = action.execute(context);

        assertFalse(result.success());
        assertTrue(result.message().contains("does not set a text to copy"));
    }

    @Test
    void testMissingTypeReturnsError() {
        var entry = new ActionEntry();
        entry.setLabel("Test");
        // No type set

        var action = new YamlToolAction("test-tool", entry);
        var context = new ActionContext("test", MachineType.CONTAINER,
                Set.of(), List.of(),
                new ActionContext.InstanceState("10.0.0.1", "RUNNING", "tpl-dev", "host"));

        var result = action.execute(context);

        assertFalse(result.success());
        assertTrue(result.message().contains("does not set a type"));
    }

    @Test
    void testUnknownTypeReturnsError() {
        var entry = new ActionEntry();
        entry.setLabel("Test");
        entry.setType("unknown-type");

        var action = new YamlToolAction("test-tool", entry);
        var context = new ActionContext("test", MachineType.CONTAINER,
                Set.of(), List.of(),
                new ActionContext.InstanceState("10.0.0.1", "RUNNING", "tpl-dev", "host"));

        var result = action.execute(context);

        assertFalse(result.success());
        assertTrue(result.message().contains("which isx does not know"));
    }

    @Test
    void testRequiresRunningDefault() {
        var entry = new ActionEntry();
        entry.setLabel("Test");
        entry.setType("url");
        entry.setUrl("http://example.com");

        var action = new YamlToolAction("test-tool", entry);

        assertTrue(action.requiresRunning());
    }

    @Test
    void testRequiresRunningExplicit() {
        var entry = new ActionEntry();
        entry.setLabel("Test");
        entry.setType("url");
        entry.setUrl("http://example.com");
        entry.setRequiresRunning(false);

        var action = new YamlToolAction("test-tool", entry);

        assertFalse(action.requiresRunning());
    }

    @Test
    void testExtractScheme() {
        assertEquals("vscode", YamlToolAction.extractScheme("vscode://vscode-remote/ssh-remote+test/path"));
        assertEquals("jetbrains-gateway", YamlToolAction.extractScheme("jetbrains-gateway://connect#host=10.0.0.1"));
        assertEquals("http", YamlToolAction.extractScheme("http://example.com"));
        assertEquals("https", YamlToolAction.extractScheme("https://example.com"));
        assertNull(YamlToolAction.extractScheme("no-scheme-here"));
        assertNull(YamlToolAction.extractScheme(""));
    }

    @Test
    void testExtractSchemeCaseInsensitive() {
        assertEquals("vscode", YamlToolAction.extractScheme("VSCode://something"));
    }

    @Test
    void testCheckUrlPrerequisitesSkipsUnknownSchemes() {
        assertNull(YamlToolAction.checkUrlPrerequisites("http://example.com", null));
        assertNull(YamlToolAction.checkUrlPrerequisites("https://example.com", null));
        assertNull(YamlToolAction.checkUrlPrerequisites("custom://something", null));
    }

    // --- vscode-remote folder URI conversion ---

    @Test
    void testToVscodeRemoteFolderUri() {
        assertEquals("vscode-remote://ssh-remote+my-instance/home/agentuser/project",
                YamlToolAction.toVscodeRemoteFolderUri("vscode://vscode-remote/ssh-remote+my-instance/home/agentuser/project"));
    }

    @Test
    void mixedCaseEditorUriStillUsesTheProfileAndKeepsTheFolderName() {
        var url = "VSCode://VSCode-Remote/ssh-remote+dev/home/Project";
        assertTrue(YamlToolAction.isVscodeSshUrl(url));
        assertEquals("vscode-remote://ssh-remote+dev/home/Project", YamlToolAction.toVscodeRemoteFolderUri(url));
    }

    @Test
    void testToVscodeRemoteFolderUriReturnsNullForNonVscodeUrl() {
        assertNull(YamlToolAction.toVscodeRemoteFolderUri("http://example.com"));
        assertNull(YamlToolAction.toVscodeRemoteFolderUri("jetbrains-gateway://connect#host=10.0.0.1"));
    }

    @Test
    void testToVscodeRemoteFolderUriReturnsNullForPlainVscodeUrl() {
        assertNull(YamlToolAction.toVscodeRemoteFolderUri("vscode://extension/ms-vscode-remote.remote-ssh"));
    }

    @Test
    void testAllVariableInterpolation() {
        var entry = new ActionEntry();
        entry.setLabel("${repo_name}");
        entry.setType("copy-to-clipboard");
        entry.setText("Instance: ${name}, IP: ${ip}, Parent: ${parent}, Repo: ${repo_name} at ${repo_path} (${repo_url})");

        var repo = new ActionContext.RepoInfo("my-project", "/home/agentuser/my-project", "https://github.com/user/my-project");
        var action = new YamlToolAction("test-tool", entry, repo);

        var context = new ActionContext("test-instance", MachineType.CONTAINER,
                Set.of(), List.of(repo),
                new ActionContext.InstanceState("10.0.0.1", "RUNNING", "tpl-dev", "host"));

        assertEquals("my-project", action.label());
        assertEquals("test-tool", action.toolName());
        assertFalse(action.isUrl());
        assertFalse(action.needsDeferredExecution());
    }

    // --- shell action type ---

    @Test
    void testShellDoesNotNeedDeferredExecution() {
        var entry = new ActionEntry();
        entry.setLabel("Claude Code");
        entry.setType("shell");
        entry.setCommand("claude");
        var action = new YamlToolAction("claude", entry);
        assertFalse(action.needsDeferredExecution());
    }

    @Test
    void testShellCommandReturnsCommand() {
        var entry = new ActionEntry();
        entry.setLabel("Claude Code");
        entry.setType("shell");
        entry.setCommand("claude --continue");
        var action = new YamlToolAction("claude", entry);
        assertEquals("claude --continue", action.shellCommand(null).orElse(null));
    }

    @Test
    void testShellCommandBlankReturnsEmptyAndExecuteShowsUserError() {
        var entry = new ActionEntry();
        entry.setLabel("Broken");
        entry.setType("shell");
        var action = new YamlToolAction("test", entry);
        assertTrue(action.shellCommand(null).isEmpty());
        var result = action.execute(new ActionContext("t", MachineType.CONTAINER,
                Set.of(), List.of(),
                new ActionContext.InstanceState("10.0.0.1", "RUNNING", "tpl", "host")));
        assertFalse(result.success());
        assertTrue(result.message().contains("does not set a command"));
    }

    @Test
    void testNonShellReturnsEmptyShellCommand() {
        var entry = new ActionEntry();
        entry.setLabel("Open");
        entry.setType("url");
        entry.setUrl("http://example.com");
        var action = new YamlToolAction("test", entry);
        assertTrue(action.shellCommand(null).isEmpty());
    }

    // --- action id ---

    @Test
    void testIdWithoutRepo() {
        var entry = new ActionEntry();
        entry.setLabel("Test");
        entry.setType("shell");
        entry.setId("launch");
        var action = new YamlToolAction("claude", entry);
        assertEquals("launch", action.id().orElse(null));
    }

    @Test
    void testIdWithRepoExpansion() {
        var entry = new ActionEntry();
        entry.setLabel("Test");
        entry.setType("url");
        entry.setId("open-ide");
        var repo = new ActionContext.RepoInfo("my-project", "/home/user/my-project", "https://github.com/u/p");
        var action = new YamlToolAction("vscode", entry, repo);
        assertEquals("open-ide/my-project", action.id().orElse(null));
    }

    @Test
    void testIdNotSet() {
        var entry = new ActionEntry();
        entry.setLabel("Test");
        entry.setType("shell");
        var action = new YamlToolAction("test", entry);
        assertTrue(action.id().isEmpty());
    }

    private static final String REMOTE_SSH_URL = "vscode://vscode-remote/ssh-remote+dev-1/home/agentuser/p";

    /** A host with {@code code} and without the Remote-SSH extension, recording what it is asked to open. */
    private static YamlToolAction.VscodeProbe missingRemoteSsh(List<String> opened) {
        return new YamlToolAction.VscodeProbe() {
            @Override public String cli() { return "code"; }
            @Override public boolean installed() { return true; }
            @Override public boolean hasExtension(String cli, String id) { return false; }
            @Override public boolean open(String url) { return opened.add(url); }
        };
    }

    @Test
    void usualProfileCanOpenWhenItsCliCannotStart() {
        var probe = new YamlToolAction.VscodeProbe() {
            @Override public String cli() { return "code"; }
            @Override public boolean installed() { return true; }
            @Override public boolean hasExtension(String cli, String id) throws java.io.IOException {
                throw new java.io.IOException("Missing interpreter");
            }
            @Override public boolean open(String url) { throw new AssertionError(url); }
        };
        assertNull(YamlToolAction.checkVscodePrerequisites(REMOTE_SSH_URL, null, probe));
    }

    @Test
    void withoutPromptingAMissingRemoteSshExtensionIsAnErrorNotAQuestion() {
        // The shell status bar runs this while the session holds the terminal in raw mode: a
        // prompt would be drawn over the session and its Enter would go to the shell.
        var opened = new java.util.ArrayList<String>();
        var originalIn = System.in;
        dev.incusspawn.util.RecordingOutput printed;
        try {
            System.setIn(new java.io.InputStream() {
                @Override public int read() { throw new AssertionError("read the terminal"); }
            });
            printed = dev.incusspawn.util.RecordingOutput.during(() -> {
                var result = YamlToolAction.checkVscodePrerequisites(REMOTE_SSH_URL, null, missingRemoteSsh(opened));
                assertFalse(result.success());
                assertTrue(result.message().contains("Install ms-vscode-remote.remote-ssh, then try the action again."), result.message());
                assertFalse(result.message().contains("\n"));
            });
        } finally {
            System.setIn(originalIn);
        }
        assertEquals(List.of(), printed.events());
        assertEquals(List.of(), opened);
    }

    @Test
    void anUnansweredRemoteSshQuestionOpensNothing() {
        // isx run <instance> <action> </dev/null: the question reads EOF, and nobody confirmed (#1786).
        var opened = new java.util.ArrayList<String>();
        var asked = new java.util.ArrayList<String>();
        var printed = dev.incusspawn.util.RecordingOutput.during(() -> {
            var result = YamlToolAction.checkVscodePrerequisites(REMOTE_SSH_URL,
                    question -> { asked.add(question); return null; }, missingRemoteSsh(opened));
            assertFalse(result.success());
            assertTrue(result.message().contains("Install ms-vscode-remote.remote-ssh, then try the action again."), result.message());
        });
        assertEquals(List.of("Press Enter to open the extension in VS Code, where you install it:"), asked);
        assertEquals(List.of(new dev.incusspawn.util.RecordingOutput.Event(dev.incusspawn.util.RecordingOutput.Kind.STEP,
                "This action needs VS Code's 'Remote - SSH' extension, which is not installed.")), printed.events());
        assertEquals(List.of(), opened);
    }

    @Test
    void aConfirmedRemoteSshQuestionOpensTheExtensionPage() {
        var opened = new java.util.ArrayList<String>();
        dev.incusspawn.util.RecordingOutput.during(() -> {
            var result = YamlToolAction.checkVscodePrerequisites(REMOTE_SSH_URL, question -> "", missingRemoteSsh(opened));
            assertFalse(result.success());
            assertTrue(result.message().contains("Once VS Code has installed the extension, try the action again."), result.message());
        });
        assertEquals(List.of("vscode:extension/ms-vscode-remote.remote-ssh"), opened);
    }

    @Test
    void aRemoteSshExtensionPageThatDoesNotOpenIsNotAnInstallationToWaitFor() {
        var probe = new YamlToolAction.VscodeProbe() {
            @Override public String cli() { return "code"; }
            @Override public boolean installed() { return true; }
            @Override public boolean hasExtension(String cli, String id) { return false; }
            @Override public boolean open(String url) { return false; }
        };
        dev.incusspawn.util.RecordingOutput.during(() -> {
            var result = YamlToolAction.checkVscodePrerequisites(REMOTE_SSH_URL, question -> "", probe);
            assertFalse(result.success());
            assertTrue(result.message().contains("Install ms-vscode-remote.remote-ssh, then try the action again."), result.message());
        });
    }

    @Test
    void withoutPromptingACommandActionDoesNotTakeTheTerminal() {
        var entry = new ActionEntry();
        entry.setLabel("Run script");
        entry.setType("command");
        entry.setCommand("touch /tmp/isx-must-not-exist-" + System.nanoTime());
        var result = new YamlToolAction("t", entry).executeWithoutPrompting(
                new ActionContext("dev-1", MachineType.CONTAINER));
        assertFalse(result.success());
    }
}
