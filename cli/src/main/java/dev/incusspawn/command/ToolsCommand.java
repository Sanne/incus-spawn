package dev.incusspawn.command;

import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.RuntimeServices;
import dev.incusspawn.config.LayeredDefinitions;
import dev.incusspawn.config.DefinitionFiles;
import dev.incusspawn.config.Jjq;
import dev.incusspawn.config.SchemaModeline;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.config.YamlErrors;
import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolDefValidator;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.tool.YamlToolSetup;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.Report;
import dev.incusspawn.util.TerminalText;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Argument;
import org.aesh.command.option.Option;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.literal;

@CommandDefinition(
        name = "tools",
        description = "List, inspect and create tool definitions",
        generateHelp = true,
        groupCommands = {
                ToolsCommand.ListSub.class,
                ToolsCommand.Show.class,
                ToolsCommand.New.class,
                ToolsCommand.Validate.class
        }
)
public class ToolsCommand extends BaseCommand {

    // Bare, the command is its list, so it takes list's --format.
    @Option(name = "format", completer = Completers.Format.class, description = "Output format: table (default), plain or json")
    String format;

    @Override
    protected CommandResult doExecute() throws Exception {
        var list = new ListSub();
        list.format = format;
        return list.doExecute();
    }

    // ── list ────────────────────────────────────────────────────────────────────

    @CommandDefinition(name = "list", description = "List available tools",
            generateHelp = true)
    public static class ListSub extends BaseCommand {

        @Option(shortName = 'v', name = "verbose", description = "Also show where each definition comes from, and what the tool is for",
                hasValue = false)
        boolean verbose;

        // Output for scripts (#1036): see OutputFormat for what plain and json promise.
        @Option(name = "format", completer = Completers.Format.class, description = "Output format: table (default), plain or json")
        String format;

        @Override
        protected CommandResult doExecute() throws Exception {
            var outputFormat = OutputFormat.parse(format);
            var loader = RuntimeServices.toolDefLoader();
            var tools = new TreeMap<>(loader.allToolSetups());
            if (outputFormat != OutputFormat.TABLE) {
                outputFormat.print(BuildOutput.results(), records(tools, loader::getSource));
                return CommandResult.SUCCESS;
            }
            printTable(BuildOutput.results(), tools, loader::getSource, verbose);
            return CommandResult.SUCCESS;
        }

        /** The {@code table} format: the names, or with {@code verbose} a name, source and description per row. */
        static void printTable(PrintStream out, Map<String, ToolSetup> tools,
                               UnaryOperator<String> sourceOf, boolean verbose) {
            if (!verbose) {
                tools.keySet().forEach(name -> out.println(cell(name)));
                return;
            }
            var table = Report.table("NAME", "SOURCE", "DESCRIPTION");
            for (var entry : tools.entrySet()) {
                table.row(entry.getKey(), sourceOf.apply(entry.getKey()), entry.getValue().description());
            }
            table.print(out);
        }

        /** The fields of {@code isx tools list --format=plain|json}, in order: add to the end, never rename. */
        static List<Map<String, Object>> records(Map<String, ToolSetup> tools,
                                                 UnaryOperator<String> sourceOf) {
            var records = new ArrayList<Map<String, Object>>();
            tools.forEach((name, tool) -> {
                var record = new LinkedHashMap<String, Object>();
                record.put("name", name);
                record.put("source", sourceOf.apply(name));
                record.put("description", tool.description());
                records.add(record);
            });
            return records;
        }
    }

    // ── show ────────────────────────────────────────────────────────────────────

    @CommandDefinition(name = "show", description = "Show details of a tool definition",
            generateHelp = true)
    public static class Show extends BaseCommand {

        @Argument(required = true, completer = Completers.Tool.class, description = "Tool name")
        String name;

        // Output for scripts (#1036): see OutputFormat for what plain and json promise.
        @Option(name = "format", completer = Completers.Format.class, description = "Output format: table (default), plain or json")
        String format;

        @Override
        protected CommandResult doExecute() throws Exception {
            var outputFormat = OutputFormat.parse(format);
            var loader = RuntimeServices.toolDefLoader();
            var tools = loader.allToolSetups();
            var tool = tools.get(name);
            if (tool == null) {
                BuildOutput.error(format("Tool '%s' not found.", TerminalText.line(name)),
                        format("Available tools: %s", TerminalText.line(String.join(", ", new TreeMap<>(tools).keySet()))));
                return CommandResult.valueOf(1);
            }
            if (outputFormat != OutputFormat.TABLE) {
                outputFormat.printOne(BuildOutput.results(), record(tool, loader.getSource(name)));
                return CommandResult.SUCCESS;
            }

            print(BuildOutput.results(), tool, loader.getSource(name));
            return CommandResult.SUCCESS;
        }

        /**
         * The fields of {@code isx tools show --format=plain|json}, in order: add to the end,
         * never rename. Lists name what the table details; {@code proxy_domains} are the
         * domains whose credentials the proxy injects for the tool.
         */
        static Map<String, Object> record(ToolSetup tool, String source) {
            var record = new LinkedHashMap<String, Object>();
            record.put("name", tool.name());
            record.put("description", tool.description());
            record.put("source", source);
            record.put("feature", tool.feature());
            record.put("requires", List.copyOf(tool.requires()));
            record.put("packages", List.copyOf(tool.packages()));
            record.put("parameters", List.copyOf(tool.parameters().keySet()));
            record.put("actions", tool.actions().stream().map(a -> a.getLabel()).toList());
            record.put("downloads", tool instanceof YamlToolSetup yaml
                    ? yaml.toolDef().getDownloads().stream().map(d -> d.getUrl()).toList() : List.of());
            var domains = new ArrayList<String>();
            var proxy = tool.proxy();
            if (proxy != null) {
                for (var auth : proxy.getAuth()) {
                    domains.addAll(auth.getDomains());
                }
            }
            record.put("proxy_domains", domains);
            record.put("architectures", architectures(tool));
            return record;
        }

        /**
         * The architectures a build can install {@code tool} on, declared or inferred from its
         * downloads, as {@code isx build} decides ({@link ToolSetup#unsupportedOn}).
         */
        static List<String> architectures(ToolSetup tool) {
            return dev.incusspawn.config.BaseImagePin.ARCHES.stream().filter(arch -> tool.unsupportedOn(arch) == null).toList();
        }

        /** The {@code table} format: the tool's details, one per line. */
        static void print(PrintStream out, ToolSetup tool, String source) {
            out.println(Report.heading(tool.name()));
            var fields = Report.fields().indent(2)
                    .field("Description", tool.description())
                    .field("Source", source);
            if (tool.feature() != null) {
                fields.field("Feature gate", tool.feature());
            }
            var architectures = architectures(tool);
            if (architectures.size() < dev.incusspawn.config.BaseImagePin.ARCHES.size()) {
                fields.field("Architectures", architectures.isEmpty() ? "none" : String.join(", ", architectures));
            }
            if (!tool.requires().isEmpty()) {
                fields.field("Requires", String.join(", ", tool.requires()));
            }
            if (!tool.packages().isEmpty()) {
                fields.field("Packages", String.join(", ", tool.packages()));
            }
            fields.print(out);

            printParameters(out, tool);
            printActions(out, tool);
            printDownloads(out, tool);
            printProxy(out, tool);
        }

        private static void printParameters(PrintStream out, ToolSetup tool) {
            var params = tool.parameters();
            if (params.isEmpty()) return;
            line(out, "  Parameters:");
            for (var entry : params.entrySet()) {
                var p = entry.getValue();
                var sb = new StringBuilder("    ").append(entry.getKey());
                if (p.getType() != null) sb.append(" (").append(p.getType()).append(')');
                if (p.getDefault() != null) sb.append(" default=").append(p.getDefault());
                line(out, sb);
                if (p.getDescription() != null && !p.getDescription().isBlank()) {
                    line(out, "      " + p.getDescription());
                }
                if (!p.getOptions().isEmpty()) {
                    line(out, "      options: " + String.join(", ", p.getOptions()));
                }
            }
        }

        private static void printActions(PrintStream out, ToolSetup tool) {
            var actions = tool.actions();
            if (actions.isEmpty()) return;
            line(out, "  Actions:");
            for (var a : actions) {
                var sb = new StringBuilder("    ").append(a.getLabel());
                if (a.getType() != null) sb.append(" (").append(a.getType()).append(')');
                line(out, sb);
            }
        }

        private static void printDownloads(PrintStream out, ToolSetup tool) {
            if (!(tool instanceof YamlToolSetup yaml)) return;
            var downloads = yaml.toolDef().getDownloads();
            if (downloads.isEmpty()) return;
            line(out, "  Downloads:");
            for (var dl : downloads) {
                var sb = new StringBuilder("    ").append(dl.getUrl());
                if (dl.getArch() != null) sb.append(" [").append(dl.getArch()).append(']');
                line(out, sb);
            }
        }

        private static void printProxy(PrintStream out, ToolSetup tool) {
            var proxy = tool.proxy();
            if (proxy == null) return;
            var auth = proxy.getAuth();
            if (auth.isEmpty()) return;
            line(out, "  Proxy domains:");
            for (var a : auth) {
                for (var domain : a.getDomains()) {
                    line(out, "    " + domain + " (" + a.getType() + ")");
                }
            }
        }
    }

    // ── new ─────────────────────────────────────────────────────────────────────

    @CommandDefinition(name = "new", description = "Create a new tool definition",
            generateHelp = true)
    public static class New extends BaseCommand {

        @Argument(required = true, description = "Tool name, used as given (e.g. my-tool)")
        String name;

        @Option(name = "project",
                description = "Create it in this project's .incus-spawn/tools/ directory",
                hasValue = false)
        boolean project;

        @Option(name = "from", completer = Completers.HostPath.class,
                description = "Take the whole definition from this file ('-' for stdin): check it and store it, without opening an editor")
        String from;

        @Option(name = "replace", hasValue = false,
                description = "With --from, replace the tool's file when it already has one")
        boolean replace;

        // Output for scripts (#1036): see OutputFormat for what plain and json promise.
        @Option(name = "format", completer = Completers.Format.class,
                description = "With --from, output format: table (default), plain or json, with the check's findings")
        String format;

        /** The editor, where it asks to re-edit, and where {@code --from -} reads, which a test replaces. */
        TemplatesCommand.Editor editor = TemplatesCommand::launchEditor;
        java.util.function.Supplier<Prompts> reEdit = Prompts::terminal;
        java.util.function.Supplier<java.io.InputStream> stdin = () -> System.in;

        @Override
        protected CommandResult doExecute() throws Exception {
            if (from == null && (replace || format != null)) {
                BuildOutput.error((replace ? "--replace" : "--format") + " needs --from.");
                return CommandResult.valueOf(1);
            }
            var outputFormat = OutputFormat.parse(format);
            var invalid = ToolDefValidator.invalidName(name);
            if (invalid != null) {
                BuildOutput.error(TerminalText.line(invalid));
                return CommandResult.valueOf(1);
            }
            var dir = project ? ToolDefLoader.projectToolsDir() : ToolDefLoader.userToolsDir();
            var target = dir.resolve(name + ".yaml");
            var searchPaths = SpawnConfig.load().getSearchPaths();
            // Read now, not the process's cached tools, so a file just written counts
            var loader = new ToolDefLoader(searchPaths);
            var refused = placeProblem(name, target, loader, from != null && replace, from != null);
            if (from != null) return fromDefinition(target, refused, loader, outputFormat);
            if (refused != null) {
                if (loader.allToolSetups().containsKey(name)) {
                    BuildOutput.error(TerminalText.line(refused),
                            format("Use 'isx tools show %s' to see where it is defined.", TerminalText.line(name)));
                } else {
                    BuildOutput.error(TerminalText.line(refused));
                }
                return CommandResult.valueOf(1);
            }
            try {
                TemplatesCommand.store(target, SKELETON.replace("CHANGEME", name), false, SchemaModeline.TOOL);
            } catch (IOException e) {
                BuildOutput.error(TerminalText.line(TemplatesCommand.failed("Failed to create tool file", e)));
                return CommandResult.valueOf(1);
            }
            BuildOutput.step(format("Created %s", TerminalText.line(target)));
            if (!editLoop(target, name, searchPaths, editor, reEdit, new java.util.HashSet<>(loader.warnings()))) {
                return CommandResult.valueOf(1);
            }
            BuildOutput.note(format("Add '%s' to a template's tools: list to install it", TerminalText.line(name)));
            return CommandResult.SUCCESS;
        }

        /**
         * {@code --from}: the whole definition, checked as {@code isx tools validate} checks it,
         * stored only when it has no error, never with a prompt or an editor.
         */
        private CommandResult fromDefinition(Path target, String refused, ToolDefLoader loader,
                                             OutputFormat outputFormat) {
            String yaml;
            try {
                yaml = TemplatesCommand.readDefinition(from, stdin);
            } catch (IOException e) {
                BuildOutput.error("-".equals(from)
                        ? format("Could not read stdin: %s", TerminalText.line(e.getMessage()))
                        : format("Could not read '%s': %s", TerminalText.line(from), TerminalText.line(e.getMessage())));
                return CommandResult.valueOf(1);
            }
            var findings = new ArrayList<Validate.Finding>();
            if (refused != null) findings.add(new Validate.Finding(true, refused));
            var named = Validate.checkText(yaml, target.getFileName().toString(), loader, findings);
            if (named != null && !named.equals(name)) {
                findings.add(new Validate.Finding(true, "The definition is named '" + named
                        + "', not '" + name + "': the two must agree"));
            }
            var written = false;
            if (findings.stream().noneMatch(Validate.Finding::error)) {
                try {
                    TemplatesCommand.store(target, yaml, replace, SchemaModeline.TOOL);
                    written = true;
                } catch (IOException e) {
                    findings.add(new Validate.Finding(true, TemplatesCommand.failed("Could not write " + target, e)));
                }
            }
            var result = Validate.report(outputFormat, named, target.toString(), findings, literal("Tool is valid"), written);
            if (written && outputFormat == OutputFormat.TABLE) {
                BuildOutput.step(format("Created %s", TerminalText.line(target)));
                BuildOutput.note(format("Add '%s' to a template's tools: list to install it", TerminalText.line(name)));
            }
            return result;
        }

        /**
         * Why tool {@code name} cannot be stored at {@code target}, or null when it can. A tool
         * defined elsewhere (a built-in, another file or layer) is never shadowed by accident, and
         * a file already there is replaced only with {@code replace}, and only when it is that
         * tool's or names no tool. {@code fromFile} says whether the command was given {@code --from},
         * the only way to replace a file.
         */
        static String placeProblem(String name, Path target, ToolDefLoader loader, boolean replace, boolean fromFile) {
            var absolute = target.toAbsolutePath().normalize();
            var tool = loader.allToolSetups().get(name);
            var source = tool == null ? null : loader.getSource(name);
            var here = source != null && !"built-in".equals(source)
                    && Path.of(source).toAbsolutePath().normalize().equals(absolute);
            if (tool != null && !here) {
                return "Tool '" + name + "' already exists (source: " + source + ")"
                        + (replace ? "; --replace replaces only " + target : "");
            }
            for (var failure : loader.loadFailures()) {
                // A file elsewhere that did not load would shadow the new tool once it is fixed
                if (failure.likelyName().equals(name) && !failure.file().equals(absolute)) {
                    return "Tool file " + failure.file() + " is for '" + name + "' but did not load; fix it"
                            + " or delete it, or choose another name ('isx tools validate " + name + "' says why)";
                }
            }
            for (var other : loader.allToolSetups().keySet()) {
                var otherSource = loader.getSource(other);
                if (other.equals(name) || otherSource == null || "built-in".equals(otherSource)) continue;
                if (Path.of(otherSource).toAbsolutePath().normalize().equals(absolute)) {
                    return "File " + target + " defines tool '" + other + "', which "
                            + (replace ? "--replace would remove" : "a new tool cannot replace");
                }
            }
            // A link whose file is not there now, such as a dotfiles checkout, counts too
            if (replace && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                // A file whose tool another layer overrides is not listed above under its own path
                String inFile;
                try {
                    inFile = Validate.nameIn(target);
                } catch (IOException e) {
                    return TemplatesCommand.unreadableTarget(target, e);
                }
                if (inFile != null && !inFile.equals(name)) {
                    // inFile may be the name of a file the loader refused, which holds anything
                    return "File " + target + " defines tool '" + OutputFormat.oneLine(inFile)
                            + "', which --replace would remove";
                }
            }
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !replace) {
                return "File already exists: " + target + (fromFile
                        ? "; add --replace to replace it"
                        : "; edit it, or replace it with --from and --replace");
            }
            return null;
        }

        /**
         * Edits {@code file} until it is a valid tool named {@code name} or the user stops; whether
         * it ended valid. The name must stay the one checked before the file was made, so an edit
         * never shadows a tool defined elsewhere. {@code shown} holds the loader warnings already
         * reported, each said once whatever the number of passes. Until a pass finds the file
         * valid, isx stopping at any point, Ctrl-C included, sets it aside, or removes it while it is
         * still the untouched skeleton, so no unchecked file stays where builds read it.
         */
        static boolean editLoop(Path file, String name, List<String> searchPaths, TemplatesCommand.Editor editor,
                                java.util.function.Supplier<Prompts> reEdit, java.util.Set<String> shown) {
            var skeleton = readOrNull(file);
            // Not yet found valid: the skeleton itself is, but whatever the editor writes is unchecked
            var unchecked = new java.util.concurrent.atomic.AtomicBoolean(true);
            Runnable abandon = () -> {
                if (unchecked.getAndSet(false)) abandon(file, skeleton);
            };
            var aside = new Thread(abandon, "isx-tools-new-aside");
            Runtime.getRuntime().addShutdownHook(aside);
            try {
                return editPasses(file, name, searchPaths, editor, reEdit, shown, unchecked);
            } finally {
                abandon.run();
                try {
                    Runtime.getRuntime().removeShutdownHook(aside);
                } catch (IllegalStateException shuttingDown) {
                    // The hook runs, and acts only if this did not
                }
            }
        }

        /** Removes {@code file} while it is still {@code skeleton}, so a rerun starts afresh; else sets it aside. */
        private static void abandon(Path file, String skeleton) {
            if (skeleton != null) {
                try {
                    // Seen before the read, so a change after the read refuses the delete
                    var seen = HostFile.look(file);
                    if (skeleton.equals(readOrNull(file))) {
                        HostFile.delete(file).because("it is still the skeleton isx wrote", seen).ifPresent();
                        return;
                    }
                } catch (IOException e) {
                    // Set aside instead
                }
            }
            setAside(file);
        }

        private static boolean editPasses(Path file, String name, List<String> searchPaths,
                                          TemplatesCommand.Editor editor, java.util.function.Supplier<Prompts> reEdit,
                                          java.util.Set<String> shown,
                                          java.util.concurrent.atomic.AtomicBoolean unchecked) {
            while (true) {
                try {
                    int exitCode = editor.edit(file);
                    if (exitCode != 0) BuildOutput.warn(format("Editor exited with code %s", TerminalText.number(exitCode)));
                } catch (IOException e) {
                    BuildOutput.error(literal("the editor did not start."),
                            TemplatesCommand.editorNotStarted(TemplatesCommand.resolveEditor(), e),
                            literal(TemplatesCommand.EDITOR_ADVICE));
                    return false;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
                var findings = new ArrayList<Validate.Finding>();
                var loader = new ToolDefLoader(searchPaths).withoutReportingWarnings();
                var named = Validate.checkFile(file, loader, findings);
                if (named != null && !named.equals(name)) {
                    findings.add(new Validate.Finding(true, "The definition is named '" + named
                            + "', not '" + name + "': the two must agree"));
                }
                // The file is in a tools directory, so the loader warns about it too: the check says it once
                var own = OutputFormat.oneLine(file.getFileName().toString()) + ": ";
                var said = findings.stream().map(Validate.Finding::message).toList();
                loader.warnings().stream()
                        .filter(w -> !w.startsWith(own) && !said.contains(w))
                        .filter(shown::add)
                        .forEach(w -> dev.incusspawn.Warnings.warn(TerminalText.lines(w)));
                var valid = Validate.report(OutputFormat.TABLE, null, file.toString(), findings,
                        literal("Tool is valid")).getResultValue() == 0;
                if (valid) {
                    unchecked.set(false);
                    return true;
                }
                // Only on a terminal: piped stdin is not an answer. Its end, like Ctrl-D, stops editing.
                var prompts = reEdit.get();
                if (prompts == null || !askYesNo(prompts, "Re-edit?", true, false)) {
                    return false;
                }
            }
        }

        private static String readOrNull(Path file) {
            try {
                return Files.readString(file);
            } catch (IOException e) {
                return null;
            }
        }

        /**
         * Moves a file left invalid out of the loader's sight, to a name without {@code .yaml}, and
         * says where: left in place, it would make {@code isx build} refuse every build, or, renamed
         * to another tool, load and shadow that tool. What the person typed is kept.
         */
        private static void setAside(Path file) {
            Path aside;
            HostFile.Seen seen = null;
            try {
                // What is moved: only that is deleted when the move fails
                seen = HostFile.look(file);
                aside = InvalidAside.move(file);
                // Deleted in the editor: there is nothing left to set aside, and nothing to report
                if (aside == null) return;
            } catch (IOException e) {
                // Deleted rather than left: a file left here could stop every build, or shadow another tool
                try {
                    if (seen == null) throw e;
                    HostFile.delete(file).because("it is not valid and could not be moved aside", seen).ifPresent();
                    BuildOutput.warn(format("Removed %s, which is not valid: it could not be moved aside (%s).",
                            TerminalText.line(file), TerminalText.line(e.getMessage())));
                } catch (IOException gone) {
                    BuildOutput.error(format("Could not move aside or remove %s, which is not valid: %s",
                                    TerminalText.line(file), TerminalText.line(gone.getMessage())),
                            literal("Delete it, or isx build may refuse to build or use it."));
                }
                return;
            }
            BuildOutput.warn(format("Moved %s to %s, since it is not valid.", TerminalText.line(file), TerminalText.line(aside)),
                    format(file.startsWith(ToolDefLoader.projectToolsDir())
                                    ? "isx does not read that name. Fix it, then run: isx tools new %s --project --from %s"
                                    : "isx does not read that name. Fix it, then run: isx tools new %s --from %s",
                            TerminalText.line(nameOf(file)),
                            TerminalText.line(dev.incusspawn.incus.Container.shellQuote(aside.toString()))));
        }

        private static String nameOf(Path file) {
            var fileName = file.getFileName().toString();
            return fileName.substring(0, fileName.length() - ".yaml".length());
        }

        /** What a new tool starts as: a name, a description, and where every other field is described. */
        static final String SKELETON = """
                # yaml-language-server: $schema=https://isx.run/schema/tool.json
                # Every other field, with what it does: https://isx.run/docs/tools#tool-schema-fields

                name: CHANGEME
                description: My custom tool

                # dnf packages to install
                # packages:
                #   - htop
                """;
    }

    // ── validate ────────────────────────────────────────────────────────────────

    @CommandDefinition(name = "validate", description = "Check a tool definition without building it",
            generateHelp = true)
    public static class Validate extends BaseCommand {

        @Argument(required = true, completer = Completers.Tool.class,
                description = "A tool definition file, or a tool's name")
        String target;

        // Output for scripts (#1036): see OutputFormat for what plain and json promise.
        @Option(name = "format", completer = Completers.Format.class, description = "Output format: table (default), plain or json")
        String format;

        /** One thing the check found: an error, which a build fails or skips on, or a warning. */
        public record Finding(boolean error, String message) {
            String severity() { return error ? "error" : "warning"; }
        }

        @Override
        protected CommandResult doExecute() throws Exception {
            var outputFormat = OutputFormat.parse(format);
            // Read now, not the process's cached tools, so a file just written counts
            var loader = new ToolDefLoader(SpawnConfig.load().getSearchPaths()).withoutReportingWarnings();
            // The files checked, whose faults are reported as errors and not as the load's warnings too
            List<Path> checked = List.of();
            var findings = new ArrayList<Finding>();
            String name = null;
            String path;
            Path file;
            try {
                file = Path.of(target);
            } catch (java.nio.file.InvalidPathException e) {
                file = null;
            }
            if (file != null && Files.exists(file) && !Files.isDirectory(file)) {
                path = file.toString();
                checked = List.of(file);
                name = checkFile(file, loader, findings);
                addRefusals(file, loader, findings);
            } else {
                var tool = loader.allToolSetups().get(target);
                var failures = loader.loadFailures().stream()
                        .filter(f -> f.likelyName().equals(target)).toList();
                if (tool == null && failures.isEmpty()) {
                    TemplatesCommand.passOn(loader.warnings());
                    BuildOutput.error(format("No tool or file named '%s'.", TerminalText.line(target)),
                            literal("Run 'isx tools list' to see the tools."));
                    return CommandResult.valueOf(1);
                }
                if (!failures.isEmpty()) {
                    // Files of this name the loader skipped, every one, since the build refuses on each;
                    // the tool listed, if any, is another layer's
                    path = failures.getFirst().file().toString();
                    checked = failures.stream().map(LayeredDefinitions.LoadFailure::file).toList();
                    for (var failure : failures) name = checkLoaded(failure.file(), loader, findings);
                } else {
                    path = loader.getSource(target);
                    name = tool.name();
                    if (!"built-in".equals(path)) {
                        name = checkLoaded(Path.of(path), loader, findings);
                    } else if (tool instanceof YamlToolSetup yaml) {
                        check(yaml.toolDef(), loader, findings);
                    }
                    // A tool in isx's own code has no definition to check
                }
            }
            TemplatesCommand.passOn(loader.warningsBesides(checked));
            return report(outputFormat, name, path, findings, literal("Tool is valid"));
        }

        /** Prints {@code findings} in {@code outputFormat}; success when none is an error. */
        static CommandResult report(OutputFormat outputFormat, String name, String path, List<Finding> findings,
                                    TerminalText validMessage) {
            return report(outputFormat, name, path, findings, validMessage, null);
        }

        /**
         * {@link #report(OutputFormat, String, String, List, TerminalText)}, with {@code written} last in
         * the {@code json} record when it is not null: whether {@code isx tools new --from} stored it.
         */
        static CommandResult report(OutputFormat outputFormat, String name, String path, List<Finding> findings,
                                    TerminalText validMessage, Boolean written) {
            var valid = findings.stream().noneMatch(Finding::error);
            if (outputFormat == OutputFormat.PLAIN) {
                var lines = new ArrayList<Map<String, Object>>();
                for (var f : findings) {
                    var line = new LinkedHashMap<String, Object>();
                    line.put("kind", f.severity());
                    line.put("text", f.message());
                    lines.add(line);
                }
                outputFormat.print(BuildOutput.results(), lines);
            } else if (outputFormat == OutputFormat.JSON) {
                var record = record(name, path, valid, findings);
                if (written != null) record.put("written", written);
                outputFormat.printOne(BuildOutput.results(), record);
            } else {
                findings.stream().filter(Finding::error).forEach(f -> BuildOutput.error(TerminalText.line(f.message())));
                findings.stream().filter(f -> !f.error()).forEach(f -> BuildOutput.warn(TerminalText.line(f.message())));

                if (findings.isEmpty()) BuildOutput.ok(validMessage);
            }
            return valid ? CommandResult.SUCCESS : CommandResult.valueOf(1);
        }

        /**
         * The fields of {@code isx tools validate --format=json}, in order: add to the end, never
         * rename. {@code name} is the name the definition gives, or null when it gives none.
         */
        static Map<String, Object> record(String name, String path, boolean valid, List<Finding> findings) {
            var record = new LinkedHashMap<String, Object>();
            record.put("name", name);
            record.put("path", path);
            record.put("valid", valid);
            record.put("findings", findings.stream().map(f -> {
                var finding = new LinkedHashMap<String, Object>();
                finding.put("severity", f.severity());
                finding.put("message", f.message());
                return (Object) finding;
            }).toList());
            return record;
        }

        /** As {@link #checkFile}, for {@code yaml}, the text of the file named {@code fileName}. */
        public static String checkText(String yaml, String fileName, ToolDefLoader loader, List<Finding> findings) {
            var result = ToolDefValidator.validate(yaml, fileName);
            result.errors().forEach(e -> findings.add(new Finding(true, e)));
            result.warnings().forEach(w -> findings.add(new Finding(false, w)));
            if (result.hasErrors()) {
                try {
                    return ToolDef.loadFromStream(new java.io.ByteArrayInputStream(
                            yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8))).getName();
                } catch (java.io.IOException | RuntimeException e) {
                    return null;
                }
            }
            try {
                var def = ToolDef.loadFromStream(new java.io.ByteArrayInputStream(
                        yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                checkRequires(def, loader, findings);
                ToolDefValidator.embeddedTokens(def).forEach(w -> findings.add(new Finding(false, w)));
                return def.getName();
            } catch (java.io.IOException e) {
                return null;
            }
        }

        /** Checks the tool file {@code file}; the name it gives, or null. */
        static String checkFile(Path file, ToolDefLoader loader, List<Finding> findings) {
            return checkRead(file, () -> DefinitionFiles.readNamed(file), loader, findings);
        }

        /**
         * {@link #checkFile} for a file {@code loader} found, confined as the loader confines it: a
         * search path may be a project's {@code .incus-spawn/}, whose files are then trusted. What
         * the load refused the file for is added ({@link #addRefusals}).
         */
        private static String checkLoaded(Path file, ToolDefLoader loader, List<Finding> findings) {
            var own = new ArrayList<Finding>();
            var name = checkRead(file, () -> DefinitionFiles.readLoaded(file, ToolDefLoader.projectToolsDir()), loader, own);
            addRefusals(file, loader, own);
            findings.addAll(own);
            return name;
        }

        /**
         * Adds why {@code isx build} refuses because of {@code file}, as {@code loader} loaded it, to
         * what the check of the file's own text found (#3832). Only {@code validate} asks: a tool
         * being written is checked on its text alone.
         */
        static void addRefusals(Path file, ToolDefLoader loader, List<Finding> findings) {
            loader.refusals(file, findings.stream().anyMatch(Finding::error))
                    .forEach(r -> findings.add(new Finding(true, r)));
        }

        private interface Read {
            byte[] bytes() throws java.io.IOException;
        }

        private static String checkRead(Path file, Read read, ToolDefLoader loader, List<Finding> findings) {
            var fileName = file.getFileName().toString();
            String yaml;
            try {
                // Read once: a pipe has nothing left for a second read
                yaml = DefinitionFiles.decode(read.bytes());
            } catch (java.io.IOException e) {
                findings.add(new Finding(true, YamlErrors.friendly(fileName, e)));
                return null;
            }
            return checkText(yaml, fileName, loader, findings);
        }

        /** The name {@code file} gives, or null when it does not parse or gives none; throws when it cannot be read. */
        private static String nameIn(Path file) throws java.io.IOException {
            // Decoded first: a file that is not UTF-8 cannot be read, rather than names nothing
            var yaml = DefinitionFiles.decode(DefinitionFiles.readNamed(file));
            try {
                return Jjq.toolDef(yaml).getName();
            } catch (java.io.IOException | RuntimeException e) {
                return null;
            }
        }

        /** Checks a built-in definition as {@link #checkFile} checks a file. */
        private static void check(ToolDef def, ToolDefLoader loader, List<Finding> findings) {
            var errors = new ArrayList<String>();
            var warnings = new ArrayList<String>();
            ToolDefValidator.validateDef(def, errors, warnings);
            errors.forEach(e -> findings.add(new Finding(true, e)));
            warnings.forEach(w -> findings.add(new Finding(false, w)));
            if (errors.isEmpty()) checkRequires(def, loader, findings);
        }

        /**
         * A warning for each tool {@code def} requires that isx does not know: {@code isx build}
         * refuses a template that uses it, but the tool it requires may be defined later.
         */
        private static void checkRequires(ToolDef def, ToolDefLoader loader, List<Finding> findings) {
            var known = loader.allToolSetups().keySet();
            for (var required : def.getRequires()) {
                var name = required.getName();
                if (name == null || known.contains(name) || name.equals(def.getName())) continue;
                findings.add(new Finding(false, OutputFormat.oneLine("'" + def.getName() + "' requires '" + name
                        + "', which is not a tool isx knows, so isx build refuses a template that uses it until it is defined;"
                        + " 'isx tools list' lists the tools")));
            }
        }
    }

    // Definition text is untrusted (a project-local tool ships with a cloned repository), so a
    // table shows it as --format=plain does: nothing in it can drive the terminal (#1133).
    private static String cell(Object value) {
        return OutputFormat.oneLine(String.valueOf(value));
    }

    private static void line(PrintStream out, Object text) {
        out.println(cell(text));
    }
}
