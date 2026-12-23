package dev.incusspawn;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.yaml.JqYaml;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Under {@code pipefail}, {@code writer | grep -q pattern} can read a match as a miss: grep exits at
 * its match, SIGPIPE ends the writer still writing, and the pipeline fails with it. In a guard that
 * should refuse, that miss lets the thing through. It was fixed one place at a time (#2576, #3528,
 * #3532) before this gate (#3536).
 *
 * <p>It reads every shell script and every workflow and action step that runs with {@code pipefail}.
 * A script that another one sources, or that has no {@code #!} line, runs under its caller's options
 * and is read too. The word after a {@code -c} is another shell's script, which does not inherit the option, so
 * it is passed over unless it, or the line before it, names {@code pipefail}. Scripts inside Java
 * and tool definitions, and a {@code grep} behind a wrapper other than those named here, are not seen.
 */
class PipefailGrepGateTest {

    /** A pipe into a grep that stops at its first match, the pipe at the end of a line or the start of one included. */
    private static final Pattern PIPE_TO_QUIET_GREP = Pattern.compile(
            "(?<!\\|)\\|(?!\\|)&?(?:\\s|\\\\\\n)*(?:(?:sudo|command|\\w+=\\S*)\\s+)*[efz]?grep\\b"
                    + "(?:(?:[ \\t]|\\\\\\n)+(?>(?:'[^'\\n]*'|\"(?:[^\"\\\\\\n]|\\\\.)*\"|[^\\s|;&)])+))*?"
                    + "(?:[ \\t]|\\\\\\n)+(?:-[A-Za-z0-9]*q[A-Za-z0-9]*|--quiet|--silent)(?![\\w-])");

    private static final Pattern COMMENT_LINE = Pattern.compile("(?m)^[ \\t]*#.*$");

    /** What {@code sh -c} runs: one shell word, its quoted parts joined ({@code '…'"$x"'…'}). */
    private static final Pattern OTHER_SHELLS_SCRIPT = Pattern.compile(
            "(?<=\\s)-[A-Za-z]*c\\s+((?:'[^']*+'|\"(?:[^\"\\\\]++|\\\\[\\s\\S])*+\"|\\\\[\\s\\S]|[^\\s'\"\\\\|;&()<>]++)++)");

    private static final Pattern NOT_A_NEWLINE = Pattern.compile("[^\\n]");
    private static final Pattern SHEBANG = Pattern.compile("#!\\s*/\\S*(?:/env\\s+(?:-S\\s+)?)?\\S*\\b(?:ba|da|k|z)?sh\\b");
    private static final Pattern WORKFLOW = Pattern.compile("\\.github/(?:workflows|actions)/.*\\.ya?ml");

    /** The file name of a script that a line sources. */
    private static final Pattern SOURCED = Pattern.compile(
            "(?m)(?:^|[;&|({]|\\b(?:then|do|else)\\b)[ \\t]*(?:source|\\.)[ \\t]+[^\\n;&|]*?([\\w.-]+\\.sh)\\b");

    /** Build output and what a checkout fetches. */
    private static final Set<String> SKIPPED = Set.of(".git", "target", "node_modules", ".build");

    /** Tagged since a change to {@code site/} or {@code pages.yml} alone runs only the docs gates. */
    @Test
    @Tag("docs")
    void noPipeIntoGrepQuietUnderPipefail() throws IOException {
        var repo = RawOutputGateTest.repo();
        var strays = new StringBuilder();
        int scripts = 0;
        int steps = 0;
        var files = files(repo);
        var sourced = new HashSet<String>();
        for (var file : files.entrySet()) {
            var text = WORKFLOW.matcher(file.getKey()).matches()
                    ? Files.readString(file.getValue()) : shellScript(file.getValue());
            if (text != null) sourced.addAll(sourcedScripts(text));
        }
        for (var file : files.entrySet()) {
            var path = file.getKey();
            if (WORKFLOW.matcher(path).matches()) {
                for (var step : steps(JqYaml.parse(Files.readString(file.getValue()))).entrySet()) {
                    steps++;
                    report(strays, path + ", " + step.getKey() + ", its script", lines(step.getValue()));
                }
            } else {
                var text = shellScript(file.getValue());
                if (text == null) continue;
                if (!runsWithPipefail(text) && !sourced.contains(file.getValue().getFileName().toString())) continue;
                scripts++;
                report(strays, path, lines(text));
            }
        }
        assertEquals("", strays.toString(),
                "under pipefail a match can read as a miss here: use grep -q ... <<<\"$text\", or <<<\"$(command)\","
                        + " or a match in bash; a command whose failure matters is assigned to a variable first");
        assertTrue(scripts > 0 && steps > 0, "read " + scripts + " scripts and " + steps + " steps with pipefail");
    }

    @Test
    void findsThePipeHoweverItIsWritten() {
        assertEquals(List.of(1, 2, 3, 5, 7, 8, 9, 11, 12, 13, 15, 16), lines("""
                echo "$x" | grep -q a
                ! ls | sudo grep -Fxq -- "$a" && die
                ls |& LC_ALL=C egrep -A 1 -iq a
                ls \\
                  | grep --quiet a
                ls |
                  grep "a" -q
                expect 'api /1.0 | grep -q "x"' "evaluated here"
                sh -c 'true' | grep -q a
                set -o pipefail; bash -c 'x | grep -c y
                  x | grep -q y'
                ls | wc -c | grep -q 5
                ls | grep "a|b; c" -q
                ls | grep -A 1 \\
                  -q a
                ls | grep -qm1 a
                """));
    }

    @Test
    void passesOverWhatPipefailDoesNotReach() {
        assertEquals(List.of(), lines("""
                # ls | grep -q a
                grep -q a <<<"$x" || grep -q b "$f"
                ls | grep -c a || [ 1 -eq 2 ]
                n=$(ls | grep a) -q
                incus exec "$i" -- bash -c '
                    ip addr | grep -q inet && exit 0'
                su -l a -c "env | grep -q \\"$k\\""
                sh -c 'env | grep -q '"$k"' && x | grep -q b'
                """));
    }

    @Test
    void readsTheOptionFromTheScriptOrTheStepsShell() {
        assertTrue(runsWithPipefail("#!/bin/bash\nset -euo pipefail\n"));
        assertTrue(runsWithPipefail("# sourced\nf() { :; }\n"));
        assertEquals(false, runsWithPipefail("#!/bin/bash\n# no pipefail\nset -e\n"));
        var steps = steps(JqYaml.parse("""
                jobs:
                  a:
                    steps:
                      - {name: default, run: x}
                      - {name: bash, shell: bash, run: x}
                      - {name: sets it, run: set -o pipefail}
                  b:
                    defaults: {run: {shell: bash}}
                    steps:
                      - {name: inherits, run: x}
                      - {name: own, shell: "bash -e {0}", run: x}
                """));
        assertEquals(Set.of("a: bash", "a: sets it", "b: inherits"), steps.keySet());
    }

    @Test
    void findsTheScriptsALineSources() {
        assertEquals(List.of("a.sh", "b.sh", "c.sh"), sourcedScripts("""
                source "$HERE/a.sh"
                [ -n "$x" ] && . "$(dirname "$0")/b.sh"
                if true; then source c.sh; fi
                # source d.sh
                bash e.sh . f
                """));
    }

    private static void report(StringBuilder strays, String where, List<Integer> lines) {
        if (!lines.isEmpty()) strays.append(where).append(" at lines ").append(lines).append('\n');
    }

    /** The one-based lines of the greps {@code script} pipes into and that may stop early. */
    private static List<Integer> lines(String script) {
        var text = withoutOtherShellsScripts(withoutComments(script));
        return PIPE_TO_QUIET_GREP.matcher(text).results()
                .map(m -> 1 + (int) text.substring(0, m.end()).chars().filter(c -> c == '\n').count()).toList();
    }

    private static List<String> sourcedScripts(String script) {
        return SOURCED.matcher(withoutComments(script)).results().map(m -> m.group(1)).toList();
    }

    private static boolean runsWithPipefail(String script) {
        return !script.startsWith("#!") || withoutComments(script).contains("pipefail");
    }

    private static String withoutComments(String script) {
        return COMMENT_LINE.matcher(script).replaceAll("");
    }

    private static String withoutOtherShellsScripts(String script) {
        var text = new StringBuilder(script);
        var words = OTHER_SHELLS_SCRIPT.matcher(script);
        while (words.find()) {
            int line = script.lastIndexOf('\n', words.start()) + 1;
            if (script.substring(line, words.end()).contains("pipefail")) continue;
            text.replace(words.start(1), words.end(1), NOT_A_NEWLINE.matcher(words.group(1)).replaceAll("x"));
        }
        return text.toString();
    }

    /** The script of each step that runs with {@code pipefail}, by job and step name, of a workflow or a composite action. */
    private static Map<String, String> steps(JqValue file) {
        var steps = new TreeMap<String, String>();
        addSteps(steps, "action", file.path("runs"), "");
        var shell = file.path("defaults").path("run").pathText("shell", "");
        for (var job : file.path("jobs").asMap().entrySet()) {
            addSteps(steps, job.getKey(), job.getValue(),
                    job.getValue().path("defaults").path("run").pathText("shell", shell));
        }
        return steps;
    }

    /** GitHub runs {@code shell: bash} with {@code -o pipefail}, and a step that names no shell without it. */
    private static void addSteps(Map<String, String> found, String job, JqValue steps, String defaultShell) {
        for (var step : steps.path("steps").asList()) {
            var run = step.pathText("run", "");
            var shell = step.pathText("shell", defaultShell);
            if (run.isEmpty() || !shell.equals("bash") && !shell.contains("pipefail") && !withoutComments(run).contains("pipefail")) continue;
            found.merge(job + ": " + step.pathText("name", "a step without a name"), run, (a, b) -> a + "\n" + b);
        }
    }

    /** The file's text when it is a shell script, by its name or its first line; null when it is not. */
    private static String shellScript(Path file) throws IOException {
        if (!file.getFileName().toString().endsWith(".sh")) {
            try (var in = Files.newInputStream(file)) {
                if (!SHEBANG.matcher(new String(in.readNBytes(80), StandardCharsets.ISO_8859_1)).lookingAt()) return null;
            }
        }
        return Files.readString(file);
    }

    /** Every file of the checkout, by repository path, without build output or another checkout inside it. */
    private static Map<String, Path> files(Path repo) throws IOException {
        var files = new TreeMap<String, Path>();
        Files.walkFileTree(repo, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) {
                boolean skipped = !dir.equals(repo)
                        && (SKIPPED.contains(dir.getFileName().toString()) || Files.exists(dir.resolve(".git")));
                return skipped ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (attributes.isRegularFile()) files.put(repo.relativize(file).toString().replace('\\', '/'), file);
                return FileVisitResult.CONTINUE;
            }
        });
        return files;
    }
}
