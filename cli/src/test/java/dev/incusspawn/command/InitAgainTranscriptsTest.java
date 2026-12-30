package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.ForcedAnsi;
import dev.incusspawn.util.TerminalOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A transcript of each way {@code isx init} runs outside the first run (#2542), as a terminal
 * shows it: a re-run at a terminal with its menu, a run without a terminal, and each step run
 * alone by name. The setup's own steps run over a host of the test's ({@link
 * InitTranscriptsTest#prepareHost}), on Linux and worded for a Mac through {@link
 * dev.incusspawn.Platform#wordedAs}, and only what cannot be faked prints a marker.
 *
 * <p>Each transcript is written to {@code target/init-again-transcripts/<flow>.txt}, for a person
 * to read, and is held to {@link TranscriptGate}.
 */
@ExtendWith(IsolatedHome.class)
class InitAgainTranscriptsTest {

    static final Path OUT = Path.of("target", "init-again-transcripts");

    /**
     * The words no flow outside the first run uses (.claude/rules/interface-text.md "One word for
     * one thing"): "instance" is what an agent runs in, and "host" is the computer, so neither is
     * here. "MITM" is left out because two step titles say it, and a title is a {@code --plan}
     * value that is not reworded.
     */
    private static final Pattern NEVER = Pattern.compile("(?i)\\b(machines?|containers?|box|placeholders?)\\b");

    /** A template name long enough that its "not built yet" note would carry its question past the frame. */
    private static final String LONG_NAME = "tpl-a-rather-long-template-name-for-wrapping";

    /** One flow: where it runs, what the person types, and which of init's entries it takes. */
    record Flow(String name, String about, boolean macOs, boolean terminal, ScriptedPrompts answers, Entry entry) { }

    @FunctionalInterface
    interface Entry {
        void run(InitTranscriptsTest.Init init) throws Exception;
    }

    static List<Flow> flows() {
        var f = new ArrayList<Flow>();
        Entry again = init -> {
            if (init.macOs) init.doMacOsInit();
            else init.runLinuxAgain(false);
        };
        // The proxy service declined, then every step of the menu, Enter at each, a choice it does not have, and Enter
        var menu = new ScriptedPrompts().line("n", "1", "9", "2", "", "", "3", "", "4", "", "5", "", "9", "");
        f.add(new Flow("01-rerun-linux", "isx init again at a terminal; the service declined; each step of the menu, then Enter",
                false, true, menu, again));
        f.add(new Flow("02-rerun-mac", "isx init again at a terminal; the services declined; each step of the menu, then Enter",
                true, true, new ScriptedPrompts().line("n", "1", "9", "2", "", "", "3", "", "4", "", "5", "", "9", ""), again));
        f.add(new Flow("03-rerun-linux-service", "isx init again at a terminal; the proxy service installed; Enter at the menu",
                false, true, new ScriptedPrompts().line("", ""), again));
        f.add(new Flow("04-no-terminal-linux", "isx init with no terminal, as CI and scripts run it",
                false, false, new ScriptedPrompts(), again));
        f.add(new Flow("05-no-terminal-mac", "isx init with no terminal, as CI and scripts run it",
                true, false, new ScriptedPrompts(), again));
        f.add(new Flow("06-no-sudo-again", "isx init --no-sudo again, its script already run",
                false, true, new ScriptedPrompts().line("n", ""), init -> {
                    init.noSudo = true;
                    init.runLinuxAgain(false);
                }));
        // isx init agent on a host with no tpl-agent: an agent, its account skipped; then again, with the tpl-agent it wrote (#3604)
        f.add(new Flow("17-alone-agent-claude", "isx init agent at a terminal; Claude Code, no account; then isx init agent again",
                false, true, new ScriptedPrompts().line("3", "4"), init -> {
                    init.runOne("agent");
                    init.runOne("agent");
                }));
        for (var step : InitCommand.DEFERRED) {
            f.add(new Flow("10-alone-" + step, "isx init " + step + " at a terminal; Enter at each question",
                    false, true, new ScriptedPrompts().line("", "", "", ""), init -> init.runOne(step)));
            f.add(new Flow("11-alone-" + step + "-no-terminal", "isx init " + step + " with no terminal",
                    false, false, new ScriptedPrompts(), init -> init.runOne(step)));
        }
        f.add(new Flow("12-alone-unknown", "isx init firewall, a step that does not run alone",
                false, true, new ScriptedPrompts(), init -> init.runOne("firewall")));
        // The approval loop, which 10-alone-mcp declines before: a long name that is not built and
        // templates whose agent delegate does not run each say a note before their question
        var decline = new ScriptedPrompts().line("y");
        for (int i = 0; i < 20; i++) decline.line("n");
        f.add(new Flow("13-alone-mcp-approve", "isx init mcp at a terminal; yes, then no to every template",
                false, true, decline, init -> {
                    var images = dev.incusspawn.config.ImageDef.userImagesDir();
                    Files.createDirectories(images);
                    Files.writeString(images.resolve(LONG_NAME + ".yaml"),
                            "name: " + LONG_NAME + "\nparent: tpl-minimal\ntools: [claude]\n");
                    // Gemini CLI is a coding agent that delegate does not run
                    Files.writeString(images.resolve("tpl-gemini.yaml"), "name: tpl-gemini\nparent: tpl-minimal\ntools: [gemini-cli]\n");
                    init.runOne("mcp");
                }));
        // The same loop answered yes, which reaches the list of what was saved
        f.add(new Flow("14-alone-mcp-approve-all", "isx init mcp at a terminal; yes to MCP and to every template",
                false, true, new ScriptedPrompts().line("y", "y", "y", "y", "y", "y"), init -> {
                    seedTemplates("name: " + LONG_NAME + "\nparent: tpl-minimal\ntools: [claude]\n",
                            "name: tpl-bob\nparent: tpl-minimal\ntools: [bob]\n");
                    init.runOne("mcp");
                }));
        // isx init mcp again after approving two of three templates: the re-run's summary names both lists (#2772)
        f.add(new Flow("15-alone-mcp-again", "isx init mcp, approving two of three templates; then isx init mcp again, Enter",
                false, true, new ScriptedPrompts().line("y", "y", "y", "n", ""), init -> {
                    seedTemplates("name: " + LONG_NAME + "\nparent: tpl-minimal\ntools: [claude]\n",
                            "name: tpl-bob\nparent: tpl-minimal\ntools: [bob]\n",
                            "name: tpl-gemini\nparent: tpl-minimal\ntools: [gemini-cli]\n");
                    init.runOne("mcp");
                    init.runOne("mcp");
                }));
        // isx init podman on a host whose AppArmor restricts user namespaces: the question, then Enter (#3010)
        f.add(new Flow("16-alone-podman-restricted", "isx init podman at a terminal, AppArmor restricting user namespaces; Enter",
                false, true, new ScriptedPrompts().line(""), init -> {
                    var restriction = init.root.resolve(HostSetup.USERNS_RESTRICTION.substring(1));
                    Files.createDirectories(restriction.getParent());
                    Files.writeString(restriction, "1\n");
                    init.runOne("podman");
                }));
        f.add(new Flow("18-rerun-wsl", "isx init again on WSL; select the usual VS Code profile",
                false, true, ScriptedPrompts.lines("n", "2", ""), init -> {
                    init.distro = "Fedora";
                    init.runLinuxAgain(false);
                    assertEquals("", dev.incusspawn.tool.VscodeProfile.selection().orElseThrow());
                }));
        f.add(new Flow("19-rerun-wsl-configured", "isx init again on WSL with the editor profile already set",
                false, true, ScriptedPrompts.lines("n", ""), init -> {
                    init.distro = "Fedora";
                    dev.incusspawn.tool.VscodeProfile.select(InitTranscriptsTest.windowsProfile("Fedora"));
                    init.runLinuxAgain(false);
                    assertEquals(InitTranscriptsTest.windowsProfile("Fedora"), dev.incusspawn.tool.VscodeProfile.selection().orElseThrow());
                }));
        f.add(new Flow("20-rerun-wsl-import", "isx init after importing a WSL distribution under another name",
                false, true, ScriptedPrompts.lines("n", "2", ""), init -> {
                    init.distro = "Fedora-copy";
                    dev.incusspawn.tool.VscodeProfile.select(InitTranscriptsTest.windowsProfile("Fedora"));
                    init.runLinuxAgain(false);
                    assertEquals("", dev.incusspawn.tool.VscodeProfile.selection().orElseThrow());
                }));
        return f;
    }

    /** Templates of the person's own, in the directory isx reads them from. */
    static void seedTemplates(String... yamls) throws Exception {
        var dir = dev.incusspawn.config.ImageDef.userImagesDir();
        Files.createDirectories(dir);
        for (var yaml : yamls) {
            var name = yaml.substring("name: ".length(), yaml.indexOf('\n'));
            Files.writeString(dir.resolve(name + ".yaml"), yaml);
        }
    }

    @Test
    void everyFlowIsWrittenAndHeldToTheRulesOfInterfaceText() throws Exception {
        if (Files.isDirectory(OUT)) try (var old = Files.list(OUT)) { for (var f : old.toList()) Files.delete(f); }
        Files.createDirectories(OUT);
        var faults = new ArrayList<String>();
        for (var flow : flows()) {
            var text = transcript(flow);
            Files.writeString(OUT.resolve(flow.name() + ".txt"), text);
            faults.addAll(TranscriptGate.faults(flow.name(), text, NEVER, null));
            var other = flow.macOs() ? "this computer" : "this Mac";
            if (text.substring(text.indexOf('\n') + 1).contains(other)) faults.add(flow.name() + ": says \"" + other + "\"");
            if (flow.name().equals("19-rerun-wsl-configured") && text.contains("A dedicated isx profile")) {
                faults.add(flow.name() + ": asks again for the saved profile");
            }
            if (text.contains("⟪the run threw")) faults.add(flow.name() + ": the run threw");
        }
        Files.writeString(OUT.resolve("faults.txt"), String.join("\n", faults) + "\n");
        assertEquals(List.of(), faults, "against .claude/rules/interface-text.md");
    }

    /** {@code flow} run from a fresh home on a host init set up before, as the terminal shows it. */
    static String transcript(Flow flow) throws Exception {
        IsolatedHome.configFile().toFile().delete();
        Files.deleteIfExists(Environment.configDir().resolve("vscode-profile"));
        var bytes = new ByteArrayOutputStream();
        var out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        var init = new InitTranscriptsTest.Init();
        init.realSetup = true;
        init.noSudoRun = false;
        init.credentials = new InitTranscriptsTest.Host();
        var echoing = new InitTranscriptsTest.Echoing(flow.answers(), out);
        init.prompts = flow.terminal() ? new Prompts() {
            @Override public String readLine() { return echoing.readLine(); }
            @Override public char[] readPassword() { return echoing.readPassword(); }
            @Override public void show(dev.incusspawn.util.TerminalText question) { flow.answers().show(question); }
            @Override public void say(dev.incusspawn.util.TerminalText line) { flow.answers().say(line); }
        } : null;
        try (var ansi = ForcedAnsi.on(); var bound = BuildOutput.bind(TerminalOutput.to(out, out))) {
            dev.incusspawn.Platform.wordedAs(flow.macOs(), () -> {
                out.println("⟪" + flow.about() + (flow.macOs() ? ", on a Mac" : ", on Linux") + "⟫");
                InitTranscriptsTest.prepareHost(init);
                init.screen = out;
                init.macOs = flow.macOs();
                // A computer init set up before
                var marker = Environment.initCompleteMarker();
                Files.createDirectories(marker.getParent());
                Files.writeString(marker, "");
                init.rerun = flow.terminal();
                flow.entry().run(init);
                return null;
            });
        } catch (Exception | AssertionError e) {
            out.println("⟪the run threw: " + e + "⟫");
        } finally {
            dev.incusspawn.util.Privilege.allow();
            if (init.root != null) dev.incusspawn.FileTrees.deleteQuietly(init.root);
        }
        out.flush();
        return InitTranscriptsTest.drawn(bytes.toString(StandardCharsets.UTF_8));
    }
}
