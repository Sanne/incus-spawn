package dev.incusspawn.command;

import dev.incusspawn.RuntimeServices;
import dev.incusspawn.config.AccountResolver;
import dev.incusspawn.config.AccountSelection;
import dev.incusspawn.config.AccountUsage;
import dev.incusspawn.config.AccountWarnings;
import dev.incusspawn.config.CredentialCheck;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.Jjq;
import dev.incusspawn.config.NamespaceName;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.InstanceLifecycle;
import dev.incusspawn.proxy.InstanceRegistry;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.Report;
import dev.incusspawn.util.TerminalText;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Argument;
import org.aesh.command.option.Arguments;
import org.aesh.command.option.Option;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.IntSupplier;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.literal;

/**
 * Inspect and change which credential account an instance uses.
 *
 * <p>Accounts themselves are configured by {@code isx init}'s credential steps, which
 * {@code isx account add} runs one at a time; the rest of this command decides who uses them.
 * Re-pointing a running instance takes effect on its next request -- credentials
 * live in the proxy, never in the container, so nothing inside has to be restarted.
 */
@CommandDefinition(
        name = "account",
        description = "Add, remove or rename credentials, and show or change the accounts an instance uses",
        generateHelp = true,
        groupCommands = {
                AccountCommand.ListSub.class,
                AccountCommand.Add.class,
                AccountCommand.Remove.class,
                AccountCommand.Default.class,
                AccountCommand.Rename.class,
                AccountCommand.Show.class,
                AccountCommand.Set.class,
                AccountCommand.Unset.class,
                AccountCommand.ResetProofs.class
        }
)
public class AccountCommand extends BaseCommand {

    @CommandDefinition(name = "reset-proofs", description = "Revoke and replace an instance's shared credential proofs", generateHelp = true)
    public static class ResetProofs extends BaseCommand {
        @Argument(completer = Completers.Instance.class, description = "Instance name", required = true)
        String instance;

        @Override protected CommandResult doExecute() {
            var incus = RuntimeServices.incus();
            if (!incus.exists(instance)) return noInstance(instance);
            dev.incusspawn.lifecycle.CredentialProofReset.reset(incus, instance);
            BuildOutput.step(format("Previous credential proofs for %s are revoked; the proxy confirmed the reset.", line(instance)));
            BuildOutput.step("Open a new login shell and restart tools and nested services with the new tokens. Existing requests and WebSockets continue.");
            return CommandResult.SUCCESS;
        }
    }

    /** What every subcommand naming a missing instance says, as {@code isx stop} and {@code isx exec} do. */
    static CommandResult noInstance(String instance) {
        BuildOutput.error(format("no instance named '%s' found.", line(instance)),
                "Run 'isx list' to see available instances.");
        return CommandResult.valueOf(1);
    }

    // Bare, the command is its list, so it takes list's --format.
    @Option(name = "format", completer = Completers.Format.class, description = "Output format: table (default), plain or json")
    String format;

    @Option(shortName = 'v', name = "verbose", hasValue = false,
            description = "Name the instances that follow each default, which are otherwise counted")
    boolean verbose;

    @Override
    protected CommandResult doExecute() throws Exception {
        var list = new ListSub();
        list.format = format;
        list.verbose = verbose;
        return list.doExecute();
    }

    // ── list ────────────────────────────────────────────────────────────────────

    @CommandDefinition(name = "list",
            description = "List configured accounts per namespace, and the instances pinned to each",
            generateHelp = true)
    public static class ListSub extends BaseCommand {

        // Output for scripts (#1036): see OutputFormat for what plain and json promise.
        @Option(name = "format", completer = Completers.Format.class, description = "Output format: table (default), plain or json")
        String format;

        @Option(shortName = 'v', name = "verbose", hasValue = false,
                description = "Name the instances that follow each default, which are otherwise counted")
        boolean verbose;

        // Read by the completion scripts of releases before #1842; see completionLines.
        @Option(name = "completion", hasValue = false,
                description = "Print <namespace>=<account> candidates for shell completion")
        boolean completion;

        @Override
        protected CommandResult doExecute() throws Exception {
            if (completion) {
                // Names only, and no Incus: this runs on every TAB.
                var config = SpawnConfig.load();
                completionLines(config, AccountSelection.namespaceSetups(config)).forEach(BuildOutput.results()::println);
                return CommandResult.SUCCESS;
            }
            var outputFormat = OutputFormat.parse(format);
            var config = SpawnConfig.load();
            var setups = AccountSelection.namespaceSetups(config);

            // Which instances pin what. Listing accounts must not need Incus -- on a fresh host,
            // or with the daemon down, the configured accounts are still worth seeing.
            Map<String, InstanceRegistry.AccountState> states;
            boolean pinsKnown = true;
            String pinsUnavailable = "";
            try {
                states = InstanceRegistry.accountStates(RuntimeServices.incus());
            } catch (Exception e) {
                states = Map.of();
                pinsKnown = false;
                pinsUnavailable = failure(e);
            }

            var namespaces = new ArrayList<NamespaceListing>();
            for (var entry : setups.entrySet()) {
                namespaces.add(listNamespace(config, entry.getKey(), entry.getValue(), states));
            }
            if (outputFormat != OutputFormat.TABLE) {
                // Unknown pins print as null, never as "pinned by nobody"; the reason goes to stderr.
                if (!pinsKnown) {
                    BuildOutput.warnAside(format("Could not read which instances use each account: %s", line(pinsUnavailable)));
                }
                outputFormat.print(BuildOutput.results(), listRecords(namespaces, pinsKnown));
                return CommandResult.SUCCESS;
            }
            renderList(namespaces, pinsUnavailable, verbose, Report.widthOnce(), Report.onTerminal())
                    .forEach(BuildOutput.results()::println);
            return CommandResult.SUCCESS;
        }
    }

    /**
     * What completion offers for accounts. {@code namespaces} is every namespace, for
     * {@code isx account unset}: it repairs a pin whatever the namespace's accounts look like now.
     * {@code selections} is what {@code --account} and {@code isx account set} take: {@code ns=}
     * for each namespace with a usable account, then {@code ns=account} for each usable one, of
     * which {@code defaults} are each namespace's default. Only names, never an account's values,
     * so nothing secret can reach a completion script; a name holding a control character is
     * skipped, as it could not be typed and would break a line.
     */
    record CompletionNames(List<String> namespaces, List<String> selections, java.util.Set<String> defaults) {}

    static CompletionNames completionNames(SpawnConfig config, Map<String, ToolSetup> setups) {
        var tree = config.tree();
        var namespaces = new ArrayList<String>();
        var selections = new ArrayList<String>();
        var defaults = new java.util.HashSet<String>();
        for (var entry : setups.entrySet()) {
            var ns = entry.getKey();
            if (!typable(ns)) continue;
            namespaces.add(ns);
            var shape = entry.getValue().accountShape();
            var names = AccountResolver.usableAccountNames(tree, ns, shape).stream()
                    .filter(AccountCommand::typable).toList();
            if (names.isEmpty()) continue;
            var defaultName = AccountResolver.effectiveAccount(tree, ns, shape, null);
            selections.add(ns + "=");
            for (var name : names) {
                selections.add(ns + "=" + name);
                if (name.equals(defaultName)) defaults.add(ns + "=" + name);
            }
        }
        return new CompletionNames(namespaces, selections, defaults);
    }

    /**
     * {@link #completionNames} one per line, as {@code isx account list --completion} prints them
     * for the completion scripts of releases before #1842: the namespaces, then the selections,
     * the default followed by a TAB and {@code default}.
     */
    static List<String> completionLines(SpawnConfig config, Map<String, ToolSetup> setups) {
        var names = completionNames(config, setups);
        var lines = new ArrayList<>(names.namespaces());
        for (var selection : names.selections()) {
            lines.add(names.defaults().contains(selection) ? selection + "\tdefault" : selection);
        }
        return lines;
    }

    static boolean typable(String name) {
        return !name.isEmpty() && name.chars().noneMatch(Character::isISOControl);
    }

    /**
     * One configured account, as {@code isx account list} shows it.
     *
     * @param following for the default account, the instances that follow the default -- the
     *                  ones a change of default would move; otherwise empty
     */
    record AccountLine(String name, String description, boolean isDefault, String problem,
                       List<String> pinnedBy, List<String> following) {}

    /** A namespace's accounts, plus pins naming an account it no longer has. */
    record NamespaceListing(String namespace, List<AccountLine> accounts,
                            Map<String, List<String>> danglingPins) {}

    static NamespaceListing listNamespace(SpawnConfig config, String namespace, ToolSetup setup,
                                          Map<String, InstanceRegistry.AccountState> states) {
        var pins = new LinkedHashMap<String, Map<String, String>>();
        var following = new ArrayList<String>();
        states.forEach((instance, state) -> {
            if (!state.pins().isEmpty()) pins.put(instance, state.pins());
            if (state.followsDefault(namespace)) following.add(instance);
        });
        var tree = config.tree();
        var shape = setup.accountShape();
        var usable = AccountResolver.usableAccountNames(tree, namespace, shape);
        var defaultName = AccountResolver.effectiveAccount(tree, namespace, shape, null);
        var lines = new ArrayList<AccountLine>();
        var names = AccountResolver.accountNames(tree, namespace, shape);
        for (var name : names) {
            var problem = "";
            if (!usable.contains(name)) {
                try {
                    AccountResolver.effectiveAccount(tree, namespace, shape, name);
                } catch (AccountResolver.UnknownAccountException e) {
                    problem = "incomplete";
                }
            }
            var description = setup.describeAccount(config, name);
            var isDefault = name.equals(defaultName);
            lines.add(new AccountLine(name, description == null ? "" : description,
                    isDefault, problem, AccountUsage.pinnedTo(pins, namespace, name),
                    isDefault ? following : List.of()));
        }
        var dangling = new LinkedHashMap<String, List<String>>();
        pins.forEach((instance, selection) -> {
            var account = selection.get(namespace);
            if (account != null && !names.contains(account)
                    && !dev.incusspawn.config.AccountResolver.INHERIT.equals(account)) {
                dangling.computeIfAbsent(account, k -> new ArrayList<>()).add(instance);
            }
        });
        return new NamespaceListing(namespace, lines, dangling);
    }

    /**
     * The fields of {@code isx account list --format=plain|json}, in order: add to the end, never
     * rename. One record per account, and one per account a pin names but the config lacks
     * ({@code problem} {@code not-configured}); {@code pinned_by} and {@code following} are
     * {@code null} when the instances could not be read.
     */
    static List<Map<String, Object>> listRecords(List<NamespaceListing> namespaces, boolean pinsKnown) {
        var records = new ArrayList<Map<String, Object>>();
        for (var ns : namespaces) {
            for (var a : ns.accounts()) {
                records.add(accountRecord(ns.namespace(), a.name(), a.description(), a.isDefault(),
                        a.problem(), pinsKnown ? a.pinnedBy() : null, pinsKnown ? a.following() : null));
            }
            ns.danglingPins().forEach((account, instances) -> records.add(accountRecord(
                    ns.namespace(), account, "", false, "not-configured", instances, List.of())));
        }
        return records;
    }

    private static Map<String, Object> accountRecord(String namespace, String account, String description,
                                                     boolean isDefault, String problem,
                                                     List<String> pinnedBy, List<String> following) {
        var record = new LinkedHashMap<String, Object>();
        record.put("namespace", namespace);
        record.put("account", account);
        record.put("description", description.isEmpty() ? null : description);
        record.put("default", isDefault);
        record.put("problem", problem.isEmpty() ? null : problem);
        record.put("pinned_by", pinnedBy);
        record.put("following", following);
        return record;
    }

    /**
     * The {@code table} format. An account's pins are named, since they are the exceptions; the
     * instances following a default are nearly all of them, so they are counted, and named only
     * with {@code verbose}. {@code width} is the terminal's, asked only when a list needs wrapping.
     */
    static List<String> renderList(List<NamespaceListing> namespaces, String pinsUnavailable, boolean verbose,
                                   IntSupplier width, boolean cut) {
        var table = Report.table("NAMESPACE", "ACCOUNT", "DEFAULT", "PROBLEM", "DETAILS")
                .optional("PROBLEM")
                .detailUnder("DETAILS");
        boolean followed = false;
        for (var ns : namespaces) {
            if (ns.accounts().isEmpty() && ns.danglingPins().isEmpty()) continue;
            boolean first = true;
            for (var a : ns.accounts()) {
                followed |= !a.following().isEmpty();
                table.row(first ? ns.namespace() : "", a.name(),
                        Report.cell(a.isDefault() ? "yes" : "", Report.Tone.STRONG),
                        Report.cell(a.problem(), Report.Tone.CAUTION),
                        a.description());
                first = false;
                if (!a.following().isEmpty()) {
                    if (verbose) table.detail("following it:", a.following());
                    else table.detail(Report.Tone.QUIET,
                            Report.count(a.following().size(), "instance follows it", "instances follow it"));
                }
                if (!a.pinnedBy().isEmpty()) table.detail("pinned to it:", a.pinnedBy());
            }
            for (var entry : ns.danglingPins().entrySet()) {
                table.row(first ? ns.namespace() : "", entry.getKey(), "",
                        Report.cell("not configured", Report.Tone.CAUTION), "");
                first = false;
                table.detail("pinned to it:", entry.getValue());
            }
        }
        var out = new ArrayList<String>();
        if (table.isEmpty()) {
            out.add("No accounts configured. Run 'isx account add' to add one.");
        } else {
            out.addAll(table.lines(width, cut));
            if (followed) {
                out.add("");
                out.add(Report.styled(Report.Tone.QUIET,
                        "Instances not pinned to an account use the default; changing it moves them all."));
                if (!verbose) out.add(Report.styled(Report.Tone.QUIET, "Name them with: isx account list --verbose"));
            }
        }
        if (!pinsUnavailable.isEmpty()) {
            out.add("(Could not read which instances use each account: " + pinsUnavailable + ")");
        }
        return out;
    }

    // ── add ─────────────────────────────────────────────────────────────────────

    @CommandDefinition(name = "add",
            description = "Add or replace one credential, without re-running the rest of 'isx init'",
            generateHelp = true)
    public static class Add extends BaseCommand {

        @Argument(completer = Completers.Credential.class, description = "The credential: its namespace (e.g. github, claude) or its tool (e.g. gh);"
                + " without one, choose from a menu")
        String credential;

        // Read by the completion scripts of releases before #1842; see addCompletionLines.
        @Option(name = "completion", hasValue = false,
                description = "Print the credential names it takes, for shell completion")
        boolean completion;

        @Override
        protected CommandResult doExecute() throws Exception {
            if (completion) {
                // Names only, and no Incus: this runs on every TAB.
                addCompletionLines(new ToolDefLoader().allToolSetups()).forEach(BuildOutput.results()::println);
                return CommandResult.SUCCESS;
            }
            return CommandResult.valueOf(new InitCommand().addCredential(credential));
        }
    }

    /**
     * What {@code isx account add} takes, one per line, sorted: the names the command resolves
     * ({@link CredentialCheck#acceptedNames}), the identifiers among them. Names only, never a
     * value. The loader already refuses a tool whose name is not an identifier (#1778); this
     * check stays as a backstop for a name that reaches the map another way, since a cloned
     * repository's tool named {@code $(...)} would run if a shell expanded the list on TAB.
     */
    static List<String> addCompletionLines(Map<String, ToolSetup> tools) {
        return CredentialCheck.acceptedNames(tools).stream().filter(NamespaceName::isValid).toList();
    }

    // ── remove, default, rename ─────────────────────────────────────────────────
    //
    // The account menu's 'x', 'd' and 'n' as commands (#2608), running the menu's own code, so
    // a person finds them on TAB and the last account of a namespace can be removed too.

    @CommandDefinition(name = "remove",
            description = "Remove a credential account, after naming what still uses it",
            generateHelp = true)
    public static class Remove extends BaseCommand {

        @Argument(completer = Completers.ConfiguredAccount.class, description = "The account, as <namespace>=<account>", required = true)
        String selection;

        @Option(name = "skip-confirmation", hasValue = false,
                description = "Skip the confirmation prompt; instances that follow a removed default switch to the new default")
        boolean skipConfirmation;

        @Override
        protected CommandResult doExecute() throws Exception {
            return CommandResult.valueOf(remove(new CredentialSetup(), SpawnConfig.load(), selection, skipConfirmation, Prompts.terminal()));
        }
    }

    @CommandDefinition(name = "default",
            description = "Make a credential account the default of its namespace",
            generateHelp = true)
    public static class Default extends BaseCommand {

        @Argument(completer = Completers.Account.class, description = "The account, as <namespace>=<account>", required = true)
        String selection;

        @Override
        protected CommandResult doExecute() throws Exception {
            return CommandResult.valueOf(makeDefault(new CredentialSetup(), SpawnConfig.load(), selection, Prompts.terminal()));
        }
    }

    @CommandDefinition(name = "rename",
            description = "Rename a credential account, and re-point the instances pinned to it",
            generateHelp = true)
    public static class Rename extends BaseCommand {

        @Arguments(completer = Completers.AccountToRename.class,
                description = "The account, as <namespace>=<account>, then its new name")
        List<String> args;

        @Override
        protected CommandResult doExecute() throws Exception {
            if (args == null || args.size() != 2) {
                BuildOutput.error("name the account and its new name.",
                        "Usage: isx account rename <namespace>=<account> <new-name>",
                        "Example: isx account rename github=personal home");
                return CommandResult.valueOf(1);
            }
            return CommandResult.valueOf(rename(new CredentialSetup(), SpawnConfig.load(), args.get(0), args.get(1)));
        }
    }

    /** A configured account a command names, as {@code <namespace>=<account>}. */
    record Named(NamespaceName namespace, String account) {}

    /** The account {@code spec} names, or null once the reason it names none is reported. */
    static Named named(SpawnConfig config, String spec) {
        Map<String, String> parsed;
        try {
            parsed = AccountSelection.parse(spec == null ? List.of() : List.of(spec));
        } catch (AccountSelection.InvalidSelectionException e) {
            parsed = Map.of();
        }
        if (parsed.size() != 1) {
            BuildOutput.error("name one account as <namespace>=<account>, for example github=personal.");
            return null;
        }
        var entry = parsed.entrySet().iterator().next();
        var namespace = entry.getKey();
        var account = entry.getValue();
        if (!NamespaceName.isValid(namespace)
                || !dev.incusspawn.config.NamespaceAccounts.names(config, namespace).contains(account)) {
            BuildOutput.error(format("there is no %s account named '%s'.", line(namespace), line(account)),
                    "Run 'isx account list' to see the accounts.");
            return null;
        }
        return new Named(NamespaceName.of(namespace), account);
    }

    /**
     * {@code isx account remove}: names what uses the account and asks, unless {@code yes}
     * ({@code --skip-confirmation}). With no terminal ({@code prompts} null) it refuses without it, since it deletes a
     * credential. Declining is not an error.
     */
    static int remove(CredentialSetup setup, SpawnConfig config, String spec, boolean yes, Prompts prompts) {
        return warningOfMoves(() -> removeAsked(setup, config, spec, yes, prompts));
    }

    private static int removeAsked(CredentialSetup setup, SpawnConfig config, String spec, boolean yes, Prompts prompts) {
        var named = named(config, spec);
        if (named == null) return 1;
        if (prompts == null && !yes) {
            BuildOutput.error("removing an account deletes its credential, and isx cannot ask you to confirm it without a terminal.",
                    "Re-run with --skip-confirmation to remove it without asking.");
            return 1;
        }
        var namespace = named.namespace();
        var account = named.account();
        // One listing of the instances, for what is named here and what the removal moves
        var states = setup.listedAccountStates();
        if (states == null) {
            BuildOutput.step(account.equals(CredentialSetup.currentDefault(config, namespace.value()))
                    ? format("isx cannot list the instances, so it cannot name the ones that use '%s'."
                            + " Any that follow the %s default would switch to the new default.", line(account), namespace)
                    : format("isx cannot list the instances, so it cannot name the ones that use '%s'.", line(account)));
            states = Map.of();
        }
        setup.nameWhatUses(config, namespace, List.of(account), item -> BuildOutput.step(line(item)), states);
        var usable = AccountResolver.usableAccountNames(config, namespace.value());
        if (usable.equals(List.of(account))) {
            BuildOutput.step(format("This is the last %s account that works. Once it is removed, instances"
                    + " do not get a %s credential until you add one with 'isx account add %s'.",
                    namespace, namespace, namespace));
        }
        if (!yes && !askYesNo(prompts, "Remove the " + namespace
                + " account '" + OutputFormat.oneLine(account) + "'?", false)) {
            BuildOutput.step("Aborted.");
            return 0;
        }
        setup.removeAccount(config, namespace, account, states);
        return 0;
    }

    /**
     * {@code isx account default}: asks what the instances following the default do, as the
     * menu's 'd' does. With no terminal it refuses when any instance follows the default, since
     * changing whose account they spend is never done unasked.
     */
    static int makeDefault(CredentialSetup setup, SpawnConfig config, String spec, Prompts prompts) {
        return warningOfMoves(() -> makeDefaultAsked(setup, config, spec, prompts));
    }

    /**
     * Runs {@code change}, then names the templates whose tool cannot use the account the change
     * moved them onto, as {@code isx account add} does (#3211): moving or removing the default
     * moves every template and instance that follows it.
     */
    private static int warningOfMoves(java.util.function.IntSupplier change) {
        var before = SpawnConfig.load();
        var exit = change.getAsInt();
        InitCommand.warnOfChangedAccounts(before, new AccountWarnings());
        return exit;
    }

    private static int makeDefaultAsked(CredentialSetup setup, SpawnConfig config, String spec, Prompts prompts) {
        var named = inheriting(config, spec);
        if (named == null) named = named(config, spec);
        if (named == null || named == REFUSED) return 1;
        var namespace = named.namespace();
        var account = named.account();
        if (!AccountResolver.INHERIT.equals(account) && !AccountResolver.usableAccountNames(config, namespace.value()).contains(account)) {
            BuildOutput.error(format("'%s' is incomplete, so it cannot be the default.", line(account)),
                    format("Complete it with 'isx account add %s'.", namespace));
            return 1;
        }
        // The account that serves now, which with no default: line is the first usable one
        if (account.equals(CredentialSetup.currentDefault(config, namespace.value()))) {
            // It may serve only because the default: line names a missing or incomplete account,
            // which would serve again once completed: write the line, which moves no instance.
            var line = dev.incusspawn.config.AccountResolver.defaultName(config.tree(), namespace.value());
            if (!line.isBlank() && !line.equals(account)) {
                dev.incusspawn.config.NamespaceAccounts.setDefault(config, namespace.value(), account);
                config.save();
                BuildOutput.step(format("Default account is now '%s'.", line(account)));
                return 0;
            }
            BuildOutput.step(format("'%s' is already the default.", line(account)));
            return 0;
        }
        var states = setup.listedAccountStates();
        if (prompts == null && states == null) {
            // Not knowing who follows the default is not knowing that nobody does
            BuildOutput.error(format("isx cannot list the instances to tell whether any follow the %s"
                    + " default, and cannot ask without a terminal.", namespace), "Run it in a terminal, or when Incus is reachable.");
            return 1;
        }
        if (states == null) {
            // A follower would switch unnamed, so say so and let the person decide
            BuildOutput.step(format("isx cannot list the instances, so it cannot tell which follow the %s"
                    + " default. Any that do would switch to '%s'.", namespace, line(account)));
            if (!askYesNo(prompts, "Change the default anyway?", false)) {
                BuildOutput.step("Default left as it was.");
                return 0;
            }
            states = Map.of();
        }
        if (prompts == null && states.values().stream().anyMatch(s -> s.followsDefault(namespace.value()))) {
            BuildOutput.error(format("instances follow the %s default, and isx cannot ask without a terminal whether they switch to '%s'.",
                            namespace, line(account)),
                    "Run it in a terminal, or pin them first with 'isx account set'.");
            return 1;
        }
        setup.changeDefaultAccount(config, namespace, account, () -> {
            // A flat credential stays an account of its own beside the default: line
            dev.incusspawn.config.NamespaceAccounts.materialize(config, namespace.value());
            dev.incusspawn.config.NamespaceAccounts.setDefault(config, namespace.value(), account);
        }, prompts, states);
        return 0;
    }

    /** What {@link #inheriting} gives once it reported why {@code inherit} cannot be set. */
    private static final Named REFUSED = new Named(null, AccountResolver.INHERIT);

    /**
     * The reserved account {@code inherit} {@code spec} names as a default, as {@code default:
     * inherit} in config.yaml sets it (#3146); null when {@code spec} names another account.
     * {@link #REFUSED} once reported outside an isx instance, as {@code --account} refuses it,
     * and for a namespace no tool declares, since nothing would check the name before writing it.
     */
    private static Named inheriting(SpawnConfig config, String spec) {
        Map<String, String> parsed;
        try {
            parsed = AccountSelection.parse(spec == null ? List.of() : List.of(spec));
        } catch (AccountSelection.InvalidSelectionException e) {
            return null;
        }
        if (parsed.size() != 1 || !parsed.containsValue(AccountResolver.INHERIT)) return null;
        var namespace = parsed.keySet().iterator().next();
        if (!AccountSelection.namespaceSetups(config).containsKey(namespace)) {
            BuildOutput.error(format("no tool takes a credential named '%s'.", line(namespace)),
                    "Run 'isx account list' to see the credentials.");
            return REFUSED;
        }
        try {
            AccountSelection.validate(config, parsed);
        } catch (AccountResolver.UnknownAccountException e) {
            BuildOutput.error(format("'inherit' cannot be the %s default here.", line(namespace)), TerminalText.lines(e.getMessage()));
            return REFUSED;
        }
        return new Named(NamespaceName.of(namespace), AccountResolver.INHERIT);
    }

    /** {@code isx account rename}: the menu's 'n' with both names given, so it asks nothing. */
    static int rename(CredentialSetup setup, SpawnConfig config, String spec, String to) {
        var named = named(config, spec);
        if (named == null) return 1;
        var problem = CredentialSetup.accountNameProblem(to,
                new LinkedHashSet<>(dev.incusspawn.config.NamespaceAccounts.names(config, named.namespace().value())),
                named.account());
        if (!problem.isEmpty()) {
            BuildOutput.error(format("cannot rename '%s' to '%s'.", line(named.account()), line(to)), TerminalText.lines(problem));
            return 1;
        }
        setup.renameAccount(config, named.namespace(), named.account(), to);
        return 0;
    }

    // ── show ────────────────────────────────────────────────────────────────────

    @CommandDefinition(name = "show", description = "Show the account an instance uses for each credential, and why",
            generateHelp = true)
    public static class Show extends BaseCommand {

        @Argument(completer = Completers.Instance.class, description = "Instance name", required = true)
        String instance;

        // Output for scripts (#1036): see OutputFormat for what plain and json promise.
        @Option(name = "format", completer = Completers.Format.class, description = "Output format: table (default), plain or json")
        String format;

        @Override
        protected CommandResult doExecute() throws Exception {
            var outputFormat = OutputFormat.parse(format);
            var incus = RuntimeServices.incus();
            var instanceMeta = incus.instanceMetadata(instance);
            if (Jjq.isMissing(instanceMeta)) {
                return noInstance(instance);
            }
            var config = SpawnConfig.load();
            var setups = AccountSelection.namespaceSetups(config);
            // One instance read for existence, pins, identities, template, and stale-identity check.
            var metadata = IncusClient.configByPrefix(instanceMeta, Metadata.PREFIX);
            var pins = subMap(metadata, Metadata.ACCOUNT_PREFIX);
            var template = templateOf(instance, metadata);
            var uses = AccountUsage.of(config, setups, pins,
                    AccountSelection.originsFromMetadata(metadata), templateAccounts(template), instance,
                    subMap(metadata, Metadata.ACCOUNT_IDENTITY_PREFIX));
            var staleIdentities = pendingIdentityRefresh(config, instanceMeta, uses);
            if (outputFormat != OutputFormat.TABLE) {
                outputFormat.print(BuildOutput.results(), showRecords(template, uses, staleIdentities));
                return CommandResult.SUCCESS;
            }
            renderShow(instance, template, uses, staleIdentities)
                    .forEach(BuildOutput.results()::println);
            return CommandResult.SUCCESS;
        }
    }

    /**
     * Identities the instance will re-derive on its next use. Resolving them resolves every pin,
     * so a pin to a missing account throws -- and that instance is exactly the one {@code show}
     * must still describe. Its problem is already on the account line; nothing is pending.
     */
    private static Map<String, String> pendingIdentityRefresh(SpawnConfig config,
                                                              io.hyperfoil.tools.jjq.value.JqValue instanceMeta,
                                                              List<AccountUsage.Use> uses) {
        if (uses.stream().anyMatch(u -> !u.problem().isEmpty())) return Map.of();
        try {
            return AccountSelection.identityReconcile(config, instanceMeta, null).stale();
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    /** Entries of {@code metadata} (keyed without {@link Metadata#PREFIX}) under a longer prefix. */
    private static Map<String, String> subMap(Map<String, String> metadata, String fullPrefix) {
        var prefix = fullPrefix.substring(Metadata.PREFIX.length());
        var result = new LinkedHashMap<String, String>();
        metadata.forEach((key, value) -> {
            if (key.startsWith(prefix) && value != null && !value.isBlank()) {
                result.put(key.substring(prefix.length()), value.strip());
            }
        });
        return result;
    }

    /**
     * The template an instance was branched from: its recorded profile, or itself for a template
     * -- the rule {@code BranchFlow} uses to find the chain whose {@code accounts:} it stamped.
     */
    private static String templateOf(String instance, Map<String, String> metadata) {
        var profile = metadata.getOrDefault(Metadata.PROFILE.substring(Metadata.PREFIX.length()), "");
        return profile.isBlank() ? instance : profile.strip();
    }

    /** The template chain's {@code accounts:} as they read now, or empty if it is not defined. */
    private static Map<String, String> templateAccounts(String template) {
        try {
            var defs = ImageDef.loadAll(msg -> { });
            var def = defs.get(template);
            return def == null ? Map.of() : ImageDef.resolveAccounts(def, defs);
        } catch (Exception e) {
            return Map.of();
        }
    }

    /**
     * The fields of {@code isx account show --format=plain|json}, in order: add to the end, never
     * rename. One record per namespace. {@code chosen_by} is who pinned the account
     * ({@code template}, {@code explicit}, {@code copied}, {@code unknown}), or {@code default}
     * when it follows the global default; {@code chosen_in} names the template or instance it
     * came from. {@code problem} is why requests using it fail, or are refused.
     * {@code identity_pending} is the git identity the instance takes on its next start or shell,
     * when it differs from the one it was stamped with. Read from the stamps alone: an instance
     * from a template an older isx built may also have an identity it lacks filled in on that
     * start, which only its guest can tell, so that is not listed. {@code template_problem} is why the template's own
     * choice cannot be used (it names an account that is not configured), which fails a branch
     * from it.
     */
    static List<Map<String, Object>> showRecords(String template, List<AccountUsage.Use> uses,
                                                 Map<String, String> staleIdentities) {
        var records = new ArrayList<Map<String, Object>>();
        for (var use : uses) {
            var record = new LinkedHashMap<String, Object>();
            record.put("namespace", use.namespace());
            record.put("account", emptyToNull(use.account()));
            record.put("description", emptyToNull(use.description()));
            record.put("chosen_by", use.pinned()
                    ? use.origin().kind().name().toLowerCase(java.util.Locale.ROOT) : "default");
            record.put("chosen_in", use.pinned() ? emptyToNull(use.origin().source()) : null);
            record.put("template", template);
            record.put("template_account", emptyToNull(use.templateAccount()));
            record.put("problem", emptyToNull(use.problem().isEmpty() ? use.refusal() : use.problem()));
            record.put("identity_pending", staleIdentities.get(use.namespace()));
            record.put("template_problem", emptyToNull(use.templateProblem()));
            records.add(record);
        }
        return records;
    }

    private static String emptyToNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    static List<String> renderShow(String instance, String template, List<AccountUsage.Use> uses,
                                   Map<String, String> staleIdentities) {
        return renderShow(instance, template, uses, staleIdentities, Report.widthOnce(), Report.onTerminal());
    }

    static List<String> renderShow(String instance, String template, List<AccountUsage.Use> uses,
                                   Map<String, String> staleIdentities, IntSupplier width, boolean wrap) {
        var out = new ArrayList<String>();
        var isTemplate = template.equals(instance);
        out.add(Report.heading(isTemplate ? instance + " (template):" : instance + " (branched from " + template + "):"));
        if (uses.isEmpty()) {
            out.add("  No credential accounts are configured. Run 'isx account add' to add one.");
            return out;
        }
        // A block per credential: the account and what it is on the first line, then in words
        // where it comes from -- and so what would change it -- then anything that needs action.
        var fields = Report.fields().indent(2);
        for (var use : uses) {
            fields.blank();
            fields.entry(use.namespace(), label(use) + (use.description().isEmpty() ? "" : " -- " + use.description()));
            fields.note(AccountUsage.explainSource(use, template, isTemplate));
            if (!use.problem().isEmpty()) {
                fields.note(Report.Tone.CAUTION, "Problem: " + sentence(use.problem()) + " Requests using it fail until"
                        + " it is configured again, or 'isx account unset " + instance + " "
                        + use.namespace() + "' switches the instance to the global default.");
            } else if (!use.refusal().isEmpty()) {
                fields.note(Report.Tone.CAUTION, "Problem: its " + use.namespace() + " requests are refused. " + sentence(use.refusal()));
            } else if (!use.templateProblem().isEmpty()) {
                // Never suggest following a template to an account that is gone.
                fields.note(Report.Tone.CAUTION, "Problem: " + template + " chooses '" + use.templateAccount()
                        + "', which is not configured -- branching from it fails until its"
                        + " definition names an account that is.");
            } else if (use.differsFromTemplate() && isTemplate) {
                // A template's pins are what its build stamped from its own definition, so the
                // way to follow an edited definition is the build, which also re-bakes.
                fields.note("Its definition now chooses '" + use.templateAccount()
                        + "', but it was built with '" + label(use) + "'. To apply: isx build " + instance);
            } else if (use.differsFromTemplate()) {
                var fromTemplate = use.pinned() && use.origin().kind() == dev.incusspawn.config.AccountOrigin.Kind.TEMPLATE
                        && use.origin().source().equals(template);
                fields.note((fromTemplate || !use.pinned()
                        ? "Template " + template + " has since changed its accounts: to choose '"
                        : "Template " + template + " would choose '")
                        + use.templateAccount() + "'. To use that: isx account set " + instance + " "
                        + use.namespace() + "=" + use.templateAccount());
            }
            var identity = staleIdentities.get(use.namespace());
            if (identity != null) {
                fields.note("The git identity inside is updated to '" + identity
                        + "' when the instance next starts or opens a shell.");
            }
        }
        out.addAll(fields.lines(width, wrap));
        return out;
    }

    /** Resolver messages end with or without a full stop; notes append a sentence after them. */
    private static String sentence(String message) {
        var m = message.strip();
        return m.endsWith(".") ? m : m + ".";
    }

    private static String label(AccountUsage.Use use) {
        return use.account().isEmpty() ? "(none)" : use.account();
    }

    // ── set ─────────────────────────────────────────────────────────────────────

    @CommandDefinition(name = "set",
            description = "Point an instance at different credential accounts",
            generateHelp = true)
    public static class Set extends BaseCommand {

        @Arguments(completer = Completers.InstanceThenAccounts.class,
                description = "Instance name, then one or more <namespace>=<account>")
        List<String> args;

        @Override
        protected CommandResult doExecute() throws Exception {
            if (args == null || args.size() < 2) {
                BuildOutput.error("name an instance and at least one <namespace>=<account>.",
                        "Usage: isx account set <instance> <namespace>=<account> ...",
                        "Example: isx account set my-box claude=work");
                return CommandResult.valueOf(1);
            }
            var incus = RuntimeServices.incus();
            var instance = args.get(0);
            if (!incus.exists(instance)) {
                return noInstance(instance);
            }
            var box = InstanceName.of(instance);

            var config = SpawnConfig.load();
            Map<String, String> requested;
            InstanceLifecycle.AccountChange change;
            try {
                requested = AccountSelection.parse(args.subList(1, args.size()));
                change = change(incus, box, config, requested);
            } catch (AccountSelection.InvalidSelectionException
                     | AccountResolver.UnknownAccountException e) {
                BuildOutput.error(TerminalText.lines(failure(e)));
                return CommandResult.valueOf(1);
            }

            BuildOutput.step(format("%s now uses %s.", box, line(AccountSelection.describe(requested))));
            // Pinning the current default is a choice to stop following it, and looks exactly
            // like following it until the default changes -- so say which one this was.
            requested.forEach((namespace, account) -> {
                if (account.equals(AccountResolver.effectiveAccount(config, namespace, null))) {
                    BuildOutput.step(format("'%s' is also the %s default; the"
                            + " instance now keeps it even if the default changes"
                            + " ('isx account unset %s %s' follows the default instead).",
                            line(account), line(namespace), box, line(namespace)));
                }
            });
            whenItTakesEffect(requested.keySet(), change);
            return CommandResult.SUCCESS;
        }
    }

    // ── unset ───────────────────────────────────────────────────────────────────

    @CommandDefinition(name = "unset",
            description = "Make an instance follow the default account again",
            generateHelp = true)
    public static class Unset extends BaseCommand {

        @Arguments(completer = Completers.InstanceThenAccounts.class,
                description = "Instance name, then one or more namespaces (e.g. claude github)")
        List<String> args;

        @Override
        protected CommandResult doExecute() throws Exception {
            if (args == null || args.size() < 2) {
                BuildOutput.error("name an instance and at least one namespace.",
                        "Usage: isx account unset <instance> <namespace> ...",
                        "Example: isx account unset my-box claude");
                return CommandResult.valueOf(1);
            }
            var incus = RuntimeServices.incus();
            var instance = args.get(0);
            if (!incus.exists(instance)) {
                return noInstance(instance);
            }
            var box = InstanceName.of(instance);
            var namespaces = new LinkedHashSet<String>();
            for (var arg : args.subList(1, args.size())) {
                for (var ns : arg.split(",")) {
                    ns = ns.strip();
                    if (ns.contains("=")) {
                        BuildOutput.error(format("'%s' names an account; 'unset' takes only the"
                                + " namespace, e.g. 'isx account unset %s %s'.",
                                line(ns), box, line(ns.substring(0, ns.indexOf('=')).strip())));
                        return CommandResult.valueOf(1);
                    }
                    if (!ns.isEmpty()) namespaces.add(ns);
                }
            }

            var current = AccountSelection.read(incus, instance);
            var changes = new LinkedHashMap<String, String>();
            for (var ns : namespaces) {
                if (current.containsKey(ns)) {
                    changes.put(ns, null);
                } else {
                    BuildOutput.step(format("%s does not pin a %s account; it already follows the default.",
                            box, line(ns)));
                }
            }
            if (changes.isEmpty()) return CommandResult.SUCCESS;

            var config = SpawnConfig.load();
            InstanceLifecycle.AccountChange change;
            try {
                change = change(incus, box, config, changes);
            } catch (AccountSelection.InvalidSelectionException
                     | AccountResolver.UnknownAccountException e) {
                BuildOutput.error(TerminalText.lines(failure(e)));
                return CommandResult.valueOf(1);
            }

            for (var ns : changes.keySet()) {
                var account = AccountResolver.effectiveAccount(config, ns, null);
                BuildOutput.step(account.isEmpty()
                        ? format("%s now follows the %s default (none is configured).", box, line(ns))
                        : format("%s now follows the %s default (currently '%s').", box, line(ns), line(account)));
            }
            whenItTakesEffect(changes.keySet(), change);
            return CommandResult.SUCCESS;
        }
    }

    private static InstanceLifecycle.AccountChange change(IncusClient incus, InstanceName instance, SpawnConfig config,
                                                          Map<String, String> changes) {
        return InstanceLifecycle.changeAccounts(incus, instance, config,
                AccountSelection.namespaceSetups(config), changes, dev.incusspawn.util.BuildOutput.bound());
    }

    /**
     * The proxy swaps most credentials on the next request, but a program already running in the
     * instance keeps what a re-derived tool rewrote (Antigravity CLI's mode), and Codex takes a
     * ChatGPT session up only at a start. Each is said rather than promising nothing needs
     * restarting.
     *
     * @param changed the namespaces the person changed
     */
    static void whenItTakesEffect(java.util.Set<String> changed, InstanceLifecycle.AccountChange change) {
        var atStart = change.atStart();
        if (atStart.isEmpty() && change.restarts().isEmpty()) {
            BuildOutput.step("Takes effect on the instance's next request;"
                    + " nothing inside it needs restarting.");
        } else if (atStart.isEmpty()) {
            BuildOutput.step("The credentials take effect on the instance's next request.");
        } else if (!atStart.keySet().containsAll(changed)) {
            BuildOutput.step("The other accounts take effect on the instance's next request.");
        }
        change.restarts().forEach(restart -> BuildOutput.warn(TerminalText.lines(restart)));
        for (var note : atStart.values()) {
            if (change.stopped()) BuildOutput.step(TerminalText.lines(note));
            else BuildOutput.warn(TerminalText.lines(note));
        }
    }
}
