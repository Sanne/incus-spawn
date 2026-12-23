package dev.incusspawn.tool;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.guest;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.literal;

import dev.incusspawn.config.Printed;
import dev.incusspawn.config.ScrubbedText;
import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.TerminalText;

import java.util.List;

/**
 * Runs the tools' verify commands once the build has installed them all and written
 * {@code /etc/profile.d/isx-env.sh}: as agentuser in a login shell, which loads that file, or,
 * for a {@code verify_as_root} check, as root without it.
 *
 * <p>Verifying each tool right after its own install judged it in an environment the image
 * never has: Maven's {@code mvn --version} ran before the template's JDK was installed, and
 * without the {@code JAVA_HOME} the JDK declares, so it failed in an image where Maven works.
 */
public final class ToolVerifier {

    /** Longest failure reason shown: enough for a multi-line message, not a stack trace. */
    static final int MAX_REASON = 200;

    /** One tool to verify: its name and its (substituted) verify command. */
    public record Check(String toolName, String command, boolean asRoot) {
        public Check(String toolName, String command) {
            this(toolName, command, false);
        }
    }

    /** The image's user: the one whose environment a verify should judge. */
    static final String USER = "agentuser";

    /** A {@code verify_as_root} check in root's own environment, and nothing else. */
    static String[] asRoot(String command) {
        return new String[] {"env", "-i", "HOME=/root",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", "sh", "-c", command};
    }

    private ToolVerifier() {}

    /** The group's title when it covers the tools of this layer, or of its parent's build. */
    public static final TerminalText TITLE = literal("Verifying");

    /**
     * The group's title on a build that set up every layer of the chain in one instance: one
     * group at the end covers them all, and is not the last layer's alone.
     */
    public static final TerminalText TITLE_ALL_LAYERS = literal("Verifying all layers");

    /** What a check that printed nothing reports on its tool's line: that it ran and passed. */
    static final String NO_VERSION = "works, does not report its version";

    public static void verifyAll(Container container, List<Check> checks) {
        verifyAll(container, checks, TITLE);
    }

    public static void verifyAll(Container container, List<Check> checks, TerminalText title) {
        if (checks.isEmpty()) return;
        var names = String.join(", ", checks.stream().map(Check::toolName).toList());
        try (var group = BuildOutput.group(title, line(names))) {
            for (var check : checks) {
                verify(group, container, check);
            }
        }
    }

    /**
     * The step is not done until the command returns: a first {@code mx version} can take
     * seconds, and a line already saying "done" would leave that time unexplained. Its version,
     * the first line the command printed, goes on the tool's own line (#1935), so every tool
     * says what it reported in one place.
     */
    static void verify(dev.incusspawn.util.Output.Group group, Container container, Check check) {
        group.stepStart(line(check.toolName()));
        // Scrubbed as failure() shows it: the definition's command can hold a credential
        var shown = line(SecretRedactor.scrubGuest(check.command()));
        group.stepProgress(() -> shown);
        // As the user through a login shell, which sources /etc/profile.d (isx-env.sh included):
        // the image as the person using it sees it. A root check gets root's own environment
        // instead: isx-env.sh points tools into agentuser's home (zmx's ZMX_DIR), where a root
        // run leaves root-owned files. env -i also drops what the exec itself carries, such as
        // an instance's environment.* keys (GUI passthrough sets agentuser's XDG_RUNTIME_DIR).
        var step = "tool '" + check.toolName() + "' verify";
        var result = check.asRoot()
                ? container.declared(step, check.command(), () -> container.exec(asRoot(check.command())))
                : container.shDeclaredAsUser(step, USER, check.command());
        if (result.success()) {
            group.stepDone(version(result));
        } else {
            group.stepDone();
            group.stepWarn(failure(check.command(), result));
        }
    }

    /**
     * The first line a check printed, or that it printed nothing but passed. Stderr counts when
     * stdout is empty: {@code java -version} and {@code ssh -V} print their version there. A
     * diagnostic the runtime prints there first ({@code Picked up JAVA_TOOL_OPTIONS: ...}, a
     * {@code WARNING:} line) is no version, so it is passed over.
     */
    static TerminalText version(IncusClient.ExecResult result) {
        return firstLine(result.stdout().scrubbed(), false).or(() -> firstLine(result.stderr().scrubbed(), true))
                .orElse(literal(NO_VERSION));
    }

    private static java.util.Optional<TerminalText> firstLine(ScrubbedText text, boolean skipDiagnostics) {
        return text.filledLines().stream()
                .filter(l -> !skipDiagnostics || !(l.text().startsWith("Picked up ") || l.text().startsWith("WARNING")))
                .findFirst().map(TerminalText::guest);
    }

    /**
     * Word a failed verify with its reason, so the warning says what to fix. The reason keeps
     * every line of the output, joined: messages wrap across lines ("...not defined correctly,"
     * / "this environment variable is needed..."), and the first alone ends mid-sentence.
     */
    static TerminalText failure(String command, IncusClient.ExecResult result) {
        var reason = joinedLines(result.stderr());
        if (reason.isEmpty()) reason = joinedLines(result.stdout());
        if (reason.isEmpty()) reason = "exit code " + result.exitCode();
        return format("Verification failed (%s): %s", guest(SecretRedactor.scrubGuest(command)), line(reason));
    }

    private static String joinedLines(Printed text) {
        // Scrubbed and made safe before the cut: a secret cut in two has no shape left to know it
        // by, and an escape must not count toward the length
        var joined = String.join(" ", text.scrubbed().filledLines().stream().map(ScrubbedText::text).toList());
        return joined.length() > MAX_REASON ? joined.substring(0, MAX_REASON - 1) + "…" : joined;
    }
}
