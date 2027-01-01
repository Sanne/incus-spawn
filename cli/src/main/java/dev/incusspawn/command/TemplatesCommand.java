package dev.incusspawn.command;

import dev.incusspawn.BuildInfo;
import dev.incusspawn.ClientLog;
import dev.incusspawn.Environment;
import dev.incusspawn.OwnDirectory;
import dev.incusspawn.RuntimeServices;
import dev.incusspawn.Warnings;
import dev.incusspawn.config.BaseImagePin;
import dev.incusspawn.config.CredentialCheck;
import dev.incusspawn.config.DefinitionFiles;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.Jjq;
import dev.incusspawn.config.LayeredDefinitions;
import dev.incusspawn.config.SchemaModeline;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.config.TemplateFinding;
import dev.incusspawn.config.TemplateReach;
import dev.incusspawn.config.TemplateValidator;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolDefValidator;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.tool.YamlToolSetup;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.Report;
import dev.incusspawn.util.Subprocess;
import dev.incusspawn.util.TerminalText;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Argument;
import org.aesh.command.option.Option;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.literal;

@CommandDefinition(
        name = "templates",
        description = "Manage template definitions",
        generateHelp = true,
        groupCommands = {
                TemplatesCommand.ListSub.class,
                TemplatesCommand.Edit.class,
                TemplatesCommand.New.class,
                TemplatesCommand.Validate.class
        }
)
public class TemplatesCommand extends BaseCommand {
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    // Bare, the command is its list, so it takes list's --format and build-state filters.
    @Option(name = "format", completer = Completers.Format.class, description = "Output format: table (default), plain or json")
    String format;

    @Option(name = "built", description = "Only show templates that are built", hasValue = false)
    boolean builtOnly;

    @Option(name = "unbuilt", description = "Only show templates that are not built yet", hasValue = false)
    boolean unbuiltOnly;

    @Override
    protected CommandResult doExecute() throws Exception {
        var list = new ListSub();
        list.format = format;
        list.builtOnly = builtOnly;
        list.unbuiltOnly = unbuiltOnly;
        return list.doExecute();
    }

    // ── list ────────────────────────────────────────────────────────────────────

    @CommandDefinition(name = "list", description = "List available templates and what each is for",
            generateHelp = true)
    public static class ListSub extends BaseCommand {

        @Option(shortName = 'v', name = "verbose", description = "Also show where each definition comes from",
                hasValue = false)
        boolean verbose;

        @Option(name = "built", description = "Only show templates that are built", hasValue = false)
        boolean builtOnly;

        @Option(name = "unbuilt", description = "Only show templates that are not built yet", hasValue = false)
        boolean unbuiltOnly;

        // Output for scripts (#1036): see OutputFormat for what plain and json promise.
        @Option(name = "format", completer = Completers.Format.class, description = "Output format: table (default), plain or json")
        String format;

        /** Package-private so tests can drive {@link #doExecute()} against a fake daemon. */
        Supplier<IncusClient> incus = RuntimeServices::incus;

        @Override
        protected CommandResult doExecute() throws Exception {
            var outputFormat = OutputFormat.parse(format);
            if (builtOnly && unbuiltOnly) {
                throw new IllegalArgumentException("--built and --unbuilt are mutually exclusive");
            }
            var defs = ImageDef.loadAll();
            // Without a build-state filter, definitions are still listed when Incus cannot say
            // which are built (unknown/null rather than "not built", with the reason on stderr).
            // With --built or --unbuilt, fail closed so scripts never see a false empty list.
            List<TemplateStaleness.Built> built = null;
            try {
                built = InstanceListing.builtTemplates(incus.get().listJsonConfig());
            } catch (IncusException e) {
                if (builtOnly || unbuiltOnly) {
                    BuildOutput.error(TerminalText.format("Could not read which templates are built: %s",
                            TerminalText.lines(failure(e))));
                    return CommandResult.valueOf(1);
                }
                // Only Incus failing to answer is "unknown"; anything else is a bug, reported as one.
                Warnings.warn(format("Could not read which templates are built: %s", TerminalText.lines(e.getMessage())));
            }
            if (outputFormat != OutputFormat.TABLE) {
                outputFormat.print(BuildOutput.results(), records(defs, built, builtOnly, unbuiltOnly,
                        () -> TemplateStaleness.toolFingerprints(defs.values(), RuntimeServices.toolDefLoader()),
                        BuildInfo.instance().version(), ZoneId.systemDefault()));
                return CommandResult.SUCCESS;
            }
            printTable(BuildOutput.results(), filter(defs, built, builtOnly, unbuiltOnly),
                    built, verbose, LocalDateTime.now());
            return CommandResult.SUCCESS;
        }

        /**
         * The {@code table} format: name, build status, when it was built, and description per row
         * (#1441), plus the source with {@code verbose}. A project-local template ships with a
         * cloned repository, so its text is shown as {@code --format=plain} shows it: nothing in
         * it can drive the terminal (#1133).
         */
        static void printTable(PrintStream out, Map<String, ImageDef> defs,
                               List<TemplateStaleness.Built> built, boolean verbose, LocalDateTime now) {
            var builtByName = builtByName(built);
            var table = (verbose
                    ? Report.table("NAME", "STATUS", "BUILT", "SOURCE", "DESCRIPTION")
                    : Report.table("NAME", "STATUS", "BUILT", "DESCRIPTION"))
                    .optional("BUILT");
            for (var entry : defs.entrySet()) {
                var name = entry.getKey();
                var def = entry.getValue();
                var b = builtByName.get(name);
                var status = built == null ? Report.cell("unknown", Report.Tone.CAUTION)
                        : b != null ? Report.cell("built", Report.Tone.GOOD)
                        : Report.cell("not built", Report.Tone.QUIET);
                var builtAt = b == null || b.created().isEmpty() ? "-" : Metadata.ageDescription(b.created(), now);
                var description = java.util.Objects.toString(def.getDescription(), "");
                if (verbose) table.row(name, status, builtAt, def.getSource(), description);
                else table.row(name, status, builtAt, description);
            }
            table.print(out);
        }

        private static Map<String, TemplateStaleness.Built> builtByName(List<TemplateStaleness.Built> built) {
            var map = new LinkedHashMap<String, TemplateStaleness.Built>();
            if (built != null) built.forEach(b -> map.put(b.name(), b));
            return map;
        }

        private static Map<String, ImageDef> filter(Map<String, ImageDef> defs,
                                                    List<TemplateStaleness.Built> built,
                                                    boolean builtOnly, boolean unbuiltOnly) {
            if (!builtOnly && !unbuiltOnly) return defs;
            if (built == null) {
                throw new IllegalStateException("cannot filter by build state when Incus listing is unavailable");
            }
            var builtByName = builtByName(built);
            var filtered = new LinkedHashMap<String, ImageDef>();
            defs.forEach((name, def) -> {
                var isBuilt = builtByName.containsKey(name);
                if ((builtOnly && isBuilt) || (unbuiltOnly && !isBuilt)) {
                    filtered.put(name, def);
                }
            });
            return filtered;
        }

        /**
         * The fields of {@code isx templates --format=plain|json}, in order: add to the end, never
         * rename. {@code built_at} is ISO-8601; the three staleness flags are the TUI's
         * {@code ! △ ↑} ({@link TemplateStaleness}) and {@code null} for a template not built.
         * Everything from {@code built} on is {@code null} when {@code built} (the built templates
         * from one Incus listing) is: Incus could not be asked.
         */
        static List<Map<String, Object>> records(Map<String, ImageDef> defs, List<TemplateStaleness.Built> built,
                                                 Supplier<Map<String, String>> toolFingerprints,
                                                 String currentVersion, ZoneId zone) {
            return records(defs, built, false, false, toolFingerprints, currentVersion, zone);
        }

        static List<Map<String, Object>> records(Map<String, ImageDef> defs, List<TemplateStaleness.Built> built,
                                                 boolean builtOnly, boolean unbuiltOnly,
                                                 Supplier<Map<String, String>> toolFingerprints,
                                                 String currentVersion, ZoneId zone) {
            var builtByName = builtByName(built);
            var staleness = TemplateStaleness.assess(builtByName.values(), defs, Set.of(),
                    toolFingerprints, currentVersion);
            var records = new ArrayList<Map<String, Object>>();
            filter(defs, built, builtOnly, unbuiltOnly).forEach((name, def) -> {
                var record = new LinkedHashMap<String, Object>();
                record.put("name", name);
                record.put("parent", def.getParent());
                record.put("source", def.getSource());
                record.put("description", def.getDescription());
                var b = builtByName.get(name);
                var stale = staleness.get(name);
                record.put("built", built == null ? null : b != null);
                record.put("built_at", b == null ? null : Metadata.createdIso(b.created(), zone));
                record.put("version_outdated", stale == null ? null : stale.versionOutdated());
                record.put("definition_changed", stale == null ? null : stale.definitionChanged());
                record.put("parent_rebuilt", stale == null ? null : stale.parentRebuilt());
                records.add(record);
            });
            return records;
        }
    }

    // ── edit ────────────────────────────────────────────────────────────────────

    @CommandDefinition(name = "edit", description = "Edit a template definition in your editor",
            generateHelp = true)
    public static class Edit extends BaseCommand {

        @Argument(required = true, completer = Completers.Template.class, description = "Template name (e.g. tpl-minimal)")
        public String name;

        /** The editor and where it asks to re-edit, which a test replaces. */
        Editor editor = TemplatesCommand::launchEditor;
        Supplier<Prompts> reEdit = TemplatesCommand::reEditPrompts;
        /** Told of the template once it has no error: prints it, or for the TUI keeps it off the terminal. */
        public OnValid onValid = sayValid(BuildOutput.terminal());
        /** Whether this edit made a new override of a built-in, and left it valid. */
        public boolean createdOverride;

        @Override
        public CommandResult doExecute() throws Exception {
            var defs = ImageDef.loadAll();
            var def = defs.get(name);
            if (def == null) {
                BuildOutput.error(format("Template '%s' not found.", line(name)),
                        format("Available templates: %s", line(String.join(", ", defs.keySet()))));
                return CommandResult.valueOf(1);
            }

            boolean isBuiltinCopy = false;
            Path editPath;

            if (def.isBuiltIn()) {
                // The override keeps the built-in's filename (tpl-java is java.yaml), as older isx wrote it
                var filename = ImageDef.builtinFilenameFor(name);
                if (filename == null) {
                    BuildOutput.error(format("Built-in template '%s' has no definition file.", line(name)));
                    return CommandResult.valueOf(1);
                }
                editPath = ImageDef.userImagesDir().resolve(filename);

                if (Files.exists(editPath)) {
                    // A file of that name that defines another template is not the override; one that
                    // cannot be read, or names nothing, is a broken override the user needs to fix
                    var overrides = overrideName(editPath);
                    if (overrides != null && !name.equals(overrides)) {
                        BuildOutput.error(format("'%s' is not an override of '%s': it defines '%s'.",
                                        line(editPath), line(name), line(overrides)),
                                format("Rename that file to edit the built-in '%s'.", line(name)));
                        return CommandResult.valueOf(1);
                    }
                    BuildOutput.step(format("Editing existing user override: %s", line(editPath)));
                } else {
                    BuildOutput.note(format("Built-in template '%s' cannot be edited directly.", line(name)));
                    BuildOutput.step(format("Creating user-level override at %s", line(editPath)));
                    BuildOutput.note("This override will take precedence over the built-in"
                            + " and will not auto-update with isx upgrades.");
                    try {
                        OwnDirectory.create(editPath.getParent());
                        copyBuiltinResource(filename, editPath);
                    } catch (IOException e) {
                        BuildOutput.error(TerminalText.lines(failed("Failed to copy built-in template", e)));
                        return CommandResult.valueOf(1);
                    }
                    isBuiltinCopy = true;
                }
            } else {
                editPath = Path.of(def.getSource());
            }

            var valid = editLoop(editPath, name, isBuiltinCopy, editor, reEdit, onValid);
            createdOverride = valid && isBuiltinCopy;
            return valid ? CommandResult.SUCCESS : CommandResult.valueOf(1);
        }

        /** The name the file at {@code path} defines, or null when it cannot be read or names none. */
        private static String overrideName(Path path) {
            try {
                return ImageDef.parseFile(path).getName();
            } catch (IOException | RuntimeException e) {
                return null;
            }
        }

        private void copyBuiltinResource(String filename, Path target) throws IOException {
            try (InputStream is = ImageDef.class.getClassLoader()
                    .getResourceAsStream("images/" + filename)) {
                if (is == null) {
                    throw new IOException("Built-in resource not found: images/" + filename);
                }
                // A link at the name (a dotfiles checkout not there yet) is refused with its advice, never written through
                var copied = HostFile.at(target).durable().notFollowingLinks().readable().createOnce(SchemaModeline.TEMPLATE.applyTo(
                        new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)));
                if (!copied) throw new FileAlreadyExistsException(target.toString());
            }
        }
    }

    // ── new ─────────────────────────────────────────────────────────────────────

    @CommandDefinition(name = "new", description = "Create a new template definition",
            generateHelp = true)
    public static class New extends BaseCommand {

        @Argument(required = false, description = "Template name, used as given (e.g. tpl-my-app)")
        String name;

        @Option(name = "project",
                description = "Create it in this project's .incus-spawn/images/ directory",
                hasValue = false)
        boolean project;

        @Option(name = "from",
                description = "Take the whole definition from this file ('-' for stdin): check it and store it, without opening an editor")
        String from;

        @Option(name = "replace", hasValue = false,
                description = "With --from, replace the template's file when it already has one")
        boolean replace;

        // Output for scripts (#1036): see OutputFormat for what plain and json promise.
        @Option(name = "format", completer = Completers.Format.class,
                description = "With --from, output format: table (default), plain or json, with the check's findings")
        String format;

        @Option(name = "full", hasValue = false,
                description = "Start from every field, each with a note and commented out, instead of the short file")
        boolean full;

        /** Where {@code --from -} reads, which a test replaces. */
        Supplier<InputStream> stdin = () -> System.in;

        @Override
        protected CommandResult doExecute() throws Exception {
            var templateName = name;
            if (from != null && full) {
                BuildOutput.error("--full starts a file in the editor, so it cannot go with --from.");
                return CommandResult.valueOf(1);
            }
            if (from == null && (replace || format != null)) {
                BuildOutput.error((replace ? "--replace" : "--format") + " needs --from.");
                return CommandResult.valueOf(1);
            }
            if (from != null) {
                if (templateName == null) {
                    BuildOutput.error("--from needs a template name.",
                            "For example: isx templates new tpl-agent --from tpl-agent.yaml");
                    return CommandResult.valueOf(1);
                }
                return fromDefinition(templateName);
            }
            var invalid = templateName == null ? null : newTemplateNameProblem(templateName);
            if (invalid != null) {
                BuildOutput.error(line(invalid));
                return CommandResult.valueOf(1);
            }

            var defs = ImageDef.loadAll();
            if (templateName != null && defs.containsKey(templateName)) {
                BuildOutput.error(format("Template '%s' already exists (source: %s).",
                                line(templateName), line(defs.get(templateName).getSource())),
                        format("Use 'isx templates edit %s' to modify it.", line(templateName)));
                return CommandResult.valueOf(1);
            }

            if (templateName == null) {
                var dir = project ? ImageDef.projectImagesDir() : ImageDef.userImagesDir();
                var targetPath = dir.resolve("new-template.yaml");
                try {
                    makeDirectory(dir);
                    if (!HostFile.at(targetPath).durable().notFollowingLinks().readable()
                            .createOnce(full ? FULL_SKELETON : SKELETON)) {
                        BuildOutput.error(format("File already exists: %s", line(targetPath)));
                        return CommandResult.valueOf(1);
                    }
                } catch (IOException e) {
                    BuildOutput.error(TerminalText.lines(failed("Failed to create template file", e)));
                    return CommandResult.valueOf(1);
                }
                BuildOutput.step(format("Created %s", line(targetPath)));
                return editLoop(targetPath, null, false) ? CommandResult.SUCCESS : CommandResult.valueOf(1);
            }

            try {
                var dir = project ? ImageDef.projectImagesDir() : ImageDef.userImagesDir();
                var targetPath = createTemplateFile(templateName, null, dir, full);
                BuildOutput.step(format("Created %s", line(targetPath)));
                if (!editLoop(targetPath, templateName, false)) return CommandResult.valueOf(1);
            } catch (IOException e) {
                BuildOutput.error(TerminalText.lines(failed("Failed to create template", e)));
                return CommandResult.valueOf(1);
            }
            return CommandResult.SUCCESS;
        }

        /**
         * {@code --from}: the whole definition, checked by the editor's check, stored only when it
         * has no error, never with a prompt or an editor (#2076).
         */
        private CommandResult fromDefinition(String templateName) throws IOException {
            var outputFormat = OutputFormat.parse(format);
            String yaml;
            try {
                yaml = readDefinition(from, stdin);
            } catch (IOException e) {
                BuildOutput.error("-".equals(from)
                        ? format("Could not read stdin: %s", line(e.getMessage()))
                        : format("Could not read '%s': %s", line(from), line(e.getMessage())));
                return CommandResult.valueOf(1);
            }
            var dir = project ? ImageDef.projectImagesDir() : ImageDef.userImagesDir();
            var target = dir.resolve(ImageDef.filenameForName(templateName));
            var defs = ImageDef.loadAll();
            var check = new ArrayList<TemplateFinding>();
            var refused = placeProblem(templateName, target, defs, replace);
            if (refused != null) check.add(TemplateFinding.error("name", refused));
            var result = TemplateValidator.validate(yaml, target, defs);
            check.addAll(result.findings());
            var named = result.name();
            if (named != null && !named.equals(templateName)) {
                check.add(TemplateFinding.error("name", "The definition is named '" + named
                        + "', not '" + templateName + "': the two must agree"));
            }
            if (check.stream().noneMatch(TemplateFinding::isError)) {
                check.addAll(hostFindings(() -> ImageDef.parseYaml(yaml), defs));
            }
            var valid = check.stream().noneMatch(TemplateFinding::isError);
            var written = false;
            if (valid) {
                try {
                    store(target, yaml, replace);
                    written = true;
                } catch (IOException e) {
                    check.add(TemplateFinding.error(null, failed("Could not write " + target, e)));
                    valid = false;
                }
            }
            if (outputFormat != OutputFormat.TABLE) {
                printCheck(outputFormat, result.name(), target, valid, written, check, result.reach());
            } else {
                reportCheck(result.name(), check, result.reach(), BuildOutput.bound());
                if (written) {
                    BuildOutput.step(format("Created %s", line(target)));
                    BuildOutput.note(format("Build it with 'isx build %s'", line(templateName)));
                }
            }
            return written ? CommandResult.SUCCESS : CommandResult.valueOf(1);
        }
    }

    // ── validate ────────────────────────────────────────────────────────────────

    @CommandDefinition(name = "validate", description = "Check a template definition without storing or building it",
            generateHelp = true)
    public static class Validate extends BaseCommand {

        @Argument(required = true, completer = Completers.Template.class,
                description = "A definition file ('-' for stdin), or a template's name")
        String target;

        // Output for scripts (#1036): see OutputFormat for what plain and json promise.
        @Option(name = "format", completer = Completers.Format.class, description = "Output format: table (default), plain or json")
        String format;

        /** Where {@code -} reads, which a test replaces. */
        Supplier<InputStream> stdin = () -> System.in;

        @Override
        protected CommandResult doExecute() throws Exception {
            var outputFormat = OutputFormat.parse(format);
            var loadWarnings = new ArrayList<String>();
            var loaded = ImageDef.loadLayers(loadWarnings::add);
            var defs = loaded.defs();
            Path location;
            // The file checked, for what the load says of it: null for stdin and a built-in
            Path file = null;
            String yaml;
            try {
                // Any file but a directory: process substitution's /dev/fd/63 is a pipe
                var path = "-".equals(target) ? null : Path.of(target);
                if (path == null || Files.exists(path) && !Files.isDirectory(path)) {
                    yaml = readDefinition(target, stdin);
                    file = path;
                    location = path == null ? ImageDef.userImagesDir().resolve("stdin.yaml") : path;
                } else if (defs.containsKey(target)) {
                    var def = defs.get(target);
                    if (def.isBuiltIn()) {
                        var filename = ImageDef.builtinFilenameFor(target);
                        try (var is = ImageDef.class.getClassLoader().getResourceAsStream("images/" + filename)) {
                            yaml = new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                        }
                        location = Path.of(filename);
                    } else {
                        location = Path.of(def.getSource());
                        file = location;
                        // A search path may be a project's .incus-spawn/, whose files are then trusted
                        yaml = DefinitionFiles.decode(DefinitionFiles.readLoaded(location, ImageDef.projectImagesDir()));
                    }
                } else {
                    passOn(loadWarnings);
                    BuildOutput.error(format("No template or file named '%s'.", line(target)),
                            literal("Run 'isx templates list' to see the templates."));
                    return CommandResult.valueOf(1);
                }
            } catch (IOException | java.nio.file.InvalidPathException e) {
                passOn(loadWarnings);
                BuildOutput.error(format("Could not read '%s': %s", line(target), line(e.getMessage())));
                return CommandResult.valueOf(1);
            }
            return check(yaml, location, file, loaded, loadWarnings, outputFormat);
        }

        /**
         * Checks {@code yaml}, the text of the definition at {@code location}, and prints what it
         * found. {@code file} is the one it was read from, or null: what {@code loaded} refused it
         * for is an error too, since {@code isx build} refuses for it (#3832), and is not said again
         * from {@code loadWarnings}, what that load warned of.
         */
        static CommandResult check(String yaml, Path location, Path file, LayeredDefinitions<ImageDef> loaded,
                                   List<String> loadWarnings, OutputFormat outputFormat) {
            passOn(loaded.warningsBesides(file == null ? List.of() : List.of(file), loadWarnings));
            var defs = loaded.defs();
            var result = TemplateValidator.validate(yaml, location, defs);
            var findings = new ArrayList<>(result.findings());
            if (file != null) {
                loaded.refusals(file, result.hasErrors()).forEach(r -> findings.add(TemplateFinding.error(null, r)));
            }
            if (!result.hasErrors()) findings.addAll(hostFindings(() -> ImageDef.parseYaml(yaml), defs));
            var valid = findings.stream().noneMatch(TemplateFinding::isError);
            if (outputFormat != OutputFormat.TABLE) {
                printCheck(outputFormat, result.name(), location, valid, false, findings, result.reach());
            } else {
                reportCheck(result.name(), findings, result.reach(), BuildOutput.bound());
            }
            return valid ? CommandResult.SUCCESS : CommandResult.valueOf(1);
        }
    }

    // ── the shared check and write (#2076) ──────────────────────────────────────

    /** Reports what a load warned of and the check does not report itself. */
    static void passOn(List<String> loadWarnings) {
        loadWarnings.forEach(w -> Warnings.warn(TerminalText.lines(w)));
    }

    /** A definition's text, from a file a person named or ({@code -}) stdin. */
    static String readDefinition(String from, Supplier<InputStream> stdin) throws IOException {
        if (!"-".equals(from)) return DefinitionFiles.decode(DefinitionFiles.readNamed(Path.of(from)));
        try (var in = stdin.get()) {
            return DefinitionFiles.decode(DefinitionFiles.readBounded(in));
        }
    }

    /**
     * A warning, on {@code tools}, for each credential the definition's tools need that is not
     * configured: the definition is taken, but {@code isx branch} refuses its instances until the
     * command it names has run, as the build also warns (#1438). So the commands run before the
     * branch name the gap themselves (#2163). It reads the host's config, not the definition
     * alone, so it is added here rather than in {@link TemplateValidator}; and only to a
     * definition with no error, which parses and has a name. An account pin with no such account
     * is instead one warning on {@code accounts}, since the build refuses it. Only advice: whatever
     * stops it, it says nothing.
     */
    static List<TemplateFinding> credentialFindings(ImageDef def, Map<String, ImageDef> defs,
                                                    SpawnConfig config, ToolDefLoader tools) {
        try {
            var chain = new java.util.HashMap<>(defs);
            chain.put(def.getName(), def);
            // An account pin with no such account, which the build refuses and the credential check skips
            var unknownAccount = BuildCommand.validateTemplateAccounts(List.of(def.getName()), chain);
            if (unknownAccount != null) return List.of(TemplateFinding.warning("accounts", unknownAccount));
            return CredentialCheck.missingByCredential(config, List.of(def.getName()), chain, tools)
                    .keySet().stream()
                    .map(missing -> {
                        var said = new ArrayList<String>();
                        said.addAll(BuildCommand.unbranchable(missing, List.of("this template")));
                        said.addAll(missing.notes());
                        return TemplateFinding.warning("tools", String.join(" ", said));
                    })
                    .toList();
        } catch (RuntimeException e) {
            ClientLog.warn("Missing-credential check skipped: " + e);
            return List.of();
        }
    }

    /**
     * What the host's tools and config say of a definition with no error, which parses and has a
     * name: {@link #toolFindings} and {@link #credentialFindings}, over one read of the tools.
     */
    static List<TemplateFinding> hostFindings(ImageDefSource definition, Map<String, ImageDef> defs) {
        var config = SpawnConfig.load();
        return hostFindings(definition, defs, config, new ToolDefLoader(config.getSearchPaths()));
    }

    private static List<TemplateFinding> hostFindings(ImageDefSource definition, Map<String, ImageDef> defs,
                                                      SpawnConfig config, ToolDefLoader tools) {
        ImageDef def;
        try {
            def = definition.read();
        } catch (IOException e) {
            // The check that came first read it, so this is a file changed in between
            return List.of(TemplateFinding.error(null, "Could not read the definition again: " + e.getMessage()));
        }
        var findings = new ArrayList<TemplateFinding>();
        try {
            findings.addAll(toolFindings(def, tools, RuntimeServices.toolSetups()));
            findings.addAll(conflictFindings(def, defs, tools, RuntimeServices.toolSetups()));
        } catch (RuntimeException e) {
            // Said rather than a crash; an error, since a check that did not run passes nothing
            ClientLog.warn("Tool check failed: " + e);
            findings.add(TemplateFinding.error("tools", "Could not check the tools: " + OutputFormat.oneLine(String.valueOf(e.getMessage()))));
        }
        findings.addAll(credentialFindings(def, defs, config, tools));
        return findings;
    }

    /**
     * An error on {@code tools} for each pair of tools the chain of {@code def} would install
     * together while one lists the other under {@code conflicts}, which {@code isx build} refuses
     * before it creates anything. {@code def} is read as written, in place of any loaded copy.
     */
    static List<TemplateFinding> conflictFindings(ImageDef def, Map<String, ImageDef> defs, ToolDefLoader tools,
                                                  Iterable<ToolSetup> cdiTools) {
        var chain = new java.util.HashMap<>(defs);
        chain.put(def.getName(), def);
        return BuildTools.conflictingTools(def, chain, tools, cdiTools).stream()
                .map(line -> TemplateFinding.error("tools", line))
                .toList();
    }

    /**
     * Each of {@code def}'s {@code tools:} entries as {@code isx build} resolves it (#2291): an
     * error on {@code tools[i]} for parameters the tool refuses, for a tool file that names a tool
     * the entry reaches but did not load, and for a tool file's own errors ({@link ToolDefValidator}).
     * A tool no built-in or tool file defines, listed or required, is a warning on its entry, though
     * {@code isx build} refuses the template for it: a template may be saved before its tools are
     * defined. Built-in tools are not checked again. A tool behind a feature not enabled here, a
     * dependency cycle and an overridden parameter are warnings, as the build gives them. So is a
     * tool with no distribution for an architecture isx supports, which the build refuses only
     * there ({@link #unsupportedFinding}). A tool file that did not load and names none of these
     * tools is a warning on {@code tools}: the build refuses until it is fixed, but the template is
     * not why.
     */
    static List<TemplateFinding> toolFindings(ImageDef def, ToolDefLoader tools, Iterable<ToolSetup> cdiTools) {
        var findings = new ArrayList<TemplateFinding>();
        var failures = new ArrayList<>(tools.loadFailures());
        for (var check : BuildTools.checkEntries(def, tools, cdiTools)) {
            var field = "tools[" + check.entry() + "]";
            for (var problem : check.problems()) {
                if (problem.kind() == BuildTools.Problem.Kind.UNKNOWN) {
                    // A file that would have defined it did not load: that is the cause to name
                    if (failedFile(failures, problem.tool(), field, findings)) continue;
                    var name = "'" + OutputFormat.oneLine(problem.tool()) + "'";
                    var which = problem.requiredBy() == null ? "tool " + name
                            : "tool " + name + ", which '" + OutputFormat.oneLine(problem.requiredBy()) + "' requires,";
                    // A warning: a template may be saved before its tools are defined (Sanne, #2296)
                    findings.add(TemplateFinding.warning(field, which + " is not a tool isx knows,"
                            + " so isx build refuses this template until it is defined; 'isx tools list' lists the tools"));
                } else {
                    findings.add(TemplateFinding.warning(field, OutputFormat.oneLine(problem.message())));
                }
            }
            if (check.error() != null) findings.add(TemplateFinding.error(field, check.error()));
            var entry = def.getTools().get(check.entry()).getName();
            for (var tool : check.reached()) {
                failedFile(failures, tool.name(), field, findings);
                unsupportedFinding(entry, tool, field, findings);
                var source = tools.getSource(tool.name());
                if (!(tool instanceof YamlToolSetup yaml) || "built-in".equals(source)) continue;
                var errors = new ArrayList<String>();
                var warnings = new ArrayList<String>();
                ToolDefValidator.validateDef(yaml.toolDef(), errors, warnings);
                var file = OutputFormat.oneLine(Path.of(source).getFileName().toString()) + ": ";
                errors.forEach(error -> findings.add(TemplateFinding.error(field, file + error)));
                warnings.forEach(warning -> findings.add(TemplateFinding.warning(field, file + warning)));
            }
        }
        for (var failure : failures) {
            findings.add(TemplateFinding.warning("tools", failure.refusal()));
        }
        return findings;
    }

    /**
     * A warning on {@code field} when {@code tool}, which entry {@code entry} reached, has no
     * distribution for an architecture isx supports (#2368): {@code isx build} refuses the template
     * there (#2357). Every architecture is checked whatever this host's, since the host that
     * validates a template, such as CI, need not be the one that builds it.
     */
    private static void unsupportedFinding(String entry, ToolSetup tool, String field, List<TemplateFinding> findings) {
        var missing = BaseImagePin.ARCHES.stream()
                .filter(arch -> tool.unsupportedOn(arch) != null).toList();
        if (missing.isEmpty()) return;
        var name = "'" + OutputFormat.oneLine(tool.name()) + "'";
        var which = entry.equals(tool.name()) ? "tool " + name
                : "tool " + name + ", which '" + OutputFormat.oneLine(entry) + "' needs,";
        findings.add(TemplateFinding.warning(field, which + " " + OutputFormat.oneLine(tool.unsupportedOn(missing.getFirst()))
                + ", so isx build refuses this template on " + String.join(" and ", missing)));
    }

    /**
     * Takes from {@code failures} each tool file that may have defined {@code tool}, as an error on
     * {@code field}; whether there was one.
     */
    private static boolean failedFile(List<LayeredDefinitions.LoadFailure> failures, String tool, String field,
                                      List<TemplateFinding> findings) {
        var found = false;
        for (var it = failures.iterator(); it.hasNext(); ) {
            var failure = it.next();
            if (!failure.likelyName().equals(tool)) continue;
            it.remove();
            findings.add(TemplateFinding.error(field, failure.refusal()));
            found = true;
        }
        return found;
    }

    /** Where {@link #hostFindings} reads the definition it checks. */
    @FunctionalInterface
    interface ImageDefSource {
        ImageDef read() throws IOException;
    }

    /**
     * Why {@code name} cannot be stored at {@code target}, or null when it can: the name must be
     * one a new template may have, and a template or file already there is replaced only with
     * {@code replace}, and only when it is that file. A template defined elsewhere (a built-in,
     * the other layer) is never shadowed by accident.
     */
    static String placeProblem(String name, Path target, Map<String, ImageDef> defs, boolean replace) {
        var existing = defs.get(name);
        var here = existing != null && existing.getSource() != null && !existing.isBuiltIn()
                && Path.of(existing.getSource()).toAbsolutePath().normalize().equals(target.toAbsolutePath().normalize());
        if (existing != null && !here) {
            return "Template '" + name + "' already exists (source: " + existing.getSource() + ")"
                    + (replace ? "; --replace replaces only " + target : "");
        }
        if ((here || Files.exists(target, LinkOption.NOFOLLOW_LINKS)) && !replace) {
            return "File already exists: " + target + "; add --replace to replace it";
        }
        var absolute = target.toAbsolutePath().normalize();
        var other = defs.values().stream()
                .filter(d -> d.getSource() != null && !d.isBuiltIn() && !name.equals(d.getName())
                        && Path.of(d.getSource()).toAbsolutePath().normalize().equals(absolute))
                .findFirst();
        if (other.isPresent()) {
            return replaceWouldRemove(target, other.get().getName());
        }
        if (here) return null;
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            // A file that did not load is not listed above, and may still be another template's; so
            // may a link whose file is not there now, such as a dotfiles checkout
            String inFile;
            try {
                inFile = nameIn(target);
            } catch (IOException e) {
                return unreadableTarget(target, e);
            }
            if (inFile != null && !inFile.equals(name)) return replaceWouldRemove(target, inFile);
        }
        return newTemplateNameProblem(name);
    }

    private static String replaceWouldRemove(Path target, String other) {
        // other may be the name of a file the loader refused, which holds anything
        return "File " + target + " defines template '" + OutputFormat.oneLine(other) + "', which --replace would remove";
    }

    /** The name {@code file} gives, or null when it does not parse or gives none; throws when it cannot be read. */
    private static String nameIn(Path file) throws IOException {
        // Decoded first: a file that is not UTF-8 cannot be read, rather than names nothing
        var yaml = DefinitionFiles.decode(DefinitionFiles.readNamed(file));
        try {
            return Jjq.imageDef(yaml).getName();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Why {@code --replace} leaves {@code target}, which {@link DefinitionFiles} refused with {@code e}. */
    static String unreadableTarget(Path target, IOException e) {
        // The message of these two is the path alone
        var why = switch (e) {
            case NoSuchFileException missing -> "a link to a file that does not exist";
            case AccessDeniedException denied -> "permission denied";
            default -> e.getMessage();
        };
        return "Could not read " + target + " (" + why + "), so isx cannot tell what --replace would remove;"
                + " delete the file, then run this command again";
    }

    /**
     * Makes {@code dir}: in the config directory without group write whatever the umask, as every
     * writer there does (#2136); in a project, as its umask says, since its group may share it.
     */
    private static void makeDirectory(Path dir) throws IOException {
        if (dir.toAbsolutePath().normalize().startsWith(Environment.configDir())) {
            OwnDirectory.create(dir);
        } else {
            Files.createDirectories(dir);
        }
    }

    /**
     * Why writing a definition failed: a {@link HostFile.Failure}'s message alone, since it names
     * the file and the command that fixes it, else {@code what} and the error.
     */
    static String failed(String what, IOException e) {
        return e instanceof HostFile.Failure ? e.getMessage() : what + ": " + e.getMessage();
    }

    /**
     * Writes {@code yaml} as {@code target}, the one way a new definition is stored: created
     * exclusively, so nothing is overwritten, or with {@code replace} swapped in whole through a
     * file the loader never reads, so no reader sees half a definition.
     */
    static void store(Path target, String written, boolean replace) throws IOException {
        store(target, written, replace, SchemaModeline.TEMPLATE);
    }

    /** {@link #store(Path, String, boolean)} for a file of {@code schema}'s kind, which names it on its first line. */
    static void store(Path target, String written, boolean replace, SchemaModeline schema) throws IOException {
        // A definition given by --from gets the schema modeline too, unless it opens with one
        var yaml = schema.applyTo(written);
        makeDirectory(target.getParent());
        // A link planted at the name (a project's directory is a clone's) is never followed: a new
        // file refuses it, a replace puts a file in its place
        var write = HostFile.at(target).durable().notFollowingLinks().readable();
        if (replace) {
            write.replace(yaml);
        } else if (!write.createOnce(yaml)) {
            throw new FileAlreadyExistsException(target.toString());
        }
    }

    /**
     * The check for a person: each finding as the editor reports it, then what the definition
     * reaches beyond its instance, which the person reviews.
     */
    static boolean reportCheck(String name, List<TemplateFinding> findings, List<TemplateReach> reach, Output out) {
        var valid = reportFindings(findings, out,
                warnings -> sayValid(name, warnings.stream().map(TemplateFinding::message).toList(), out));
        if (!reach.isEmpty()) {
            out.warn(literal("It reaches beyond its instance; review before building:"),
                    reach.stream().map(r -> format("%s: %s", line(r.field()), line(r.detail()))).toArray(TerminalText[]::new));
        }
        return valid;
    }

    /**
     * A warning about a template its edit left valid: {@code message} as said right after the edit,
     * and {@code inLog} as said among warnings about other things, where it names what it is about.
     */
    public record ValidWarning(String message, String inLog) {}

    /** Told of a template whose check found no error: its name, and the warnings found, often none. */
    @FunctionalInterface
    public interface OnValid {
        void accept(String name, List<ValidWarning> warnings);
    }

    private static OnValid sayValid(Output out) {
        return (name, warnings) -> sayValid(name, warnings.stream().map(ValidWarning::message).toList(), out);
    }

    /** Prints the warnings on {@code out}, or that the template is valid: by name, so the line makes sense away from its command. */
    private static void sayValid(String name, List<String> warnings, Output out) {
        warnings.forEach(w -> out.warn(line(w)));
        if (warnings.isEmpty()) out.ok(format("%s is valid", line(name)));
    }

    /** Errors, then warnings, on {@code out}; with no error, {@code onValid} is told instead. Whether it has no error. */
    private static boolean reportFindings(List<TemplateFinding> findings, Output out,
                                          java.util.function.Consumer<List<TemplateFinding>> onValid) {
        var errors = findings.stream().filter(TemplateFinding::isError).toList();
        var warnings = findings.stream().filter(f -> !f.isError()).toList();
        if (errors.isEmpty()) {
            onValid.accept(warnings);
            return true;
        }
        errors.forEach(e -> out.error(TerminalText.lines(e.message())));
        warnings.forEach(w -> out.warn(line(w.message())));
        return false;
    }

    /**
     * The check for a script. {@code json}: one object, its fields in order (add to the end, never
     * rename): {@code name}, {@code path}, {@code valid}, {@code written}, {@code findings} (each
     * {@code severity}, {@code field}, {@code message}) and {@code reach} (each {@code kind},
     * {@code field}, {@code detail}). {@code plain}: one line per finding, {@code <severity> <field>
     * <message>}, then one per reach, {@code reach <field> <detail>}, tab-separated.
     */
    static void printCheck(OutputFormat format, String name, Path path, boolean valid, boolean written,
                           List<TemplateFinding> findings, List<TemplateReach> reach) {
        if (format == OutputFormat.PLAIN) {
            var lines = new ArrayList<Map<String, Object>>();
            for (var f : findings) {
                var line = new LinkedHashMap<String, Object>();
                line.put("kind", f.severity().label());
                line.put("field", f.field());
                line.put("text", f.message());
                lines.add(line);
            }
            for (var r : reach) {
                var line = new LinkedHashMap<String, Object>();
                line.put("kind", "reach");
                line.put("field", r.field());
                line.put("text", r.detail());
                lines.add(line);
            }
            format.print(BuildOutput.results(), lines);
            return;
        }
        var record = new LinkedHashMap<String, Object>();
        record.put("name", name);
        record.put("path", path.toString());
        record.put("valid", valid);
        record.put("written", written);
        record.put("findings", findings.stream().map(TemplateFinding::record).toList());
        record.put("reach", reach.stream().map(TemplateReach::record).toList());
        format.printOne(BuildOutput.results(), record);
    }

    // ── shared helpers ──────────────────────────────────────────────────────────

    public static Path createTemplateFile(String name, String parent, Path dir) throws IOException {
        return createTemplateFile(name, parent, dir, false);
    }

    public static Path createTemplateFile(String name, String parent, Path dir, boolean full) throws IOException {
        // The name becomes the filename, so it must be one a template may have before it touches the disk
        var invalid = newTemplateNameProblem(name);
        if (invalid != null) throw new IOException(invalid);
        var targetPath = dir.resolve(ImageDef.filenameForName(name));
        var skeleton = (full ? FULL_SKELETON : SKELETON).replace("tpl-CHANGEME", name);
        if (parent != null && !parent.isEmpty()) {
            skeleton = skeleton.replace(full ? "# parent: tpl-minimal" : "parent: tpl-minimal", "parent: " + parent);
        }
        try {
            store(targetPath, skeleton, false);
        } catch (FileAlreadyExistsException e) {
            throw new IOException("File already exists: " + targetPath);
        }
        return targetPath;
    }

    /**
     * Why {@code name} cannot be a new template's, or null when it can: it must be a valid instance
     * name that isx can build ({@link BuildCommand#templateNameProblem}), and its file must not be the one a built-in's override uses
     * ({@code dev} would be {@code dev.yaml}, which {@code isx templates edit tpl-dev} opens).
     */
    public static String newTemplateNameProblem(String name) {
        var invalid = ImageDef.notAnInstanceName("Template name", name);
        if (invalid != null) return invalid;
        var unbuildable = BuildCommand.templateNameProblem(name);
        if (unbuildable != null) return "Template name '" + name + "' " + unbuildable;
        var filename = ImageDef.filenameForName(name);
        // Case-blind: on a case-insensitive filesystem (macOS by default) Dev.yaml is dev.yaml
        if (ImageDef.BUILTIN_FILES.stream().anyMatch(filename::equalsIgnoreCase)) {
            return "Template name '" + name + "' would be written to " + filename
                    + ", the file a built-in template's override uses: choose another name";
        }
        return null;
    }

    /** The editor isx opens a file in: EDITOR, else VISUAL, else vi, or nano when only nano is installed (#3482). */
    static String resolveEditor() {
        return resolveEditor(System::getenv, dev.incusspawn.util.HostPath::isOnPath);
    }

    static String resolveEditor(java.util.function.UnaryOperator<String> env, java.util.function.Predicate<String> installed) {
        var editor = env.apply("EDITOR");
        if (editor != null && !editor.isBlank()) return editor;
        editor = env.apply("VISUAL");
        if (editor != null && !editor.isBlank()) return editor;
        return !installed.test("vi") && installed.test("nano") ? "nano" : "vi";
    }

    /**
     * How to choose an editor, which an edit of a template or tool says when the editor did not start.
     * It names no editor, since that one may be missing too, and says to start isx again, since the
     * TUI, which runs this edit too, cannot see a variable set after it started.
     */
    static final String EDITOR_ADVICE = "Set EDITOR in your shell to an editor that is installed, then start isx again.";

    /**
     * Why {@code editor} did not start, in words rather than the exception's (#3482): that the
     * program it names is not installed, or else what starting it reported. Shared by {@code isx
     * templates edit}, {@code isx tools edit} and the workshop review.
     */
    static TerminalText editorNotStarted(String editor, IOException e) {
        return editorInstalled(editor)
                ? format("isx tried %s: %s", line(editor), line(String.valueOf(e.getMessage())))
                : format("isx tried %s, which is not installed.", line(editorProgram(editor)));
    }

    /** Whether the program {@code editor} names is installed, so that installing it is no advice. */
    static boolean editorInstalled(String editor) {
        var program = editorProgram(editor);
        return program.contains("/")
                ? Files.isExecutable(Path.of(program))
                : dev.incusspawn.util.HostPath.isOnPath(program);
    }

    /** The program of {@code editor}, which may carry arguments. */
    private static String editorProgram(String editor) {
        var words = WHITESPACE.split(editor.strip());
        return words.length == 0 ? editor : words[0];
    }

    static int launchEditor(Path file) throws IOException, InterruptedException {
        var editor = resolveEditor();
        var parts = new ArrayList<>(List.of(WHITESPACE.split(editor)));
        parts.add(file.toString());
        var outcome = Subprocess.interactive(parts)
                .unbounded("a person's editor runs until they close it").wholeTerminal().run();
        return switch (outcome) {
            case Subprocess.Outcome.Exited exited -> exited.code();
            case Subprocess.Outcome.FailedToStart f -> throw f.cause();
            // Never with no limit and no cancel; an interrupt ends the loop that asked, as the exception that carries it
            case Subprocess.Outcome.TimedOut t -> throw stopped();
            case Subprocess.Outcome.Cancelled c -> throw stopped();
            case Subprocess.Outcome.Interrupted i -> throw stopped();
        };
    }

    /** The editor was stopped: clears the interrupt flag Subprocess set again, since the exception now carries the interrupt. */
    private static InterruptedException stopped() {
        Thread.interrupted();
        return new InterruptedException("the editor was stopped");
    }

    /**
     * The findings quote the file's name, parent, host-resource modes and sources, and tools, and
     * a project-local file is checked even when the user leaves it unchanged, so nothing in them
     * reaches the terminal raw (#1133). A warning is one line; an error keeps the line breaks of
     * the advice isx writes into it, and each line is made safe. Each finding is its own error or
     * warning on {@code out}, and a file with none is an {@code ok}.
     * <p>
     * {@code loadWarnings} are what loading {@code defs} reported. Those about this file that the
     * report states again, such as an ignored key, are left to the report, so a key added in this
     * edit is named once; every other one is passed on to {@link Warnings}, or for a file with an
     * error shown on {@code out} when it is about that file. They are matched as text, on the {@code <file name>: } prefix {@code ImageDef} gives them: both sides take an
     * ignored key's warning from {@code ImageDef.unknownKeyWarnings()}.
     */
    static boolean validateAndReport(Path file, Map<String, ImageDef> defs, List<String> loadWarnings, Output out) {
        return validateAndReport(file, defs, loadWarnings, out, sayValid(out));
    }

    /** The same, with {@code onValid} told of a template with no error, in place of {@code out}. */
    private static boolean validateAndReport(Path file, Map<String, ImageDef> defs, List<String> loadWarnings, Output out,
                                             OnValid onValid) {
        var result = TemplateValidator.validate(file, defs);
        var findings = new ArrayList<>(result.findings());
        var loaded = new ArrayList<>(loadWarnings);
        if (!result.hasErrors()) {
            var config = SpawnConfig.load();
            var tools = new ToolDefLoader(config.getSearchPaths());
            findings.addAll(hostFindings(() -> ImageDef.parseFile(file), defs, config, tools));
            // With an error nothing reads them, and the tools may be what could not be loaded
            if (findings.stream().noneMatch(TemplateFinding::isError)) loaded.addAll(tools.warnings());
        }
        // The host's tools may refuse a file its own check passed, and that is edited again too
        var invalid = findings.stream().anyMatch(TemplateFinding::isError);
        var ownPrefix = OutputFormat.oneLine(file.getFileName().toString()) + ": ";
        for (var warning : loadWarnings) {
            var own = warning.startsWith(ownPrefix) ? warning.substring(ownPrefix.length()) : null;
            // The loader words a refusal its own way, such as a missing name, but the check has an
            // error for each of them (ImageDef.repoProblem)
            var refused = own != null && own.endsWith(LayeredDefinitions.REFUSED) && result.hasErrors();
            if (refused || result.findings().stream().anyMatch(f -> saysTheSame(warning, ownPrefix, f))) continue;
            // Beside the errors, not in the TUI's log, which would keep it once the file is fixed
            if (own != null && invalid) out.warn(TerminalText.lines(warning));
            else Warnings.warn(TerminalText.lines(warning));
        }
        return reportFindings(findings, out, warnings -> onValid.accept(result.name(), warnings.stream()
                .map(w -> new ValidWarning(w.message(), inLog(result.name(), w, ownPrefix, loaded))).toList()));
    }

    /**
     * {@code warning} for a log: in the words of {@code loaded}, the loaders' warnings, when one says
     * the same, since the TUI's next load logs those and a log merges only identical texts; else
     * with the template's name before it, once.
     */
    private static String inLog(String name, TemplateFinding warning, String ownPrefix, List<String> loaded) {
        var message = OutputFormat.oneLine(warning.message());
        return loaded.stream().filter(l -> saysTheSame(l, ownPrefix, warning)).findFirst()
                .orElse(message.startsWith(name + ": ") ? message : name + ": " + message);
    }

    /** Whether {@code loaded}, a loader's warning, is what {@code finding} says of the file {@code ownPrefix} names, or of a tool file. */
    private static boolean saysTheSame(String loaded, String ownPrefix, TemplateFinding finding) {
        var message = finding.message();
        return loaded.equals(message) || loaded.equals(ownPrefix + message) || LayeredDefinitions.refusal(loaded).equals(message);
    }

    /** Edits {@code file} until it is valid or the user stops; whether it ended valid. */
    static boolean editLoop(Path file, String originalName, boolean isBuiltinCopy) {
        return editLoop(file, originalName, isBuiltinCopy, TemplatesCommand::launchEditor, TemplatesCommand::reEditPrompts);
    }

    /**
     * {@link #editLoop} for the TUI, which draws over the terminal once the file is valid:
     * {@code onValid} is told of the template and its warnings, and the terminal gets nothing,
     * since a line there would only be seen above the output of a later action.
     */
    public static boolean editLoop(Path file, String originalName, boolean isBuiltinCopy, OnValid onValid) {
        return editLoop(file, originalName, isBuiltinCopy, TemplatesCommand::launchEditor, TemplatesCommand::reEditPrompts, onValid);
    }

    /** The terminal to ask "Re-edit?" on, under the findings it is about, even when the TUI has bound its log. */
    private static Prompts reEditPrompts() {
        return Prompts.shownOn(BuildOutput.terminal(), Prompts.terminal());
    }

    /** How a pass of {@link #editLoop} edits the file: the user's editor, or a test's. */
    @FunctionalInterface
    interface Editor {
        int edit(Path file) throws IOException, InterruptedException;
    }

    /** {@link #editLoop} with its editor and where it asks to re-edit, which a test supplies. */
    static boolean editLoop(Path file, String originalName, boolean isBuiltinCopy, Editor editor,
                            java.util.function.Supplier<Prompts> reEdit) {
        return editLoop(file, originalName, isBuiltinCopy, editor, reEdit, sayValid(BuildOutput.terminal()));
    }

    private static boolean editLoop(Path file, String originalName, boolean isBuiltinCopy, Editor editor,
                                    java.util.function.Supplier<Prompts> reEdit, OnValid onValid) {
        // What the built-in was copied as: only that is removed when editing stops, never an edit
        var copy = isBuiltinCopy ? readOrNull(file) : null;
        while (true) {
            try {
                int exitCode = editor.edit(file);
                if (exitCode != 0) {
                    BuildOutput.warn(format("Editor exited with code %s", TerminalText.number(exitCode)));
                }
            } catch (IOException e) {
                BuildOutput.error(literal("the editor did not start."), editorNotStarted(resolveEditor(), e),
                        literal(EDITOR_ADVICE));
                if (isBuiltinCopy) {
                    abandonCopy(file, copy, originalName);
                }
                return false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }

            var loadWarnings = new ArrayList<String>();
            var defs = ImageDef.loadAll(loadWarnings::add);
            // On the terminal alone: they are read at the re-edit prompt, and the TUI, which lends
            // the terminal to this loop, would keep every pass's findings, fixed ones included
            boolean valid = validateAndReport(file, defs, loadWarnings, BuildOutput.terminal(), onValid);

            if (valid && originalName != null) {
                checkNameChange(file, originalName, isBuiltinCopy);
            }

            if (valid) return true;

            // Only on a terminal: piped stdin is not an answer. Its end, like Ctrl-D, stops editing.
            var prompts = reEdit.get();
            if (prompts == null || !askYesNo(prompts, "Re-edit?", true, false)) {
                if (isBuiltinCopy) {
                    abandonCopy(file, copy, originalName);
                }
                return false;
            }
        }
    }

    private static void checkNameChange(Path file, String originalName, boolean isBuiltinCopy) {
        try {
            var def = ImageDef.parseFile(file);
            if (def.getName() != null && !def.getName().equals(originalName)) {
                var renamed = format("Template name changed from '%s' to '%s'.", line(originalName), line(def.getName()));
                BuildOutput.warn(renamed, isBuiltinCopy
                        ? new TerminalText[] {format("This file will no longer override the built-in '%s' template.", line(originalName))}
                        : new TerminalText[0]);
            }
        } catch (IOException ignored) {
            // validation already reported the parse error
        }
    }

    /**
     * Removes the override isx copied from a built-in while it is still that copy; once edited,
     * sets it aside where no build reads it, so what the person wrote is kept.
     */
    private static void abandonCopy(Path file, String copy, String name) {
        if (copy != null) {
            try {
                // Seen before the read, so a change after the read refuses the delete
                var seen = HostFile.look(file);
                if (copy.equals(readOrNull(file))) {
                    HostFile.delete(file).because("it is the unchanged copy of the built-in", seen).ifPresent();
                    BuildOutput.step("Aborted. Override file removed.");
                    return;
                }
            } catch (IOException e) {
                // Set aside instead
            }
        }
        var fileName = file.getFileName().toString();
        var template = name != null ? name
                : fileName.endsWith(".yaml") ? fileName.substring(0, fileName.length() - ".yaml".length()) : fileName;
        Path aside;
        try {
            aside = InvalidAside.move(file);
        } catch (IOException e) {
            // Kept in place rather than deleted: it holds the person's edits
            BuildOutput.error(format("Could not move aside %s, which is not valid: %s", line(file), line(e.getMessage())),
                    literal("isx build refuses to run until you fix or delete that file."),
                    format("Fix it with: isx templates edit %s", line(template)));
            return;
        }
        // Deleted in the editor: there is nothing left to set aside, and nothing to report
        if (aside == null) return;
        BuildOutput.warn(format("Moved %s to %s, since it is not valid.", line(file), line(aside)),
                format("isx does not read that name, so the built-in '%s' is used meanwhile.", line(template)),
                format("To go on editing, run: mv %s %s && isx templates edit %s", line(Container.shellQuote(aside.toString())),
                        line(Container.shellQuote(file.toString())), line(template)));
    }

    private static String readOrNull(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            return null;
        }
    }

    /** What a new template starts as: the few fields everyone sets, and where the rest are described. */
    static final String SKELETON = """
            # yaml-language-server: $schema=https://isx.run/schema/template.json
            # Every other field, with a note each: https://isx.run/docs/template-example

            name: tpl-CHANGEME
            description: My custom template
            parent: tpl-minimal
            """;

    /** {@code isx templates new --full}, and the example page of the docs, which a test holds to the same text. */
    static final String FULL_SKELETON = """
            # yaml-language-server: $schema=https://isx.run/schema/template.json
            # Template definition for incus-spawn: every field isx reads, one note each.
            # Only 'name' is required; uncomment what you need.

            # Required: unique name, conventionally prefixed with 'tpl-'
            name: tpl-CHANGEME

            # Human-readable description, shown in the TUI and 'isx templates list'
            # description: My custom template

            # Parent template to inherit from (packages, tools, repos are additive)
            # parent: tpl-minimal

            # Instance type: container (default), vm, or kvm (a container that branches get
            # /dev/kvm passed into; those of a project-local template only with
            # 'isx branch --kvm'). A template without it inherits its parent's.
            # type: container

            # Base image, for a root template only (one without a parent). The default is
            # images:fedora/44; the other fields fetch a pre-baked tarball instead.
            # image: images:fedora/44                  # Incus image, or the alias a download is stored under
            # image_url: https://example.com/{tag}/fedora-{arch}.tar.xz  # container tarball; {arch}, {tag} filled in
            # image_tag: v1                            # release tag that replaces {tag}
            # image_sha256:                            # SHA256 of the image_url download, per architecture
            #   x86_64: 0000000000000000000000000000000000000000000000000000000000000000
            #   aarch64: 0000000000000000000000000000000000000000000000000000000000000000
            # vm_image_url: https://example.com/{tag}/fedora-{arch}-vm.tar.xz  # VM image, used when type is vm
            # vm_image_sha256:                         # SHA256 of the vm_image_url download, per architecture
            #   x86_64: 0000000000000000000000000000000000000000000000000000000000000000
            #   aarch64: 0000000000000000000000000000000000000000000000000000000000000000
            # pinned: true                             # keep image_tag instead of tracking the newest release

            # Extra package repositories to enable before installing packages
            # package_repos:
            #   - type: copr                           # repository kind; copr is the only one
            #     name: owner/project                  # the repository to enable

            # System packages to install via dnf
            # packages:
            #   - htop
            #   - ripgrep

            # System packages to remove via dnf, before packages are installed
            # remove_packages:
            #   - nano

            # systemd units to mask in the image
            # mask_services:
            #   - packagekit.service

            # Tool definitions to set up (run 'isx tools list' for all available tools)
            # tools:
            #   - podman
            #   - idea-backend: {memory: "8g"}         # a tool with parameters

            # Git repositories to clone as agentuser
            # repos:
            #   - url: https://github.com/owner/repo   # clone URL (HTTPS)
            #     path: ~/repo                         # where to clone it; defaults to ~/<repo name>
            #     branch: main                         # branch or tag to check out; defaults to the repo's default
            #     depth: 1                             # keep only this many commits, on this branch only; omit for all
            #     prime: mvn -B install -DskipTests    # command, or a list of them, run in the clone once cloned
            #     remote: upstream                     # the clone's own remote's name; defaults to origin
            #     remotes:                             # other remotes, never fetched by isx
            #       origin: https://github.com/{github.login}/repo   # the instance's GitHub login
            #   - host-source: ~/work/private-repo      # instead of url; local branches/tags, including unpushed work
            #     path: ~/private-repo                  # trusted templates only; no depth or upstream access

            # Agent skills to bake into the image. Without bare names, a plain list of
            # sources works too: skills: [owner/repo@skill-name]
            # skills:
            #   repo: owner/skills-repo                # catalog that bare skill names are resolved in
            #   ref: v1.2.0                            # read bare names at this tag, each as its whole directory
            #   commit: 0123456789abcdef0123456789abcdef01234567 # the commit the tag names: git ls-remote <url> 'refs/tags/<tag>^{}'
            #   path: skills                           # directory holding <name>/SKILL.md; defaults to the repo's root
            #   list:                                  # owner/repo@skill, owner/repo, ./local-path or a bare name
            #     - owner/skills-repo@skill-name

            # Host files and directories to share with instances
            # host-resources:
            #   - source: ~/.m2/repository             # host path, or a URL with mode copy
            #     path: /home/agentuser/.m2/repository # path in the instance; defaults to the same path under /home/agentuser
            #     mode: overlay                        # readonly (default), overlay or copy

            # Environment variables, written to /etc/profile.d/isx-env.sh
            # env:
            #   - name: MAVEN_OPTS                     # variable name
            #     value: "-Xmx2g"                      # its value
            #     strategy: prepend                    # set (default), set-if-unset, prepend or append
            #     separator: " "                       # between the value and the existing one, for prepend and append

            # Credential account per namespace, overriding that namespace's default in config.yaml
            # accounts:
            #   claude: work
            #   github: acme-bot

            # GUI passthrough by default for container branches in a Wayland session (never
            # for a project-local template); 'isx branch --no-gui' opts out
            # gui: true

            # Branches are coordinators that drive isx over MCP, controlling these templates of
            # those mcp.yaml approves (never for a project-local template). The capability is on
            # by default when control-over lists any; 'isx branch --no-mcp-client' opts out
            # coordinator:
            #   isx-control-capability: true
            #   control-over: [tpl-dev]

            # Directory a shell starts in; inherited from the parent, else the first repo
            # workdir: ~/repo

            # Command to run instead of the login shell
            # shell-command: claude

            # Tool action that Enter in the TUI and 'isx run' start: a tool, or tool:action-id,
            # or - for a shell instead of the parent's
            # default-action: claude

            # Always-true fact an agent must know before acting. It costs tokens in
            # every session and the agent follows it in every session, including tasks
            # it wasn't written for, so add one only when leaving it out would cause a
            # wrong action. Descriptions, lists of installed tools (already generated)
            # and procedures don't belong here -- put procedures in a skill.
            # agent_note: |
            #   The build needs a boot JDK of 26/27/28; this box ships 26 and omits 25.

            # Marks the template as on its way out: true, or what to use instead.
            # It still builds, but builds of it and of its children warn.
            # deprecated: use tpl-other instead
            """;

}
