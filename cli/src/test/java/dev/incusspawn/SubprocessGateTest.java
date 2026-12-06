package dev.incusspawn;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A host process is started through {@code Subprocess} (common {@code util}), whose staged builder
 * makes its time limit, its input and its output each a choice, and stops the whole tree whatever way
 * it ends (#2796, design/host-processes.md "Host processes go through Subprocess").
 * The compiler cannot keep a {@code new ProcessBuilder} out, so this test does: a {@code ProcessBuilder}
 * or {@code Runtime.exec} appears only in {@code Subprocess} and in the files {@link #EXEMPT} names, each
 * with why. An entry that no longer starts a process directly fails too, so the list only shrinks.
 */
class SubprocessGateTest {

    /** Every way Java starts a process: a {@code ProcessBuilder} is made, or {@code Runtime.exec} is called. */
    static final Pattern STARTS_A_PROCESS = Pattern.compile(
            "\\bnew\\s+(?:java\\.lang\\.)?ProcessBuilder\\b|\\bProcessBuilder\\s*::\\s*new\\b"
                    + "|\\bstartPipeline\\s*\\(|\\bgetRuntime\\s*\\(\\s*\\)\\s*\\.\\s*exec\\s*\\(");

    private static final String HELPER = "common/src/main/java/dev/incusspawn/util/Subprocess.java";

    /** Started before {@code Subprocess} existed; each moves to it by area, and leaves this list then. */
    private static final String NOT_MOVED = "not moved to Subprocess yet (#2796 step 2)";
    /** Hands a child the terminal ({@code RawOutputGateTest.MAY_INHERIT_TERMINAL}), which {@code Subprocess} does not do yet. */
    private static final String TERMINAL = "hands a child the terminal, which Subprocess does not do yet (#2796 step 2)";
    /** Starts a process meant to outlive isx. */
    private static final String OUTLIVES_ISX = "starts the VM launcher, which outlives isx (#2796 step 2)";

    /** Who may still start a process without {@code Subprocess}, each with why. */
    static final Map<String, String> EXEMPT = Map.ofEntries(
            Map.entry("cli/src/main/java/dev/incusspawn/ai/AiHelpClient.java", NOT_MOVED),
            Map.entry("cli/src/main/java/dev/incusspawn/command/AgentGitIdentityStep.java", NOT_MOVED),
            Map.entry("cli/src/main/java/dev/incusspawn/command/ConfigBackup.java", NOT_MOVED),
            Map.entry("cli/src/main/java/dev/incusspawn/command/CredentialSetup.java", TERMINAL),
            Map.entry("cli/src/main/java/dev/incusspawn/command/DoctorCommand.java", TERMINAL),
            Map.entry("cli/src/main/java/dev/incusspawn/command/GroupContinuation.java", TERMINAL),
            Map.entry("cli/src/main/java/dev/incusspawn/command/InitCommand.java", TERMINAL),
            Map.entry("cli/src/main/java/dev/incusspawn/command/LogFollower.java", TERMINAL),
            Map.entry("cli/src/main/java/dev/incusspawn/command/McpCommand.java", NOT_MOVED),
            Map.entry("cli/src/main/java/dev/incusspawn/command/ProxyStartCommand.java", TERMINAL),
            Map.entry("cli/src/main/java/dev/incusspawn/command/SetupTokenCapture.java", TERMINAL),
            Map.entry("cli/src/main/java/dev/incusspawn/command/SupportBundle.java", NOT_MOVED),
            Map.entry("cli/src/main/java/dev/incusspawn/command/TemplatesCommand.java", TERMINAL),
            Map.entry("common/src/main/java/dev/incusspawn/Clipboard.java", NOT_MOVED),
            Map.entry("common/src/main/java/dev/incusspawn/Platform.java", NOT_MOVED),
            Map.entry("common/src/main/java/dev/incusspawn/git/GitCommandException.java", NOT_MOVED),
            Map.entry("common/src/main/java/dev/incusspawn/git/GitProcess.java", NOT_MOVED),
            Map.entry("common/src/main/java/dev/incusspawn/git/GitRemoteUtils.java", NOT_MOVED),
            Map.entry("common/src/main/java/dev/incusspawn/git/PreparationGit.java", NOT_MOVED),
            Map.entry("common/src/main/java/dev/incusspawn/incus/BridgeSubnetCheck.java", NOT_MOVED),
            Map.entry("common/src/main/java/dev/incusspawn/incus/BtrfsUsage.java", NOT_MOVED),
            Map.entry("common/src/main/java/dev/incusspawn/incus/FirewalldCheck.java", NOT_MOVED),
            Map.entry("common/src/main/java/dev/incusspawn/incus/IncusApi.java", TERMINAL),
            Map.entry("common/src/main/java/dev/incusspawn/incus/InteractiveShell.java", NOT_MOVED),
            Map.entry("common/src/main/java/dev/incusspawn/incus/ResourceLimits.java", NOT_MOVED),
            Map.entry("common/src/main/java/dev/incusspawn/lifecycle/InstanceLifecycle.java", NOT_MOVED),
            Map.entry("common/src/main/java/dev/incusspawn/lifecycle/RuntimeSetup.java", NOT_MOVED),
            Map.entry("common/src/main/java/dev/incusspawn/lifecycle/SystemHostCommands.java", NOT_MOVED),
            Map.entry("common/src/main/java/dev/incusspawn/proxy/ProxyService.java", NOT_MOVED),
            Map.entry("common/src/main/java/dev/incusspawn/ssh/SshKeyManager.java", NOT_MOVED),
            Map.entry("common/src/main/java/dev/incusspawn/tool/YamlToolAction.java", TERMINAL),
            Map.entry("common/src/main/java/dev/incusspawn/tool/YamlToolSetup.java", NOT_MOVED),
            Map.entry("common/src/main/java/dev/incusspawn/util/CpuInfo.java", NOT_MOVED),
            Map.entry("common/src/main/java/dev/incusspawn/util/MacKeychainTrust.java", NOT_MOVED),
            Map.entry("common/src/main/java/dev/incusspawn/util/SudoPrompt.java", NOT_MOVED),
            Map.entry("common/src/main/java/dev/incusspawn/util/TerminalProgress.java", TERMINAL),
            Map.entry("common/src/main/java/dev/incusspawn/vm/VmManager.java", OUTLIVES_ISX),
            Map.entry("common/src/main/java/dev/incusspawn/vm/VmNetwork.java", NOT_MOVED),
            Map.entry("proxy/src/main/java/dev/incusspawn/proxy/McpBridge.java", TERMINAL),
            Map.entry("proxy/src/main/java/dev/incusspawn/proxy/MitmProxy.java", NOT_MOVED));

    @Test
    void hostProcessesStartThroughSubprocess() throws IOException {
        var strays = new StringBuilder();
        for (var source : RawOutputGateTest.sources("src/main/java").entrySet()) {
            var path = source.getKey();
            if (path.equals(HELPER) || EXEMPT.containsKey(path)) continue;
            var uses = RawOutputGateTest.lines(STARTS_A_PROCESS, RawOutputGateTest.blank(source.getValue()));
            if (!uses.isEmpty()) strays.append(path).append(" at lines ").append(uses).append('\n');
        }
        assertEquals("", strays.toString(),
                "start a host process through Subprocess.command(...), which makes its time limit, input and output"
                        + " a choice and stops its whole tree; a file that cannot yet goes in EXEMPT with why");
    }

    @Test
    void everyExemptFileStillStartsAProcessItself() throws IOException {
        var sources = RawOutputGateTest.sources("src/main/java");
        var unneeded = new StringBuilder();
        for (var path : new TreeMap<>(EXEMPT).keySet()) {
            var source = sources.get(path);
            if (source == null || RawOutputGateTest.lines(STARTS_A_PROCESS, RawOutputGateTest.blank(source)).isEmpty()) {
                unneeded.append(path).append('\n');
            }
        }
        assertEquals("", unneeded.toString(), "drop these from EXEMPT: they no longer start a process themselves");
    }

    @Test
    void theGateSeesEveryWayToStartAProcess() {
        var source = """
                var a = new ProcessBuilder("ls");
                var b = new java.lang.ProcessBuilder(List.of("ls"));
                Stream.of(cmd).map(ProcessBuilder::new);
                ProcessBuilder.startPipeline(builders);
                Runtime.getRuntime().exec(new String[] {"ls"});
                // new ProcessBuilder("in a comment")
                String s = "new ProcessBuilder(";
                ProcessBuilder.Redirect.DISCARD;
                """;
        assertEquals(List.of(1, 2, 3, 4, 5), RawOutputGateTest.lines(STARTS_A_PROCESS, RawOutputGateTest.blank(source)));
    }
}
