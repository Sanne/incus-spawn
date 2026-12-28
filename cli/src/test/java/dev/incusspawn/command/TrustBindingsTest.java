package dev.incusspawn.command;

import dev.incusspawn.config.EnvEntry;
import dev.incusspawn.config.EnvResolver;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.util.RecordingOutput;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** #713: runtimes that carry their own root bundle trust the system store, and so the isx CA. */
class TrustBindingsTest {

    /** What {@code update-ca-trust} extracts; spelled out so the tests pin the paths themselves. */
    private static final String PEM = "/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem";
    private static final String HASH_DIR = "/etc/pki/ca-trust/extracted/pem/directory-hash";
    private static final String JAVA_STORE = "/etc/pki/ca-trust/extracted/java/cacerts";

    private static final IncusClient.ExecResult OK = new IncusClient.ExecResult(0, "", "");

    private static Container recordingContainer(IncusClient incus) {
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        return Container.forBuildSteps(incus, "test");
    }

    private static List<String> writtenScripts(IncusClient incus) {
        var captor = ArgumentCaptor.forClass(String[].class);
        verify(incus, atLeast(0)).shellExec(eq("test"), captor.capture());
        return captor.getAllValues().stream().map(a -> String.join(" ", a)).toList();
    }

    @Test
    void envFileExportsTheTrustVariablesOnlyWhenUnset() {
        var incus = mock(IncusClient.class);
        var container = recordingContainer(incus);
        var imageDef = new ImageDef();
        imageDef.setName("tpl-x");

        GuestProvisioning.writeEnvFile(container, imageDef, Map.of("tpl-x", imageDef), List.of(), "tpl-x");

        var all = String.join("\n", writtenScripts(incus));
        assertTrue(all.contains("export SSL_CERT_FILE=\"${SSL_CERT_FILE:-" + PEM + "}\""), all);
        assertTrue(all.contains("export REQUESTS_CA_BUNDLE=\"${REQUESTS_CA_BUNDLE:-"), all);
        assertTrue(all.contains("export NODE_EXTRA_CA_CERTS=\"${NODE_EXTRA_CA_CERTS:-"), all);
        assertTrue(all.contains("export DENO_TLS_CA_STORE=\"${DENO_TLS_CA_STORE:-system}\""), all);
    }

    @Test
    void aTemplatesOwnSetIfUnsetValueBeatsTheDefault() {
        var incus = mock(IncusClient.class);
        var container = recordingContainer(incus);
        var imageDef = new ImageDef();
        imageDef.setName("tpl-x");
        imageDef.setEnv(List.of(EnvEntry.setIfUnset("SSL_CERT_FILE", "/corp/ca.pem")));

        GuestProvisioning.writeEnvFile(container, imageDef, Map.of("tpl-x", imageDef), List.of(), "tpl-x");

        var all = String.join("\n", writtenScripts(incus));
        assertTrue(all.contains("${SSL_CERT_FILE:-/corp/ca.pem}"), all);
        assertFalse(all.contains("${SSL_CERT_FILE:-/etc/pki"), all);
    }

    /**
     * The helper, both environment drop-ins and the path units go to the guest in one exec. Run
     * here against a scratch root, it writes each file whole and enables both watches.
     */
    @Test
    void oneExecInstallsTheHelperItsEnvironmentAndItsPathUnits(@TempDir Path root) throws Exception {
        var incus = mock(IncusClient.class);
        var container = recordingContainer(incus);

        new GuestProvisioning.TrustBinding(container).bindTrustStores();

        var script = writtenScripts(incus).getFirst();
        assertTrue(script.startsWith("sh -c set -e\n"), script);
        Files.createDirectories(root.resolve("bin"));
        // systemctl enable says what it linked on stderr, agentuser's frame, unless --quiet
        Files.writeString(root.resolve("bin/systemctl"), "#!/bin/sh\necho \"$*\" > " + root.resolve("enabled")
                + "\ncase \"$1 $2\" in 'enable --quiet') ;; *) echo 'Created symlink /etc/x.path' >&2 ;; esac\n");
        root.resolve("bin/systemctl").toFile().setExecutable(true);
        var guestScript = script.substring("sh -c ".length())
                .replace("'/usr/", "'" + root + "/usr/").replace("'/etc/", "'" + root + "/etc/")
                // Here as this user: no agentuser to switch to
                .replace("'su' '-' 'agentuser' '-c' ", "sh -c ");
        var run = runScript(root, guestScript);
        assertEquals(0, run.exitCode(), run.toString());
        var frames = GuestProvisioning.trustHelperResults(run);
        assertEquals(2, frames.size(), run.toString());
        assertTrue(frames.stream().noneMatch(f -> f.stdout().contains("Created symlink")), frames.toString());

        var helper = root.resolve(GuestProvisioning.TRUST_HELPER_PATH.substring(1));
        assertTrue(Files.isExecutable(helper));
        assertEquals(GuestProvisioning.TRUST_HELPER_SCRIPT.strip(), Files.readString(helper).strip());
        assertTrue(Files.readString(root.resolve(GuestProvisioning.TRUST_SYSTEM_CONF_D.substring(1)))
                .startsWith("[Manager]\nDefaultEnvironment="));
        assertTrue(Files.exists(root.resolve(GuestProvisioning.TRUST_ENVIRONMENT_D.substring(1))));
        for (var unit : List.of("system.path", "system.service", "home.path", "home.service")) {
            assertTrue(Files.exists(root.resolve("etc/systemd/system/isx-trust-" + unit)), unit);
        }
        assertEquals("enable --quiet isx-trust-system.path isx-trust-home.path", Files.readString(root.resolve("enabled")).strip());
    }

    @Test
    void aWriteThatFailsFailsTheBindWithWhatItSaid(@TempDir Path root) throws Exception {
        var incus = mock(IncusClient.class);
        new GuestProvisioning.TrustBinding(recordingContainer(incus)).bindTrustStores();
        Files.createDirectories(root.resolve("bin"));
        Files.writeString(root.resolve("bin/systemctl"), "#!/bin/sh\necho 'Failed to enable unit' >&2\nexit 1\n");
        root.resolve("bin/systemctl").toFile().setExecutable(true);

        var run = runScript(root, writtenScripts(incus).getFirst().substring("sh -c ".length())
                .replace("'/usr/", "'" + root + "/usr/").replace("'/etc/", "'" + root + "/etc/"));

        assertEquals(1, run.exitCode(), run.toString());
        assertTrue(run.stderr().contains("Failed to enable unit"), run.toString());
        assertEquals("", run.stdout().forParsing(), "no helper ran after the failed write");
    }

    private static IncusClient.ExecResult runScript(Path root, String script) throws Exception {
        var run = new ProcessBuilder("sh", "-c", script);
        run.environment().put("PATH", root.resolve("bin") + ":" + System.getenv("PATH"));
        var process = run.start();
        process.getOutputStream().close();
        var err = new java.io.ByteArrayOutputStream();
        var drain = Thread.ofVirtual().start(() -> {
            try {
                process.getErrorStream().transferTo(err);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
        var out = new String(process.getInputStream().readAllBytes());
        drain.join();
        return new IncusClient.ExecResult(process.waitFor(), out, err.toString());
    }

    @Test
    void theEnvironmentDropInSortsFirstSoAnyOtherFileOverridesIt() {
        var all = GuestProvisioning.trustEnvironmentDScript();
        // First in filename order, so a user's own file wins; plain values, because the
        // ${NAME:-value} form broke rootless podman's registry pulls in CI.
        assertTrue(all.contains("cat > '/etc/environment.d/00-isx-trust.conf'"), all);
        assertTrue(all.contains("\nSSL_CERT_FILE=" + PEM + "\n"), all);
        assertFalse(all.contains("${"), all);
    }

    @Test
    void systemServicesGetTheVariablesFromTheSystemManager() {
        // #2748: a system service reads neither isx-env.sh nor environment.d, so Node.js in a
        // GitHub Actions runner installed as a service rejected the proxy's certificates.
        var all = GuestProvisioning.trustEnvironmentDScript();
        assertTrue(all.contains("cat > '/etc/systemd/system.conf.d/00-isx-trust.conf'"), all);
        var line = all.lines().filter(l -> l.startsWith("DefaultEnvironment=")).findFirst().orElseThrow();
        var assignments = List.of(line.substring("DefaultEnvironment=".length()).split(" "));
        GuestProvisioning.TRUST_ENV.forEach((name, value) ->
                assertTrue(assignments.contains(name + "=" + value), name + " in " + line));
        assertEquals(GuestProvisioning.TRUST_ENV.size(), assignments.size(), line);
        assertTrue(all.contains("[Manager]\nDefaultEnvironment="), all);
    }

    @Test
    void theTrustVariablesNameTheStoreUpdateCaTrustExtracts() {
        // ca-certificates 2026.2.90 (Fedora 44) no longer ships /etc/pki/tls/certs/ca-bundle.crt;
        // curl then fails with "(77) error adding trust anchors" in every login shell (#713).
        GuestProvisioning.TRUST_ENV.forEach((name, value) -> {
            if (value.startsWith("/") && !name.equals("SSL_CERT_DIR")) assertEquals(PEM, value, name);
        });
        assertEquals(HASH_DIR, GuestProvisioning.TRUST_ENV.get("SSL_CERT_DIR"));
    }

    @Test
    void theHelperBindsCertifiToTheSameBundleAsTheVariables(@TempDir Path tmp) throws Exception {
        var script = Files.readString(helper(tmp));
        assertTrue(script.contains("bundle=${ISX_TRUST_PEM_BUNDLE:-" + PEM + "}"), script);
    }

    @Test
    void theHelperBindsJdksToTheJavaStoreUpdateCaTrustExtracts(@TempDir Path tmp) throws Exception {
        // /etc/pki/java/cacerts is a ca-certificates compat link, as /etc/pki/tls/certs/ca-bundle.crt
        // was until 2026.2.90 dropped it (#713); the extracted file is what update-ca-trust writes.
        var script = Files.readString(helper(tmp));
        assertTrue(script.contains("store=${ISX_TRUST_JAVA_STORE:-" + JAVA_STORE + "}"), script);
    }

    @ParameterizedTest
    @ValueSource(strings = {PEM, JAVA_STORE})
    void buildFailsBeforeWritingTheVariablesWhenTheBaseImageLacksAStore(String store, @TempDir Path root)
            throws Exception {
        // The guest's scripts run in a real shell, with /etc under root: only the other store exists.
        for (var present : List.of(PEM, JAVA_STORE)) {
            if (present.equals(store)) continue;
            var file = root.resolve(present.substring(1));
            Files.createDirectories(file.getParent());
            Files.writeString(file, "x");
        }
        var incus = mock(IncusClient.class);
        when(incus.shellExec(anyString(), any(String[].class))).thenAnswer(inv -> {
            var command = List.of(inv.getArguments()).subList(1, inv.getArguments().length).stream()
                    .map(String.class::cast).map(a -> a.replace("'/etc/", "'" + root + "/etc/")).toList();
            var errFile = Files.createTempFile(root, "stderr", "");
            var process = new ProcessBuilder(command).redirectError(errFile.toFile()).start();
            var out = new String(process.getInputStream().readAllBytes());
            var exit = process.waitFor();
            return new IncusClient.ExecResult(exit, out, Files.readString(errFile));
        });
        var container = Container.forBuildSteps(incus, "test");
        var imageDef = new ImageDef();
        imageDef.setName("tpl-x");

        var e = assertThrows(RuntimeException.class, () ->
                GuestProvisioning.writeEnvFile(container, imageDef, Map.of("tpl-x", imageDef), List.of(), "tpl-x"));
        assertTrue(e.getMessage().contains("no system CA store at " + root + store), e.getMessage());
        assertFalse(Files.exists(root.resolve(EnvResolver.GUEST_PATH.substring(1))));
        verify(incus, times(1)).shellExec(anyString(), any(String[].class));
    }

    @Test
    void javaIsNeverBoundThroughAVariable() {
        // JAVA_TOOL_OPTIONS and JDK_JAVA_OPTIONS print "Picked up ..." and break OpenJDK's
        // configure (#464); a Java store is bound by symlink only.
        assertFalse(GuestProvisioning.TRUST_ENV.containsKey("JAVA_TOOL_OPTIONS"));
        assertFalse(GuestProvisioning.TRUST_ENV.containsKey("JDK_JAVA_OPTIONS"));
    }

    @Test
    void buildInstallsTheHelperTheDropInAndRunsTheHelperOnTheImageJdks() {
        var incus = mock(IncusClient.class);
        var container = recordingContainer(incus);

        new GuestProvisioning.TrustBinding(container).bindTrustStores();

        var all = String.join("\n", writtenScripts(incus));
        assertTrue(all.contains("cat > '/usr/local/bin/isx-trust'"), all);
        assertTrue(all.contains("cat > '/etc/environment.d/00-isx-trust.conf'"), all);
        assertTrue(all.contains("SSL_CERT_FILE=" + PEM), all);
        assertTrue(all.contains("/usr/local/bin/isx-trust /usr/lib/jvm /opt"), all);
    }

    @Test
    void buildWatchesWhereRuntimesLandWithOnePathUnitPerOwner() {
        // #515: a JDK that lands after the build (sdk install, a Gradle toolchain, a GraalVM
        // unpacked into ~/opt) is bound without anyone running a command.
        var incus = mock(IncusClient.class);
        var container = recordingContainer(incus);

        new GuestProvisioning.TrustBinding(container).bindTrustStores();

        var all = String.join("\n", writtenScripts(incus));
        assertTrue(all.contains("cat > '/etc/systemd/system/isx-trust-system.path'"), all);
        assertTrue(all.contains("PathChanged=/usr/lib/jvm\nPathChanged=/opt\nPathChanged=/usr/local\n"), all);
        assertTrue(all.contains("cat > '/etc/systemd/system/isx-trust-home.path'"), all);
        for (var dir : List.of("opt", ".jdks", ".sdkman/candidates/java", ".gradle/jdks",
                ".jbang/cache/jdks", ".local/share/mise/installs/java", ".asdf/installs/java")) {
            assertTrue(all.contains("PathChanged=/home/agentuser/" + dir + "\n"), dir + "\n" + all);
        }
        assertTrue(all.contains("WantedBy=paths.target"), all);
        assertTrue(all.contains("Type=oneshot\nExecStart=/usr/local/bin/isx-trust --settle /usr/lib/jvm /opt /usr/local\n"), all);
        assertTrue(all.contains("Type=oneshot\nUser=agentuser\nExecStart=/usr/local/bin/isx-trust --settle /home/agentuser/opt "), all);
        assertTrue(all.contains("systemctl enable --quiet isx-trust-system.path isx-trust-home.path"), all);
    }

    @Test
    void bothBuildPathsBindAfterTheReposAreClonedAndTheirPrimesHaveRun() throws Exception {
        // A prime may download a runtime into a watched directory (./gradlew build provisions a
        // toolchain into ~/.gradle/jdks). Nothing else binds it in a build: a path unit does not
        // fire at boot for content already there. The build has no fake guest to run (see
        // BuildCommandAccountsWiringTest), so this pins the order in the source.
        var src = Files.readString(Path.of("src/main/java/dev/incusspawn/command/BuildCommand.java"));
        for (var method : List.of("void buildFromParent(", "void buildFromScratch(")) {
            int start = src.indexOf(method);
            assertTrue(start >= 0, method);
            int next = src.indexOf("\n    }\n", start);
            var body = src.substring(start, next < 0 ? src.length() : next);
            int clone = body.lastIndexOf("cloneRepos(container");
            int bind = body.indexOf("trust.bindTrustStores()");
            assertTrue(clone >= 0 && bind > clone, method + ": bindTrustStores must follow cloneRepos");
        }
    }

    @Test
    void bothBuildPathsBindBeforeTheReposPrimesToo() throws Exception {
        // A layer that adds a vendor JDK (labsjdk, JAVA_HOME=/opt/jdks/...) and primes with it
        // needs the isx CA before the prime runs, and a prime may run isx-trust itself; the bind
        // after cloneRepos covers what a prime downloads. Both are in the source order because
        // the build has no fake guest to run.
        var src = Files.readString(Path.of("src/main/java/dev/incusspawn/command/BuildCommand.java"));
        for (var method : List.of("void buildFromParent(", "void buildFromScratch(")) {
            int start = src.indexOf(method);
            var body = src.substring(start, src.indexOf("\n    }\n", start));
            int early = body.indexOf("trust.bindInstalledRuntimes(");
            assertTrue(early >= 0 && early < body.indexOf("cloneRepos(container"), method + ": bind before cloneRepos");
        }
    }

    @Test
    void aPrimeIsRetriedOnTheSymptomsTheAgentContextNames() {
        // #1746: the build's retry and the agent's advice recognise the same failures.
        var context = dev.incusspawn.config.AgentContextGenerator
                .generate("tpl-x", List.of(), List.of(), List.of(), List.of()).replaceAll("\\s+", " ");
        for (var symptom : GuestProvisioning.UNTRUSTED_CERTIFICATE) {
            assertTrue(context.contains("`" + symptom + "`"), symptom + "\n" + context);
        }
    }

    @Test
    void helperWithoutArgumentsBindsAgentusersDirectoriesWhateverHomeIs(@TempDir Path tmp) throws Exception {
        // `sudo isx-trust` has HOME=/root; the table is agentuser's.
        var script = Files.readString(helper(tmp));
        assertFalse(script.contains("$HOME"), script);
        assertTrue(script.contains("home=/home/agentuser\n"), script);
        assertTrue(script.contains("\"$home/.gradle/jdks\""), script);
    }

    @Test
    void helperDoesNotLinkInsideADirectoryThatSitsWhereTheFileShouldBe(@TempDir Path tmp) throws Exception {
        var store = Files.writeString(tmp.resolve("system-cacerts"), "system");
        var elsewhere = Files.createDirectories(tmp.resolve("elsewhere"));
        var security = Files.createDirectories(tmp.resolve("opt/jdk/lib/security"));
        Files.createSymbolicLink(security.resolve("cacerts"), elsewhere);

        run(helper(tmp), store, tmp.resolve("opt"));

        try (var inside = Files.list(elsewhere)) {
            assertEquals(0, inside.count(), "ln -sf would have created elsewhere/system-cacerts");
        }
    }

    @Test
    void theInotifyEstimateCountsOneInstancePerWatchedDirectory() {
        // systemd opens one inotify instance per PathChanged=; doctor's estimate has to follow.
        assertEquals(10 + GuestProvisioning.TRUST_SYSTEM_DIRS.size() + GuestProvisioning.TRUST_HOME_DIRS.size(),
                dev.incusspawn.incus.IncusDiagnostics.INOTIFY_INSTANCES_PER_CONTAINER);
    }

    @Test
    void theLandingDirectoriesNeedNoQuotingInAUnitFile() {
        // They go unquoted into PathChanged= and ExecStart=, where a space splits and % expands.
        for (var dir : GuestProvisioning.TRUST_SYSTEM_DIRS) assertTrue(dir.matches("/[\\w./-]+"), dir);
        for (var dir : GuestProvisioning.TRUST_HOME_DIRS) assertTrue(dir.matches("/[\\w./-]+"), dir);
    }

    @Test
    void buildBindsTheHomeDirectoriesAsTheirOwner() {
        var incus = mock(IncusClient.class);
        var container = recordingContainer(incus);

        new GuestProvisioning.TrustBinding(container).bindTrustStores();

        var all = String.join("\n", writtenScripts(incus));
        assertTrue(all.contains("'su' '-' 'agentuser' '-c' 'export PATH=/usr/local/sbin:/usr/local/bin:$PATH;"
                + " /usr/local/bin/isx-trust '\"'\"'/home/agentuser/opt'\"'\"' '\"'\"'/home/agentuser/.jdks'\"'\"' "), all);
        verify(incus, never()).execInContainer(any(), any(), any());
    }

    @Test
    void aBuildWritesTheHelperOnceAndBindsInOneExecEachTime() throws Exception {
        // A layer with primes binds before them and the build binds again after them: two execs,
        // where each was three (the helper's write, root's run, agentuser's run), and one write of
        // the helper between them.
        var incus = mock(IncusClient.class);
        var container = recordingContainer(incus);
        var trust = new GuestProvisioning.TrustBinding(container);

        trust.bindInstalledRuntimes(primed());
        trust.bindInstalledRuntimes(primed());
        trust.bindTrustStores();

        var scripts = writtenScripts(incus);
        assertEquals(3, scripts.size(), String.join("\n---\n", scripts));
        verify(incus, never()).execInContainer(any(), any(), any());
        assertEquals(1, scripts.stream().filter(s -> s.contains("cat > '/usr/local/bin/isx-trust'")).count());
        assertTrue(scripts.getFirst().contains("cat > '/usr/local/bin/isx-trust'"), "written before the first run");
        assertTrue(scripts.stream().allMatch(s -> s.contains(GuestProvisioning.RUN_TRUST_HELPER)));
    }

    @Test
    void theHelpersTwoRunsAreReportedApartFromOneExec(@TempDir Path tmp) throws Exception {
        // The framing RUN_TRUST_HELPER prints, read back: root's on stdout, agentuser's on stderr.
        var exec = new IncusClient.ExecResult(0, "bound /opt/jdk\n0", "isx-trust: /etc/pki/x is missing or empty\nsecond line\n1");
        var results = GuestProvisioning.trustHelperResults(exec);
        assertEquals(List.of(new IncusClient.ExecResult(0, "bound /opt/jdk", ""),
                new IncusClient.ExecResult(1, "isx-trust: /etc/pki/x is missing or empty\nsecond line", "")), results);

        // A line the shell printed before the helper's output stays part of it, not a failed frame
        var stray = GuestProvisioning.trustHelperResults(new IncusClient.ExecResult(0, "bound /opt/jdk\n0", "-bash: warning\nbound\n0"));
        assertEquals(new IncusClient.ExecResult(0, "-bash: warning\nbound", ""), stray.getLast());

        // A template built before isx-trust: the shell's 127, as UpdateAllCommand expects
        var missing = GuestProvisioning.trustHelperResults(new IncusClient.ExecResult(0, "not found\n127", "not found\n127"));
        assertEquals(127, missing.getFirst().exitCode());

        // An exec that did not run the script through is one failure, with what it said
        var broken = GuestProvisioning.trustHelperResults(new IncusClient.ExecResult(-1, "", "websocket closed"));
        assertEquals(List.of(new IncusClient.ExecResult(-1, "", "websocket closed")), broken);

        // One whose output lost its middle still says how the run ended, and still shows nothing the cut fell in (#3594)
        var cut = dev.incusspawn.config.Printed.endsOf("bound\nhttps://bob:hun", "\n[a gap]\n", "ter2secret@git.example/x\nit failed\n1");
        var ends = GuestProvisioning.trustHelperResults(new IncusClient.ExecResult(0, cut, dev.incusspawn.config.Printed.of("bound\n0"), null));
        assertEquals(List.of(1, 0), ends.stream().map(IncusClient.ExecResult::exitCode).toList());
        assertEquals("bound\n\n[a gap]\nit failed", ends.getFirst().stdout().toString());

        // And the script itself prints that framing, run here in a real shell
        // Here as this user: no agentuser to switch to
        var script = GuestProvisioning.RUN_TRUST_HELPER.replace("/usr/local/bin/isx-trust", tmp.resolve("isx-trust").toString())
                .replace("'su' '-' 'agentuser' '-c' ", "sh -c ");
        Files.writeString(tmp.resolve("isx-trust"), "#!/bin/sh\necho \"ran on $1\"\nexit 3\n");
        tmp.resolve("isx-trust").toFile().setExecutable(true);
        var run = new ProcessBuilder("sh", "-c", script).start();
        run.getOutputStream().close();
        var stdout = new String(run.getInputStream().readAllBytes());
        var stderr = new String(run.getErrorStream().readAllBytes());
        assertEquals(0, run.waitFor());
        var parsed = GuestProvisioning.trustHelperResults(new IncusClient.ExecResult(0, stdout, stderr));
        assertEquals(List.of(new IncusClient.ExecResult(3, "ran on /usr/lib/jvm", ""),
                new IncusClient.ExecResult(3, "ran on /home/agentuser/opt", "")), parsed);
    }

    @Test
    void aBindWhoseRunFailedWarnsAndTheBuildGoesOn() {
        // A failed run that did not leave a runtime unbound is the shell around the helper failing,
        // and a template whose JDK distrusts the isx CA should not ship without a word.
        var incus = mock(IncusClient.class);
        when(incus.shellExec(anyString(), any(String[].class)))
                .thenReturn(new IncusClient.ExecResult(0, "\n0", "su: user agentuser does not exist\n1"));
        var trust = new GuestProvisioning.TrustBinding(Container.forBuildSteps(incus, "test"));

        var said = RecordingOutput.during(trust::bindTrustStores);

        var warned = said.events(RecordingOutput.Kind.WARN).stream()
                .map(RecordingOutput.Event::msg).toList();
        assertEquals(1, warned.size(), String.join("\n", warned));
        assertTrue(warned.getFirst().contains("as agentuser on /home/agentuser/opt"), warned.getFirst());
        assertTrue(warned.getFirst().contains("su: user agentuser does not exist"), warned.getFirst());

        // A runtime the helper left unbound is named with why (#3097), once a build: it is still
        // unbound at the build's later binds, where only a runtime not named yet is warned about
        var first = GuestProvisioning.TRUST_UNBOUND_LINE + "could not link /opt/x/lib/security/cacerts\n";
        var summary = "isx-trust: 1 runtime(s) left unbound, the first: could not link /opt/x/lib/security/cacerts\n";
        when(incus.shellExec(anyString(), any(String[].class)))
                .thenReturn(new IncusClient.ExecResult(0, first + summary + GuestProvisioning.TRUST_LEFT_UNBOUND, "\n0"));
        var unbound = warnings(trust);
        assertEquals(1, unbound.size(), String.join("\n", unbound));
        assertEquals("isx-trust left a runtime unbound as root on /usr/lib/jvm, /opt, /usr/local:"
                + " could not link /opt/x/lib/security/cacerts", unbound.getFirst());
        assertTrue(warnings(trust).isEmpty());
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(new IncusClient.ExecResult(0, first
                + GuestProvisioning.TRUST_UNBOUND_LINE + "could not link /opt/y/lib/security/cacerts\n"
                + summary.replace("1 runtime", "2 runtime") + GuestProvisioning.TRUST_LEFT_UNBOUND, "\n0"));
        assertEquals(List.of("isx-trust left a runtime unbound as root on /usr/lib/jvm, /opt, /usr/local:"
                + " could not link /opt/y/lib/security/cacerts"), warnings(trust));

        // Runs that passed say nothing, and neither does an exec that printed no frame at all
        for (var passed : List.of(new IncusClient.ExecResult(0, "\n0", "\n0"), new IncusClient.ExecResult(0, "", ""))) {
            when(incus.shellExec(anyString(), any(String[].class))).thenReturn(passed);
            var quiet = RecordingOutput.during(trust::bindTrustStores);
            assertTrue(quiet.events(RecordingOutput.Kind.WARN).isEmpty(), passed.toString());
        }
    }

    private static List<String> warnings(GuestProvisioning.TrustBinding trust) {
        return RecordingOutput.during(trust::bindTrustStores).events(RecordingOutput.Kind.WARN).stream()
                .map(RecordingOutput.Event::msg).toList();
    }

    private static ImageDef primed() throws Exception {
        return ImageDef.parseYaml("name: tpl-primed\nrepos:\n"
                + "  - url: https://github.com/a/b.git\n    path: ~/b\n    prime: ./fetch-deps\n");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aLayerIsBoundBeforePrimesOnlyWhenItHasSome(boolean primed) throws Exception {
        // Every bind walks /usr/lib/jvm, /opt, /usr/local and agentuser's landing directories, so
        // a layer without primes, the common case for a child template, binds only after its clones.
        var incus = mock(IncusClient.class);
        var trust = new GuestProvisioning.TrustBinding(recordingContainer(incus));
        var layer = primed ? primed()
                : ImageDef.parseYaml("name: tpl-plain\nrepos:\n  - url: https://github.com/a/b.git\n    path: ~/b\n");

        trust.bindInstalledRuntimes(layer);
        trust.bindTrustStores();

        var scripts = writtenScripts(incus);
        assertEquals(primed ? 2 : 1, scripts.stream().filter(sc -> sc.contains(GuestProvisioning.RUN_TRUST_HELPER)).count(),
                String.join("\n---\n", scripts));
        assertEquals(1, scripts.stream().filter(sc -> sc.contains("cat > '/usr/local/bin/isx-trust'")).count());
    }

    // --- the helper itself, run for real against fake JDK trees ---

    private static Path helper(Path dir) throws Exception {
        var script = dir.resolve("isx-trust");
        try (var is = TrustBindingsTest.class.getClassLoader().getResourceAsStream("isx-trust")) {
            assertNotNull(is, "isx-trust resource");
            Files.write(script, is.readAllBytes());
        }
        script.toFile().setExecutable(true);
        return script;
    }

    private static String run(Path script, Path store, Path... dirs) throws Exception {
        var args = new String[dirs.length];
        for (int i = 0; i < dirs.length; i++) args[i] = dirs[i].toString();
        return run(script, Map.of("ISX_TRUST_JAVA_STORE", store.toString()), args);
    }

    private static String run(Path script, Map<String, String> env, String... args) throws Exception {
        return run(0, script, env, args);
    }

    private static String run(int status, Path script, Map<String, String> env, String... args) throws Exception {
        var cmd = new java.util.ArrayList<String>();
        cmd.add(script.toString());
        cmd.addAll(List.of(args));
        var pb = new ProcessBuilder(cmd).redirectErrorStream(true).directory(script.getParent().toFile());
        pb.environment().putAll(env);
        var p = pb.start();
        var out = new String(p.getInputStream().readAllBytes());
        assertEquals(status, p.waitFor(), out);
        return out;
    }

    @Test
    void helperLinksABundledCacertsAndLeavesTheRestAlone(@TempDir Path tmp) throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/bin/sh")));
        var store = Files.writeString(tmp.resolve("system-cacerts"), "system");
        var bundled = Files.createDirectories(tmp.resolve("opt/graalvm/lib/security"));
        var cacerts = Files.writeString(bundled.resolve("cacerts"), "vendor");
        var jsse = Files.writeString(bundled.resolve("jssecacerts"), "keep");
        var unrelated = Files.createDirectories(tmp.resolve("opt/other"));
        var other = Files.writeString(unrelated.resolve("cacerts"), "keep");

        var out = run(helper(tmp), store, tmp.resolve("opt"));

        assertTrue(Files.isSymbolicLink(cacerts), out);
        assertEquals("system", Files.readString(cacerts));
        assertEquals("keep", Files.readString(jsse));
        assertFalse(Files.isSymbolicLink(other));
        assertTrue(out.contains("now trusts the system store"), out);
    }

    @Test
    void helperIsSilentOnASecondRun(@TempDir Path tmp) throws Exception {
        var store = Files.writeString(tmp.resolve("system-cacerts"), "system");
        var bundled = Files.createDirectories(tmp.resolve("opt/jdk/lib/security"));
        Files.writeString(bundled.resolve("cacerts"), "vendor");
        var script = helper(tmp);

        assertFalse(run(script, store, tmp.resolve("opt")).isEmpty());
        assertEquals("", run(script, store, tmp.resolve("opt")));
    }

    @Test
    void helperFollowsADirectoryThatIsASymlink(@TempDir Path tmp) throws Exception {
        var store = Files.writeString(tmp.resolve("system-cacerts"), "system");
        var real = Files.createDirectories(tmp.resolve("graalvm-25/lib/security"));
        var cacerts = Files.writeString(real.resolve("cacerts"), "vendor");
        var link = Files.createSymbolicLink(tmp.resolve("graalvm"), tmp.resolve("graalvm-25"));

        run(helper(tmp), store, link);

        assertTrue(Files.isSymbolicLink(cacerts));
        assertEquals("system", Files.readString(cacerts));
    }

    @Test
    void helperLinksCertifisBundleToTheSystemPemBundle(@TempDir Path tmp) throws Exception {
        var store = Files.writeString(tmp.resolve("system-cacerts"), "system");
        var pem = Files.writeString(tmp.resolve("ca-bundle.crt"), "system pem");
        var certifi = Files.createDirectories(tmp.resolve("venvs/tool/lib/python3.13/site-packages/certifi"));
        var cacert = Files.writeString(certifi.resolve("cacert.pem"), "vendor");
        var other = Files.writeString(Files.createDirectories(tmp.resolve("venvs/tool/share")).resolve("cacert.pem"), "keep");
        // A source checkout of certifi is somebody's working tree, not an installed package.
        var lookalike = Files.writeString(Files.createDirectories(
                tmp.resolve("venvs/tool/lib/python3.13/site-packages/notcertifi")).resolve("cacert.pem"), "keep");
        var checkout = Files.writeString(Files.createDirectories(tmp.resolve("venvs/python-certifi/certifi"))
                .resolve("cacert.pem"), "keep");

        var out = run(helper(tmp), Map.of("ISX_TRUST_JAVA_STORE", store.toString(),
                "ISX_TRUST_PEM_BUNDLE", pem.toString()), "venvs");

        assertTrue(Files.isSymbolicLink(cacert), out);
        assertEquals("system pem", Files.readString(cacert));
        assertFalse(Files.isSymbolicLink(other));
        assertFalse(Files.isSymbolicLink(checkout));
        assertFalse(Files.isSymbolicLink(lookalike));
    }

    @Test
    void helperLeavesCertifiAloneWhenTheSystemBundleIsMissing(@TempDir Path tmp) throws Exception {
        // A link to a missing bundle would leave Python trusting nothing at all (#713).
        var store = Files.writeString(tmp.resolve("system-cacerts"), "system");
        var cacert = Files.writeString(Files.createDirectories(
                tmp.resolve("v/lib/python3.14/site-packages/certifi")).resolve("cacert.pem"), "vendor");

        var out = run(GuestProvisioning.TRUST_LEFT_UNBOUND, helper(tmp), Map.of("ISX_TRUST_JAVA_STORE", store.toString(),
                "ISX_TRUST_PEM_BUNDLE", tmp.resolve("ca-bundle.crt").toString()), "v");

        assertFalse(Files.isSymbolicLink(cacert), out);
        assertEquals("vendor", Files.readString(cacert));
        assertTrue(out.contains("ca-bundle.crt is missing or empty"), out);
    }

    @Test
    void helperDoesNotTakeAnUnresolvableRuntimeForBoundWhenTheStoreDoesNotResolveEither(@TempDir Path tmp)
            throws Exception {
        // Both readlink -f calls answer nothing: a store under a missing directory and a cacerts
        // that links to itself. Two empty answers are not the same file.
        var cacerts = Files.createSymbolicLink(Files.createDirectories(tmp.resolve("opt/jdk/lib/security"))
                .resolve("cacerts"), Path.of("cacerts"));

        var out = run(GuestProvisioning.TRUST_LEFT_UNBOUND, helper(tmp),
                Map.of("ISX_TRUST_JAVA_STORE", tmp.resolve("absent/cacerts").toString()), "opt");

        assertTrue(Files.isSymbolicLink(cacerts), out);
        assertTrue(out.contains("absent/cacerts is missing or empty"), out);
    }

    @Test
    void helperExitsApartWhenItLeavesARuntimeUnboundAndNamesItLast(@TempDir Path tmp) throws Exception {
        // #3097: a runtime the helper found and could not bind fails its run, so the build and
        // update-all warn; the others it found are still bound, and nothing to bind passes.
        var store = Files.writeString(tmp.resolve("system-cacerts"), "system");
        var cacerts = Files.writeString(Files.createDirectories(tmp.resolve("opt/jdk/lib/security")).resolve("cacerts"), "vendor");
        var cacert = Files.writeString(Files.createDirectories(
                tmp.resolve("opt/py/lib/python3.14/site-packages/certifi")).resolve("cacert.pem"), "vendor");
        var env = Map.of("ISX_TRUST_JAVA_STORE", store.toString(),
                "ISX_TRUST_PEM_BUNDLE", tmp.resolve("ca-bundle.crt").toString());

        // A later directory's bind still comes before the line, which counts the whole pass
        var later = Files.writeString(Files.createDirectories(tmp.resolve("later/jdk/lib/security")).resolve("cacerts"), "vendor");

        var out = run(GuestProvisioning.TRUST_LEFT_UNBOUND, helper(tmp), env, "opt", "later");

        assertTrue(Files.isSymbolicLink(cacerts), out);
        assertTrue(Files.isSymbolicLink(later), out);
        assertFalse(Files.isSymbolicLink(cacert), out);
        var last = out.strip().lines().reduce((a, b) -> b).orElse("");
        assertTrue(last.contains("1 runtime(s) left unbound") && last.contains("opt/py/lib/python3.14/site-packages/certifi/cacert.pem"), out);
        // isx reads which runtimes were left from their own lines
        var left = GuestProvisioning.leftUnbound(new IncusClient.ExecResult(3, out, ""));
        assertEquals(1, left.size(), out);
        assertTrue(left.getFirst().endsWith("left opt/py/lib/python3.14/site-packages/certifi/cacert.pem as it is"), out);

        // The same with --settle, which the path units run: the last pass decides
        var pb = new ProcessBuilder(helper(tmp).toString(), "--settle", "opt").redirectErrorStream(true)
                .directory(tmp.toFile());
        pb.environment().putAll(env);
        pb.environment().put("ISX_TRUST_SETTLE", "0");
        var p = pb.start();
        var settled = new String(p.getInputStream().readAllBytes());
        assertEquals(GuestProvisioning.TRUST_LEFT_UNBOUND, p.waitFor(), settled);

        Files.writeString(tmp.resolve("ca-bundle.crt"), "system pem");
        run(helper(tmp), env, "opt");
        assertTrue(Files.isSymbolicLink(cacert));
    }

    @Test
    void helperSettlingBindsARuntimeThatFinishesUnpackingAfterTheFirstPass(@TempDir Path tmp) throws Exception {
        var store = Files.writeString(tmp.resolve("system-cacerts"), "system");
        Files.writeString(Files.createDirectories(tmp.resolve("opt/first/lib/security")).resolve("cacerts"), "vendor");
        var late = Files.createDirectories(tmp.resolve("opt/late/lib/security"));

        var pb = new ProcessBuilder(helper(tmp).toString(), "--settle", tmp.resolve("opt").toString())
                .redirectErrorStream(true);
        // A stub sleep: the pause between the passes lasts until the late runtime is there, or for
        // about 10 s, so a first pass that binds nothing fails this test rather than hanging it
        var unpacked = tmp.resolve("unpacked");
        var bin = Files.createDirectories(tmp.resolve("bin"));
        var sleep = Files.writeString(bin.resolve("sleep"),
                "#!/bin/sh\nPATH=${PATH#*:}\ni=0\nwhile [ ! -e '" + unpacked + "' ] && [ $i -lt 500 ]; do i=$((i + 1)); sleep 0.02; done\n");
        assertTrue(sleep.toFile().setExecutable(true));
        pb.environment().put("PATH", bin + ":" + pb.environment().get("PATH"));
        pb.environment().put("ISX_TRUST_JAVA_STORE", store.toString());
        pb.environment().put("ISX_TRUST_SETTLE", "5");
        var p = pb.start();
        var reader = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
        // The first pass has bound "first"; "late" finishes unpacking only now.
        assertTrue(reader.readLine().contains("opt/first/lib/security/cacerts"));
        var cacerts = Files.writeString(late.resolve("cacerts"), "vendor");
        Files.createFile(unpacked);
        var rest = reader.lines().collect(java.util.stream.Collectors.joining("\n"));
        assertEquals(0, p.waitFor(), rest);

        assertTrue(Files.isSymbolicLink(cacerts), rest);
        assertEquals("system", Files.readString(cacerts));
    }

    @Test
    void helperLinksPipsVendoredCertifiToo(@TempDir Path tmp) throws Exception {
        var store = Files.writeString(tmp.resolve("system-cacerts"), "system");
        var pem = Files.writeString(tmp.resolve("ca-bundle.crt"), "system pem");
        var vendored = Files.writeString(Files.createDirectories(
                tmp.resolve("v/lib/python3.13/site-packages/pip/_vendor/certifi")).resolve("cacert.pem"), "vendor");

        run(helper(tmp), Map.of("ISX_TRUST_JAVA_STORE", store.toString(),
                "ISX_TRUST_PEM_BUNDLE", pem.toString()), "v");

        assertTrue(Files.isSymbolicLink(vendored));
    }

    @Test
    void helperSettlingStopsAfterFiveRoundsEvenIfTheDirectoryKeepsChanging(@TempDir Path tmp) throws Exception {
        var store = Files.writeString(tmp.resolve("system-cacerts"), "system");
        var opt = Files.createDirectories(tmp.resolve("opt"));
        // The pause between two passes is where the directory changes: a stub sleep adds an entry each time
        var bin = Files.createDirectories(tmp.resolve("bin"));
        var sleep = Files.writeString(bin.resolve("sleep"), "#!/bin/sh\nexec mktemp -d '" + opt + "/eXXXXXX' >/dev/null\n");
        assertTrue(sleep.toFile().setExecutable(true));
        var pb = new ProcessBuilder(helper(tmp).toString(), "--settle", opt.toString())
                .redirectErrorStream(true).redirectOutput(tmp.resolve("out").toFile());
        pb.environment().put("PATH", bin + ":" + pb.environment().get("PATH"));
        pb.environment().put("ISX_TRUST_JAVA_STORE", store.toString());
        pb.environment().put("ISX_TRUST_SETTLE", "1");
        var p = pb.start();
        try {
            assertTrue(p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS),
                    "the settle loop must end although the directory keeps changing");
        } finally {
            p.destroyForcibly();
        }
        assertEquals(0, p.exitValue(), Files.readString(tmp.resolve("out")));
        try (var entries = Files.list(opt)) {
            assertEquals(5, entries.count(), "one new entry for each round's pause");
        }
    }

    @Test
    void helperIgnoresAMissingDirectory(@TempDir Path tmp) throws Exception {
        var store = Files.writeString(tmp.resolve("system-cacerts"), "system");
        assertEquals("", run(helper(tmp), store, tmp.resolve("nowhere")));
    }

    @Test
    void helperPrunesSourceTreesWhileStillBindingRuntimes(@TempDir Path tmp) throws Exception {
        var store = Files.writeString(tmp.resolve("system-cacerts"), "system");
        var realCacerts = Files.writeString(Files.createDirectories(
                tmp.resolve("jvm/jdk-25/lib/security")).resolve("cacerts"), "vendor");
        var sourceCacerts = Files.writeString(Files.createDirectories(
                tmp.resolve("jvm/jdk-25/full_sources/lib/security")).resolve("cacerts"), "source");
        var skipped = new ArrayList<Path>();
        for (var name : List.of("generated_sources", "jmods", "legal", ".git", "__pycache__")) {
            skipped.add(Files.writeString(Files.createDirectories(
                    tmp.resolve("jvm/jdk-25/" + name + "/lib/security")).resolve("cacerts"), name));
        }

        run(helper(tmp), store, tmp.resolve("jvm"));

        assertTrue(Files.isSymbolicLink(realCacerts), "real JDK cacerts should be linked");
        assertFalse(Files.isSymbolicLink(sourceCacerts), "full_sources subtree should be pruned");
        for (var f : skipped) {
            assertFalse(Files.isSymbolicLink(f), f + " should be pruned");
        }
    }

    @Test
    void helperStillBindsARuntimeUnderNodeModules(@TempDir Path tmp) throws Exception {
        var store = Files.writeString(tmp.resolve("system-cacerts"), "system");
        var bundled = Files.writeString(Files.createDirectories(
                tmp.resolve("local/lib/node_modules/pkg/jre/lib/security")).resolve("cacerts"), "vendor");

        run(helper(tmp), store, tmp.resolve("local"));

        assertTrue(Files.isSymbolicLink(bundled), "a JRE an npm package bundles should be linked");
    }

    @Test
    void helperWalksTheDirectoryItIsGivenEvenWhenItsNameIsSkipped(@TempDir Path tmp) throws Exception {
        var store = Files.writeString(tmp.resolve("system-cacerts"), "system");
        var given = tmp.resolve("checkout/.git");
        var bundled = Files.writeString(Files.createDirectories(
                given.resolve("jre/lib/security")).resolve("cacerts"), "vendor");

        run(helper(tmp), store, given);

        assertTrue(Files.isSymbolicLink(bundled), "the directory named on the command line should be walked");
    }
}
