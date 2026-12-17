package dev.incusspawn.util;

import dev.incusspawn.Warnings;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** Where each kind of message goes under each binding the owner of the terminal makes (#1703). */
class OutputBindingTest {

    /** What a terminal was asked to print, as "kind message": {@code warnBanner CA mismatch}. */
    private static List<String> kinds(RecordingOutput terminal) {
        return terminal.events().stream().map(e -> {
            var words = e.kind().name().toLowerCase(java.util.Locale.ROOT).split("_");
            var kind = new StringBuilder(words[0]);
            for (int i = 1; i < words.length; i++) kind.append(Character.toUpperCase(words[i].charAt(0))).append(words[i].substring(1));
            return kind + " " + e.msg();
        }).toList();
    }

    private static void reportEveryKind() {
        BuildOutput.step("Copying");
        BuildOutput.warn("a warning", "what to do");
        BuildOutput.stepWarn("a step's warning");
        BuildOutput.warnBanner("CA mismatch", "rebuild the template");
        BuildOutput.stepFail("a failed step");
        BuildOutput.note("a note");
        Warnings.warn("a definition's warning");
    }

    /**
     * A branch or a build the TUI runs on its released terminal, which it then draws over: every
     * warning is printed and kept in the log, not only {@code BuildOutput.warn} (#1646, #1690). A
     * failed step is printed only: its caller reports the failure on the status line.
     */
    @Test
    void aReleasedTerminalPrintsEveryDiagnosticAndLogsIt() {
        var terminal = new RecordingOutput();
        var log = new ArrayList<String>();
        try (var ignored = BuildOutput.bind(Output.copying(terminal, Output.diagnosticsTo(log::add)))) {
            reportEveryKind();
            BuildOutput.pushWindowTitle("isx:dev-1");
            BuildOutput.windowTitle("isx:dev-1");
            BuildOutput.popWindowTitle();
        }

        assertEquals(List.of("a warning\nwhat to do", "a step's warning", "CA mismatch\nrebuild the template",
                "a definition's warning"), log);
        assertEquals(List.of("step Copying", "warn a warning", "stepWarn a step's warning",
                "warnBanner CA mismatch", "stepFail a failed step", "note a note",
                "warnAside a definition's warning", "pushWindowTitle isx:dev-1", "windowTitle isx:dev-1",
                "popWindowTitle null"), kinds(terminal));
    }

    /** While the TUI draws, a line on the terminal is drawn over: every warning goes to its log, the rest nowhere. */
    @Test
    void whileTheTuiDrawsNothingReachesTheTerminal() {
        var log = new ArrayList<String>();
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var previousOut = System.out;
        var previousErr = System.err;
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        try (var ignored = BuildOutput.bind(Output.diagnosticsTo(log::add))) {
            BuildOutput.header("Starting dev-1");
            try (var group = BuildOutput.group("Tools", "maven-3")) {
                BuildOutput.stepStart("Waiting for the guest...");
                BuildOutput.stepDone();
            }
            reportEveryKind();
            BuildOutput.forceAnsi = true;
            BuildOutput.pushWindowTitle("isx:dev-1");
            BuildOutput.windowTitle("isx:dev-1");
            BuildOutput.popWindowTitle();
        } finally {
            BuildOutput.forceAnsi = null;
            System.setOut(previousOut);
            System.setErr(previousErr);
        }

        assertEquals("", out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8));
        assertEquals(List.of("a warning\nwhat to do", "a step's warning", "CA mismatch\nrebuild the template",
                "a failed step", "a definition's warning"), log);
    }

    /**
     * Before the TUI opens, what {@code Warnings} reports is held for its log, while a warning
     * about a step, like the step, prints as it happens.
     */
    @Test
    void beforeTheTuiOpensNoticesAreHeldAndStepsPrinted() {
        var terminal = new RecordingOutput();
        var held = new ArrayList<String>();
        try (var ignored = BuildOutput.bind(Output.holding(terminal, Output.diagnosticsTo(held::add)))) {
            reportEveryKind();
        }

        assertEquals(List.of("a definition's warning"), held);
        assertEquals(List.of("step Copying", "warn a warning", "stepWarn a step's warning",
                "warnBanner CA mismatch", "stepFail a failed step", "note a note"), kinds(terminal));

        Output.holding(terminal, Output.diagnosticsTo(held::add)).warnAside("asked directly");
        assertEquals("asked directly", held.getLast());
        assertEquals("note a note", kinds(terminal).getLast());
    }

    /**
     * A build the TUI runs copies its warnings into the log the TUI draws from: a definition
     * warning that log already holds is printed for the build, not added to the log again.
     */
    @Test
    void aCopyRemembersWhatItsLogAlreadyReported() {
        var terminal = new RecordingOutput();
        var log = new ArrayList<String>();
        var drawing = Output.diagnosticsTo(log::add);
        Warnings.warn(drawing, "broken tool file");
        try (var ignored = BuildOutput.bind(Output.copying(terminal, drawing))) {
            Warnings.warn("broken tool file");
            Warnings.warn("broken tool file");
        }

        assertEquals(List.of("broken tool file"), log);
        assertEquals(List.of("warnAside broken tool file"), kinds(terminal));
    }

    /** A method {@code Output} gains is forwarded, or the TUI's lent terminal and the CLI's bound output would silently lose it. */
    @Test
    void everyDecoratorForwardsEveryMethodOfOutput() throws Exception {
        for (var method : Output.class.getMethods()) {
            if (java.lang.reflect.Modifier.isStatic(method.getModifiers()) || isAdapter(method)) continue;
            var declared = ForwardingOutput.class.getMethod(method.getName(), method.getParameterTypes());
            assertEquals(ForwardingOutput.class, declared.getDeclaringClass(), method.toString());
        }
        // The copying, holding and underHeader terminals, and BuildOutput.bound(), forward through it
        assertTrue(Output.copying(BuildOutput.terminal(), Output.diagnosticsTo(m -> {})) instanceof ForwardingOutput);
        assertTrue(Output.underHeader(BuildOutput.terminal(), TerminalText.literal("Starting dev")) instanceof ForwardingOutput);
        assertTrue(BuildOutput.bound() instanceof ForwardingOutput);
    }

    /**
     * A method that only hands its message on to another of {@code Output}'s, which is the one an
     * output overrides: each {@code String} overload with a {@link TerminalText} twin (#3163), the
     * twins that take fewer details or a constant's advice, and {@code stepDone()}. Of the methods
     * of one name, the one to override takes no {@code String} message where another takes it as
     * text, and the most parameters.
     */
    private static boolean isAdapter(java.lang.reflect.Method method) {
        var named = java.util.Arrays.stream(Output.class.getMethods())
                .filter(m -> m.getName().equals(method.getName()) && !java.lang.reflect.Modifier.isStatic(m.getModifiers()))
                .toList();
        var typed = named.stream().filter(m -> !takesString(m)).toList();
        var candidates = typed.isEmpty() ? named : typed;
        var primary = candidates.stream().max(java.util.Comparator.comparingInt(java.lang.reflect.Method::getParameterCount)).orElseThrow();
        return !primary.equals(method);
    }

    private static boolean takesString(java.lang.reflect.Method method) {
        return java.util.Arrays.stream(method.getParameterTypes()).anyMatch(t -> t == String.class || t == String[].class);
    }

    /**
     * An output overrides only the method each adapter reaches: one that overrode a {@code String}
     * overload would see only what code outside the gate's list says, and miss what typed code says.
     */
    @Test
    void noOutputOverridesAnAdapter() {
        for (var output : List.<Class<?>>of(ForwardingOutput.class, CopyingOutput.class, DetailsLoggedOutput.class,
                LogOutput.class, TerminalOutput.class, BoundOutput.class, RecordingOutput.class)) {
            for (var method : output.getDeclaredMethods()) {
                if (java.lang.reflect.Modifier.isStatic(method.getModifiers()) || method.isSynthetic()) continue;
                java.lang.reflect.Method inOutput;
                try {
                    inOutput = Output.class.getMethod(method.getName(), method.getParameterTypes());
                } catch (NoSuchMethodException e) {
                    continue;
                }
                assertFalse(isAdapter(inOutput), output.getSimpleName() + " overrides " + inOutput);
            }
        }
    }

    /** What code outside the gate's list hands a String overload reaches the output exactly as given. */
    @Test
    void theStringOverloadsHandTheirTextOnAsGiven() {
        var out = new RecordingOutput();
        String styled = BuildOutput.GREEN + "built" + BuildOutput.RESET;
        out.step(styled);
        try (var block = out.header("Building", null)) {
            block.success(styled);
        }
        out.stepDone((String) null);
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.STEP, styled),
                        new RecordingOutput.Event(RecordingOutput.Kind.HEADER, "Building"),
                        new RecordingOutput.Event(RecordingOutput.Kind.SUCCESS, styled),
                        new RecordingOutput.Event(RecordingOutput.Kind.STEP_DONE, null)),
                out.events());
    }

    /** The recording binding records every kind, or a test could not see a message move to another. */
    @Test
    void theRecorderRecordsEveryMethodOfOutput() throws Exception {
        for (var method : Output.class.getMethods()) {
            if (java.lang.reflect.Modifier.isStatic(method.getModifiers()) || isAdapter(method)) continue;
            var declared = RecordingOutput.class.getMethod(method.getName(), method.getParameterTypes());
            assertEquals(RecordingOutput.class, declared.getDeclaringClass(), method.toString());
        }
    }

    /**
     * The recorder reads as a terminal shows it: it skips a blank warning or note, but not a blank
     * failed step, which still ends the live step, nor a banner with no title, which still prints;
     * it drops a warning's own marker and prints a null detail as one.
     */
    @Test
    void theRecorderSkipsOnlyWhatATerminalSkips() {
        var out = new RecordingOutput();
        out.warn(" ");
        out.warnAside((String) null);
        out.stepWarn("");
        out.note((String) null);
        out.note("  ");
        out.stepFail((String) null);
        out.warnBanner("", "rebuild the template");
        out.warn("Warning: marked", (String) null);

        assertEquals(List.of(RecordingOutput.Kind.STEP_FAIL, RecordingOutput.Kind.WARN_BANNER, RecordingOutput.Kind.WARN),
                out.events().stream().map(RecordingOutput.Event::kind).toList());
        // Its own marker dropped for the ⚠, and a null detail printed as one
        assertEquals(new RecordingOutput.Event(RecordingOutput.Kind.WARN, "marked", "null"), out.events().getLast());
    }

    /** A header reads as one line, as a terminal draws it; a warning's advice goes under it. */
    @Test
    void theRecordersLinesReadAsATerminalShowsThem() {
        var out = new RecordingOutput();
        out.header("Restarting vm1", "VM agent not responding");
        out.buildHeader("tpl-b", 1, 3);
        out.warn("a warning", "what to do");

        assertEquals(List.of("Restarting vm1 VM agent not responding", "tpl-b [1/3]", "a warning\nwhat to do"),
                out.lines());
    }

    /**
     * A command's answer goes to the terminal's stdout, and to the terminal the TUI lends, but
     * nowhere while the TUI draws, where a line would be drawn over.
     */
    @Test
    void resultsReachOnlyATerminal() {
        var terminal = new RecordingOutput();
        try (var ignored = BuildOutput.bind(Output.copying(terminal, Output.diagnosticsTo(m -> fail(m))))) {
            BuildOutput.results().println("Proxy is running.");
            BuildOutput.results().println();
        }
        assertEquals(List.of("Proxy is running.", ""), terminal.resultLines());

        var out = new ByteArrayOutputStream();
        var previousOut = System.out;
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        try (var ignored = BuildOutput.bind(Output.diagnosticsTo(m -> fail(m)))) {
            BuildOutput.results().println("drawn over");
        } finally {
            System.setOut(previousOut);
        }
        assertEquals("", out.toString(StandardCharsets.UTF_8));
        assertEquals(Output.DISCARD, Output.logTo(m -> {}, m -> {}, m -> {}).results());
    }

    /** The proxy's log keeps what shared code reports: progress as info, notes apart, warnings as warnings, one line each. */
    @Test
    void aDaemonsLogKeepsProgressAsInfoAndWarningsAsWarnings() {
        var info = new ArrayList<String>();
        var notes = new ArrayList<String>();
        var warned = new ArrayList<String>();
        try (var ignored = BuildOutput.bind(Output.logTo(info::add, notes::add, warned::add))) {
            try (var block = BuildOutput.header("Proxy setup")) {
                BuildOutput.step("DNS overrides: 3 domains");
                BuildOutput.stepStart("Waiting...");
                BuildOutput.stepDone();
                BuildOutput.note("[debug] GET /v1 -> 1.txt");
                BuildOutput.warn("Warning: could not persist cert", "disk full");
                block.success("Proxy ready");
            }
        }

        assertEquals(List.of("Proxy setup", "DNS overrides: 3 domains", "Waiting...", "Proxy ready"), info);
        assertEquals(List.of("[debug] GET /v1 -> 1.txt"), notes);
        assertEquals(List.of("could not persist cert", "disk full"), warned);
    }

    @Test
    void bindingsClosedOutOfOrderAreRefused() {
        var outer = BuildOutput.bind(Output.diagnosticsTo(m -> {}));
        var inner = BuildOutput.bind(Output.diagnosticsTo(m -> {}));
        try {
            assertThrows(IllegalStateException.class, outer::close);
        } finally {
            inner.close();
            outer.close();
        }
        assertEquals(BuildOutput.terminal(), BuildOutput.current());
    }

    /**
     * A query command's stdout holds only its results: a definition warning raised while it loads
     * goes to stderr alone, without the blank line that ends a command's own warning on stdout.
     */
    @Test
    void aWarningFromCodeWithNoCallerKeepsStdoutClean() {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var previousOut = System.out;
        var previousErr = System.err;
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        Warnings.forgetReported(BuildOutput.terminal());
        try {
            Warnings.warn("broken tool file, seen by " + getClass().getName());
        } finally {
            System.setOut(previousOut);
            System.setErr(previousErr);
        }

        assertEquals("", out.toString(StandardCharsets.UTF_8));
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("⚠ broken tool file"), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void closingABindingPutsThePreviousOneBack() {
        var outer = new ArrayList<String>();
        var inner = new ArrayList<String>();
        try (var ignored = BuildOutput.bind(Output.diagnosticsTo(outer::add))) {
            try (var nested = BuildOutput.bind(Output.diagnosticsTo(inner::add))) {
                BuildOutput.warn("inner");
            }
            BuildOutput.warn("outer");
        }

        assertEquals(List.of("inner"), inner);
        assertEquals(List.of("outer"), outer);
        assertEquals(BuildOutput.terminal(), BuildOutput.current());
    }

    /** What a log shows is made safe, since a warning can quote template text. */
    @Test
    void aLoggedMessageCannotDriveTheTerminal() {
        var log = new ArrayList<String>();
        Output.diagnosticsTo(log::add).warn("Warning: tool \u001b]0;title\u0007x", "line one\nline two");

        var lines = log.get(0).lines().toList();
        assertEquals(3, lines.size(), log.get(0));
        assertTrue(lines.get(0).startsWith("tool "), lines.get(0));
        assertEquals(List.of("line one", "line two"), lines.subList(1, 3));
        assertTrue(log.get(0).chars().noneMatch(c -> c == 0x1b || c == 0x07), log.get(0));
    }
}
