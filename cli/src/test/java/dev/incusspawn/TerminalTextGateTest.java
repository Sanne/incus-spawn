package dev.incusspawn;

import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ConditionalExpressionTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import org.junit.jupiter.api.Test;

import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.TypeMirror;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Text drawn on the terminal is typed as safe ({@code TerminalText}, #3163), in the areas moved to
 * the type so far, and isx's own wording is the only text that becomes one unfiltered.
 * <ul>
 *   <li>In a file of {@link #MIGRATED}, a message the {@code Output} seam prints
 *       ({@code BuildOutput}'s and {@code Output}'s {@link #SINKS}) is either a
 *       {@code TerminalText} or a constant: a {@code String} built at run time must go through
 *       one of {@code TerminalText}'s factories, so text isx did not write cannot reach the
 *       terminal by forgetting a filter.</li>
 *   <li>In cli and common, {@code TerminalText.literal}, {@code TerminalText.format}'s template and
 *       {@code TerminalText.styled}'s style take a constant: they are the type's ways in with no
 *       filter.</li>
 * </ul>
 * A constant is what the compiler knows (a literal, a {@code static final} constant, the two
 * joined with {@code +}), or a conditional between two constants, read from the source as the
 * compiler attributes it, so a variable's type is never guessed.
 */
class TerminalTextGateTest {

    /** The sources held to the type, relative to the cli module: whole packages end in '/'. */
    static final List<String> MIGRATED = List.of(
            "../common/src/main/java/dev/incusspawn/",
            "src/main/java/dev/incusspawn/IncusSpawn.java",
            "src/main/java/dev/incusspawn/command/AccountCommand.java",
            "src/main/java/dev/incusspawn/command/AgentCommand.java",
            "src/main/java/dev/incusspawn/command/AgentInstructions.java",
            "src/main/java/dev/incusspawn/command/AgentGitIdentityStep.java",
            "src/main/java/dev/incusspawn/command/AiHelpAccount.java",
            "src/main/java/dev/incusspawn/command/AiHelpRecovery.java",
            "src/main/java/dev/incusspawn/command/AskCommand.java",
            "src/main/java/dev/incusspawn/command/BaseCommand.java",
            "src/main/java/dev/incusspawn/command/BaseImageAge.java",
            "src/main/java/dev/incusspawn/command/BranchCommand.java",
            "src/main/java/dev/incusspawn/command/BuildCommand.java",
            "src/main/java/dev/incusspawn/command/BuildDownloads.java",
            "src/main/java/dev/incusspawn/command/BuildInterrupt.java",
            "src/main/java/dev/incusspawn/command/BuildLog.java",
            "src/main/java/dev/incusspawn/command/BuildProgress.java",
            "src/main/java/dev/incusspawn/command/BuildTools.java",
            "src/main/java/dev/incusspawn/command/CleanCommand.java",
            "src/main/java/dev/incusspawn/command/ConfigBackup.java",
            "src/main/java/dev/incusspawn/command/CredentialSetup.java",
            "src/main/java/dev/incusspawn/command/DestroyCommand.java",
            "src/main/java/dev/incusspawn/command/DoctorCommand.java",
            "src/main/java/dev/incusspawn/command/DoctorExplain.java",
            "src/main/java/dev/incusspawn/command/ExampleTemplate.java",
            "src/main/java/dev/incusspawn/command/ExecCommand.java",
            "src/main/java/dev/incusspawn/command/GitRemoteHelperCommand.java",
            "src/main/java/dev/incusspawn/command/GroupContinuation.java",
            "src/main/java/dev/incusspawn/command/GuestFlushes.java",
            "src/main/java/dev/incusspawn/command/GuestProvisioning.java",
            "src/main/java/dev/incusspawn/command/GuestStderr.java",
            "src/main/java/dev/incusspawn/command/GuestUpdate.java",
            "src/main/java/dev/incusspawn/command/HostSetup.java",
            "src/main/java/dev/incusspawn/command/InitCommand.java",
            "src/main/java/dev/incusspawn/command/InstancePrep.java",
            "src/main/java/dev/incusspawn/command/InstanceStart.java",
            "src/main/java/dev/incusspawn/command/KeptPaths.java",
            "src/main/java/dev/incusspawn/command/ListCommand.java",
            "src/main/java/dev/incusspawn/command/Lines.java",
            "src/main/java/dev/incusspawn/command/LogFollower.java",
            "src/main/java/dev/incusspawn/command/McpClientGrant.java",
            "src/main/java/dev/incusspawn/command/McpCommand.java",
            "src/main/java/dev/incusspawn/command/McpServerRegistration.java",
            "src/main/java/dev/incusspawn/command/NpmUpdate.java",
            "src/main/java/dev/incusspawn/command/OverviewCommand.java",
            "src/main/java/dev/incusspawn/command/ProjectCommand.java",
            "src/main/java/dev/incusspawn/command/Prompts.java",
            "src/main/java/dev/incusspawn/command/ProxyCommand.java",
            "src/main/java/dev/incusspawn/command/ProxyStartCommand.java",
            "src/main/java/dev/incusspawn/command/PurposeCommand.java",
            "src/main/java/dev/incusspawn/command/RepoCloner.java",
            "src/main/java/dev/incusspawn/command/ResetCommand.java",
            "src/main/java/dev/incusspawn/command/RunCommand.java",
            "src/main/java/dev/incusspawn/command/SetupTokenCapture.java",
            "src/main/java/dev/incusspawn/command/ShellCommand.java",
            "src/main/java/dev/incusspawn/command/ShellFarewell.java",
            "src/main/java/dev/incusspawn/command/SkillInstaller.java",
            "src/main/java/dev/incusspawn/command/SshProxyCommand.java",
            "src/main/java/dev/incusspawn/command/StartCommand.java",
            "src/main/java/dev/incusspawn/command/StopCommand.java",
            "src/main/java/dev/incusspawn/command/WorkshopDiscard.java",
            "src/main/java/dev/incusspawn/command/WorkshopLaunch.java",
            "src/main/java/dev/incusspawn/command/TemplateChanges.java",
            "src/main/java/dev/incusspawn/command/TemplateDetails.java",
            "src/main/java/dev/incusspawn/command/TemplateStaleness.java",
            "src/main/java/dev/incusspawn/command/TemplateUpdate.java",
            "src/main/java/dev/incusspawn/command/TemplatesCommand.java",
            "src/main/java/dev/incusspawn/command/ToolsCommand.java",
            "src/main/java/dev/incusspawn/command/UpdateAllCommand.java",
            "src/main/java/dev/incusspawn/command/UpdateBaseCommand.java",
            "src/main/java/dev/incusspawn/command/ValidateCommand.java",
            "src/main/java/dev/incusspawn/command/VmCommand.java",
            "src/main/java/dev/incusspawn/command/WorkshopCommand.java",
            "src/main/java/dev/incusspawn/command/WorkshopReview.java",
            "src/main/java/dev/incusspawn/mcp/",
            "src/main/java/dev/incusspawn/tui/");

    /**
     * The seam's own two files, whose {@code String} overloads hand on what they are given
     * ({@code TerminalText.given}) until those overloads are removed or held to constants (#3163):
     * the gate holds the code that calls them, and every output implements the typed methods.
     */
    static final Set<String> SEAM = Set.of(
            "../common/src/main/java/dev/incusspawn/util/Output.java",
            "../common/src/main/java/dev/incusspawn/util/BuildOutput.java");

    /** The methods of {@code Output} and {@code BuildOutput} that draw a message they are given. */
    static final Set<String> SINKS = Set.of(
            "warn", "error", "warnAside", "stepWarn", "warnBanner", "stepFail", "note", "header",
            "buildHeader", "branchHeader", "section", "group", "step", "stepNote", "failureDetail",
            "ok", "success", "frame", "prompt", "stepStart", "stepProgress", "stepDone", "liveStep");

    /** {@code TerminalText}'s factories whose first argument it takes unfiltered: isx's own wording, or its colour. */
    static final Set<String> UNFILTERED = Set.of("literal", "format", "styled");

    /** {@code TerminalText}'s factories that take a {@code String} as given, for the seam's {@code String} overloads alone. */
    static final Set<String> AS_GIVEN = Set.of("given", "givenAll");

    private static final String OUTPUT = "dev.incusspawn.util.Output";
    private static final String OUTPUT_BLOCK = "dev.incusspawn.util.Output.Block";
    private static final String BUILD_OUTPUT = "dev.incusspawn.util.BuildOutput";
    private static final String TERMINAL_TEXT = "dev.incusspawn.util.TerminalText";
    /** {@code Warnings.warn}, which a terminal prints beside the flow: a sink like the seam's own. */
    private static final String WARNINGS = "dev.incusspawn.Warnings";

    /** Whether {@code method} of {@code owner} draws a message it is given. */
    private static boolean isSink(String owner, ExecutableElement method) {
        var name = method.getSimpleName().toString();
        return (owner.equals(OUTPUT) || owner.equals(OUTPUT_BLOCK) || owner.equals(BUILD_OUTPUT)) && SINKS.contains(name)
                || owner.equals(WARNINGS) && name.equals("warn");
    }

    /** Whether a sink's parameter of {@code type} takes text the gate holds: a String, String[] or Supplier<String>. */
    private static boolean holdsText(TypeMirror type) {
        return isString(type) || isStringArray(type) || type.toString().equals("java.util.function.Supplier<java.lang.String>");
    }

    @Test
    void migratedCodeHandsTheSeamOnlyTerminalTextOrConstants() throws IOException {
        var files = new ArrayList<Path>();
        // Not the proxy's sources: they need Vert.x and Netty, which are not on this module's classpath
        for (var root : new String[] {"src/main/java", "../common/src/main/java"}) {
            try (Stream<Path> walk = Files.walk(Path.of(root))) {
                for (var file : walk.filter(f -> f.toString().endsWith(".java")).sorted().toList()) {
                    if (migrated(file) || Files.readString(file).contains("TerminalText")) files.add(file);
                }
            }
        }
        var units = new ArrayList<JavaFileObject>();
        for (var file : files) units.add(source(file.toString(), Files.readString(file)));
        assertEquals(List.of(), offenders(units),
                "hand the seam a TerminalText (line, lines, guest, format) or a constant; only a constant"
                        + " becomes TerminalText.literal (design/terminal.md \"Text the seam draws is typed\")");
    }

    @Test
    void theGateSeesRunTimeStrings() {
        var found = offenders(List.of(source(MIGRATED.get(0) + "A.java", """
                import dev.incusspawn.util.*;
                class A {
                    void f(String name, Output out, Exception e, int n) {
                        BuildOutput.step("Started " + name);
                        out.warn("Could not stop it", e.getMessage());
                        BuildOutput.note(name);
                        BuildOutput.stepStart("Waiting " + n + "s");
                        BuildOutput.header("Resizing", name);
                        try (var block = BuildOutput.header("Resizing")) {
                            block.success("Resized " + name);
                        }
                        var t = TerminalText.literal(name);
                        var u = TerminalText.format("%s" + name, TerminalText.line(n));
                        out.warn("Could not stop it", new String[] {name});
                        java.util.function.Consumer<String> say = out::step;
                        BuildOutput.stepProgress(() -> name);
                        dev.incusspawn.Warnings.warn("Masked " + name);
                        java.util.function.Consumer<String> aside = dev.incusspawn.Warnings::warn;
                        var w = TerminalText.format("%s and %s", TerminalText.line(n));
                        var d = TerminalText.format("%s at %d", TerminalText.line(n), TerminalText.number(n));
                        var end = TerminalText.format("100%", new TerminalText[0]);
                    }
                }
                """)));
        assertEquals(16, found.size(), String.join("\n", found));
    }

    @Test
    void theGateLetsThroughConstantsAndTerminalText() {
        var found = offenders(List.of(source(MIGRATED.get(0) + "A.java", """
                import dev.incusspawn.util.*;
                import static dev.incusspawn.util.TerminalText.*;
                class A {
                    static final String NAME = "isx";
                    void f(String name, Output out, Exception e, boolean b) {
                        BuildOutput.step("Started " + NAME + ".");
                        out.warn(line(name), lines(e.getMessage()), literal("Check 'isx vm console'."));
                        BuildOutput.note(b ? "VM running." : "VM not running.");
                        BuildOutput.stepStart(format("Starting %s (%s CPUs)", line(name), number(4)));
                        BuildOutput.stepDone();
                        BuildOutput.header("Resizing", null);
                        out.stepFail(guest(name));
                        BuildOutput.styled(BuildOutput.DIM, name);
                        BuildOutput.stepProgress("verifying");
                        dev.incusspawn.Warnings.warn(line(name));
                        var t = format(b ? "%s%% of %s" : "%s, %s", line(name), number(1));
                    }
                }
                """)));
        assertEquals(List.of(), found);
    }

    @Test
    void outsideTheMigratedAreasOnlyLiteralsAreHeld() {
        var found = offenders(List.of(source("src/main/java/dev/incusspawn/command/A.java", """
                import dev.incusspawn.util.*;
                class A {
                    void f(String name) {
                        BuildOutput.step("Started " + name);
                        BuildOutput.step(TerminalText.literal(name));
                    }
                }
                """)));
        assertEquals(1, found.size(), String.join("\n", found));
        assertTrue(found.get(0).contains(":5:"), found.get(0));
    }

    /** Only the seam's String overloads take a String as given: an output that did would hand its text on unfiltered. */
    @Test
    void onlyTheSeamTakesAStringAsGiven() {
        var source = """
                package dev.incusspawn.util;
                class A {
                    void f(String name, String[] details) {
                        BuildOutput.step(TerminalText.given(name));
                        BuildOutput.warn(TerminalText.line(name), TerminalText.givenAll(details));
                    }
                }
                """;
        var found = offenders(List.of(source("../common/src/main/java/dev/incusspawn/util/A.java", source)));
        assertEquals(2, found.size(), String.join("\n", found));
        assertEquals(List.of(), offenders(List.of(source(SEAM.iterator().next(), source))));
    }

    private static boolean migrated(Path file) {
        var path = file.toString();
        return !SEAM.contains(path) && MIGRATED.stream().anyMatch(m -> m.endsWith("/") ? path.startsWith(m) : path.equals(m));
    }

    private static JavaFileObject source(String path, String text) {
        return new SimpleJavaFileObject(URI.create("string:///" + path.replace("../", "up/")), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return text;
            }

            @Override
            public String getName() {
                return path;
            }
        };
    }

    /** Each run-time String the seam is handed in a migrated file, and each non-constant literal or template, as {@code file:line: code}. */
    static List<String> offenders(List<JavaFileObject> units) {
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        var classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        var task = (JavacTask) compiler.getTask(null, compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8),
                diagnostics, List.of("-proc:none", "-implicit:none", "-classpath", classpath), null, units);
        Iterable<? extends CompilationUnitTree> parsed;
        try {
            parsed = task.parse();
            task.analyze();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        var errors = diagnostics.getDiagnostics().stream()
                .filter(d -> d.getKind() == Diagnostic.Kind.ERROR).map(Object::toString).toList();
        assertEquals(List.of(), errors, "the gate reads attributed sources, so they must compile");
        var trees = Trees.instance(task);
        var found = new ArrayList<String>();
        for (var unit : parsed) {
            var name = unit.getSourceFile().getName();
            boolean held = migrated(Path.of(name));
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
                    var path = getCurrentPath();
                    if (trees.getElement(path) instanceof ExecutableElement method
                            && method.getEnclosingElement() instanceof TypeElement owner) {
                        var type = owner.getQualifiedName().toString();
                        var args = call.getArguments();
                        if (type.equals(TERMINAL_TEXT) && AS_GIVEN.contains(method.getSimpleName().toString())) {
                            if (!SEAM.contains(name)) {
                                long line = unit.getLineMap().getLineNumber(trees.getSourcePositions().getStartPosition(unit, call));
                                found.add(name + ":" + line + ": " + call);
                            }
                        } else if (type.equals(TERMINAL_TEXT) && UNFILTERED.contains(method.getSimpleName().toString())) {
                            if (!args.isEmpty()) check(args.get(0), path);
                            if (method.getSimpleName().contentEquals("format")) checkPlaceholders(args, path);
                        } else if (held && isSink(type, method)) {
                            var params = method.getParameters();
                            for (int i = 0; i < args.size(); i++) {
                                var param = params.get(Math.min(i, params.size() - 1)).asType();
                                // A String[] handed whole to a varargs sink is held too, and a
                                // Supplier<String> (stepProgress) is never a constant: only null passes
                                if (holdsText(param)) check(args.get(i), path);
                            }
                        }
                    }
                    return super.visitMethodInvocation(call, unused);
                }

                @Override
                public Void visitMemberReference(MemberReferenceTree ref, Void unused) {
                    // out::step hands the seam whatever String the callee builds, which no check sees
                    if (held && trees.getElement(getCurrentPath()) instanceof ExecutableElement method
                            && method.getEnclosingElement() instanceof TypeElement owner
                            && isSink(owner.getQualifiedName().toString(), method)
                            && method.getParameters().stream().anyMatch(p -> holdsText(p.asType()))) {
                        long line = unit.getLineMap().getLineNumber(trees.getSourcePositions().getStartPosition(unit, ref));
                        found.add(name + ":" + line + ": " + ref);
                    }
                    return super.visitMemberReference(ref, unused);
                }

                /**
                 * A constant template's {@code %s} count against its arguments: a mismatch throws
                 * when the message is made, often in a catch block that was only to warn.
                 */
                private void checkPlaceholders(List<? extends ExpressionTree> args, TreePath call) {
                    if (args.isEmpty()) return;
                    var templates = constantValues(args.get(0), new TreePath(call, args.get(0)), trees);
                    if (templates == null) return;
                    // An array handed whole carries a count the source does not show
                    boolean counted = !(args.size() == 2
                            && trees.getTypeMirror(new TreePath(call, args.get(1))) instanceof ArrayType);
                    long line = unit.getLineMap().getLineNumber(trees.getSourcePositions().getStartPosition(unit, args.get(0)));
                    for (var template : templates) {
                        int count = placeholders(template);
                        if (count < 0) {
                            found.add(name + ":" + line + ": a conversion other than %s or %%, or a trailing %: " + args.get(0));
                        } else if (counted && count != args.size() - 1) {
                            found.add(name + ":" + line + ": " + count + " %s for " + (args.size() - 1) + " arguments: " + args.get(0));
                        }
                    }
                }

                private void check(ExpressionTree arg, TreePath call) {
                    if (isConstant(arg, new TreePath(call, arg), trees)) return;
                    long line = unit.getLineMap().getLineNumber(trees.getSourcePositions().getStartPosition(unit, arg));
                    found.add(name + ":" + line + ": " + arg);
                }
            }.scan(unit, null);
        }
        return found;
    }

    private static boolean isString(TypeMirror type) {
        return type.toString().equals("java.lang.String");
    }

    private static boolean isStringArray(TypeMirror type) {
        return type instanceof ArrayType array && isString(array.getComponentType());
    }

    /**
     * How many {@code %s} {@code template} holds, a {@code %%} not counted; -1 when it holds any
     * other conversion or ends in a lone {@code %}, which {@code TerminalText.format} throws on.
     */
    static int placeholders(String template) {
        int count = 0;
        for (int i = 0; i < template.length(); i++) {
            if (template.charAt(i) != '%') continue;
            if (i + 1 == template.length()) return -1;
            char conversion = template.charAt(++i);
            if (conversion == 's') count++;
            else if (conversion != '%') return -1;
        }
        return count;
    }

    /** Each text a constant {@code expr} may be (a conditional gives two), or null when it is not one. */
    private static List<String> constantValues(ExpressionTree expr, TreePath path, Trees trees) {
        return switch (expr) {
            case LiteralTree literal -> literal.getValue() == null ? null : List.of(String.valueOf(literal.getValue()));
            case ParenthesizedTree p -> constantValues(p.getExpression(), new TreePath(path, p.getExpression()), trees);
            case ConditionalExpressionTree c -> {
                var a = constantValues(c.getTrueExpression(), new TreePath(path, c.getTrueExpression()), trees);
                var b = constantValues(c.getFalseExpression(), new TreePath(path, c.getFalseExpression()), trees);
                if (a == null || b == null) yield null;
                var both = new ArrayList<>(a);
                both.addAll(b);
                yield both;
            }
            case BinaryTree bin when bin.getKind() == Tree.Kind.PLUS -> {
                var left = constantValues(bin.getLeftOperand(), new TreePath(path, bin.getLeftOperand()), trees);
                var right = constantValues(bin.getRightOperand(), new TreePath(path, bin.getRightOperand()), trees);
                if (left == null || right == null) yield null;
                var joined = new ArrayList<String>();
                for (var l : left) for (var r : right) joined.add(l + r);
                yield joined;
            }
            default -> trees.getElement(path) instanceof VariableElement v && v.getKind() == ElementKind.FIELD
                    && v.getConstantValue() != null ? List.of(String.valueOf(v.getConstantValue())) : null;
        };
    }

    /** Whether {@code expr} is text the source fixes: a constant, null, or a conditional between two. */
    private static boolean isConstant(ExpressionTree expr, TreePath path, Trees trees) {
        return switch (expr) {
            case LiteralTree literal -> true;
            case ParenthesizedTree p -> isConstant(p.getExpression(), new TreePath(path, p.getExpression()), trees);
            case ConditionalExpressionTree c -> isConstant(c.getTrueExpression(), new TreePath(path, c.getTrueExpression()), trees)
                    && isConstant(c.getFalseExpression(), new TreePath(path, c.getFalseExpression()), trees);
            case BinaryTree b when b.getKind() == Tree.Kind.PLUS ->
                    isConstant(b.getLeftOperand(), new TreePath(path, b.getLeftOperand()), trees)
                            && isConstant(b.getRightOperand(), new TreePath(path, b.getRightOperand()), trees);
            default -> trees.getElement(path) instanceof VariableElement v
                    && v.getKind() == ElementKind.FIELD && v.getConstantValue() != null;
        };
    }
}
