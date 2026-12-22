package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.config.BuildSource;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/** Which failed builds name the workshop that can fix them (#3521), through a build of {@code tpl-app}. */
@ExtendWith(IsolatedHome.class)
class WorkshopFailureTest {

    private static final String COMMAND = "isx workshop tpl-app --with-failure-report";
    private static final String BUILD = "tpl-app-rebuilding";

    private final FakeIncusDaemon daemon = new FakeIncusDaemon().servesExecs();
    private final ImageDef template = new ImageDef();
    private final BuildCommand build = spy(new BuildCommand());

    @BeforeEach
    void setUp() {
        template.setName("tpl-app");
        template.setImage("images:fedora/44");
        template.setSource("/home/me/.config/incus-spawn/images/tpl-app.yaml");
        build.yes = true;
        built("tpl-agent", "claude");
    }

    /** A built template with {@code tool} in the stamp the workshop reads its agent from. */
    private void built(String name, String tool) {
        var def = new ImageDef();
        def.setName(name);
        def.setTools(List.of(new ToolDef.ToolRef(tool)));
        daemon.container(name, Map.of(Metadata.TYPE, Metadata.TYPE_BASE,
                Metadata.BUILD_SOURCE, new BuildSource(Map.of(name, def), null, null, null).toJson()));
    }

    /** What a build whose steps are {@code steps} prints. */
    private String said(Consumer<Container> steps) {
        build.incus = daemon.client();
        doAnswer(call -> {
            daemon.container(BUILD, Map.of(Metadata.BUILD_NAME, BUILD));
            steps.accept(Container.forBuildSteps(build.incus, BUILD, BuildOutput.bound()));
            return null;
        }).when(build).buildInto(any(), any(), any());
        return RecordingOutput.during(() -> assertThrows(BuildCommand.BuildFailedException.class,
                () -> build.buildSingleImage(template, Map.of("tpl-app", template)))).events().stream()
                .map(RecordingOutput.Event::text).collect(java.util.stream.Collectors.joining("\n"));
    }

    /** What a build prints whose tool runs a command that exits with {@code code}, having printed {@code stderr}. */
    private String toolFails(int code, String stderr) {
        daemon.execStderr("make install", stderr).execExit("make install", code);
        return said(container -> container.runDeclared("tool 'x' run", "make install", "Failed to run setup for x"));
    }

    @Test
    void aFailedToolCommandNamesTheWorkshopAfterTheReport() {
        var said = toolFails(2, "make: *** No rule to make target 'install'.\n");

        var report = said.indexOf(Environment.buildFailureLogFile("tpl-app").toString());
        assertTrue(report >= 0 && said.indexOf(COMMAND) > report, said);
        assertEquals(List.of("tpl-app"), List.copyOf(build.reportedFailures));
    }

    @Test
    void aFailureOfIsxOrTheHostNamesNoWorkshop() {
        var said = said(container -> { throw new IncusException("Failed to start tpl-app-rebuilding"); });

        assertTrue(said.contains("The failure report is in"), said);
        assertFalse(said.contains("isx workshop"), said);
    }

    @ParameterizedTest
    @ValueSource(strings = {"cp: error writing 'x': No space left on device", "curl: (6) Could not resolve host: example.com",
            "fatal: could not read Username for 'https://github.com': terminal prompts disabled",
            "installing package gcc-16.1.1-1.fc45.x86_64 needs 214MB more space on the / filesystem",
            "installing package gcc-16.1.1-1.fc45.x86_64 needs 12 more inodes on the /usr filesystem",
            "Curl error (6): Couldn't resolve host name for https://mirrors.fedoraproject.org/",
            "ssh: connect to host example.com: Name or service not known",
            "git@github.com: Permission denied (publickey).",
            "fatal: unable to access 'https://github.com/o/r.git/': The requested URL returned error: 502",
            "fatal: unable to access 'https://github.com/o/r.git/': The requested URL returned error: 504",
            "Failed to connect to x.org:443 after 0 ms: Could not connect to server",
            "ssh: connect to host example.com port 22: Connection timed out",
            "curl: (7) Connection refused",
            "connect: Network is unreachable",
            "Could not transfer artifact a:b:pom:1 from/to central: Connect to repo.maven.apache.org:443 failed: Connect timed out",
            "java.net.SocketTimeoutException: Read timed out",
            "Could not transfer artifact a:b:pom:1 from/to central (https://repo.maven.apache.org/maven2): Connection reset",
            "curl: (56) Recv failure: Connection reset by peer",
            "Could not transfer artifact a:b:pom:1 from/to central: repo.maven.apache.org: Unknown host repo.maven.apache.org",
            "java.net.UnknownHostException: services.gradle.org",
            "npm error code ENOTFOUND",
            "npm error network request to https://registry.npmjs.org/x failed, reason: connect ETIMEDOUT 104.16.0.35:443",
            "wget: unable to resolve host address 'example.com'",
            "dial tcp: lookup proxy.golang.org: no such host",
            "dial tcp 142.250.1.1:443: i/o timeout",
            "java.io.IOException: Server returned HTTP response code: 502 for URL: https://example.com/x",
            "requests.exceptions.HTTPError: 502 Server Error: Bad Gateway for url: https://example.com/x",
            "Error: connect ENETUNREACH 104.16.0.35:443",
            "Error: connect EHOSTUNREACH 104.16.0.35:443",
            "npm error code E401",
            "npm error 403 Forbidden - GET https://registry.example.com/x",
            "Could not transfer artifact a:b:pom:1 from/to internal: status code: 401, reason phrase: Unauthorized (401)",
            "curl: (22) The requested URL returned error: 401",
            "fatal: unable to access 'https://x/': The requested URL returned error: 403",
            "requests.exceptions.HTTPError: 401 Client Error: Unauthorized for url: https://example.com/x",
            "2026-12-22 20:00:00 ERROR 502: Bad Gateway.",
            "Status code: 503 for https://example.com/repodata/repomd.xml",
            "g++: fatal error: Killed signal terminated program cc1plus",
            "Gradle build daemon disappeared unexpectedly (it may have been killed or may have crashed)",
            "net/http: TLS handshake timeout",
            "curl: (28) Resolving timed out after 5000 milliseconds",
            "curl: (28) SSL connection timeout",
            "error: RPC failed; curl 92 HTTP/2 stream 5 was not closed cleanly: CANCEL (err 8)",
            "fatal: early EOF",
            "fatal: the remote end hung up unexpectedly",
            "curl: (22) The requested URL returned error: 429",
            "npm error 429 Too Many Requests - GET https://registry.npmjs.org/x",
            "curl: (22) The requested URL returned error: 500",
            "requests.exceptions.HTTPError: 500 Server Error: Internal Server Error for url: https://example.com/x",
            "Error: toomanyrequests: You have reached your pull rate limit"})
    void aCommandThatNamesAHostFaultNamesNoWorkshop(String stderr) {
        assertFalse(toolFails(1, stderr + "\n").contains("isx workshop"));
    }

    /** A server's own answer is no fault of the host's: the URL the template names is wrong. */
    @Test
    void aMissingRepositoryStillNamesTheWorkshop() {
        assertTrue(toolFails(22, "curl: (22) The requested URL returned error: 404\n").contains(COMMAND));
    }

    /** A user service without a user session: the template's command is what needs to change. */
    @ParameterizedTest
    @ValueSource(strings = {"Failed to connect to user scope bus via local transport: No medium found",
            "Failed to connect to bus: No medium found"})
    void anUnreachableBusStillNamesTheWorkshop(String stderr) {
        assertTrue(toolFails(1, stderr + "\n").contains(COMMAND));
    }

    /** The report of a host's failure can be handed over too, so the message does not say the template is wrong. */
    @Test
    void theReturnLeavesOpenWhatIsAtFault() {
        var message = WorkshopFailure.returnMessage(List.of("tpl-a", "tpl-b"));

        assertTrue(message.startsWith("The build failed for tpl-a, tpl-b. Read ~/BUILD_FAILURE-tpl-a.txt and ~/BUILD_FAILURE-tpl-b.txt"), message);
        assertTrue(message.contains("Change a template only if it is at fault."), message);
    }

    /** The pool fills during the build, and the command says so in words of its own. */
    @Test
    void aPoolTheDiagnosticsFoundFullNamesNoWorkshop() {
        daemon.execStderr("make install", "write failed: Input/output error\n").execExit("make install", 1);
        var said = said(container -> {
            daemon.poolSpace("default", 99L << 30, 100L << 30);
            container.runDeclared("tool 'x' run", "make install", "Failed to run setup for x");
        });

        assertTrue(said.contains("Likely cause: storage pool is 99% full"), said);
        assertFalse(said.contains("isx workshop"), said);
    }

    /** The host's wordings alone withdraw the suggestion: a permission a script lacks is the template's to fix. */
    @Test
    void aFileThatMayNotRunStillNamesTheWorkshop() {
        assertTrue(toolFails(126, "bash: ./install.sh: Permission denied\n").contains(COMMAND));
    }

    @Test
    void aKilledCommandNamesNoWorkshop() {
        assertFalse(toolFails(137, "Killed\n").contains("isx workshop"));
    }

    @Test
    void aBuiltInTemplateNamesNoWorkshop() {
        template.setSource("built-in");
        assertFalse(toolFails(1, "boom\n").contains("isx workshop"));
        assertTrue(build.reportedFailures.isEmpty(), "a review's return does not tell the agent to fix it");
    }

    @Test
    void aProjectLocalTemplateNamesNoWorkshop() {
        template.setProjectRoot(Path.of("/home/me/app"));
        assertFalse(toolFails(1, "boom\n").contains("isx workshop"));
    }

    @Test
    void aHostWithNoTemplateThatHoldsAnAgentNamesNoWorkshop() {
        built("tpl-agent", "maven");
        assertFalse(toolFails(1, "boom\n").contains("isx workshop"));
    }

    @Test
    void aBuildFromAnOpenWorkshopLeavesTheCommandOutAndKeepsTheFailure() {
        build.suggestWorkshop = false;
        assertFalse(toolFails(1, "boom\n").contains("isx workshop"));
        assertEquals(List.of("tpl-app"), List.copyOf(build.reportedFailures));
    }

    /** The report an older isx saved is scrubbed as today's, and what is shown is what is given. */
    @Test
    void aReadReportIsScrubbedAndSafeToDraw() throws IOException {
        var file = Environment.buildFailureLogFile("tpl-app");
        Files.createDirectories(file.getParent());
        var proof = "gho_isx_" + "0123456789abcdef".repeat(2);
        Files.writeString(file, "Build failed\n\u001b[31mGH_TOKEN=" + proof + "\u001b[0m\n");

        var report = WorkshopFailure.read("tpl-app");

        assertFalse(report.text().text().contains(proof), report.text().text());
        assertFalse(report.text().text().contains("\u001b"), report.text().text());
        assertTrue(report.text().text().startsWith("Build failed\n"), report.text().text());
        assertNull(WorkshopFailure.read("tpl-other"));
    }

    /** The stamp a build writes is local time; one that gives no time never makes a report out of date. */
    @Test
    void aBuildStampIsReadAsTheTimeItNames() {
        var before = java.time.Instant.now().minusSeconds(2);
        var built = WorkshopFailure.builtAt(Metadata.now());
        assertTrue(built.isAfter(before) && built.isBefore(before.plusSeconds(60)), built.toString());
        assertNull(WorkshopFailure.builtAt("2026-09-01"));
        assertNull(WorkshopFailure.builtAt(""));
    }
}
