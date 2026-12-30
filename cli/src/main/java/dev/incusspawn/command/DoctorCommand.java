package dev.incusspawn.command;

import dev.incusspawn.util.HostFile;
import dev.incusspawn.incus.GuestExec;
import dev.incusspawn.BuildInfo;
import dev.incusspawn.Environment;
import dev.incusspawn.RuntimeServices;
import dev.incusspawn.config.AccountResolver;
import dev.incusspawn.config.AccountSelection;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.Jjq;
import dev.incusspawn.config.LayeredDefinitions;
import dev.incusspawn.config.McpConfig;
import dev.incusspawn.config.McpScope;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.config.UnreadConfigKeys;
import dev.incusspawn.config.YamlErrors;
import dev.incusspawn.incus.BridgeAddress;
import dev.incusspawn.incus.BridgeSubnetCheck;
import dev.incusspawn.incus.BtrfsUsage;
import dev.incusspawn.incus.ExecTimeLimitException;
import dev.incusspawn.incus.FirewalldCheck;
import dev.incusspawn.incus.UfwCheck;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.LeftoverVm;
import dev.incusspawn.incus.IncusDiagnostics;
import dev.incusspawn.incus.InstanceStatus;
import dev.incusspawn.incus.InstanceSubvolumes;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.DnfCacheDevice;
import dev.incusspawn.lifecycle.InstanceNetwork;
import dev.incusspawn.lifecycle.TemplateLock;
import dev.incusspawn.proxy.BridgeDns;
import dev.incusspawn.proxy.CertificateAuthority;
import dev.incusspawn.proxy.CredentialProof;
import dev.incusspawn.proxy.InheritedProof;
import dev.incusspawn.proxy.InstanceRegistry;
import dev.incusspawn.proxy.InstanceSecret;
import dev.incusspawn.proxy.ProofToken;
import dev.incusspawn.proxy.ProxyActivity;
import dev.incusspawn.proxy.ProxyConfig;
import dev.incusspawn.proxy.ProxyHealthCheck;
import dev.incusspawn.proxy.ProxyHolder;
import dev.incusspawn.proxy.ProxyService;
import dev.incusspawn.proxy.ToolProxyResolver;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.MacKeychainTrust;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.Subprocess;
import dev.incusspawn.util.SystemTrust;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.vm.VmAgentClient;
import dev.incusspawn.vm.VmManager;
import dev.incusspawn.vm.VmException;
import dev.incusspawn.vm.VmLoad;
import dev.incusspawn.Platform;
import dev.incusspawn.config.SecretRedactor;
import io.hyperfoil.tools.jjq.value.JqValue;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Option;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;
import static dev.incusspawn.util.TerminalText.literal;
import static dev.incusspawn.util.TerminalText.number;

/**
 * Runs a battery of health checks across the host, VM, and vsock tunnel and reports a
 * grouped pass/warn/fail summary. For problems that have a remediation, it offers to apply
 * the fix interactively (when attached to a terminal) or prints the suggested action otherwise.
 *
 * Fine-grained diagnostics/recovery are intentionally not separate top-level commands — they
 * live here as checks so there is a single, discoverable entry point.
 */
@CommandDefinition(
        name = "doctor",
        description = "Run health checks and offer to fix problems",
        generateHelp = true
)
public class DoctorCommand extends BaseCommand {
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern TRAILING_PERIOD = Pattern.compile("\\.$");

    @Option(name = "bundle", hasValue = false,
            description = "Collect findings and logs into a redacted support archive (tar.gz); implies --deep")
    boolean bundle;

    @Option(name = "explain", hasValue = false,
            description = "Send the findings and the redacted support material to an AI model for a first diagnosis (uses AI tokens from your account); implies --deep")
    boolean explain;

    @Option(name = "account", completer = Completers.AiHelpAccount.class,
            description = "With --explain, the account that answers, as <namespace>=<account>, such as claude=work")
    String account;

    @Option(name = "deep", hasValue = false,
            description = "Run per-instance checks (DNS, TLS, resolv.conf)")
    boolean deep;

    // Output for scripts (#1036): see OutputFormat for what plain and json promise.
    @Option(name = "format", completer = Completers.Format.class, description = "Output format: table (default), plain or json")
    String format;

    /**
     * {@code NOTE} states a fact that is neither healthy nor broken -- something the user may
     * want to know about their setup, but which nothing is waiting on. It is deliberately not a
     * quiet WARN: everything that reads a status ({@link #exitFor}, the "issues can be addressed"
     * list, the closing summary) asks {@link #isProblem()}, so a note never turns a clean run
     * into a reported problem.
     */
    enum Status {
        OK("✓"), NOTE("·"), WARN("⚠"), FAIL("✗");
        final String symbol;
        Status(String symbol) { this.symbol = symbol; }
        boolean isProblem() { return this == WARN || this == FAIL; }
    }

    /** A remediation a check can offer. {@code destructive} marks one that stops instances or deletes data; its description says which. */
    interface Action { void run() throws Exception; }
    /**
     * {@code before} is said ahead of the question, such as what a yes gives up; {@code declined}
     * runs on a no, such as keeping it so the offer is not made again.
     */
    record Remediation(String description, boolean destructive, Action action, List<String> before, Action declined) {
        Remediation(String description, boolean destructive, Action action) {
            this(description, destructive, action, List.of(), null);
        }
    }

    /**
     * {@code laidOut}: the detail is advice isx words over several lines, commands to copy included
     * ({@link #incusNotReachable}, {@link #vmCannotStart}), so the list keeps its lines; any other
     * detail is one line there ({@link #formatFindings}).
     */
    record Finding(Status status, String label, String detail, Remediation remediation, boolean laidOut) {
        Finding(Status status, String label, String detail, Remediation remediation) {
            this(status, label, detail, remediation, false);
        }
        /** Incus did not answer: {@code detail} is {@link IncusClient#checkConnectivity}'s advice, commands included. */
        static Finding incusNotReachable(String detail, Remediation r) {
            return new Finding(Status.FAIL, "Incus not reachable", detail, r, true);
        }
        /** No {@code isx-vm} to start the VM with: {@code advice} is {@link VmManager#findLauncher}'s, its install commands included. */
        static Finding vmCannotStart(String advice) {
            return new Finding(Status.FAIL, "VM not running", "(" + advice + ")", null, true);
        }
        static Finding ok(String label, String detail) { return new Finding(Status.OK, label, detail, null); }
        static Finding note(String label, String detail) { return new Finding(Status.NOTE, label, detail, null); }
        static Finding warn(String label, String detail, Remediation r) { return new Finding(Status.WARN, label, detail, r); }
        static Finding fail(String label, String detail, Remediation r) { return new Finding(Status.FAIL, label, detail, r); }
    }

    @Override
    protected CommandResult doExecute() throws Exception {
        var outputFormat = OutputFormat.parse(format);
        if (outputFormat != OutputFormat.TABLE) {
            if (bundle) throw new IllegalArgumentException("--bundle writes an archive; it cannot be combined with --format");
            if (explain) throw new IllegalArgumentException("--explain prints a diagnosis for people; it cannot be combined with --format");
            if (account != null) throw new IllegalArgumentException("--account names the account that explains the findings with --explain, which cannot be combined with --format");
            // Only the findings: no remediation is offered or applied, and the exit code is the same.
            var findings = withStdoutOnStderr(() -> Platform.isLinux() ? runLinuxChecks() : runMacChecks());
            outputFormat.print(BuildOutput.results(), findingRecords(findings));
            return exitFor(findings);
        }
        if (account != null) {
            if (!explain) throw new IllegalArgumentException("--account names the account that explains the findings; it needs --explain");
            var refused = refusedBeforeChecks(spawnConfig(), account);
            if (refused != null) {
                BuildOutput.error(lines(refused.getMessage()), TerminalText.each(refused.advice()));
                return CommandResult.valueOf(1);
            }
        }
        try (var block = BuildOutput.header("Running isx doctor")) {
            var findings = Platform.isLinux() ? runLinuxChecks() : runMacChecks();

            // The report is the command's answer, at the step indent of the lines around it
            BuildOutput.results().println();
            BuildOutput.results().print(formatFindings(findings, !(bundle || explain)).indent(BuildOutput.STEP_INDENT.length()));

            if (bundle || explain) {
                return reportBundle(findings) ? exitFor(findings) : CommandResult.valueOf(1);
            }

            var actionable = findings.stream()
                    .filter(f -> f.status().isProblem() && f.remediation() != null)
                    .toList();

            // A note with something to run is advice isx can apply, never a problem (#3370)
            var offers = findings.stream()
                    .filter(f -> f.status() == Status.NOTE && f.remediation() != null && f.remediation().action() != null)
                    .toList();
            var prompts = actionable.isEmpty() && offers.isEmpty() ? null : Prompts.terminal();

            if (actionable.isEmpty()) {
                boolean anyProblem = findings.stream().anyMatch(f -> f.status().isProblem());
                if (anyProblem) {
                    // The report went to the results stream, which the step's spacing does not see
                    BuildOutput.results().println();
                    BuildOutput.step("isx cannot offer a fix for the issues above. Their details say what is wrong.");
                }
                offer(offers, prompts);
                if (!anyProblem) block.success("All checks passed");
                return exitFor(findings);
            }

            try (var group = BuildOutput.group(format(actionable.size() == 1
                    ? "What to do about %s issue" : "What to do about %s issues", number(actionable.size())), null)) {
                var fixes = offered(actionable);
                for (int i = 0; i < actionable.size(); i++) {
                    var f = actionable.get(i);
                    BuildOutput.step(heading(f));
                    applyOrSuggest(fixes.get(i), prompts);
                }
            }
            offer(offers, prompts);
            return exitFor(findings);
        }
    }

    /**
     * Why {@code --account} is refused before the checks run, rather than after them, or null.
     * An unreadable config.yaml is never refused here: it is the checks' to report first
     * ({@link #checkConfigFile}), and {@link DoctorExplain} refuses the pin after them.
     */
    static dev.incusspawn.ai.AiHelpChoice.Refused refusedBeforeChecks(SpawnConfig config, String account) {
        if (config.unreadableReason() != null) return null;
        try {
            dev.incusspawn.ai.AiHelpChoice.pinned(config, account);
            return null;
        } catch (dev.incusspawn.ai.AiHelpChoice.Refused e) {
            return e;
        }
    }

    /**
     * A bundle is the artifact we ask a user to attach to an issue, and the in-container DNS
     * and TLS probes are its most conclusive evidence — a bundle without them is one we would
     * have to ask them to generate again. So {@code --bundle} runs them too, and so does
     * {@code --explain}, which sends the same material to the model.
     */
    boolean deepChecks() {
        return deep || bundle || explain;
    }

    /** The Incus every check reads; a test answers it from a {@code FakeIncusDaemon}. */
    IncusClient incus() {
        return RuntimeServices.incus();
    }

    private CommandResult exitFor(List<Finding> findings) {
        boolean anyFail = findings.stream().anyMatch(f -> f.status() == Status.FAIL);
        return anyFail ? CommandResult.valueOf(1) : CommandResult.SUCCESS;
    }

    /** Either the loaded definitions or the message from a failed load -- never both null. */
    private record ImageDefsLoad(LayeredDefinitions<ImageDef> loaded, String errorMessage) {}

    private ImageDefsLoad imageDefsLoad;

    /**
     * Loads and caches the full image definition tree for this run. Layer 1 (credentials, via
     * {@code toolInUse}) and Layer 6 ({@code checkTemplates}) both need it; a command instance
     * lives for exactly one invocation, so caching here means the template tree is parsed from
     * disk once per {@code isx doctor} run rather than twice.
     */
    private ImageDefsLoad loadImageDefs() {
        if (imageDefsLoad == null) {
            try {
                imageDefsLoad = new ImageDefsLoad(ImageDef.loadAllWithConflicts(), null);
            } catch (Exception e) {
                imageDefsLoad = new ImageDefsLoad(null, e.getMessage());
            }
        }
        return imageDefsLoad;
    }

    /**
     * The remediation to offer for each of {@code actionable}, in order: its own, except that
     * the VM restart is offered once, by the first finding that has it, and a later one is told
     * accepting that one also fixes it (never that it is fixed: the person may decline, or the
     * restart fail). Accepting a second offer would restart the VM, and stop every running
     * instance, twice, whichever pair of findings both offered it.
     */
    static List<Remediation> offered(List<Finding> actionable) {
        var offers = new ArrayList<Remediation>();
        boolean vmRestart = false;
        for (var f : actionable) {
            var r = f.remediation();
            if (r.action() == RESTART_VM) {
                if (vmRestart) r = new Remediation("Accepting the VM restart above also fixes it", false, null);
                vmRestart = true;
            }
            offers.add(r);
        }
        return offers;
    }

    /** The finding an offer is for: its mark and its label, which can name an instance, a template or a path. */
    private static TerminalText heading(Finding f) {
        return format("%s %s", line(f.status().symbol), lines(f.label()));
    }

    /** Offers what the notes among the findings can apply, after the problems' fixes. */
    static void offer(List<Finding> offers, Prompts prompts) {
        if (offers.isEmpty()) return;
        try (var group = BuildOutput.group("What isx can change", null)) {
            for (var f : offers) {
                BuildOutput.step(heading(f));
                applyOrSuggest(f.remediation(), prompts);
            }
        }
    }

    /** Prompt to apply a remediation (TTY), or print the suggestion when non-interactive. */
    static void applyOrSuggest(Remediation r, Prompts prompts) {
        if (r.action() == null) {
            BuildOutput.stepNote(lines(r.description()));
            return;
        }
        if (prompts == null) {
            BuildOutput.stepNote(format("%s: isx offers to do this when you run 'isx doctor' in a terminal", lines(r.description())));
            return;
        }
        for (var sentence : r.before()) {
            for (var line : Lines.wrap(sentence)) prompts.say(line);
        }
        if (!askYesNo(prompts, r.description() + ". Do it now?", false)) {
            BuildOutput.stepNote("Not done");
            if (r.declined() != null) {
                try {
                    r.declined().run();
                } catch (Exception e) {
                    BuildOutput.warn(format("Could not keep your answer: %s", lines(failure(e))));
                }
            }
            return;
        }
        try {
            r.action().run();
            BuildOutput.stepNote("Done");
        } catch (Exception e) {
            BuildOutput.warn(format("Could not do it: %s", lines(failure(e))));
        }
    }

    // ---- macOS checks (the VM + vsock tunnel + shared layers) ----

    private List<Finding> runMacChecks() {
        var findings = new ArrayList<Finding>();

        // Layer 1: Host configuration
        findings.addAll(checkHostConfig());
        findings.add(keychainTrustFinding(SystemTrust.keychain(), SystemTrust.findBundle()));
        // Said here so nobody has to find it out from a failed build or branch (#1254)
        findings.add(Finding.note("VM instances and KVM", "(isx on macOS runs containers only, so it cannot make a VM instance)"));

        // Layer 2: Incus daemon (via VM)
        boolean vmRunning = VmManager.isRunning();
        findings.add(checkVmRunning(vmRunning));
        if (!vmRunning) {
            findings.add(checkRootDiskIntegrity());
        }
        boolean incusUp = false;
        if (vmRunning) {
            long t0 = System.nanoTime();
            boolean reachable = IncusClient.isReachable();
            double seconds = (System.nanoTime() - t0) / 1_000_000_000.0;
            // The forwarder is checked before the Incus finding is made: when it locates a leak
            // the no-reboot restart clears, that finding must not offer the VM restart first (#1277).
            var forwarderFinding = checkForwarderLeak();
            var incusFinding = incusReachableFinding(reachable, seconds,
                    () -> incus().checkConnectivity(), forwarderFinding, VmManager::incusNeedsMoreThanTime, VmLoad::read);
            findings.add(incusFinding);
            boolean overloaded = isOverload(incusFinding);
            incusUp = incusFinding.status() == Status.OK;
            findings.add(forwarderFinding);
            // One restart applies every reason: a second offer would restart the VM, and stop every instance, twice.
            var appliance = checkApplianceVersion(offersVmRestart(findings));
            findings.add(overloaded ? restartLater(appliance) : appliance);
            var launcher = launcherFinding(VmManager.launcherCheck(), offersVmRestart(findings));
            findings.add(overloaded ? restartLater(launcher) : launcher);
            findings.add(checkVmDiskHeadroom());
        }

        if (!incusUp) return findings;
        runSharedChecks(findings);
        return findings;
    }

    // ---- Linux checks (native Incus + shared layers) ----

    private List<Finding> runLinuxChecks() {
        var findings = new ArrayList<Finding>();

        // Layer 1: Host configuration
        findings.addAll(checkHostConfig());
        // Layer 1b: when isx runs inside an instance, the credentials it was given
        findings.addAll(checkInstanceCredentials());
        findings.addAll(checkInstanceGitIdentity());
        var virtiofsd = virtiofsdFinding(InitCommand::commandExists, path -> Files.exists(Path.of(path)));
        if (virtiofsd != null) findings.add(virtiofsd);
        var writeTuning = checkWriteTuning();
        if (writeTuning != null) findings.add(writeTuning);

        // Layer 2: Incus daemon
        boolean incusUp;
        if (IncusClient.isReachable()) {
            findings.add(Finding.ok("Incus reachable", ""));
            incusUp = true;
        } else {
            var detail = incus().checkConnectivity();
            findings.add(Finding.incusNotReachable(detail == null ? "" : "(" + detail + ")", null));
            incusUp = false;
        }

        if (!incusUp) return findings;
        runSharedChecks(findings);
        return findings;
    }

    /** Layers 2 (storage) through 7 — shared between Linux and macOS once Incus is reachable. */
    void runSharedChecks(List<Finding> findings) {
        findings.addAll(checkStoragePool());
        findings.addAll(leftoverVms(name -> {
                    try {
                        return BuildCommand.statusOrThrow(incus(), name);
                    } catch (RuntimeException cannotTell) {
                        return "unknown";  // never taken for an instance Incus does not run
                    }
                }, LeftoverVm.Host::read,
                TemplateLock::buildInProgress, LeftoverVm.SECOND_LOOK_MS));
        findings.add(checkInotifyBudget());
        var missingBridge = checkBridgeExists();
        // On macOS the proxy runs on the Mac and answers at 127.0.0.1, bridge or not
        if (missingBridge == null || Platform.isMacOS()) {
            findings.addAll(checkProxy());
        }
        if (missingBridge == null) {
            findings.addAll(checkDnsAndBridge());
            findings.add(checkInstanceSubnets());
        } else {
            findings.add(missingBridge);
        }
        findings.add(checkInstanceAccounts());
        findings.addAll(checkRexTailscale());
        var sshEntries = sshEntryFinding(dev.incusspawn.ssh.SshKeyManager.hostsWithMissingIsx(),
                dev.incusspawn.ssh.SshKeyManager.isxPath());
        if (sshEntries != null) findings.add(sshEntries);
        findings.addAll(checkTemplates());
        findings.addAll(checkBaseImages());
        if (deepChecks()) {
            findings.addAll(checkInstances());
        }
    }

    /**
     * Whether Incus can give a VM its disks, on a host that can run VMs (#3480): without virtiofsd
     * every VM build fails at its first download or host directory. Null on a host without KVM.
     */
    static Finding virtiofsdFinding(Predicate<String> hasCommand, Predicate<String> exists) {
        if (!exists.test(HostSetup.KVM_DEVICE)) return null;
        if (!HostSetup.lacksVirtiofsd(hasCommand, exists)) return Finding.ok("virtiofsd for VMs", "");
        var install = HostSetup.installCommand(hasCommand, "virtiofsd");
        var how = install == null ? "Install the virtiofsd package" : "Install it with '" + String.join(" ", install) + "'";
        return Finding.warn("virtiofsd missing", "(this host can run VMs, but every VM build fails without it)",
                new Remediation(how + ", then run 'sudo systemctl restart incus'", false, null));
    }

    /**
     * The host's write tuning (#3370), or null when there is nothing to say: inside a container the
     * values are the outermost host's, which nothing isx runs here can write.
     */
    private Finding checkWriteTuning() {
        if (HostSetup.inContainer(Path.of(HostSetup.UID_MAP),
                HostSetup.CONTAINER_MARKERS.stream().map(Path::of).toArray(Path[]::new))) return null;
        return HostWriteTuningCheck.finding(HostWriteTuningCheck.read(), writeTuningOffered(),
                HostWriteTuningCheck::apply, DoctorCommand::declineWriteTuning);
    }

    /** False once a person declined; an unreadable config.yaml offers, and its own finding says why. */
    private boolean writeTuningOffered() {
        return spawnConfig().hostWriteTuning(w -> {}).offer();
    }

    /** Keeps a person's no in config.yaml, so the offer is not made again. */
    static void declineWriteTuning() {
        var config = SpawnConfig.load();
        config.useHostWriteTuning(dev.incusspawn.config.HostWriteTuning.DECLINED);
        config.save();
        BuildOutput.stepNote(HostWriteTuningCheck.DECLINED);
    }

    /**
     * The bridge DNS and instance network checks read incusbr0, and so does the proxy's on Linux:
     * without it they would only repeat its absence, or end the run (#1665). Null when it exists
     * or Incus cannot say, in which case those checks report for themselves.
     */
    private Finding checkBridgeExists() {
        try {
            if (incus().networkExists(BridgeAddress.BRIDGE)) return null;
        } catch (Exception e) {
            return null;
        }
        return Finding.fail("Bridge " + BridgeAddress.BRIDGE + " missing",
                Platform.isMacOS() ? "(isx skipped the bridge DNS and instance network checks, which need it)"
                        : "(isx skipped the proxy, bridge DNS and instance network checks, which need it)",
                new Remediation("Run 'isx init' to create it", false, null));
    }

    // ---- Layer 1: Host configuration ----

    List<Finding> checkHostConfig() {
        var findings = new ArrayList<Finding>();
        findings.add(checkConfigFile());
        findings.add(checkCaCertificate());
        findings.addAll(checkCredentials());
        // A local file, so it shows while Incus is down too
        var sshKey = sshKeyFinding(dev.incusspawn.ssh.SshKeyManager.unreadableKey());
        if (sshKey != null) findings.add(sshKey);
        try {
            // With no config.yaml, checkConfigFile already says to run 'isx init', which asks each of them
            if (Files.exists(SpawnConfig.file())) {
                var config = SpawnConfig.loadStrict();
                findings.addAll(Platform.isLinux() ? notSetUpOnLinux(config) : notSetUp(config));
                findings.addAll(searchPathFindings(config));
            }
        } catch (IOException e) {
            // An unreadable config.yaml reads as empty: checkConfigFile already says it is invalid
        }
        findings.addAll(hostAgentFindings(HostAgentProbe.probe()));
        findings.addAll(mcpEntryFindings(McpEntryProbe.gone()));
        // Needs neither Incus nor the proxy, so a broken mirror shows while they are down too
        findings.addAll(checkMavenMirrors());
        return findings;
    }

    /**
     * A note for each step a person runs when they want it ({@code isx init <step>}, #2407) and
     * has not: a capability not set up, which is never a problem.
     * An unreadable {@code mcp.yaml} is not noted here: approvals it may hold are not missing,
     * and {@link #mcpClientFindings} reports it where a coordinator depends on it.
     */
    static List<Finding> notSetUp(SpawnConfig config) {
        var findings = new ArrayList<Finding>();
        if (config.getSearchPaths().isEmpty()) {
            findings.add(Finding.note("Template search paths", "(not set up: 'isx init search-paths' adds a directory of your templates)"));
        }
        if (config.getHostPaths().isEmpty()) {
            findings.add(Finding.note("Code directories", "(not set up: 'isx init code-directories' adds the directories of your code)"));
        }
        try {
            if (McpConfig.load().templates().isEmpty()) {
                findings.add(Finding.note("Agent access over MCP", "(you have not approved any template: 'isx init mcp' asks which ones an agent may branch)"));
            }
        } catch (McpConfig.Invalid e) {
            // Said by the MCP checks
        }
        return findings;
    }

    /**
     * {@link #notSetUp(SpawnConfig, HostSetup.UserNamespaces)} for this host. A method of its own, so the
     * macOS binary drops {@code HostSetup} (design/native-image.md "Build-time initialization must not capture host paths").
     */
    private static List<Finding> notSetUpOnLinux(SpawnConfig config) {
        return notSetUp(config, HostSetup.userNamespaces(Path.of(HostSetup.USERNS_RESTRICTION),
                Path.of(HostSetup.USERNS_CONF), Path.of(HostSetup.UID_MAP),
                HostSetup.CONTAINER_MARKERS.stream().map(Path::of).toArray(Path[]::new)));
    }

    static List<Finding> notSetUp(SpawnConfig config, HostSetup.UserNamespaces userNamespaces) {
        var findings = notSetUp(config);
        switch (userNamespaces) {
            case ASKS -> findings.add(Finding.note("Podman and Docker in instances", "(not set up: 'isx init podman' asks whether to lift"
                    + " AppArmor's user namespace restriction, which they need)"));
            // An isx in a container cannot lift it, so no step of its own is owed
            case OUTER_HOST -> findings.add(Finding.note("Podman and Docker in instances", "(AppArmor restricts the user namespaces"
                    + " they need; this isx runs in a container, and " + HostSetup.OUTER_HOST_LIFTS + ")"));
            case FREE -> { }
        }
        return findings;
    }

    /** A warning for each search path isx does not read any definitions from (#2848). */
    static List<Finding> searchPathFindings(SpawnConfig config) {
        return dev.incusspawn.config.SearchPaths.problems(config.getSearchPaths()).stream()
                .map(problem -> Finding.warn("Template search path", "(" + problem + ")", null))
                .toList();
    }

    /**
     * The coding agents already set up on the host (#2408), one note each: what init will be able
     * to reuse. A note, so an agent that is not signed in never turns a clean run into a problem.
     */
    static List<Finding> hostAgentFindings(List<HostAgentProbe.HostAgent> agents) {
        if (agents.isEmpty()) return List.of(Finding.note("Coding agents on this host", "(isx did not find any)"));
        return agents.stream().map(a -> Finding.note(a.title() + " on this host", "(" + a.summary() + ")")).toList();
    }

    /**
     * What macOS's Keychain adds to isx's own TLS trust (#1467), so a user can tell why an inspection CA is or is not used.
     * {@code bundle} is the system CA bundle, or null: whether anything is left to trust is the proxy's own decision.
     */
    static Finding keychainTrustFinding(MacKeychainTrust.Trust trust, Path bundle) {
        // As the proxy decides: with no say from the Keychain it loads the bundle by path, whatever it holds
        if (!trust.isEmpty()) {
            try {
                SystemTrust.upstreamAnchors(bundle, trust);
            } catch (GeneralSecurityException e) {
                // Nothing left: the proxy refuses to start and every download fails, and a user-level process can cause it (#1552)
                return Finding.warn("Keychain CAs trusted for TLS", "(isx does not trust any CA, so the proxy will not start: " + e.getMessage()
                        + (trust.problem() == null ? "" : "; " + trust.problem()) + ")", null);
            }
        }
        if (trust.problem() != null) {
            // A deny of the default roots left nothing to trust, which the check above reported
            var trusts = "isx trusts /etc/ssl/cert.pem and the CA list it was built with, but not any Keychain CA"
                    + (trust.denied().isEmpty() ? "" : ", less the " + trust.denied().size() + " the Keychain denies");
            return Finding.warn("Keychain trust settings unreadable", "(" + trust.problem() + "; " + trusts + ")", null);
        }
        // A deny of the default roots leaves isx trusting the Keychain's CAs alone: say so, and where to look
        var denies = (trust.defaultRootsDenied() ? "the default roots" + (trust.denied().isEmpty() ? "" : " and ") : "")
                + (trust.denied().isEmpty() ? "" : trust.denied().size());
        var denied = denies.isEmpty() ? "" : "; " + denies + " denied (security dump-trust-settings, with -d for an administrator's)";
        if (trust.trusted().isEmpty()) {
            return Finding.note("Keychain CAs trusted for TLS", "(isx does not trust any Keychain CA" + denied + "; it does not use a CA trusted only in a login keychain."
                    + " To trust one system-wide: sudo security add-trusted-cert -d -r trustRoot -k /Library/Keychains/System.keychain <ca.pem>)");
        }
        var cas = trust.trusted().stream()
                .map(c -> c.getSubjectX500Principal().getName() + " sha256:" + CertificateAuthority.fingerprintOf(c))
                .collect(Collectors.joining("; "));
        return Finding.ok("Keychain CAs trusted for TLS", "(" + cas + denied + ")");
    }

    // ---- Layer 1b: Inside an instance ----

    /** Where {@link #instanceCredentialFindings} sends a user who wants a nested machine to share them. */
    static final String CREDENTIALS_DOCS = "https://isx.run/docs.html#credentials-reach-the-login-environment";

    private List<Finding> checkInstanceCredentials() {
        return instanceCredentialFindings(System.getenv(), Path.of(dev.incusspawn.proxy.CredentialProof.GUEST_PATH),
                Path.of(InstanceSecret.PROOFS_PATH), ProofToken::declared, DoctorCommand::guardHolds);
    }

    /**
     * Inside an instance -- its secret file exists, or the login profile named one -- whether the
     * proof tokens this shell exports are the ones the secret derives ({@link ProofToken}, #1109):
     * a box rebooted behind isx's back has no secret, and a shell opened before a proof reset or
     * upgrade keeps the proofs, or the build's placeholders, it was opened with.
     * Only what this start delivered a proof for is compared, against the token it delivered ({@link
     * ProofToken#delivered}): a variable the host's tools leave alone, or whose guard fails in this
     * image, keeps its static placeholder by design, and a value somebody else set is theirs.
     * Nothing outside the instance: on the host, {@code declared} is never read.
     */
    static List<Finding> instanceCredentialFindings(Map<String, String> env, Path guestSecret, Path proofsFile,
                                                    Supplier<List<ProofToken.Placeholder>> declared,
                                                    Predicate<String> guardHolds) {
        var named = env.get(dev.incusspawn.proxy.CredentialProof.FILE_ENV_VAR);
        boolean profileNamedOne = named != null && !named.isBlank();
        var secretFile = profileNamedOne ? Path.of(named) : guestSecret;
        if (!profileNamedOne && !Files.exists(secretFile) && !env.containsKey(InstanceSecret.FILE_ENV_VAR)) return List.of();

        var findings = new ArrayList<Finding>();
        findings.add(Finding.note("Credentials", "(reach only processes started from this login environment;"
                + " a nested container or sandbox gets them only if you pass them in: " + CREDENTIALS_DOCS + ")"));
        var redeliverText = "run 'isx shell' for this instance on the host, which restores its credential proofs";
        var redeliver = new Remediation(redeliverText, false, null);
        String secret;
        try {
            secret = Files.readString(secretFile).strip();
        } catch (java.nio.file.NoSuchFileException e) {
            secret = ""; // as the guest's own check does (InstanceSecret.GUEST_CHECK): absent and empty are both missing
        } catch (IOException e) {
            findings.add(Finding.warn("Credential secret unreadable", "(" + secretFile + ": " + e.getMessage()
                    + "; it is readable by the instance user's group only)", null));
            return findings;
        }
        if (secret.isEmpty()) {
            findings.add(Finding.warn("Credential secret missing", "(" + secretFile
                    + " is missing or empty, as after a reboot that isx did not make, so this shell cannot get its credential proofs back)",
                    redeliver));
            return findings;
        }
        if (!InstanceSecret.isWellFormed(secret)) {
            findings.add(Finding.warn("Credential secret invalid", "(" + secretFile + " does not hold a secret isx made)", redeliver));
            return findings;
        }
        String proofs;
        try {
            proofs = Files.readString(proofsFile);
        } catch (java.nio.file.NoSuchFileException e) {
            findings.add(Finding.warn("Proof tokens missing", "(" + proofsFile
                    + ": this instance's secret came without them, from an older isx or from a write that failed)", redeliver));
            return findings;
        } catch (IOException e) {
            findings.add(Finding.warn("Proof tokens unreadable", "(" + proofsFile + ": " + e.getMessage()
                    + "; they are readable by the instance user's group only)", null));
            return findings;
        }

        var delivered = ProofToken.delivered(proofs);
        var fix = new Remediation("Start a new login shell; if it still shows this, " + redeliverText, false, null);
        List<ProofToken.Placeholder> placeholders;
        try {
            placeholders = delivered.isEmpty() ? List.of() : declared.get();
        } catch (RuntimeException e) {
            findings.add(Finding.warn("Proof tokens not checked", "(could not read the tools' placeholder declarations: "
                    + e.getMessage() + ")", null));
            return findings;
        }
        var declaredByEnv = new java.util.HashMap<String, ProofToken.Placeholder>();
        for (var placeholder : placeholders) declaredByEnv.put(placeholder.env(), placeholder);
        int matching = 0;
        boolean mismatch = false;
        var skewed = new LinkedHashSet<String>();
        for (var entry : delivered.entrySet()) {
            var name = entry.getKey();
            var token = entry.getValue();
            var value = env.get(name);
            if (value == null) continue;
            var placeholder = declaredByEnv.get(name);
            // What this start gave the variable is what the file says; this isx's own reading of the
            // declaration is only a cross-check, and where they differ no fix here would change it
            if (placeholder == null || !token.equals(placeholder.tokenFor(secret))) skewed.add(name);
            if (value.equals(token)) {
                matching++;
                continue;
            }
            var marker = token.indexOf(ProofToken.MARKER);
            var prefix = marker < 0 ? token : token.substring(0, marker);
            boolean earlier = value.startsWith(prefix + ProofToken.MARKER);
            boolean build = value.startsWith(prefix + ProofToken.STATIC_MARKER);
            if (build && placeholder != null && !placeholder.guard().isEmpty() && !guardHolds.test(placeholder.guard())) {
                mismatch = true;
                findings.add(Finding.warn(name + " requires a rebuilt image",
                        "(the proxy does not add credentials for its placeholder, and this image cannot replace it at login)",
                        new Remediation("Rebuild this instance's template and branch it again: a new login does not fix this image",
                                false, null)));
                continue;
            }
            if (earlier || build) {
                mismatch = true;
                findings.add(Finding.warn(name + " does not match this start's secret",
                        earlier ? "(it holds an earlier start's proof token)" : "(it still holds the build's placeholder)", fix));
            }
        }
        if (!skewed.isEmpty()) {
            findings.add(Finding.note("Proof tokens not cross-checked", "(" + String.join(", ", skewed)
                    + ": this isx does not derive what the host that started the instance delivered, so its tool"
                    + " declarations differ from the host's; compared with what was delivered)"));
        }
        if (!mismatch) {
            findings.add(Finding.ok("Proof tokens", matching == 0 ? "(this shell does not export any of this start's proof tokens)"
                    : "(" + matching + " match this start's secret)"));
        }
        return findings;
    }

    /**
     * Whether a placeholder's guard holds in this login, as the profile would test it. Code-only
     * shell ({@link ProofToken.Placeholder#onlyWhen}), never read from a file. When it cannot
     * tell, it says the guard holds: a mismatch reported with its fix beats one hidden.
     */
    private static boolean guardHolds(String guard) {
        return !(Subprocess.command(List.of("sh", "-c", guard)).timeout(HOST_PROBE_LIMIT).noInput().discard().run()
                instanceof Subprocess.Outcome.Exited exited) || exited.code() == 0;
    }

    private Finding checkConfigFile() {
        var configFile = SpawnConfig.configDir().resolve("config.yaml");
        if (!Files.exists(configFile)) {
            return Finding.warn("config.yaml missing", "",
                    new Remediation("Run 'isx init', which creates it", false, null));
        }
        try {
            var perms = PosixFilePermissions.toString(Files.getPosixFilePermissions(configFile));
            var permFinding = evaluateConfigPermissions(perms);
            if (permFinding.status() != Status.OK) {
                return new Finding(permFinding.status(), permFinding.label(), permFinding.detail(),
                        new Remediation("Make it readable by you alone (chmod 600)", false, () -> {
                            Files.setPosixFilePermissions(configFile,
                                    PosixFilePermissions.fromString("rw-------"));
                        }));
            }
        } catch (UnsupportedOperationException ignored) {
            // non-POSIX filesystem
        } catch (IOException e) {
            return Finding.warn("config.yaml", "(could not check permissions: " + e.getMessage() + ")", null);
        }
        try {
            Jjq.spawnConfig(Files.readString(configFile, StandardCharsets.UTF_8));
            return Finding.ok("config.yaml", "exists and parses");
        } catch (Exception e) {
            return Finding.fail("config.yaml invalid",
                    "(" + YamlErrors.friendly("config.yaml", e) + ")", null);
        }
    }

    static Finding evaluateConfigPermissions(String perms) {
        if (perms.length() >= 9) {
            for (int i = 3; i < 9; i++) {
                if (perms.charAt(i) != '-') {
                    return Finding.warn("config.yaml permissions too open", "(" + perms + ")", null);
                }
            }
        }
        return Finding.ok("config.yaml permissions", "(" + perms + ")");
    }

    private Finding checkCaCertificate() {
        if (!CertificateAuthority.exists()) {
            return Finding.warn("CA certificate missing", "",
                    new Remediation("Run 'isx init', which creates it", false, null));
        }
        try {
            var ca = CertificateAuthority.loadOrCreate();
            var cert = ca.caCert();
            cert.checkValidity();
            var daysLeft = ChronoUnit.DAYS.between(Instant.now(), cert.getNotAfter().toInstant());
            if (daysLeft < 30) {
                return Finding.warn("CA certificate expires soon",
                        "(" + daysLeft + " days left)", null);
            }
            return Finding.ok("CA certificate", "valid (" + daysLeft + " days left)");
        } catch (CertificateExpiredException e) {
            return Finding.fail("CA certificate expired", "",
                    new Remediation("Delete the expired CA certificate, then run 'isx init', which creates a new one", true, null));
        } catch (CertificateNotYetValidException e) {
            return Finding.warn("CA certificate not yet valid", "(" + e.getMessage() + ")", null);
        } catch (Exception e) {
            return Finding.fail("CA certificate unreadable", "(" + e.getMessage() + ")", null);
        }
    }

    private List<Finding> checkCredentials() {
        var config = spawnConfig();
        var findings = new ArrayList<>(credentialFindings(config, ToolProxyResolver.proxyToolSetups(config),
                toolInUse(), Inheritance.here()));
        findings.addAll(unreadKeyFindings(config.tree(), UnreadConfigKeys.trustedTools(config)));
        var gitIdentity = hostGitIdentityFinding(config);
        if (gitIdentity != null) findings.add(gitIdentity);
        return findings;
    }

    /**
     * The {@code git-identity:} of config.yaml (#2410): whom agents commit as where no GitHub
     * account gives them a name, or why the section is ignored; null when there is none.
     */
    static Finding hostGitIdentityFinding(SpawnConfig config) {
        var problems = new ArrayList<String>();
        var identity = config.gitIdentity(problems::add);
        if (identity != null) {
            return Finding.ok("Git identity for agents", "(" + identity + ", from the git-identity in config.yaml,"
                    + " for templates built with no GitHub account)");
        }
        if (problems.isEmpty()) return null;
        return Finding.warn("Git identity for agents", "(" + problems.getFirst() + ")",
                new Remediation("Give git-identity in config.yaml both a name: and an email:", false, null));
    }

    /**
     * Inside an instance, whom this user's commits are made as and where that came from (#2410):
     * the GitHub account's identity in {@code ~/.gitconfig}, the git-identity of config.yaml in
     * {@code /etc/gitconfig}, or none.
     */
    private List<Finding> checkInstanceGitIdentity() {
        if (!Files.exists(Path.of(dev.incusspawn.proxy.CredentialProof.GUEST_PATH))) return List.of();
        if (!dev.incusspawn.util.HostPath.isOnPath("git")) return List.of();
        return List.of(instanceGitIdentityFinding(gitConfig("--show-origin", "--get", "user.name")
                + gitConfig("--show-origin", "--get", "user.email")
                + gitConfig("--file", dev.incusspawn.lifecycle.AgentGitIdentity.SYSTEM_FILE, "--get",
                        dev.incusspawn.lifecycle.AgentGitIdentity.MARKER_KEY)));
    }

    /** The finding for what {@code git config --show-origin} printed for the name, then the email. */
    static Finding instanceGitIdentityFinding(String showOrigin) {
        var effective = dev.incusspawn.lifecycle.AgentGitIdentity.parse(showOrigin);
        if (effective == null) {
            return Finding.warn("Git identity", "(commits made here do not get an author name or email)",
                    new Remediation("On the host, add a GitHub account with 'isx account add github', or run"
                            + " 'isx init --git-identity-from-host', then rebuild the template", false, null));
        }
        // The guest's own text, on one line
        return Finding.ok("Git identity", "(" + OutputFormat.oneLine(effective.identity().toString())
                + ", from " + effective.source().description() + ")");
    }

    /** How long a host probe of the doctor's (a placeholder's guard, a Git setting) may take. */
    private static final java.time.Duration HOST_PROBE_LIMIT = java.time.Duration.ofSeconds(5);
    /** What {@link #gitConfig} keeps of each stream: a setting is a line. */
    private static final int GIT_CONFIG_LIMIT = 16 * 1024;

    /** What {@code git config <args>} prints, or nothing when the key is unset. */
    private static String gitConfig(String... args) {
        var command = new ArrayList<String>(List.of("git", "config"));
        command.addAll(List.of(args));
        // From /, as a build reads it: a repository's own identity is not the instance's
        var outcome = Subprocess.command(command).timeout(HOST_PROBE_LIMIT).noInput()
                .capture(GIT_CONFIG_LIMIT, GIT_CONFIG_LIMIT).directory(Path.of("/")).run();
        return outcome instanceof Subprocess.Outcome.Exited exited && exited.code() == 0 ? exited.out().stdout().forParsing() : "";
    }

    /**
     * Keys in a credential namespace that no tool reads (#1733): a credential written under the
     * wrong name is kept and never used, and would otherwise only show as missing.
     */
    static List<Finding> unreadKeyFindings(JqValue tree, Map<String, ToolSetup> tools) {
        var findings = new ArrayList<Finding>();
        // A top-level key close to one isx or a tool reads (#2463)
        UnreadConfigKeys.misspelt(tree, tools).forEach(note -> findings.add(Finding.warn("Unread keys in config.yaml",
                "(" + note + ")", new Remediation("Rename or remove it in config.yaml", false, null))));
        UnreadConfigKeys.all(tree, tools).forEach((namespace, unread) ->
                findings.add(Finding.warn("Unread keys in config.yaml",
                        // In parentheses like every detail, without the sentence's own full stop
                        "(" + TRAILING_PERIOD.matcher(UnreadConfigKeys.note(namespace, unread, tools)).replaceFirst("") + ")",
                        new Remediation("Rename or remove them in config.yaml", false, null))));
        return findings;
    }

    /**
     * Whether a template the user wrote installs this tool -- the only evidence doctor has that
     * they intend to run it. See {@link #toolsInUse}.
     *
     * <p>If the definitions can't be read, every tool counts as in use: the conservative
     * direction is to keep reporting, and {@code checkTemplates} surfaces the load failure.
     */
    private Predicate<String> toolInUse() {
        var loaded = loadImageDefs().loaded();
        if (loaded == null) return name -> true;
        return toolsInUse(loaded.defs(), RuntimeServices.toolDefLoader().allToolSetups())::contains;
    }

    /**
     * The tools the user's templates install: each one's own and those of every ancestor,
     * built-in parents included (#2159), each expanded through its `requires:` chain. A user
     * template {@code parent: tpl-dev} gets {@code gh} from {@code tpl-dev}, and {@code isx
     * branch} refuses it without a GitHub token, so the token is in use. A wrapper tool that
     * requires codex pulls codex into the build exactly as if the template had listed it.
     * Built-in templates alone count nothing: they ship with isx and declare tools for everyone,
     * so counting them would warn every user about every credential again. Templates are also
     * not the hard gate -- {@code isx build} and {@code isx branch} refuse to run without the
     * credentials a template actually needs.
     */
    static Set<String> toolsInUse(Map<String, ImageDef> defs, Map<String, ToolSetup> allTools) {
        var declared = new HashSet<String>();
        // A layer shared by several user templates is expanded once
        var layers = new HashSet<String>();
        for (var def : defs.values()) {
            if (def.isBuiltIn()) continue;
            for (var layer : ImageDef.chain(def, defs)) {
                if (!layers.add(layer.getName())) continue;
                for (var toolRef : layer.getTools()) {
                    ToolSetup.addWithRequires(toolRef.getName(), allTools, declared);
                }
            }
        }
        return declared;
    }

    /**
     * Every tool's credential is offered unconditionally, so "not configured" on its own says
     * nothing about health: an OpenAI key is missing for the user who never touches codex just
     * as it is for the one whose template installs it. Only the second is a warning; the first
     * is a NOTE, which keeps `isx doctor` honest without training people to ignore it.
     *
     * <p>Anthropic credentials are the exception: isx itself uses them (`isx ask`), so there is
     * no template to check against and a missing one is always worth flagging.
     *
     * <p>A namespace whose default is {@link AccountResolver#INHERIT} holds no credential here by
     * design (#2055): inside an isx instance the outer instance's account serves it, so it counts
     * as configured; outside one there is nothing to inherit from, and that is what is reported.
     *
     * @param inheritance whether this isx can inherit, the test a selection of it must pass
     */
    static List<Finding> credentialFindings(SpawnConfig config, Map<String, ToolSetup> toolSetups,
            Predicate<String> toolInUse, Inheritance inheritance) {
        var tree = config.tree();
        return credentialFindings(config.getClaude().hasAuth(),
                ToolProxyResolver.findUnresolved(tree, toolSetups), toolInUse,
                namespace -> AccountResolver.inherits(tree, namespace, null), inheritance);
    }

    /** Whether the account {@code inherit} can be served here, and if not, why not. */
    enum Inheritance {
        /** In an isx instance whose secret this isx reads: the outer instance's account serves it. */
        AVAILABLE,
        /** Not in an isx instance: there is nothing to inherit from. */
        NOT_NESTED,
        /** In an instance whose secret is missing its content or is not one isx wrote. */
        SECRET_UNUSABLE;

        static Inheritance here() {
            if (InheritedProof.parentSecret() != null) return AVAILABLE;
            return InheritedProof.nested() ? SECRET_UNUSABLE : NOT_NESTED;
        }
    }

    static List<Finding> credentialFindings(boolean claudeConfigured,
            List<ToolProxyResolver.UnresolvedToolProxy> unresolved,
            Predicate<String> toolInUse, Predicate<String> inherits, Inheritance inheritance) {
        var needed = new ArrayList<String>();
        var unused = new ArrayList<String>();
        var inherited = new LinkedHashSet<String>();
        if (!claudeConfigured) {
            if (inherits.test(SpawnConfig.ClaudeConfig.NAMESPACE)) inherited.add(SpawnConfig.ClaudeConfig.NAMESPACE);
            else needed.add("claude");
        }
        for (var u : unresolved) {
            if (!u.namespace().isBlank() && inherits.test(u.namespace())) {
                inherited.add(u.namespace());
                continue;
            }
            var entry = u.toolName() + " " + u.configKey();
            if (toolInUse.test(u.toolName())) needed.add(entry); else unused.add(entry);
        }

        var findings = new ArrayList<Finding>();
        if (!needed.isEmpty()) {
            findings.add(Finding.warn("Missing credentials", "(" + String.join(", ", needed) + ")",
                    new Remediation("Run 'isx account add' to add them", false, null)));
        } else if (inherited.isEmpty() || inheritance == Inheritance.AVAILABLE) {
            // An inherited credential that cannot be served here is not configured: its own warning follows
            var detail = unused.isEmpty() ? "configured" : "configured for the tools in use";
            if (!inherited.isEmpty()) {
                detail += "; " + String.join(", ", inherited) + " inherited from the outer instance";
            }
            findings.add(Finding.ok("Credentials", detail));
        }
        if (inheritance == Inheritance.NOT_NESTED && !inherited.isEmpty()) {
            findings.add(Finding.warn("Credentials set to inherit outside an isx instance",
                    "(" + String.join(", ", inherited) + ")",
                    new Remediation("Set 'default:' to an account of yours in config.yaml,"
                            + " adding one with 'isx account add' if you do not have one yet", false, null)));
        } else if (inheritance == Inheritance.SECRET_UNUSABLE && !inherited.isEmpty()) {
            findings.add(Finding.warn("Credentials set to inherit, but this instance's secret cannot be read",
                    "(" + String.join(", ", inherited) + ")",
                    new Remediation("Run this isx as the instance user, who can read "
                            + CredentialProof.GUEST_PATH
                            + ", or run 'isx shell' for this instance on the host, which restores its secret",
                            false, null)));
        }
        if (!unused.isEmpty()) {
            findings.add(Finding.note("Credentials not configured",
                    "(" + String.join(", ", unused) + ": your templates do not use these tools)"));
        }
        return findings;
    }

    // ---- Layer 2: Incus daemon ----

    static final long GIB = 1024L * 1024 * 1024;
    static final long MIN_POOL_SIZE = 100 * GIB;

    private List<Finding> checkStoragePool() {
        try {
            var incus = incus();
            var poolInfo = incus.listPoolInfo();
            var pools = IncusClient.drivers(poolInfo);
            String pool = null;
            for (var e : pools.entrySet()) {
                if (IncusClient.isCowDriver(e.getValue())) { pool = e.getKey(); break; }
            }
            if (pool == null) return List.of(noCowPoolFinding(pools, Platform.isLinux(),
                    Platform.isLinux() ? CowPoolBacking.filesystemOf(CowPoolBacking.POOLS_DIR) : null,
                    () -> incus.hasApiExtension(HostSetup.STORAGE_CREATE_OPTIONS_EXTENSION)));
            var findings = new ArrayList<Finding>();
            findings.addAll(checkProfilePool(incus, pool, pools));
            findings.addAll(checkInstancesOffCowPool(incus, pool, pools));
            findings.addAll(checkDiskAccounting(pool, pools.get(pool)));
            findings.addAll(checkSubvolumes(incus, pool, pools.get(pool)));
            findings.addAll(dnfCacheHolders(incus, pool, TemplateLock::buildInProgress));
            var info = poolInfo.get(pool);
            findings.addAll(CowPoolBacking.doctorFindings(pool, info, CowPoolBacking::filesystemType,
                    incus::setPoolConfig));
            var usage = incus.getPoolUsageBytes(pool);
            if (usage == null) {
                findings.add(Finding.ok("Storage pool " + pool, "(no usage info)"));
                return findings;
            }
            findings.add(evaluateStorageUsage(pool, usage));
            if (usage.isCritical()) {
                findings.addAll(analyzePoolUsage(incus, pool, usage, info.config()));
            }
            return findings;
        } catch (Exception e) {
            return List.of(Finding.warn("Storage pool", "(could not check: " + e.getMessage() + ")", null));
        }
    }

    static Finding noCowPoolFinding(Map<String, String> pools, boolean linux, String hostFs,
                                    java.util.function.BooleanSupplier skipTrim) {
        var poolDesc = pools.isEmpty() ? "Incus does not have any storage pool"
                : String.join(", ", pools.entrySet().stream()
                        .map(e -> "'" + e.getKey() + "' (" + e.getValue() + ")")
                        .toList());
        Remediation remediation = null;
        if (linux) {
            remediation = new Remediation(
                    "btrfs".equals(hostFs) ? "Create a btrfs copy-on-write pool 'cow' as a subvolume of the host filesystem"
                            : "Create a 100 GiB btrfs copy-on-write pool 'cow'",
                    false,
                    () -> {
                        var created = CowPoolBacking.create(CowPoolBacking::filesystemOf, skipTrim,
                                CowPoolBacking::runCapturingStderr, DoctorCommand::makeDisksDir,
                                // The explanation can quote what the command printed: shown as text
                                (msg, details) -> BuildOutput.warn(lines(msg),
                                        TerminalText.guestLines(SecretRedactor.scrubGuest(String.join("\n", details)))));
                        if (created.result().exitCode() != 0) {
                            var why = CowPoolBacking.failureExplanation(created.result().stderr());
                            throw new RuntimeException("Failed to create pool: " + (why.isEmpty()
                                    ? "Incus did not say why; check that the 'loop' kernel module is loaded (sudo modprobe loop)"
                                    : SecretRedactor.scrubGuest(String.join(" ", why)).text()));
                        }
                    });
        }
        return Finding.fail("No copy-on-write storage pool",
                poolDesc + ": every branch, and every build on a parent template, starts from a full copy."
                        + " Each copy takes minutes instead of under a second, and the template's full size on disk",
                remediation);
    }

    private static void makeDisksDir() {
        var mkdir = CowPoolBacking.runCapturingStderr("sudo", "mkdir", "-p", CowPoolBacking.DISKS_DIR);
        if (mkdir.exitCode() != 0) {
            throw new RuntimeException("Failed to create " + CowPoolBacking.DISKS_DIR + ": "
                    + mkdir.stderr());
        }
    }

    static List<Finding> checkProfilePool(IncusClient incus, String cowPool,
                                          Map<String, String> pools) {
        try {
            var devices = incus.profileDevices("default");
            var profilePool = IncusClient.rootDiskPoolFromDevices(devices);
            if (profilePool == null || profilePool.equals(cowPool)) return List.of();
            var driver = pools.getOrDefault(profilePool, "unknown");
            if (IncusClient.isCowDriver(driver)) return List.of();
            return List.of(Finding.warn(
                    "Default profile root disk on non-CoW pool '" + profilePool + "'",
                    "the default profile's root disk uses '" + profilePool + "' (" + driver
                            + ") instead of copy-on-write pool '" + cowPool + "', so new instances are made on it",
                    new Remediation(
                            "Point the default profile's root disk at pool '" + cowPool + "'",
                            false,
                            () -> {
                                if (!incus.updateProfileRootDiskPool("default", cowPool)) {
                                    throw new RuntimeException("Failed to update profile root disk pool");
                                }
                            })));
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * Whether the btrfs pool's qgroup accounting — the source of every per-row size the TUI shows —
     * is trustworthy. The kernel flags it {@code inconsistent} after quotas are enabled on a
     * populated pool or a subvolume delete exceeds {@code drop_subtree_threshold}, and from then on
     * every counter is frozen at a plausible-looking stale value until a rescan. The TUI and builds
     * trigger that rescan automatically; this surfaces the state (and offers the rescan) for the
     * case where the automatic repair couldn't run — e.g. a sudoers rule from before it existed.
     */
    private List<Finding> checkDiskAccounting(String pool, String driver) {
        if (!"btrfs".equals(driver)) return List.of();
        var status = dev.incusspawn.incus.BtrfsUsage.status(pool);
        if (!status.available()) return List.of();                  // quota off / old kernel or agent: nothing to assess
        if (!status.enabled()) return List.of(Finding.ok("Disk accounting", "(btrfs quotas not enabled yet)"));
        var detail = "(" + status.mode() + ", drop_subtree_threshold=" + status.dropSubtreeThreshold() + ")";
        if (status.inconsistent()) {
            return List.of(Finding.warn("Disk accounting inconsistent",
                    "btrfs marked its qgroup counters inconsistent, so every template and instance size isx shows may be wrong " + detail,
                    new Remediation("Start a btrfs quota rescan, which rebuilds the counters in the background and does not change any data",
                            false,
                            () -> {
                                if (!dev.incusspawn.incus.BtrfsUsage.rescan(pool)) {
                                    throw new RuntimeException("could not start the rescan"
                                            + (Platform.isLinux() ? "; run 'isx init' again, which updates the sudoers rule" : ""));
                                }
                            })));
        }
        var findings = new ArrayList<Finding>();
        findings.add(Finding.ok("Disk accounting", "consistent " + detail));
        if (slowsCleanup(status)) {
            BtrfsUsage.pendingCleanup(pool).flatMap(p -> pendingCleanupFinding(pool, p, Platform.isMacOS()))
                    .ifPresent(findings::add);
            // isx sets the threshold before each of its deletes; a rule without the entry never can.
            // With no filesystem found, re-running 'isx init' writes no entry either, so no note; nor
            // on a kernel with no threshold (-1), where there is nothing for the rule to set.
            if (Platform.isLinux() && status.dropSubtreeThreshold() >= 0 && BtrfsUsage.fsid(pool).isPresent()
                    && !BtrfsUsage.canSkipDropAccounting(pool)) {
                findings.add(thresholdNotSettable(pool));
            }
        }
        return findings;
    }

    /**
     * Whether a cleaner backlog delays new snapshots on this pool (#2061): full qgroup accounting
     * at a {@code drop_subtree_threshold} other than 0 traces every freed extent. Simple quotas,
     * quotas off and threshold 0 measured no slowdown, and an inconsistent pool's counters are
     * frozen, so a backlog read from them could be a stale one. A kernel that reports no
     * {@code mode} predates simple quotas, so its accounting is full.
     */
    static boolean slowsCleanup(BtrfsUsage.QgroupStatus status) {
        return status.tracesDrops() && !status.inconsistent();
    }

    /**
     * A note when isx cannot set the pool's threshold before a delete (#2061): the sudoers rule
     * predates the entry. The kernel resets the threshold at every mount, so seeing it above 0 is
     * not enough to say so; the rule is asked instead.
     */
    static Finding thresholdNotSettable(String pool) {
        return Finding.note("Deletes slow down later branches",
                "(isx cannot set drop_subtree_threshold on pool '" + pool + "', so after a bulk delete a new branch"
                        + " can take seconds for minutes; run 'isx init' again, which updates the btrfs sudoers rule)");
    }

    /**
     * A note while btrfs is still freeing deleted instances (#2061). It is a NOTE, not a WARN: it
     * clears on its own and nothing is broken, but until then every branch's snapshot waits behind
     * it, which is otherwise a slowdown with no visible cause.
     */
    static Optional<Finding> pendingCleanupFinding(String pool, BtrfsUsage.PendingCleanup pending, boolean macOS) {
        if (pending.subvolumes() == 0) return Optional.empty();
        var wait = macOS ? "" : "; 'sudo btrfs subvolume sync " + BtrfsUsage.POOL_MOUNT_PREFIX + pool
                + "' waits until it finishes";
        return Optional.of(Finding.note("Deleted instances still being freed",
                "(btrfs is freeing " + pending.subvolumes() + " deleted subvolume(s), "
                        + VmManager.humanSize(pending.referencedBytes()) + " referenced, on pool '" + pool
                        + "'. Until btrfs finishes, a new branch can take seconds instead of a fraction of one" + wait + ")"));
    }

    /**
     * Orphaned subvolumes and dangling records on the btrfs CoW pool (#717): the pool's instance
     * subvolumes and Incus's records disagree. Silent when the pool cannot be inspected.
     */
    private List<Finding> checkSubvolumes(IncusClient incus, String pool, String driver) {
        if (!"btrfs".equals(driver)) return List.of();
        var scan = incus.scanSubvolumes(pool).orElse(null);
        if (scan == null) return List.of();
        var sizes = scan.orphans().isEmpty() ? Map.<String, Long>of() : BtrfsUsage.probe(pool, false);
        var loaded = loadImageDefs().loaded();
        Set<String> templates = loaded == null ? Set.of() : loaded.defs().keySet();
        var findings = subvolumeFindings(scan, templates, sizes, Platform.isMacOS());
        // Probed before offering the live remediation, not discovered after the user confirms
        // it (review on #874): an appliance too old for the verb keeps today's "wipe the pool
        // with isx vm reset" text instead of a destructive action that only then reports it
        // cannot do what it just offered.
        if (Platform.isMacOS() && !scan.orphans().isEmpty() && VmAgentClient.supportsOrphanDelete(pool)) {
            // subvolumeFindings always adds the orphan finding first when there are any (see its
            // own source, right below): replace its "wipe the whole pool" suggestion with a live
            // per-subvolume delete through the VM agent (#874). subvolumeFindings itself stays
            // pure — no VmAgentClient call — so it is testable without a VM; this impure wrapper
            // is where the action actually gets wired in.
            var orphan = findings.get(0);
            findings = new ArrayList<>(findings);
            findings.set(0, new Finding(orphan.status(), orphan.label(), orphan.detail(),
                    new Remediation("Delete them one by one through the VM agent, keeping the rest of the pool",
                            true, () -> deleteOrphans(scan))));
        }
        return findings;
    }

    /**
     * Deletes each orphan through the {@code btrfs-orphan-delete} agent verb (#874). The agent
     * re-checks Incus itself, from inside the VM and in every project, before touching
     * anything — a separate trust boundary from this scan, which can be stale by the time the
     * user confirms. Stops at the first {@code error: unknown verb}: an appliance too old for
     * one of these orphans is too old for all of them, and {@code isx vm reset} is still there.
     * {@code checkSubvolumes} probes for that case before ever offering this remediation, so
     * reaching it here would mean the verb regressed between the probe and the confirm.
     */
    private static void deleteOrphans(InstanceSubvolumes.Scan scan) throws IOException {
        deleteOrphans(scan, ref -> VmAgentClient.btrfsOrphanDelete(scan.pool(), ref.kind().dir, ref.name()));
    }

    /** {@link #deleteOrphans(InstanceSubvolumes.Scan)} against an injected agent call, for tests. */
    static void deleteOrphans(InstanceSubvolumes.Scan scan,
                               java.util.function.Function<InstanceSubvolumes.Ref, Optional<String>> agent)
            throws IOException {
        var failures = new ArrayList<String>();
        for (var ref : scan.orphans()) {
            var replyOpt = agent.apply(ref);
            // Empty means no answer at all — VmAgentClient.send's own 5s timeout, same as an
            // unreachable agent — which is not the same claim as the literal "error: unknown
            // verb" an old appliance's agent actually makes (review on #874): a slow-but-working
            // verb reaching this on a later orphan would otherwise be told it is unsupported
            // while its delete finishes anyway inside the VM.
            if (replyOpt.isEmpty()) {
                throw new IOException(ref.path() + ": the VM agent did not answer in time;"
                        + " re-run 'isx doctor' to see whether the delete went through anyway");
            }
            var reply = replyOpt.get();
            if ("deleted".equals(reply)) {
                BuildOutput.stepNote(format("deleted %s", line(ref.path())));
            } else if ("error: unknown verb".equals(reply)) {
                throw new IOException("this appliance does not support removing a single subvolume yet;"
                        + " wipe the pool instead with 'isx vm reset', or update the appliance");
            } else {
                failures.add(ref.path() + ": " + reply);
            }
        }
        if (!failures.isEmpty()) throw new IOException(String.join("; ", failures));
    }

    static List<Finding> subvolumeFindings(InstanceSubvolumes.Scan scan, Set<String> templates,
                                           Map<String, Long> referencedBytes, boolean macOS) {
        if (scan.isClean()) {
            return List.of(Finding.ok("Pool subvolumes", "match Incus's records"));
        }
        var findings = new ArrayList<Finding>();
        var mount = BtrfsUsage.POOL_MOUNT_PREFIX + scan.pool() + "/";
        if (!scan.orphans().isEmpty()) {
            // A template's build creates <name>-rebuilding and renames it to <name>: either one
            // already on disk makes that build fail at the end with "file exists".
            var blocked = new LinkedHashSet<String>();
            var listed = new ArrayList<String>();
            for (var ref : scan.orphans()) {
                var name = ref.name();
                var template = name.endsWith(BuildCommand.REBUILDING_SUFFIX)
                        ? name.substring(0, name.length() - BuildCommand.REBUILDING_SUFFIX.length()) : name;
                if (templates.contains(template)) blocked.add(template);
                var size = referencedBytes.get(name);
                listed.add(ref.path() + (size == null ? "" : " (" + VmManager.humanSize(size) + " referenced)"));
            }
            var detail = "Incus has no record of " + String.join(", ", listed)
                    + ": Incus does not use the data, which still takes space and blocks creating an instance of the same name"
                    + (blocked.isEmpty() ? "" : "; builds of " + String.join(", ", blocked)
                            + " will fail with \"file exists\"");
            var remediation = macOS
                    ? new Remediation("If nothing on the pool is worth keeping, wipe it with 'isx vm reset'"
                            + " (instances are lost; rebuild templates with 'isx build --all')", true, null)
                    : new Remediation("Check nothing there is worth keeping, then remove them: sudo btrfs subvolume delete -R "
                            + String.join(" ", scan.orphans().stream().map(r -> mount + r.path()).toList()),
                            true, null);
            var label = scan.orphans().size() + " orphaned subvolume(s) on pool '" + scan.pool() + "'";
            findings.add(blocked.isEmpty() ? Finding.warn(label, detail, remediation)
                    : Finding.fail(label, detail, remediation));
        }
        if (!scan.dangling().isEmpty()) {
            var names = scan.dangling().stream().map(InstanceSubvolumes.Ref::name).toList();
            findings.add(Finding.warn(
                    scan.dangling().size() + " instance record(s) without storage on pool '" + scan.pool() + "'",
                    String.join(", ", names) + ": Incus lists them, but the pool does not have a subvolume at their path."
                            + " If a build or branch is running, run 'isx doctor' again once it finishes. isx does not delete"
                            + " them: their data may be under another name, and deleting the record would orphan it",
                    null));
        }
        return findings;
    }

    /**
     * Instances whose root disk is on a pool without copy-on-write. A stopped one can be moved to
     * the CoW pool in place (a full copy, once); a running one cannot, so it is only listed.
     */
    private List<Finding> checkInstancesOffCowPool(IncusClient incus, String cowPool,
                                                   Map<String, String> pools) {
        List<IncusClient.InstanceRoot> roots;
        try {
            roots = IncusClient.instanceRoots(instanceListing());
        } catch (RuntimeException e) {
            // This check's own finding: the other pool checks do not need the listing
            return List.of(Finding.warn("Instances on CoW pool '" + cowPool + "'",
                    "(could not check: " + e.getMessage() + ")", null));
        }
        return checkInstancesOffCowPool(incus, cowPool, pools, roots);
    }

    static List<Finding> checkInstancesOffCowPool(IncusClient incus, String cowPool,
                                                   Map<String, String> pools,
                                                   List<IncusClient.InstanceRoot> roots) {
        var instancePools = new LinkedHashMap<String, String>();
        var running = new HashSet<String>();
        for (var r : roots) {
            instancePools.put(r.name(), r.pool());
            if (r.running()) running.add(r.name());
        }
        var offPool = classifyOffCowPool(cowPool, pools, instancePools);
        if (offPool.isEmpty()) return List.of();
        var findings = new ArrayList<Finding>();
        for (var entry : offPool.entrySet()) {
            var poolName = entry.getKey();
            var driver = pools.getOrDefault(poolName, "unknown");
            var names = entry.getValue();
            var listed = names.size() <= 5 ? String.join(", ", names)
                    : String.join(", ", names.subList(0, 5)) + ", … (" + names.size() + " total)";
            var movable = names.stream().filter(n -> !running.contains(n)).toList();
            var busy = names.stream().filter(running::contains).toList();
            var detail = "on '" + poolName + "' (" + driver + "): " + listed
                    + ". A branch of any of them is a full copy: rebuild a template with 'isx build <name>', or move them"
                    + (busy.isEmpty() ? "" : "; " + String.join(", ", busy) + (busy.size() == 1
                            ? " is running: stop it and re-run 'isx doctor' to move it"
                            : " are running: stop them and re-run 'isx doctor' to move them"));
            var remediation = movable.isEmpty() ? null : new Remediation(
                    "Move " + movable.size() + " stopped instance(s) to pool '" + cowPool + "' (a full copy, once)",
                    false,
                    () -> {
                        var failures = new ArrayList<String>();
                        for (var name : movable) {
                            try {
                                incus.moveToPool(name, cowPool);
                            } catch (RuntimeException e) {
                                failures.add(name + ": " + e.getMessage());
                            }
                        }
                        if (!failures.isEmpty()) throw new IOException(String.join("; ", failures));
                    });
            findings.add(Finding.warn(names.size() + " instance(s) not on CoW pool '" + cowPool + "'",
                    detail, remediation));
        }
        return findings;
    }

    static Map<String, List<String>> classifyOffCowPool(String cowPool,
                                                         Map<String, String> pools,
                                                         Map<String, String> instancePools) {
        var result = new LinkedHashMap<String, List<String>>();
        for (var entry : instancePools.entrySet()) {
            var pool = entry.getValue();
            if (pool.equals(cowPool)) continue;
            if (IncusClient.isCowDriver(pools.getOrDefault(pool, ""))) continue;
            result.computeIfAbsent(pool, k -> new ArrayList<>()).add(entry.getKey());
        }
        return result;
    }

    static Finding evaluateStorageUsage(String poolName, IncusClient.PoolUsage usage) {
        if (usage.totalBytes() == 0) {
            return Finding.ok("Storage pool " + poolName, "(no space info)");
        }
        var usageString = usage.format(poolName);
        if (usage.isCritical()) {
            return Finding.warn("Storage pool " + poolName + " nearly full",
                    usageString + "; 'isx clean pool' frees space", null);
        }
        return Finding.ok("Storage pool " + poolName, usageString);
    }

    private List<Finding> analyzePoolUsage(IncusClient incus, String pool,
                                            IncusClient.PoolUsage usage, Map<String, String> config) {
        var findings = new ArrayList<Finding>();

        // 1. Pool too small — suggest resize. Only a loop file has a size to grow; a pool on a
        // subvolume or a device is as large as what holds it.
        if (CowPoolBacking.isLoopFile(config)) {
            var resizeFinding = evaluatePoolSize(pool, usage, config.get("source"), incus);
            if (resizeFinding != null) {
                findings.add(resizeFinding);
            }
        }

        // The pool's usage, its size, images and cache are still reported when Incus cannot list the
        // instances; the check for instances off the CoW pool has already said that it cannot
        List<Map<String, String>> instances;
        try {
            instances = instanceList();
        } catch (RuntimeException e) {
            instances = List.of();
        }

        // 2. Failed-build instances
        findings.addAll(findFailedBuilds(incus, instances));

        // 3. Unused base images
        findings.addAll(findUnusedImages(incus));

        // 4. DNF cache volume
        var dnfFinding = findDnfCache(incus, pool);
        if (dnfFinding != null) {
            findings.add(dnfFinding);
        }

        // 5. Stopped non-template instances (informational)
        var stoppedFinding = findStoppedInstances(instances);
        if (stoppedFinding != null) {
            findings.add(stoppedFinding);
        }

        return findings;
    }

    static Finding evaluatePoolSize(String pool, IncusClient.PoolUsage usage, String source,
                                     IncusClient incus) {
        long total = usage.totalBytes();
        long maxSize = maxResizeBytes(source, total);

        if (total >= MIN_POOL_SIZE) {
            if (usage.isCritical()) {
                long newSize = total * 2;
                if (maxSize > 0 && newSize > maxSize) newSize = maxSize;
                if (newSize <= total) {
                    return Finding.warn("Pool " + pool + " is full",
                            "currently " + (total / GIB) + "GiB; isx cannot enlarge it, since the host"
                                    + " filesystem does not have enough free space", null);
                }
                String newSizeStr = (newSize / GIB) + "GiB";
                return Finding.warn("Pool " + pool + " could be enlarged",
                        "currently " + (total / GIB) + "GiB. The pool is a sparse file, which takes host disk"
                                + " only as data is written, so enlarging it does not take any",
                        new Remediation("Resize to " + newSizeStr, false,
                                () -> incus.resizePool(pool, newSizeStr)));
            }
            return null;
        }
        long target = MIN_POOL_SIZE;
        if (maxSize > 0 && target > maxSize) target = maxSize;
        if (target <= total) {
            return Finding.warn("Pool " + pool + " is undersized",
                    (total / GIB) + "GiB, where the default is " + (MIN_POOL_SIZE / GIB) + "GiB; isx cannot enlarge it,"
                            + " since the host filesystem does not have enough free space", null);
        }
        String targetStr = (target / GIB) + "GiB";
        return Finding.warn("Pool " + pool + " is undersized",
                (total / GIB) + "GiB, where the default is " + (MIN_POOL_SIZE / GIB) + "GiB."
                        + " The pool is a sparse file, which takes host disk only as data is written,"
                        + " so resizing it does not take any",
                new Remediation("Resize pool to " + targetStr, false,
                        () -> incus.resizePool(pool, targetStr)));
    }

    static long maxResizeBytes(String source, long currentPoolSize) {
        try {
            if (source == null || source.isEmpty()) return 0;
            var path = Path.of(source);
            long freeSpace = Files.getFileStore(path).getUsableSpace();
            return currentPoolSize + freeSpace;
        } catch (Exception e) {
            return 0;
        }
    }

    private List<Finding> findFailedBuilds(IncusClient incus, List<Map<String, String>> instances) {
        var findings = new ArrayList<Finding>();
        for (var name : CleanCommand.findFailedBuilds(instances)) {
            findings.add(Finding.warn("Failed build: " + name, "deleting it frees its space",
                    new Remediation("Delete " + name, true,
                            () -> CleanCommand.deleteFailedBuild(incus, name))));
        }
        return findings;
    }

    private List<Finding> findUnusedImages(IncusClient incus) {
        var findings = new ArrayList<Finding>();
        try {
            for (var image : CleanCommand.findUnusedImages(incus)) {
                findings.add(Finding.warn("Unused image: " + image.label(),
                        CleanCommand.formatSize(image.size()),
                        new Remediation("Delete image " + image.label(), true,
                                () -> CleanCommand.deleteImage(incus, image))));
            }
        } catch (Exception ignored) {}
        return findings;
    }

    /**
     * An instance left holding the shared DNF cache (#2849), such as a build that failed or was
     * interrupted: {@code isx clean dnf} cannot delete the volume while one does. A build's
     * {@code <template>-rebuilding} instance holds it only while that build runs, which
     * {@code buildInProgress} tells by the template's build lock, so a running build is not named.
     */
    static List<Finding> dnfCacheHolders(IncusClient incus, String pool, Predicate<String> buildInProgress) {
        List<String> holders;
        try {
            holders = incus.storageVolumeHolders(pool, GuestProvisioning.DNF_CACHE_VOLUME);
        } catch (Exception e) {
            return List.of();
        }
        var findings = new ArrayList<Finding>();
        for (var name : holders) {
            if (isRunningBuild(name, buildInProgress)) continue;
            findings.add(Finding.warn(name + " holds the DNF cache",
                    "it still has the build cache attached, and 'isx clean dnf' cannot delete the cache while it does",
                    new Remediation("Remove the DNF cache from " + name, false, () -> {
                        // A build may have started under this name since the check: leave it its cache
                        if (isRunningBuild(name, buildInProgress)) {
                            throw new IllegalStateException("a build of " + name + " started meanwhile");
                        }
                        incus.deviceRemove(name, DnfCacheDevice.NAME);
                    })));
        }
        return findings;
    }

    /**
     * A QEMU process or a device mount Incus left on this host for an instance it does not run
     * (#3438). A lost QEMU holds its instance's config drive, so every later start under that name
     * fails, every build of a template when the name is its {@code <template>-rebuilding}. Only root
     * can end it, so the finding gives the command. A running build's instance is not named, nor
     * anything gone by the second look, and {@code statusOf} is asked at each look, so a start in
     * progress is not taken for one. Asks Incus nothing when the host shows nothing. On a Mac the
     * host shows neither, since they live in its VM.
     */
    static List<Finding> leftoverVms(java.util.function.Function<String, String> statusOf, Supplier<LeftoverVm.Host> host,
                                     Predicate<String> buildInProgress, long secondLookMs) {
        List<LeftoverVm> leftovers;
        try {
            leftovers = LeftoverVm.lasting(host,
                    name -> !isRunningBuild(name, buildInProgress) && BuildCommand.notRunning(statusOf.apply(name)),
                    secondLookMs);
        } catch (RuntimeException e) {
            return List.of();
        }
        var findings = new ArrayList<Finding>();
        for (var leftover : leftovers) {
            var name = leftover.instance();
            var blocked = name.endsWith(BuildCommand.REBUILDING_SUFFIX)
                    ? "every build of " + name.substring(0, name.length() - BuildCommand.REBUILDING_SUFFIX.length())
                    : "every start of " + name;
            if (!leftover.pids().isEmpty()) {
                var pids = String.join(" ", leftover.pids().stream().map(String::valueOf).toList());
                findings.add(Finding.warn("VM process left running for " + name,
                        "QEMU process " + pids + " still runs for " + name + ", which Incus does not run, and "
                                + blocked + " fails while it holds that VM's config drive",
                        new Remediation("Run '" + leftover.killCommand() + "', which needs root", false, null)));
            } else {
                var mount = leftover.mounts().getFirst();
                findings.add(Finding.note("Devices of " + name + " still mounted",
                        String.join(", ", leftover.mounts()) + "; Incus unmounts them at the next start of " + name
                                + ", and " + blocked + " fails while a process holds one open,"
                                + " which '" + LeftoverVm.holdersCommand(mount) + "' names"));
            }
        }
        return findings;
    }

    /** Whether {@code name} is the {@code <template>-rebuilding} instance of a build under way. */
    private static boolean isRunningBuild(String name, Predicate<String> buildInProgress) {
        return name.endsWith(BuildCommand.REBUILDING_SUFFIX) && buildInProgress.test(
                name.substring(0, name.length() - BuildCommand.REBUILDING_SUFFIX.length()));
    }

    private Finding findDnfCache(IncusClient incus, String pool) {
        try {
            if (incus.storageVolumeExists(pool, GuestProvisioning.DNF_CACHE_VOLUME)) {
                return Finding.warn("DNF build cache volume exists",
                        "deleting it frees its space; the next build makes it again",
                        new Remediation("Delete DNF cache volume", false,
                                () -> incus.deleteStorageVolume(pool, GuestProvisioning.DNF_CACHE_VOLUME)));
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * Whether a listed instance is a template, or one being built: by the {@code base} or {@code project}
     * type a build stamps and the build's temporary name, never by a {@code tpl-} prefix, which is only a convention.
     */
    static boolean isTemplate(Map<String, String> inst) {
        var type = inst.get("isx-type");
        return Metadata.TYPE_BASE.equals(type) || Metadata.TYPE_PROJECT.equals(type)
                || inst.getOrDefault("name", "").endsWith(BuildCommand.REBUILDING_SUFFIX);
    }

    private Finding findStoppedInstances(List<Map<String, String>> instances) {
        var stopped = new ArrayList<String>();
        for (var inst : instances) {
            var name = inst.get("name");
            if (isTemplate(inst)) continue;
            if (Metadata.TYPE_FAILED_BUILD.equals(inst.get("isx-type"))) continue;
            if ("Stopped".equals(inst.get("status"))) {
                stopped.add(name);
            }
        }
        if (!stopped.isEmpty()) {
            return Finding.warn("Stopped instances",
                    stopped.size() + " stopped: " + String.join(", ", stopped)
                            + "; 'isx destroy <name>' deletes one", null);
        }
        return null;
    }

    static final int INOTIFY_RECOMMENDED_MIN = 1024;

    private Finding checkInotifyBudget() {
        try {
            var incus = incus();
            int limit = new IncusDiagnostics(incus).getInotifyMaxInstances();
            if (limit < 0) return Finding.ok("Inotify budget", "(could not read)");

            var instances = instanceList();
            long running = instances.stream()
                    .filter(i -> InstanceStatus.isRunning(i.get("status")))
                    .count();
            int perContainer = IncusDiagnostics.INOTIFY_INSTANCES_PER_CONTAINER;
            long estimated = running * perContainer;

            if (limit < INOTIFY_RECOMMENDED_MIN) {
                return Finding.warn("Inotify instance limit low",
                        "max_user_instances=" + limit + " (recommended ≥" + INOTIFY_RECOMMENDED_MIN
                                + "); at about " + perContainer + " per container, builds fail at about "
                                + (limit / perContainer) + " concurrent containers",
                        new Remediation(
                                "Run 'isx init' to raise fs.inotify.max_user_instances to 8192",
                                false, null));
            }
            if (estimated >= limit * 0.7) {
                return Finding.warn("Inotify budget nearly exhausted",
                        running + " running containers × ~" + perContainer + " ≈ " + estimated
                                + " instances, limit is " + limit,
                        new Remediation(
                                "Run 'isx init' to raise fs.inotify.max_user_instances",
                                false, null));
            }
            return Finding.ok("Inotify budget",
                    "max_user_instances=" + limit + " (" + running + " running containers)");
        } catch (Exception e) {
            return Finding.ok("Inotify budget", "(could not check)");
        }
    }

    // ---- Layer 3: VM/tunnel (macOS) ----

    private Finding checkVmRunning(boolean running) {
        if (running) return Finding.ok("VM running", "");
        try {
            VmManager.findLauncher();
        } catch (VmException e) {
            return Finding.vmCannotStart(e.getMessage());
        }
        return Finding.fail("VM not running", "",
                new Remediation("Start the VM", false, VmManager::start));
    }

    /** An answer to {@code GET /1.0} slower than this is a fault of its own. */
    private static final double SLOW_SECONDS = 5.0;

    /** Said before the restart is offered, when the VM's agent could not say how loaded it is. */
    static final String OVERLOAD_UNKNOWN = "isx could not read the VM's load. The VM may only be short of memory:"
            + " then Incus answers again by itself, and a restart would stop the instances for nothing.";

    private static final String OVERLOADED = "The VM is short of memory";

    /**
     * The Incus reachability finding on macOS. When {@code forwarder} offers the no-reboot forwarder
     * restart, leaked forwarder connections are the likely cause, so this finding defers to it: no
     * VM restart of its own, and no detail pointing at the VM (#1277). Without a leak, {@code load}
     * tells a VM short of memory, which offers no restart since waiting cures it (#3562), unless
     * {@code needsMoreThanTime} knows another cause. Both are asked only when Incus is slow or silent.
     */
    static Finding incusReachableFinding(boolean reachable, double seconds, Supplier<String> connectivity,
                                         Finding forwarder, BooleanSupplier needsMoreThanTime,
                                         Supplier<Optional<VmLoad>> load) {
        if (forwarder.remediation() == MacForwarderFix.RESTART) {
            var cause = "the leaked vsock connections below are the likely cause";
            if (!reachable) return Finding.fail("Incus not reachable", "(the Incus API did not answer; " + cause + ")", null);
            if (seconds > SLOW_SECONDS) return Finding.warn("Incus reachable but slow", String.format("(%.1fs; %s)", seconds, cause), null);
        }
        // A leak in the launcher, or one that cannot be located: the forwarder finding below offers
        // the VM restart, and a second offer here would restart the VM, and stop every instance, twice.
        boolean restartBelow = forwarder.remediation() != null && forwarder.remediation().action() == RESTART_VM;
        if (!reachable && restartBelow) {
            var detail = connectivity.get();
            return Finding.incusNotReachable(
                    "(" + (detail == null ? "" : detail + "; ") + "the VM restart offered for the leak restores it)", null);
        }
        var overloadUnknown = "";
        if ((!reachable || seconds > SLOW_SECONDS) && !restartBelow && !needsMoreThanTime.getAsBoolean()) {
            var read = load.get();
            if (read.filter(VmLoad::explainsSlowIncus).isPresent()) return overloadFinding(reachable, seconds, read.get(), load);
            if (read.isEmpty()) overloadUnknown = OVERLOAD_UNKNOWN;
        }
        if (!reachable) {
            var detail = connectivity.get();
            // The diagnosis reads the load itself, at another moment than this check: when it found
            // the shortage and this check did not, the finding must not offer the restart beside it.
            if (detail != null && detail.startsWith(VmLoad.SHORT_OF_MEMORY)) {
                return new Finding(Status.FAIL, OVERLOADED,
                        "(" + detail.substring(VmLoad.SHORT_OF_MEMORY.length()).stripTrailing() + ")", null, true);
            }
            var advice = (detail == null ? "" : detail.stripTrailing())
                    + (detail == null || overloadUnknown.isEmpty() ? "" : "\n") + overloadUnknown;
            return Finding.incusNotReachable(advice.isEmpty() ? "" : "(" + advice + ")",
                    new Remediation("Restart the VM, which restores the tunnel and stops the running instances", true, RESTART_VM));
        }
        if (seconds > SLOW_SECONDS && restartBelow) {
            return Finding.warn("Incus reachable but slow",
                    String.format("(%.1fs; the VM restart offered for the leak clears it)", seconds), null);
        }
        if (seconds > SLOW_SECONDS) {
            return Finding.warn("Incus reachable but slow",
                    String.format("(%.1fs; the VM's forwarder may be overloaded%s)", seconds,
                            overloadUnknown.isEmpty() ? "" : ". " + overloadUnknown),
                    new Remediation("Restart the VM, which clears the tunnel and stops the running instances", true, RESTART_VM));
        }
        return Finding.ok("Incus reachable", String.format("(%.1fs)", seconds));
    }

    /** The VM is short of memory: what it lacks, who uses the most, and what brings Incus back, with no fix to accept. */
    private static Finding overloadFinding(boolean reachable, double seconds, VmLoad load,
                                           Supplier<Optional<VmLoad>> again) {
        var advice = new ArrayList<String>();
        advice.add("(" + (reachable ? String.format("Incus took %.1fs to answer", seconds) : "Incus is too slow to answer")
                + "; " + load.summary() + ")");
        try {
            Thread.sleep(SWAP_SAMPLE_MILLIS);
            again.get().flatMap(later -> later.swappingSince(load)).ifPresent(advice::add);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        advice.add("The instances are still running, and Incus answers again when they need less memory.");
        load.largestInstances().ifPresent(advice::add);
        advice.add("Wait, or end a build in one of them.");
        // A plain stop waits for a shutdown that an instance swapped out may not manage (#3902)
        advice.add("'isx stop --force <name>' stops a whole instance at once: it keeps its disk, but unsaved work in its memory is lost.");
        advice.add("Only if this does not clear: 'isx vm restart' stops every running instance.");
        return new Finding(reachable ? Status.WARN : Status.FAIL, OVERLOADED, String.join("\n", advice), null, true);
    }

    /** Long enough apart for two readings of the swap counters to give a rate. */
    private static final long SWAP_SAMPLE_MILLIS = 1000;

    static boolean isOverload(Finding f) {
        return f.label().equals(OVERLOADED);
    }

    /**
     * {@code f} with an offered VM restart turned into advice: while the VM is short of memory its
     * instances still work, and an update can wait for them.
     */
    static Finding restartLater(Finding f) {
        if (!offersVmRestart(List.of(f))) return f;
        return new Finding(f.status(), f.label(), f.detail(),
                new Remediation("Run 'isx vm restart' when you can stop the running instances", false, null), f.laidOut());
    }

    private Finding checkForwarderLeak() {
        return forwarderLeakFinding(VmManager.vsockForwarderConnectionCount(),
                VmAgentClient::socatCount, VmAgentClient::ping);
    }

    /**
     * Turns the launcher's relay count and the guest's forwarder count into the forwarder finding, and
     * picks its fix: the no-reboot forwarder restart when the leak is in the forwarder (or cannot be
     * located) and the agent answers, a VM restart otherwise. Each agent round trip is spent only
     * when it can change the finding: {@code guest} is asked only when the host count reports a
     * leak or cannot be measured, and {@code agentAnswers} only when {@code guest} did not answer,
     * since a guest count already came back over the agent lane (#1214).
     */
    static Finding forwarderLeakFinding(int host, Supplier<OptionalInt> guest, BooleanSupplier agentAnswers) {
        var base = forwarderFinding(host);
        if (host < 0) {
            // No host count: the guest's is the only leak signal left, so it is shown.
            var guestCount = guest.get();
            return guestCount.isEmpty() ? base
                    : Finding.ok(base.label(), base.detail() + " (in-guest forwarder: " + guestCount.getAsInt() + ")");
        }
        if (base.status() == Status.OK) return base;

        var guestCount = guest.get();
        if (guestCount.isEmpty()) {
            // The leak cannot be located: the forwarder restart is worth trying if the agent answers.
            return agentAnswers.getAsBoolean() ? offerForwarderRestart(base, base.detail()) : base;
        }
        var layer = VmManager.leakLayer(host, guestCount.getAsInt());
        var detail = base.detail() + " (in-guest forwarder: " + guestCount.getAsInt() + ") — " + layer.description;
        return layer == VmManager.LeakLayer.FORWARDER
                ? offerForwarderRestart(base, detail)
                : new Finding(base.status(), base.label(), detail, base.remediation());
    }

    /**
     * Lazy holder so {@code DoctorCommand.<clinit>} does not pull {@link VmAgentClient} into the
     * Linux native image; still one instance so {@link #incusReachableFinding} can tell when the
     * forwarder finding offers it.
     */
    private static final class MacForwarderFix {
        static final Remediation RESTART = new Remediation(
                "Restart the forwarder in the VM, without a reboot, so the running instances keep running",
                false, DoctorCommand::restartForwarderViaAgent);
    }

    private static Finding offerForwarderRestart(Finding base, String detail) {
        return Finding.warn(base.label(), detail, MacForwarderFix.RESTART);
    }

    private Finding checkApplianceVersion(boolean restartOffered) {
        var running = VmManager.runningApplianceVersion();
        return applianceFinding(running, running == null ? null : VmManager.applianceSkew(running), restartOffered);
    }

    /**
     * The running appliance against the installed one. When {@code restartOffered}, an earlier
     * finding already offers the VM restart, which applies the appliance too, so this one offers
     * none of its own.
     */
    static Finding applianceFinding(String running, VmManager.ApplianceSkew skew, boolean restartOffered) {
        if (running == null) return Finding.ok("Appliance version", "(unknown)");
        if (skew == null) return Finding.ok("Appliance version", running);
        var detail = "running " + running + ", installed " + skew.installed();
        if (restartOffered) {
            return Finding.warn("Appliance outdated", detail + "; the VM restart offered above applies it too", null);
        }
        return Finding.warn("Appliance outdated", detail,
                new Remediation("Restart the VM to apply appliance " + skew.installed()
                        + ", which stops the running instances", true, RESTART_VM));
    }

    /**
     * Whether the VM runs the installed {@code isx-vm}, as {@code check} found. When
     * {@code restartOffered}, an earlier finding already offers the VM restart, which starts the
     * installed launcher too, so this one offers none of its own.
     */
    static Finding launcherFinding(VmManager.LauncherCheck check, boolean restartOffered) {
        if (check.state() == VmManager.LauncherState.CURRENT) return Finding.ok("VM launcher", "the installed isx-vm");
        // A note, not a pass: "no isx-vm is installed" with a check mark reads as healthy.
        if (check.state() == VmManager.LauncherState.UNKNOWN) return Finding.note("VM launcher", "(unknown: " + check.why() + ")");
        // Not "an install replaced it": with two installs of isx, the other one may have started it.
        var skew = check.skew();
        var detail = skew.running().equals(skew.installed())
                ? "started from an earlier build of " + skew.running()
                : "started from " + skew.running() + ", not the isx-vm this isx starts, " + skew.installed();
        if (restartOffered) {
            return Finding.warn("VM launcher outdated", detail + "; the VM restart offered above starts the installed one too", null);
        }
        return Finding.warn("VM launcher outdated", detail,
                new Remediation("Restart the VM to use the installed isx-vm, which stops the running instances",
                        true, RESTART_VM));
    }

    private Finding checkVmDiskHeadroom() {
        try {
            var diskImage = Environment.vmDiskImage();
            if (!Files.exists(diskImage)) return Finding.ok("VM disk", "(isx did not find a disk image)");
            var store = Files.getFileStore(diskImage.getParent());
            long usable = store.getUsableSpace();
            long total = store.getTotalSpace();
            if (total == 0) return Finding.ok("VM disk", "(no space info)");
            long usedPct = (total - usable) * 100 / total;
            var detail = String.format("%dMiB free / %dMiB total (%d%% used)",
                    usable / (1024 * 1024), total / (1024 * 1024), usedPct);
            if (usable < 2L * 1024 * 1024 * 1024) {
                return Finding.warn("VM host disk low", detail, null);
            }
            return Finding.ok("VM host disk", detail);
        } catch (Exception e) {
            return Finding.ok("VM disk", "(could not check)");
        }
    }

    private Finding checkRootDiskIntegrity() {
        var diskImage = Environment.vmDiskImage();
        if (!Files.exists(diskImage)) {
            return Finding.ok("Root disk", "(not extracted yet; the next start makes it)");
        }
        var f = validateBtrfsSuperblock(diskImage);
        if (f.status() == Status.FAIL) {
            return new Finding(f.status(), f.label(), f.detail(),
                    new Remediation("Delete the corrupted image, which the next start extracts again", true, () -> {
                        HostFile.delete(diskImage).insideOwnDirectory().ifPresent();
                        HostFile.delete(Environment.vmDiskVersion()).insideOwnDirectory().ifPresent();
                    }));
        }
        return f;
    }

    static Finding validateBtrfsSuperblock(Path diskImage) {
        try {
            VmManager.validateBtrfsMagic(diskImage);
            return Finding.ok("Root disk", "btrfs superblock valid");
        } catch (IOException e) {
            return Finding.fail("Root disk corrupted", e.getMessage(), null);
        }
    }

    private static void restartForwarderViaAgent() {
        if (!VmAgentClient.restartForwarder()) {
            throw new RuntimeException("control agent did not confirm forwarder restart");
        }
    }

    static Finding forwarderFinding(int conns) {
        if (conns < 0) return Finding.ok("vsock forwarder", "(not measurable)");
        if (conns > VmManager.VSOCK_CONN_WARN_THRESHOLD) {
            return Finding.warn("vsock forwarder connections: " + conns,
                    "(high: leaked connections slow down every new one)",
                    // Names no layer: it also stands for a LAUNCHER leak, which the forwarder did not cause.
                    new Remediation("Restart the VM, which releases the leaked vsock connections "
                            + "and stops the running instances", true, RESTART_VM));
        }
        return Finding.ok("vsock forwarder connections: " + conns, "");
    }

    /**
     * The VM restart every macOS finding that needs one offers, one action, so that a later
     * finding sees whether an earlier one offers it already ({@link #offersVmRestart}).
     */
    static final Action RESTART_VM = DoctorCommand::restartVm;

    /**
     * Whether a finding in {@code findings} already offers the VM restart: a second offer would
     * restart the VM, and stop every running instance, twice when both are accepted.
     */
    static boolean offersVmRestart(List<Finding> findings) {
        return findings.stream().anyMatch(f -> f.remediation() != null && f.remediation().action() == RESTART_VM);
    }

    private static void restartVm() {
        // Only macOS checks offer it; the guard keeps the VM's code out of the Linux image, whose
        // analysis cannot tell this action from the others a remediation holds
        if (!Platform.isMacOS()) throw new IllegalStateException("isx runs no VM on Linux");
        try (var ignored = BuildOutput.header("Restarting VM")) {
            if (!VmManager.restart()) throw new RuntimeException("VM failed to start");
        }
    }

    // ---- Layer 4: Proxy ----

    private ProxyHealthCheck.CheckResult proxyHealth;

    private List<Finding> checkProxy() {
        var incus = incus();
        var findings = new ArrayList<Finding>();
        ProxyHealthCheck.CheckResult checked = null;
        boolean infoFailed = false;
        try {
            checked = ProxyHealthCheck.checkWithInfo(incus);
            proxyHealth = checked;
            findings.add(proxyRunningFinding(checked.status()));
        } catch (Exception e) {
            infoFailed = true;
            findings.add(Finding.warn("Proxy running", "(could not check: " + e.getMessage() + ")", null));
        }
        var info = checked == null ? null : checked.info();
        var address = checked == null ? null : checked.address();
        var holder = ProxyService.isInstalled() ? ProxyService.foreignHolder(info) : null;
        var holderFinding = holderFinding(holder);
        if (holderFinding != null) findings.add(holderFinding);
        // Another user's proxy: its drift, auth and callers are theirs, and their remedies,
        // restarting this user's service among them, cannot help (#1570).
        if (holder != null && holder.otherUser()) return findings;
        findings.addAll(checkProxyDrift(incus, info, infoFailed));
        var authFinding = checkProxyAuth(info);
        if (authFinding != null) findings.add(authFinding);
        if (info != null) findings.addAll(checkProxyPlacement(address));
        var config = spawnConfig();
        var dropped = new ArrayList<String>();
        var exposed = exposedHostPortsFinding(config.exposedHostPorts().ports(dropped::add), dropped, info);
        if (exposed != null) findings.add(exposed);
        var confirmed = confirmedCacheFinding(config);
        if (confirmed != null) findings.add(confirmed);
        return findings;
    }

    /**
     * Whether each {@code maven-mirrors:} entry the proxy uses serves an artifact (#2681), asked as
     * the proxy asks it ({@link MavenMirrorProbe}); nothing while config.yaml names none. Every
     * mirror failure falls back to the repository, so without this a mirror that serves nothing
     * is invisible. The mirrors are asked at once, so several that hang cost one time limit.
     */
    private List<Finding> checkMavenMirrors() {
        var mirrors = usedMavenMirrors(spawnConfig());
        if (mirrors.isEmpty()) return List.of();
        var results = new ArrayList<MavenMirrorProbe.Result>();
        try (var client = MavenMirrorProbe.networkClient();
             var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var probe = MavenMirrorProbe.overNetwork(client);
            var asked = mirrors.stream().map(m -> executor.submit(() -> probe.probe(m))).toList();
            for (int i = 0; i < asked.size(); i++) {
                try {
                    results.add(asked.get(i).get());
                } catch (java.util.concurrent.ExecutionException e) {
                    // One mirror's unexpected failure is that mirror's finding, never the end of doctor's run
                    var cause = e.getCause();
                    results.add(new MavenMirrorProbe.Result(mirrors.get(i),
                            MavenMirrorProbe.KNOWN_ARTIFACTS.get(mirrors.get(i).repository().toString()),
                            "the check failed (" + (cause.getMessage() == null ? cause.getClass().getSimpleName()
                                    : dev.incusspawn.util.OutputFormat.oneLine(cause.getMessage())) + ")"));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return mavenMirrorFindings(results);
                }
            }
        }
        return mavenMirrorFindings(results);
    }

    /** The {@code maven-mirrors:} entries the proxy attaches, as {@code isx validate} works them out. */
    static List<dev.incusspawn.config.MavenMirrors.Entry> usedMavenMirrors(SpawnConfig config) {
        var mirrors = config.mavenMirrors().entries(ignored -> {});
        if (mirrors.isEmpty()) return List.of();
        var acrossAccounts = ToolProxyResolver.resolveAcrossAccounts(config, ToolProxyResolver.proxyToolSetups(config));
        var repositories = config.mavenRepositories().cached(
                ToolProxyResolver.repositoryDomainsTaken(config, acrossAccounts), ignored -> {});
        return dev.incusspawn.proxy.CachedRepositoryRules.usedMirrors(repositories, mirrors, acrossAccounts, ignored -> {});
    }

    static List<Finding> mavenMirrorFindings(List<MavenMirrorProbe.Result> results) {
        var findings = new ArrayList<Finding>();
        // One mirror often stands in for both of Central's names: its plain-HTTP note is said once, naming both
        var servedBy = new java.util.LinkedHashMap<dev.incusspawn.config.MavenRepositories.Url, List<String>>();
        for (var result : results) {
            servedBy.computeIfAbsent(result.entry().mirror(), m -> new ArrayList<>()).add(result.entry().repository().toString());
        }
        var notedPlain = new java.util.HashSet<dev.incusspawn.config.MavenRepositories.Url>();
        for (var result : results) {
            var mirror = result.entry().mirror();
            var repository = result.entry().repository();
            if (result.untested()) {
                findings.add(Finding.note("Maven mirror " + mirror + " not checked",
                        "(isx does not know an artifact of " + repository + " to ask the mirror for)"));
            } else if (result.problem() == null) {
                findings.add(Finding.ok("Maven mirror " + mirror, "(serves " + result.artifact() + " for " + repository + ")"));
            } else {
                findings.add(Finding.warn("Maven mirror " + mirror + " does not work",
                        "(asked for " + result.artifact() + ": " + result.problem()
                                + ". Builds still pass, since the proxy asks " + repository + " instead)",
                        new Remediation("Check that the mirror runs and serves " + repository
                                + ", or remove it from maven-mirrors: in config.yaml", false, null)));
            }
            // The person's choice (#3188), said aloud: on loopback there is no network path to trust
            if (!mirror.tls() && !mirror.host().equals("localhost") && notedPlain.add(mirror)) {
                findings.add(Finding.note("Maven mirror " + mirror + " uses plain HTTP",
                        "(a build that fetches an artifact from it first trusts every network between the host and "
                                + mirror.host() + ", until " + String.join(" or ", servedBy.get(mirror))
                                + " confirms the copy at its next use)"));
            }
        }
        return findings;
    }

    /**
     * What {@code confirmed-cache:} keeps on this host (#2518), as information, or null while it
     * lists no domain: the domains, what their copies take and where, since private content may be
     * among them. A domain the proxy drops warns with why.
     */
    static Finding confirmedCacheFinding(SpawnConfig config) {
        var dropped = new ArrayList<String>();
        var domains = dev.incusspawn.proxy.ToolProxyResolver.servedConfirmedCacheDomains(config,
                dev.incusspawn.proxy.ToolProxyResolver.resolveAcrossAccounts(config,
                        dev.incusspawn.proxy.ToolProxyResolver.proxyToolSetups(config)), dropped::add);
        var maxSize = config.confirmedCache().maxSize(dropped::add);
        if (domains.isEmpty() && dropped.isEmpty()) return null;
        var dir = dev.incusspawn.Environment.confirmedCacheDir();
        return confirmedCacheFinding(domains, dropped, maxSize, storedBytes(dir), dir);
    }

    static Finding confirmedCacheFinding(List<String> domains, List<String> dropped, long maxSize, long stored, Path dir) {
        if (!dropped.isEmpty()) {
            return Finding.warn("Confirmed cache", String.join("; ", dropped),
                    new Remediation("Correct confirmed-cache: in config.yaml as the details say", false, null));
        }
        return Finding.note("Confirmed cache", String.join(", ", domains) + ": "
                + dev.incusspawn.util.MemorySize.shown(stored) + " of at most " + dev.incusspawn.util.MemorySize.shown(maxSize)
                + " in " + dir + ", private downloads included. Each is served only when upstream answers 304. 'isx clean cache' removes them");
    }

    /** The bytes the files under {@code dir} take, 0 when it is missing or cannot be read. */
    private static long storedBytes(Path dir) {
        if (!java.nio.file.Files.isDirectory(dir)) return 0;
        var total = new java.util.concurrent.atomic.AtomicLong();
        try {
            // The proxy's eviction removes object directories meanwhile: one gone is skipped, never the whole count
            java.nio.file.Files.walkFileTree(dir, new java.nio.file.SimpleFileVisitor<>() {
                @Override
                public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) {
                    if (attrs.isRegularFile()) total.addAndGet(attrs.size());
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult visitFileFailed(Path file, java.io.IOException gone) {
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        } catch (java.io.IOException e) {
            return 0;
        }
        return total.get();
    }

    /**
     * What {@code exposed-host-ports:} hands every instance (#2117), as information, or null while
     * it lists none. A port the proxy could not bind warns: instances reach whatever holds it on
     * the proxy's address, never this host's loopback, and the proxy cannot tell which it is.
     * A port the config lists but isx refuses ({@code dropped}: a quoted, reserved or repeated
     * one) warns with why, since this is where a user looks when one does not answer.
     */
    static Finding exposedHostPortsFinding(List<Integer> ports, List<String> dropped, ProxyHealthCheck.ProxyInfo info) {
        if (ports.isEmpty() && dropped.isEmpty()) return null;
        // Said beside the rest, never instead of it: a held port still warns while another is refused
        var refused = dropped.isEmpty() ? "" : "; " + String.join("; ", dropped);
        var unbound = info == null ? List.<Integer>of()
                : info.unboundHostPorts().stream().filter(ports::contains).sorted().toList();
        if (!unbound.isEmpty()) {
            var held = unbound.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(", "));
            return Finding.warn("Exposed host ports",
                    held + " could not be bound on the proxy's address: instances reach whatever holds it, not loopback"
                            + refused,
                    new Remediation("See why in the proxy's log; if a service holds it on every address, bind it to"
                            + " loopback only or stop it, then run 'isx proxy restart'",
                            false, null));
        }
        if (!dropped.isEmpty()) {
            return Finding.warn("Exposed host ports", refused.substring(2),
                    new Remediation("List each port once, as a number, and leave out the ports isx serves (443, 18443, 18080, 53)",
                            false, null));
        }
        var listed = ports.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(", "));
        if (info == null) {
            return Finding.note("Exposed host ports", listed + " at " + dev.incusspawn.config.ExposedHostPorts.HOST_NAME
                    + ", relayed once the proxy runs");
        }
        return Finding.note("Exposed host ports", listed + " at " + dev.incusspawn.config.ExposedHostPorts.HOST_NAME
                + ", reachable from every instance with network");
    }

    /**
     * The proxy answering is not the active service's (#1570): the service cannot bind while it
     * holds the ports. Another user's fails, since instances then reach that user's CA and
     * credentials; an orphan of this user's warns.
     */
    static Finding holderFinding(ProxyHolder holder) {
        if (holder == null) return null;
        var detail = "(" + holder.describe() + " holds the ports, not the proxy service)";
        var remediation = new Remediation(holder.remedy(), false, null);
        return holder.otherUser()
                ? Finding.fail("Proxy ownership", detail, remediation)
                : Finding.warn("Proxy ownership", detail, remediation);
    }

    private static List<Finding> checkProxyPlacement(String healthAddress) {
        try {
            return placementFindings(ProxyActivity.fetch(healthAddress), Platform.isMacOS(), java.time.Instant.now());
        } catch (ProxyActivity.Unavailable e) {
            // A proxy that is down or predates /activity is reported by the checks above
            return List.of();
        }
    }

    /** How long after its last 429 a domain still counts as rate limiting in {@link #placementFindings}. */
    static final java.time.Duration RECENT_THROTTLE = java.time.Duration.ofMinutes(30);

    /** How long an address miss with no traffic placed since keeps {@link #placementFindings} failing. */
    static final java.time.Duration RECENT_ADDRESS_MISS = java.time.Duration.ofMinutes(10);

    /**
     * Whether the proxy can tell its callers apart (#1586), from its host-only {@code /activity}:
     * nothing when it can, as for every other healthy check. #1582 served every macOS instance
     * the defaults for a year while the proxy reported itself healthy.
     */
    static List<Finding> placementFindings(ProxyActivity activity, boolean macOS, java.time.Instant now) {
        var findings = new ArrayList<Finding>();
        var placement = activity.placement();
        var unplaced = placement.unplacedRunning();
        if (placement.registryStale()) {
            findings.add(Finding.warn("Proxy instance listing", "(its last listing of the instances failed or has not answered."
                            + " Until one succeeds, it refuses every credential proof after a failure, and every new or renewed one while it waits)",
                    new Remediation("Check that Incus answers, then read 'isx proxy logs'", false, null)));
        }
        if (placement.refusedAddressMisses() > 0 && !unplaced.isEmpty()) {
            // The misses never go down and an idle instance is unplaced too. #1582's signature is a
            // recent miss with no traffic placed since; anything else may have been a transient miss
            var lastMiss = placement.lastAddressMissAt();
            var failing = lastMiss != null && lastMiss.isAfter(now.minus(RECENT_ADDRESS_MISS))
                    && activity.instances().values().stream().map(i -> i.traffic().total().lastActivityAt())
                            .noneMatch(at -> at != null && at.isAfter(lastMiss));
            var names = OutputFormat.andList(unplaced.stream().map(OutputFormat::oneLine).toList());
            var one = unplaced.size() == 1;
            var misses = placement.refusedAddressMisses() + " proof(s) came from an address that is no instance since the proxy started"
                    + (lastMiss == null ? "" : ", the last "
                            + Math.max(0, java.time.Duration.between(lastMiss, now).toMinutes()) + " min ago");
            var detail = (failing
                    ? "(the proxy cannot tell " + unplaced.size() + " running instance" + (one ? "" : "s")
                            + " apart; credentials are not injected: " + misses + ", and no instance has had traffic"
                            + " attributed since: " + names + (one ? " is" : " are") + " running"
                    : "(" + misses + ", and no traffic is attributed to " + names
                            + "; if one of them is in use, the proxy cannot tell it apart")
                    + (macOS ? ". On macOS the appliance's NAT hides each instance's address" : "") + ")";
            var remediation = new Remediation("Restart the proxy with 'isx proxy restart' on the host; if it happens again, report it with"
                    + " 'isx proxy logs'", false, null);
            findings.add(new Finding(failing ? Status.FAIL : Status.WARN, "Proxy caller placement", detail, remediation));
        }
        var limited = activity.throttled().entrySet().stream()
                .filter(e -> e.getValue().lastAt().isAfter(now.minus(RECENT_THROTTLE)))
                .sorted(Map.Entry.comparingByKey()).toList();
        if (!limited.isEmpty()) {
            var domains = OutputFormat.andList(limited.stream().map(e -> OutputFormat.oneLine(e.getKey())
                    + (e.getValue().refusing() ? " (refusing at its last answer)" : "")).toList());
            var refusals = limited.stream().mapToLong(e -> e.getValue().refusals()).sum();
            var unconfirmed = limited.stream().mapToLong(e -> e.getValue().servedUnconfirmed()).sum();
            findings.add(Finding.warn("Upstream rate limit", "(" + domains + " answered 429, too many requests, " + refusals
                    + " time(s) since the proxy started. The limit is upstream's, not isx's: a registry's is on this host's address,"
                    + " a model API's or GitHub's may be the account's. Cached artifacts are still served, "
                    + unconfirmed + " of them unconfirmed)",
                    new Remediation("Wait until upstream allows requests again, or build from another network; 'isx proxy activity'"
                            + " shows the counts", false, null)));
        }
        if (placement.refusedProofs() > 0) {
            findings.add(Finding.warn("Credential proofs", "(" + placement.refusedProofs()
                            + " refused since the proxy started: an instance presented a proof that matches none of its own)",
                    new Remediation("In the instance, open a new login shell. If that does not help, run 'isx shell <name>' and"
                            + " 'isx doctor' inside it, which says whether its template needs a rebuild", false, null)));
        }
        return findings;
    }

    private Finding proxyRunningFinding(ProxyHealthCheck.ProxyStatus status) {
        return switch (status) {
            case RUNNING -> Finding.ok("Proxy running", "");
            case WAITING_FOR_DNS -> Finding.warn("Proxy running", "(waiting for DNS configuration)", null);
            // The missing-binary case is checked first so the `systemctl show` behind
            // failedWithConfigError() is not spent on a diagnosis that ignores it.
            case NOT_RUNNING -> ProxyService.resolveProxyBinaryPath() == null
                    ? missingProxyBinaryFinding()
                    : proxyNotRunningFinding(
                            ProxyService.isInstalled(), ProxyService.failedWithConfigError());
            case STALE_DNS -> Finding.fail("Proxy not running", "(the bridge still sends intercepted domains to it, so instances cannot reach them)",
                    new Remediation("Start the proxy with 'isx proxy start', which restores their network", false, null));
            case STALE_GATEWAY -> staleGatewayFinding(ProxyService.isActive());
        };
    }

    /**
     * Restarts the proxy service and waits for it to answer: a restart counts a unit systemd is
     * still starting as restarted, so only an answer says the remedy worked (#2619).
     */
    static void restartProxyService() throws IOException {
        restartProxyService(ProxyService::restart,
                () -> ProxyService.awaitStarted(ProxyService.configuredStartWaitSeconds()),
                ProxyService::answeringIsTheService, ProxyService::notAnsweringAfterRestart);
    }

    /** {@link #restartProxyService()} with the service's calls given, for tests. */
    static void restartProxyService(BooleanSupplier restart, BooleanSupplier answers,
            BooleanSupplier answeringIsTheService, Supplier<ProxyService.NotAnswering> why) throws IOException {
        // The restart has warned that it did not restart; this adds where to look
        if (!restart.getAsBoolean()) throw new IOException(ProxyService.CHECK_LOGS);
        BuildOutput.stepStart("Waiting for the proxy to answer");
        if (!answers.getAsBoolean()) {
            BuildOutput.stepBreak();
            // The details say where to look; applyOrSuggest shows only the message
            var notAnswering = why.get();
            throw new IOException(String.join(" ", notAnswering.message(), String.join(" ", notAnswering.details())).strip());
        }
        BuildOutput.stepDone();
        // Another proxy on the ports answers for a service that did not come back (#1570); it reports the holder
        if (!answeringIsTheService.getAsBoolean()) throw new IOException("another proxy answers on the service's ports");
    }

    /**
     * The proxy outlived a change of the bridge's address (#919): only a restart rebinds it. A
     * service restart only helps when the service is what runs it, not a foreground proxy.
     */
    static Finding staleGatewayFinding(boolean serviceActive) {
        var detail = "(running, but on an old address of incusbr0 that instances can no longer reach)";
        return Finding.fail("Proxy unreachable", detail, serviceActive
                ? new Remediation("Restart the proxy service", false, DoctorCommand::restartProxyService)
                : new Remediation("Restart the proxy with 'isx proxy stop && isx proxy start'", false, null));
    }

    /**
     * Restarting cannot help when the binary the service runs does not exist, and this is the one
     * state where that happens in practice: a JBang install of `isx` without `isx-proxy`. The
     * remedy text comes from ProxyService so `isx doctor` and `isx proxy start` cannot disagree.
     */
    static Finding missingProxyBinaryFinding() {
        return Finding.fail("Proxy not running",
                "(isx did not find 'isx-proxy' next to 'isx'. The proxy is a program of its own, "
                        + "and 'isx' cannot run it in its place)",
                new Remediation(ProxyService.MISSING_PROXY_REMEDIATION, false, null));
    }

    static Finding proxyNotRunningFinding(boolean installed, boolean configError) {
        if (installed) {
            if (configError) {
                return Finding.fail("Proxy not running",
                        "(the service stopped on a configuration error; 'journalctl --user -u "
                                + Environment.PROXY_SERVICE_NAME + "' shows it. "
                                + "If it names the incus-admin group, log out and back in)",
                        new Remediation("Restart the proxy service once the error is fixed", false,
                                DoctorCommand::restartProxyService));
            }
            return Finding.fail("Proxy not running", "(its service is installed but not running)",
                    new Remediation("Restart the proxy service", false, DoctorCommand::restartProxyService));
        }
        return Finding.fail("Proxy not running", "",
                new Remediation("Start it with 'isx proxy start', or install its service with 'isx init'", false, null));
    }

    private List<Finding> checkProxyDrift(IncusClient incus, ProxyHealthCheck.ProxyInfo info, boolean infoFailed) {
        if (infoFailed) return List.of(Finding.ok("Proxy version", "(could not check)"));
        try {
            if (info == null) return List.of(Finding.ok("Proxy version", "(not checked: the proxy does not answer)"));
            var report = ProxyHealthCheck.assessDrift(info);
            if (report.isEmpty()) {
                return List.of(Finding.ok("Proxy version", "matches CLI"));
            }
            Remediation restart;
            if (report.futileReason() != null) {
                restart = new Remediation(report.futileReason(), false, null);
            } else if (ProxyService.isActive()) {
                restart = new Remediation("Restart the proxy service, which runs the new version", false,
                        () -> ProxyService.reinstallIfChanged(incus, info));
            } else {
                restart = new Remediation("Restart the proxy with 'isx proxy stop && isx proxy start', which runs the new version", false, null);
            }
            var findings = new ArrayList<Finding>();
            for (var drift : report.drifts()) {
                findings.add(Finding.warn("Proxy drift", drift,
                        findings.isEmpty() ? restart : null));
            }
            return findings;
        } catch (Exception e) {
            return List.of(Finding.ok("Proxy version", "(could not check)"));
        }
    }

    private Finding checkProxyAuth(ProxyHealthCheck.ProxyInfo info) {
        if (info == null) return null;
        if (!info.hasAuthError()) return Finding.ok("Proxy auth", "credentials valid");
        var hint = info.authRemediationHint();
        return Finding.fail("Proxy auth", info.authError(),
                new Remediation("Run '" + hint + "'", false,
                        () -> runInteractive(WHITESPACE.split(hint))));
    }

    private static void runInteractive(String... command) {
        var outcome = Subprocess.interactive(List.of(command))
                .unbounded("a remediation the person chose, which may ask them to sign in").wholeTerminal().run();
        int rc = outcome.orThrow(RuntimeException::new).code();
        if (rc != 0) throw new RuntimeException("exited with code " + rc);
    }

    // ---- Layer 5: DNS + bridge plumbing ----

    private List<Finding> checkDnsAndBridge() {
        var findings = new ArrayList<Finding>();
        var incus = incus();
        findings.add(checkBridgeDns(incus));
        if (Platform.isLinux()) {
            // Linux only: on macOS the bridge is in the VM, whose routes the Mac's are not (#1202).
            findings.add(checkBridgeSubnet(incus));
            findings.addAll(checkIptablesRedirect());
        }
        return findings;
    }

    private Finding checkBridgeSubnet(IncusClient incus) {
        try {
            return bridgeSubnetFinding(BridgeSubnetCheck.detect(incus),
                    () -> InitCommand.moveBridgeOffSubnetConflict(incus));
        } catch (Exception e) {
            return Finding.warn("Bridge subnet", "(could not check: " + e.getMessage() + ")", null);
        }
    }

    /**
     * A bridge subnet a host route (typically a VPN's) overlaps sends DNS for the gateway out
     * through that route. The fix {@code move} applies is {@code isx init}'s, narrowed to the
     * bridge and what follows its address (#1203); it detects again when applied, since the
     * routes may have changed while the user read this.
     */
    static Finding bridgeSubnetFinding(BridgeSubnetCheck.ConflictResult result, Action move) {
        if (!result.conflictDetected()) {
            return Finding.ok("Bridge subnet", result.oldSubnet() == null ? "(no IPv4 address)"
                    : "(" + result.oldSubnet() + ", which does not overlap any host route)");
        }
        var detail = "(" + result.oldSubnet() + " overlaps host route: " + result.conflictingRoute() + ")";
        if (result.newSubnet() == null) {
            // The same words as isx init's stop (#3294): what holds the subnets, and what frees one
            var why = new ArrayList<>(BridgeSubnetCheck.noFreeSubnet(result));
            why.add("Free one of them, then re-run 'isx doctor'");
            return Finding.warn("Bridge subnet conflict", detail, new Remediation(String.join(" ", why), false, null));
        }
        return Finding.warn("Bridge subnet conflict", detail, new Remediation(
                "Move the bridge to " + result.newSubnet() + ", migrate instances to it (running ones are"
                        + " stopped and started again), and update the firewall redirect for the new gateway"
                        + " (sudo required)", true, move));
    }

    private Finding checkBridgeDns(IncusClient incus) {
        SpawnConfig config;
        Set<String> allDomains;
        BridgeDns.Status status;
        ProxyHealthCheck.ProxyStatus proxy;
        try {
            config = spawnConfig();
            allDomains = ProxyConfig.bridgeDnsDomains(config);
            status = ProxyConfig.bridgeDnsStatus(incus, config);
            // The proxy check's own answer, so the two findings never disagree about the proxy
            proxy = proxyHealth != null ? proxyHealth.status() : ProxyHealthCheck.check(incus);
        } catch (Exception e) {
            return Finding.warn("Bridge DNS overrides", "(could not check: " + e.getMessage() + ")", null);
        }
        return bridgeDnsFinding(proxy, status, allDomains,
                () -> ProxyConfig.writeBridgeDns(incus(), config));
    }

    /**
     * Overrides only help while the proxy is listening: written without it, they send every
     * intercepted domain to a gateway where nothing answers, which is worse than bypassing it.
     * So with the proxy down this reports nothing to fix (the "Proxy running" finding carries
     * the problem), and with it up, missing overrides are a failure the rewrite repairs (#839),
     * and so are overrides that all point at a gateway the bridge no longer has (#840).
     */
    static Finding bridgeDnsFinding(ProxyHealthCheck.ProxyStatus proxy, BridgeDns.Status status,
                                    Set<String> domains, Action rewrite) {
        if (proxy == ProxyHealthCheck.ProxyStatus.NOT_RUNNING
                || proxy == ProxyHealthCheck.ProxyStatus.STALE_DNS) {
            return Finding.note("Bridge DNS overrides", "(not checked: the proxy is not running)");
        }
        if (proxy == ProxyHealthCheck.ProxyStatus.STALE_GATEWAY) {
            // Rewriting them to the current gateway would only move them to where nothing listens.
            return Finding.note("Bridge DNS overrides", "(not checked: the proxy must be restarted first)");
        }
        if (status.complete()) {
            return Finding.ok("Bridge DNS overrides", "all " + domains.size() + " domains configured");
        }
        var repair = new Remediation("Rewrite bridge DNS overrides", false, rewrite);
        if (status.legacy().isEmpty() && status.missing().size() == domains.size()) {
            return Finding.fail("Bridge DNS overrides",
                    "not set up: instances reach the intercepted domains directly, without the proxy and so without credentials",
                    repair);
        }
        if (status.legacy().isEmpty() && status.stale().size() == domains.size()) {
            return Finding.fail("Bridge DNS overrides", status.describe(), repair);
        }
        return Finding.warn("Bridge DNS overrides incomplete", status.describe(), repair);
    }

    private List<Finding> checkIptablesRedirect() {
        var firewalld = FirewalldCheck.state();
        if (firewalld == FirewalldCheck.State.ACTIVE) {
            return List.of(checkFirewalldRedirect());
        }
        if (UfwCheck.isActive()) {
            var beforeRules = UfwCheck.readBeforeRules();
            return ufwFindings(beforeRules, true, checkUfwRedirect(beforeRules));
        }
        if (FirewalldCheck.isInstalled()) {
            var stopped = firewalldNotRunningFinding(firewalld);
            // A ufw beside it may be the firewall that could not load and disabled itself
            return UfwCheck.isInstalled() ? ufwFindings(UfwCheck.readBeforeRules(), false, stopped) : List.of(stopped);
        }
        if (UfwCheck.isInstalled()) {
            return ufwFindings(UfwCheck.readBeforeRules(), false,
                    Finding.fail("Firewall not running", "(UFW is installed but not enabled)",
                            new Remediation("Enable UFW and re-run 'isx init'", false, null)));
        }
        return List.of(Finding.warn("Firewall redirect", "(not checked: this host does not have firewalld or UFW)", null));
    }

    /**
     * UFW's own finding, after one for a forward block an older {@code isx init} wrote into the
     * comment naming {@code COMMIT} in {@code before.rules} (#1932). ufw cannot load that file and may
     * disable itself, and then {@code isx init} stops before its repair, so the inactive case points
     * at the manual one (#1944).
     */
    static List<Finding> ufwFindings(String beforeRules, boolean active, Finding firewall) {
        if (!UfwCheck.forwardBlockMisplaced(beforeRules)) return List.of(firewall);
        var repair = active
                ? new Remediation("Re-run 'isx init', which moves the block before the COMMIT line", false, null)
                : new Remediation("Remove the block as described in " + CowPoolBacking.MIGRATIONS
                        + "#ufw-forward-rules-written-into-the-stock-commit-comment"
                        + ", then enable UFW and re-run 'isx init'", false, null);
        return List.of(Finding.fail("UFW forward rules",
                "(an older isx wrote them into a comment in /etc/ufw/before.rules, so UFW cannot load its rules)", repair),
                firewall);
    }

    /**
     * An installed firewalld that is not running. One systemd reports {@code failed} is already
     * enabled and may have left its rules in the kernel, so it is restarted rather than enabled (#1654).
     */
    static Finding firewalldNotRunningFinding(FirewalldCheck.State state) {
        if (state == FirewalldCheck.State.FAILED) {
            return Finding.fail("Firewall not running",
                    "(firewalld failed: rules it loaded before failing may remain until the next reboot"
                            + " or reload; see 'systemctl status firewalld')",
                    new Remediation("Restart firewalld ('sudo systemctl restart firewalld'),"
                            + " then re-run 'isx init' if the redirect is missing;"
                            + " if systemd refuses, 'sudo systemctl reset-failed firewalld' first", false, null));
        }
        return Finding.fail("Firewall not running", "(firewalld is installed but not running)",
                new Remediation("Enable firewalld and re-run 'isx init'", false, null));
    }

    /**
     * firewalld lets only root read its direct rules on a server or cloud Fedora, so a user without
     * a sudo that asks for nothing just now cannot check them: a note, as nothing is known to be wrong (#1441).
     */
    static Finding directRulesUnreadable() {
        return Finding.note("Firewall PREROUTING redirect",
                "(not checked: could not read firewalld's direct rules, which a server Fedora shows only to root;"
                        + " 'sudo firewall-cmd --direct --get-all-rules' lists them)");
    }

    private Finding checkFirewalldRedirect() {
        try {
            var output = FirewalldCheck.readDirectRules();
            if (output == null) return directRulesUnreadable();
            var gatewayIp = ProxyConfig.resolveGatewayIp(incus());
            if (isPreRoutingRulePresent(output, ProxyConfig.DEFAULT_MITM_PORT, gatewayIp)) {
                return Finding.ok("Firewall PREROUTING redirect (firewalld)", "443 -> " + ProxyConfig.DEFAULT_MITM_PORT);
            }
            var staleIp = FirewalldCheck.extractRedirectGatewayIp(output, ProxyConfig.DEFAULT_MITM_PORT);
            if (staleIp != null) {
                return Finding.fail("Firewall PREROUTING redirect",
                        "rule points to stale gateway " + staleIp + " (current: " + gatewayIp + ")",
                        new Remediation("Run 'isx init' again, which updates the rule", false, null));
            }
            return Finding.fail("Firewall PREROUTING redirect", "rule not found",
                    new Remediation("Run 'isx init' again, which adds the rule", false, null));
        } catch (Exception e) {
            return Finding.warn("Firewall PREROUTING redirect", "(check failed: " + e.getMessage() + ")", null);
        }
    }

    private Finding checkUfwRedirect(String beforeRules) {
        try {
            var gatewayIp = ProxyConfig.resolveGatewayIp(incus());
            if (beforeRules.isEmpty()) {
                return Finding.warn("Firewall PREROUTING redirect", "(could not read /etc/ufw/before.rules)", null);
            }
            if (UfwCheck.hasPreRoutingRedirect(beforeRules, ProxyConfig.DEFAULT_MITM_PORT, gatewayIp)) {
                return Finding.ok("Firewall PREROUTING redirect (UFW)", "443 -> " + ProxyConfig.DEFAULT_MITM_PORT);
            }
            var staleIp = UfwCheck.extractRedirectGatewayIp(beforeRules, ProxyConfig.DEFAULT_MITM_PORT);
            if (staleIp != null) {
                return Finding.fail("Firewall PREROUTING redirect",
                        "rule points to stale gateway " + staleIp + " (current: " + gatewayIp + ")",
                        new Remediation("Run 'isx init' again, which updates the rule", false, null));
            }
            return Finding.fail("Firewall PREROUTING redirect", "rule not found in /etc/ufw/before.rules",
                    new Remediation("Run 'isx init' again, which adds the rule", false, null));
        } catch (Exception e) {
            return Finding.warn("Firewall PREROUTING redirect", "(check failed: " + e.getMessage() + ")", null);
        }
    }

    static boolean isPreRoutingRulePresent(String firewalldOutput, int mitmPort, String gatewayIp) {
        return FirewalldCheck.isPreRoutingRulePresent(firewalldOutput, mitmPort, gatewayIp);
    }

    // ---- Layer 5b: Instance subnet consistency ----

    /**
     * Instances pinned to an account that is no longer configured.
     *
     * <p>Worth a check of its own because the failure is silent from the host's side: the
     * proxy fails those requests closed rather than serving another account, so the user sees
     * a container that stopped working with no local symptom. There is no auto-fix -- only the
     * user knows whether the account was renamed or the instance should follow the default.
     */
    private Finding checkInstanceAccounts() {
        try {
            var config = spawnConfig();
            var dangling = new ArrayList<String>();
            var refused = new ArrayList<String>();
            var setups = AccountSelection.namespaceSetups(config);
            // Reuse doctor's cached recursion=1 listing rather than fetching it again.
            for (var entry : InstanceRegistry.accountStates(instanceListing()).entrySet()) {
                var state = entry.getValue();
                try {
                    AccountSelection.validate(config, state.pins(), setups);
                } catch (AccountResolver.UnknownAccountException e) {
                    dangling.add(entry.getKey() + " (" + e.namespace() + "=" + e.accountName() + ")");
                    continue;
                }
                // What the proxy refuses: an account the instance was not built for -- most
                // often the global default it follows, since moved to another Claude auth mode.
                var mismatches = AccountSelection.servingMismatches(config, setups, entry.getKey(),
                        state.pins(), state.bakedIdentities());
                if (!mismatches.isEmpty()) {
                    refused.add(entry.getKey() + " (" + String.join(", ", mismatches.keySet()) + ")");
                }
            }
            if (dangling.isEmpty() && refused.isEmpty()) {
                return Finding.ok("Instance credential accounts", "(all resolve)");
            }
            var problems = new ArrayList<String>();
            if (!dangling.isEmpty()) {
                problems.add(dangling.size() + " pinned to a missing account: " + String.join(", ", dangling));
            }
            if (!refused.isEmpty()) {
                problems.add(refused.size() + (refused.size() == 1 ? " has its" : " have their")
                        + " requests refused, since each has an account of another kind than the one its template was built for: "
                        + String.join(", ", refused));
            }
            return Finding.fail("Instance credential accounts", "(" + String.join("; ", problems) + ")",
                    new Remediation("'isx account show <instance>' says why and what to pin it to;"
                            + " re-point with 'isx account set <instance> <ns>=<account>'", false, null));
        } catch (Exception e) {
            return Finding.warn("Instance credential accounts",
                    "(could not check: " + e.getMessage() + ")", null);
        }
    }

    /**
     * The SSH Host entries that run an isx no longer there, as after isx moved from one install
     * channel to another (#2916), or null when there are none. Reported only: the next instance
     * isx starts rewrites every entry, so doctor changes nothing.
     *
     * @param missing each entry's Host alias, with the isx path it runs
     * @param isx the isx a start points them at, {@code SshKeyManager.isxPath()}: when it is not
     *     there either, a start repoints nothing, so the advice is to put isx on the {@code PATH}
     */
    static Finding sshEntryFinding(java.util.Map<String, String> missing, String isx) {
        if (missing.isEmpty()) return null;
        var paths = String.join(", ", new java.util.LinkedHashSet<>(missing.values()));
        var advice = dev.incusspawn.ssh.SshKeyManager.isRunnable(isx)
                ? "The next instance with SSH that isx starts or restarts points every such entry at " + isx
                        + "; 'isx start <name>' on a stopped one does it"
                : "No isx is on the PATH, so a start does not repoint them: put isx on the PATH,"
                        + " then start or restart an instance with SSH";
        return Finding.warn("SSH entries of instances",
                "('ssh' fails for " + String.join(", ", missing.keySet()) + ", since "
                        + (missing.size() == 1 ? "its entry runs" : "their entries run")
                        + " an isx that is not there: " + paths + ")",
                new Remediation(advice, false, null));
    }

    /**
     * A warning for each MCP client whose {@code isx} entry runs a program that is not there, as
     * after isx moved from one install channel to another (#3563). Reported only: the entry is in
     * the client's settings, which a person has it change with {@code isx mcp register}.
     */
    static List<Finding> mcpEntryFindings(List<McpEntryProbe.Gone> gone) {
        return gone.stream().map(entry -> Finding.warn("isx mcp in " + entry.client().label,
                "(" + entry.client().label + " cannot start it: its entry in " + entry.file() + " runs "
                        + entry.missing() + ", which is not there)",
                new Remediation((entry.outranks() ? "Remove the 'isx' entry from " + entry.file() + ", then run '" : "Run '")
                        + entry.client().registerCommand() + "', then start a new "
                        + entry.client().label + " session", false, null))).toList();
    }

    /**
     * isx's SSH private key when this user cannot read it, as a {@code sudo isx} leaves it, or null
     * when it can or there is none. Every instance accepts the key's public half, so ssh to each
     * one fails with {@code Permission denied} until the key is the user's again (#3075).
     *
     * @param unreadable {@code SshKeyManager.unreadableKey()}
     */
    static Finding sshKeyFinding(java.nio.file.Path unreadable) {
        if (unreadable == null) return null;
        return Finding.warn("SSH key unreadable",
                "('ssh' fails for every instance, since isx cannot read its key " + unreadable + ")",
                new Remediation(dev.incusspawn.ssh.SshKeyManager.unreadableKeyAdvice(), false, null));
    }

    /** Whether the host's Tailscale is ready to serve each {@code rex} instance's Rex (#3423). */
    List<Finding> checkRexTailscale() {
        var rex = spawnConfig().rex();
        if (rex.tailscale() == dev.incusspawn.config.RexConfig.Tailscale.OFF) return List.of();
        List<InstanceRegistry.RexTarget> instances;
        try {
            instances = InstanceRegistry.rexInstances(instanceListing());
        } catch (RuntimeException e) {
            instances = null;
        }
        Optional<dev.incusspawn.incus.CidrUtils.Cidr> subnet;
        try {
            // Read only where the check can speak, so a host that uses neither pays nothing
            subnet = instances == null || instances.isEmpty() && rex.tailscale() != dev.incusspawn.config.RexConfig.Tailscale.ON
                    ? Optional.empty() : BridgeAddress.read(incus()).map(BridgeAddress::subnet);
        } catch (RuntimeException e) {
            subnet = Optional.empty();
        }
        return RexTailscaleCheck.findings(rex, Platform.isMacOS(), tailscale(), instances, subnet,
                () -> dev.incusspawn.tailscale.TailscaleInstall.onHost(Platform.isMacOS()));
    }

    /** The host's Tailscale; a test answers it from a fake. */
    dev.incusspawn.tailscale.TailscaleClient tailscale() {
        return dev.incusspawn.tailscale.TailscaleClient.forHost();
    }

    private Finding checkInstanceSubnets() {
        try {
            var incus = incus();
            var stale = InstanceNetwork.findStaleSubnetInstances(incus);
            if (stale.isEmpty()) {
                return Finding.ok("Instance network config", "(all on current subnet)");
            }
            var names = stale.size() <= 3
                    ? String.join(", ", stale)
                    : stale.get(0) + ", " + stale.get(1) + " + " + (stale.size() - 2) + " more";
            return Finding.fail("Instance network config",
                    "(" + stale.size() + " on an old subnet of the bridge: " + names + ")",
                    new Remediation("Move every instance to the bridge's current subnet,"
                            + " which restarts the running ones",
                            false,
                            () -> {
                                var incusClient = incus();
                                var migrated = InstanceNetwork.migrateAllInstancesToNewSubnet(
                                        incusClient);
                                BuildOutput.stepNote(format(migrated == 1 ? "Migrated %s instance." : "Migrated %s instances.",
                                        number(migrated)));
                                var remaining = InstanceNetwork.findStaleSubnetInstances(
                                        incusClient);
                                if (!remaining.isEmpty()) {
                                    BuildOutput.warn(format("%s instance(s) could not be migrated: %s",
                                            number(remaining.size()), line(String.join(", ", remaining))));
                                }
                            }));
        } catch (Exception e) {
            return Finding.warn("Instance network config",
                    "(could not check: " + e.getMessage() + ")", null);
        }
    }

    // ---- Layer 6: Templates ----

    /**
     * One warning per way a coordinator template's {@code coordinator.control-over} and {@code mcp.yaml}
     * disagree (#1812), with the same remedy {@code isx branch} and {@code isx mcp} give. Only for a
     * trusted definition whose own {@code coordinator:} says anything, since that layer decides its
     * scope alone, so a chain is reported once. Then one per coordinator instance in
     * {@code listing} (null when Incus cannot be asked) that controls no template, which covers
     * one branched with {@code --mcp-client} from a template that says nothing.
     */
    static List<Finding> mcpClientFindings(Map<String, ImageDef> defs, io.hyperfoil.tools.jjq.value.JqValue listing) {
        var byName = listing == null ? Map.<String, io.hyperfoil.tools.jjq.value.JqValue>of()
                : dev.incusspawn.proxy.InstanceRegistry.configsByName(listing);
        var callers = byName.entrySet().stream()
                .filter(e -> Metadata.isMcpCallerGrant(e.getValue().pathText(Metadata.MCP_CALLER, null)))
                .map(Map.Entry::getKey).sorted().toList();
        var coordinators = defs.values().stream()
                .filter(def -> def.getCoordinator() != null && def.getProjectRoot() == null && declaresScope(def, defs))
                .map(ImageDef::getName).sorted().toList();
        if (coordinators.isEmpty() && callers.isEmpty()) return List.of();
        List<String> approved;
        try {
            approved = McpConfig.load().templates();
        } catch (McpConfig.Invalid e) {
            return List.of(Finding.warn("MCP policy", OutputFormat.oneLine(e.getMessage()), null));
        }
        var findings = new ArrayList<Finding>();
        for (var name : coordinators) {
            for (var mismatch : McpScope.coordinator(name, null, defs, approved).mismatches()) {
                findings.add(Finding.warn("Coordinator template " + name, mismatch, null));
            }
        }
        for (var name : callers) {
            var lineage = dev.incusspawn.proxy.InstanceRegistry.lineageOf(byName.get(name), byName);
            var scope = McpScope.coordinator(lineage, defs, approved);
            if (scope.templates().isEmpty()) {
                findings.add(Finding.warn("Coordinator " + OutputFormat.oneLine(name),
                        "does not control any template, so isx releases its workers when it next connects. "
                                + String.join(" ", scope.mismatches()), null));
            }
        }
        return findings;
    }

    /**
     * One finding per built template in {@code listing} with no definition in {@code defs}
     * (#2057), which isx build refuses: a WARN when its file was renamed or is gone, a NOTE when
     * it is only loaded elsewhere, such as another project's.
     */
    static List<Finding> missingDefinitionFindings(JqValue listing, Map<String, ImageDef> defs) {
        var findings = new ArrayList<Finding>();
        for (var i : InstanceListing.collectEntries(listing)) {
            if (!Metadata.TYPE_BASE.equals(i.type()) || i.name().endsWith(BuildCommand.REBUILDING_SUFFIX)) continue;
            var why = MissingDefinition.of(i.name(), i.buildSourceJson(), defs);
            if (why == null) continue;
            var label = "Template " + OutputFormat.oneLine(i.name()) + " has no definition here";
            var detail = why.reason() + ". " + why.advice();
            findings.add(why.kind() == MissingDefinition.Kind.OUT_OF_SCOPE
                    ? Finding.note(label, detail) : Finding.warn(label, detail, null));
        }
        return findings;
    }

    /** Whether {@code def}'s own {@code coordinator:} says anything, so it decides its chain's scope alone. */
    private static boolean declaresScope(ImageDef def, Map<String, ImageDef> defs) {
        return ImageDef.coordinatorLayer(def, defs) == def;
    }

    /** Every instance's config, asked of Incus once per run: the template and base-image checks share it. */
    private io.hyperfoil.tools.jjq.value.JqValue instanceListing() {
        if (instanceListing == null) instanceListing = incus().listJsonConfig();
        return instanceListing;
    }

    private io.hyperfoil.tools.jjq.value.JqValue instanceListing;
    private SpawnConfig spawnConfig;

    private SpawnConfig spawnConfig() {
        if (spawnConfig == null) spawnConfig = SpawnConfig.load();
        return spawnConfig;
    }

    private List<Map<String, String>> instanceList() {
        var listing = instanceListing();
        var result = new ArrayList<Map<String, String>>();
        if (listing == null || !listing.isArray()) return result;
        for (var inst : listing.asList()) {
            var config = inst.path("config");
            result.add(Map.of(
                    "name", inst.pathText("name", ""),
                    "status", inst.pathText("status", ""),
                    "type", inst.pathText("type", ""),
                    "isx-type", config.pathText(Metadata.TYPE, "")
            ));
        }
        return result;
    }

    private List<Finding> checkTemplates() {
        var findings = new ArrayList<Finding>();
        var load = loadImageDefs();
        if (load.loaded() == null) {
            findings.add(Finding.warn("Templates", "(could not check: " + load.errorMessage() + ")", null));
            return findings;
        }
        try {
            var incus = incus();
            var caTrust = CertificateAuthority.CaTrust.snapshot();
            var currentVersion = BuildInfo.instance().version();
            var loaded = load.loaded();
            var allDefs = loaded.defs();

            // Same-directory collisions are always a mistake and make builds ambiguous;
            // cross-layer overrides are intentional but surfacing them explains the
            // "built image doesn't match the file I'm editing" confusion.
            addDefinitionFindings(findings, loaded.conflicts(), loaded.overrides());
            var toolLoader = RuntimeServices.toolDefLoader();
            addDefinitionFindings(findings, toolLoader.conflicts(), toolLoader.overrides());
            // The trusted layers isx mcp reads, not the working directory's
            io.hyperfoil.tools.jjq.value.JqValue listing;
            try {
                listing = instanceListing();
            } catch (RuntimeException e) {
                listing = null; // the coordinator templates are still checked
            }
            findings.addAll(mcpClientFindings(ImageDef.loadTrusted(), listing));
            if (listing != null) findings.addAll(missingDefinitionFindings(listing, allDefs));

            Map<String, io.hyperfoil.tools.jjq.value.JqValue> byName = null;
            if (listing != null && listing.isArray()) {
                byName = new java.util.HashMap<>();
                for (var entry : listing.asList()) {
                    var entryName = entry.pathText("name", "");
                    if (!entryName.isEmpty()) byName.put(entryName, entry);
                }
            }

            int builtCount = 0;
            for (var name : allDefs.keySet()) {
                String caFingerprint;
                String buildVersion;
                if (byName != null) {
                    var inst = byName.get(name);
                    if (inst == null) continue;
                    var config = inst.path("config");
                    caFingerprint = config.pathText(Metadata.CA_FINGERPRINT, "");
                    buildVersion = config.pathText(Metadata.BUILD_VERSION, "");
                } else {
                    if (!incus.exists(name)) continue;
                    caFingerprint = incus.configGet(name, Metadata.CA_FINGERPRINT);
                    buildVersion = incus.configGet(name, Metadata.BUILD_VERSION);
                }
                builtCount++;

                switch (caTrust.classify(caFingerprint)) {
                    // Instances self-repair on first use, so a rebuild only refreshes the
                    // template's own baked copy — informational, not something to act on.
                    case REPAIRABLE -> findings.add(Finding.warn(
                            "Template " + name + " has the pre-upgrade CA cert",
                            "isx fixes its instances automatically, each the first time isx starts it", null));
                    case FOREIGN -> findings.add(Finding.warn(
                            "Template " + name + " CA mismatch", "it was built to trust another CA than the one isx uses now",
                            new Remediation("Rebuild it with 'isx build " + name + "'", false, null)));
                    default -> { }
                }

                if (!buildVersion.isEmpty() && !buildVersion.equals(currentVersion)) {
                    findings.add(Finding.warn("Template " + name + " built with " + buildVersion,
                            "(current: " + currentVersion + ")", null));
                }
            }

            if (findings.isEmpty() && builtCount > 0) {
                findings.add(Finding.ok("Templates", builtCount + " checked, all current"));
            }
        } catch (Exception e) {
            findings.add(Finding.warn("Templates", "(could not check: " + e.getMessage() + ")", null));
        }
        return findings;
    }

    /** Layer 6b: templates and instances on an older base image than a rebuild would use (#1657). */
    private List<Finding> checkBaseImages() {
        var load = loadImageDefs();
        if (load.loaded() == null) return List.of(); // checkTemplates reports why
        try {
            return baseImageFindings(instanceListing(), load.loaded().defs());
        } catch (Exception e) {
            return List.of(Finding.warn("Base images", "(could not check: " + e.getMessage() + ")", null));
        }
    }

    /**
     * One finding per release a rebuild would move to, naming the templates on an older one, the
     * projects and instances branched from them, and what to run, parents first. It is a NOTE,
     * or a WARN when a member lacks a known fix that rebuild would bring ({@link
     * BaseImageAge#KNOWN_FIXES}): the network watchdog of releases before fedora-44-20261009
     * restarted networkd every 30 s for weeks, unnoticed. Another NOTE lists those whose release
     * Incus did not record, or that does not compare.
     */
    static List<Finding> baseImageFindings(JqValue listing, Map<String, ImageDef> defs) {
        // By the release a rebuild would use, each in the listing's order. A project template is
        // a copy of its parent, so it moves by being created again, as an instance by a new branch.
        // Templates are keyed by their definition, which is what isx build takes.
        record Template(String name, String definition, String tag) {}
        // Which members lack each known fix a rebuild would bring: what makes the finding a WARN
        record Older(List<Template> templates, List<String> projects, List<String> instances, Set<String> parents,
                     Map<BaseImageAge.KnownFix, List<String>> lacking) {}
        // One finding per release, so a rebuild is planned once; releases in their own order
        Comparator<String> releaseOrder = (a, b) -> {
            var order = BaseImageAge.compareTags(a, b);
            return order != null && order != 0 ? order : a.compareTo(b);
        };
        var older = new TreeMap<String, Older>(releaseOrder);
        // On another line than the release a rebuild would use (#1994): neither older nor newer
        var otherLine = new TreeMap<String, Older>(releaseOrder);
        // The definitions whose template is on the release a rebuild would use, or a newer one
        var current = new HashSet<String>();
        var unrecorded = new ArrayList<String>();
        var incomparable = new ArrayList<String>();
        int checked = 0;
        for (var i : InstanceListing.collectEntries(listing)) {
            if (Metadata.TYPE_FAILED_BUILD.equals(i.type()) || i.name().endsWith(BuildCommand.REBUILDING_SUFFIX)) continue;
            var age = BaseImageAge.assess(i.metadata(), defs);
            if (age == null) continue;
            checked++;
            var name = OutputFormat.oneLine(i.name());
            // Not null: assess found its definition
            var definition = Metadata.templateOf(i.metadata().getField("config"));
            switch (age.standing()) {
                case OLDER, OTHER_LINE -> {
                    var groups = age.standing() == BaseImageAge.Standing.OLDER ? older : otherLine;
                    var group = groups.computeIfAbsent(age.expectedTag(), k -> new Older(new ArrayList<>(),
                            new ArrayList<>(), new ArrayList<>(), new LinkedHashSet<>(), new LinkedHashMap<>()));
                    for (var known : BaseImageAge.missingFixes(age)) {
                        group.lacking().computeIfAbsent(known, k -> new ArrayList<>()).add(name);
                    }
                    if (Metadata.TYPE_BASE.equals(i.type())) {
                        group.templates().add(new Template(name, definition, OutputFormat.oneLine(age.tag())));
                    } else {
                        (Metadata.TYPE_PROJECT.equals(i.type()) ? group.projects() : group.instances()).add(name);
                        group.parents().add(definition);
                    }
                }
                case CURRENT, NEWER -> {
                    if (Metadata.TYPE_BASE.equals(i.type())) current.add(definition);
                }
                case UNKNOWN -> {
                    if (age.tag() == null) unrecorded.add(name);
                    else incomparable.add(name + " on " + OutputFormat.oneLine(age.tag()) + " (against "
                            + OutputFormat.oneLine(age.expectedTag()) + ")");
                }
            }
        }
        // The detail lists templates parents first, the order the build step names them in
        var depths = new HashMap<String, Integer>();
        Comparator<String> parentsFirst = Comparator.comparingInt(
                d -> depths.computeIfAbsent(d, k -> ImageDef.ancestors(defs.get(k), defs).size()));
        var findings = new ArrayList<Finding>();
        java.util.function.BiConsumer<String, Map<String, Older>> report = (title, groups) -> groups.forEach((release, group) -> {
            var parts = new ArrayList<String>();
            var steps = new ArrayList<String>();
            // What has to be built: the older templates, and the template behind an instance or
            // project here that is not known to be current (deleted, or its release unrecorded),
            // each with every layer under it that is not known to be current either. Parents
            // first: isx build builds in the order given, and copies a child from its parent as
            // built. Each chain is root first, and a layer under an earlier entry is in that
            // entry's chain, so no later one can come before its parent.
            var needed = new LinkedHashSet<String>();
            group.templates().forEach(t -> needed.add(t.definition()));
            group.parents().stream().filter(d -> !current.contains(d)).forEach(needed::add);
            var builds = new ArrayList<String>();
            for (var definition : needed) {
                for (var layer : ImageDef.chain(defs.get(definition), defs)) {
                    if (!current.contains(layer.getName()) && !builds.contains(layer.getName())) builds.add(layer.getName());
                }
            }
            if (!group.templates().isEmpty()) {
                var templates = new ArrayList<>(group.templates());
                templates.sort(Comparator.comparing(Template::definition, parentsFirst));
                parts.add("templates: " + String.join(", ", templates.stream().map(t -> t.name() + " on " + t.tag()).toList()));
            }
            if (!builds.isEmpty()) steps.add("isx build " + String.join(" ", builds.stream().map(OutputFormat::oneLine).toList()));
            if (!group.projects().isEmpty()) {
                parts.add("projects: " + String.join(", ", group.projects()));
                // One per project: each is created from its own incus-spawn.yaml
                for (var project : group.projects()) {
                    steps.add("run 'isx project create " + project + "' from its project's directory");
                }
            }
            if (!group.instances().isEmpty()) {
                parts.add("instances: " + String.join(", ", group.instances()));
                steps.add("branch " + String.join(", ", group.instances()) + " again");
            }
            var fix = builds.isEmpty()
                    ? capitalize(String.join(", then ", steps)) + " to pick up image fixes"
                    : "Rebuild to pick up image fixes: " + String.join(", then ", steps);
            // A routine newer release is a NOTE, not an issue to address (Sanne, #1664); a WARN
            // names the known fix a rebuild would bring, and what lacks it
            group.lacking().forEach((known, names) -> parts.add("before " + known.release() + " "
                    + known.problem() + ": " + String.join(", ", names)));
            findings.add(new Finding(group.lacking().isEmpty() ? Status.NOTE : Status.WARN,
                    title + OutputFormat.oneLine(release),
                    "(" + String.join("; ", parts) + ")", new Remediation(fix, false, null)));
        });
        report.accept("Base image older than ", older);
        report.accept("Base image on another line than ", otherLine);
        var notes = new ArrayList<String>();
        if (!unrecorded.isEmpty()) notes.add("release not recorded: " + String.join(", ", unrecorded));
        if (!incomparable.isEmpty()) notes.add("release not comparable: " + String.join(", ", incomparable));
        if (!notes.isEmpty()) findings.add(Finding.note("Base images", "(" + String.join("; ", notes) + ")"));
        if (findings.isEmpty() && checked > 0) {
            findings.add(Finding.ok("Base images", "(" + checked + " checked, each as new as a rebuild would use)"));
        }
        return findings;
    }

    /** Turn definition-loading diagnostics (image or tool) into doctor findings. */
    private static void addDefinitionFindings(List<Finding> findings,
            List<LayeredDefinitions.NameConflict> conflicts,
            List<LayeredDefinitions.LayerOverride> overrides) {
        for (var conflict : conflicts) {
            findings.add(Finding.warn(capitalize(conflict.kind()) + " name conflict: " + conflict.name(),
                    conflict.shortMessage(), null));
        }
        for (var override : overrides) {
            findings.add(Finding.ok(capitalize(override.kind()) + " override: " + override.name(),
                    override.overridingSource() + " overrides " + override.overriddenSource()));
        }
    }

    private static String capitalize(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    // ---- Layer 7: Per-instance (--deep) ----

    private List<Finding> checkInstances() {
        var findings = new ArrayList<Finding>();
        try {
            var incus = incus();
            var instances = instanceList();
            var running = instances.stream()
                    .filter(i -> InstanceStatus.isRunning(i.get("status")))
                    .toList();

            if (running.isEmpty()) {
                findings.add(Finding.ok("Instances", "not checked: no instance is running"));
                return findings;
            }

            var gatewayIp = "";
            try {
                gatewayIp = ProxyConfig.resolveGatewayIp(incus);
            } catch (Exception ignored) {}

            var targets = running.stream()
                    .filter(inst -> !isTemplate(inst))
                    .map(inst -> inst.get("name"))
                    .toList();
            if (targets.size() <= 1) {
                for (var name : targets) {
                    findings.addAll(checkSingleInstance(incus, name, gatewayIp));
                }
            } else {
                var resolvedGateway = gatewayIp;
                try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                    var futures = targets.stream()
                            .map(name -> executor.submit(() -> checkSingleInstance(incus, name, resolvedGateway)))
                            .toList();
                    for (int i = 0; i < futures.size(); i++) {
                        try {
                            findings.addAll(futures.get(i).get());
                        } catch (java.util.concurrent.ExecutionException e) {
                            findings.add(Finding.warn(targets.get(i), "(could not check: " + e.getCause().getMessage() + ")", null));
                        }
                    }
                }
            }
        } catch (Exception e) {
            findings.add(Finding.warn("Instances", "(could not check: " + e.getMessage() + ")", null));
        }
        return findings;
    }

    /**
     * How long the DNS interception check may run in a guest before it is killed and reported:
     * root in the guest can block what it runs. Above {@code getent hosts}' worst case with a
     * resolver that does not answer: an IPv6 lookup, then an IPv4 one, each the default 5 s twice.
     */
    static final java.time.Duration DNS_CHECK_LIMIT = java.time.Duration.ofSeconds(25);
    /** How long the TLS check may run in a guest: above its own {@code curl --max-time 5}. */
    static final java.time.Duration TLS_CHECK_LIMIT = java.time.Duration.ofSeconds(15);
    /** What either check keeps of the guest's output: an address, or nothing. */
    private static final int CHECK_OUTPUT_BYTES = 4096;

    static List<Finding> checkSingleInstance(IncusClient incus, String name, String gatewayIp) {
        var findings = new ArrayList<Finding>();
        var prefix = name + ": ";

        // Check /etc/resolv.conf
        try {
            var result = ProxyConfig.readResolvConf(incus, name);
            if (result.success()) {
                var content = result.stdout().forParsing();
                if (!gatewayIp.isEmpty() && content.lines().anyMatch(("nameserver " + gatewayIp)::equals)) {
                    findings.add(Finding.ok(prefix + "resolv.conf", "points to gateway"));
                } else if (gatewayIp.isEmpty()) {
                    findings.add(Finding.ok(prefix + "resolv.conf", "(gateway unknown, skipped)"));
                } else {
                    findings.add(Finding.warn(prefix + "resolv.conf",
                            "does not point to gateway " + gatewayIp, null));
                }
            } else {
                findings.add(Finding.warn(prefix + "resolv.conf", "(could not read)", null));
            }
        } catch (Exception e) {
            findings.add(Finding.warn(prefix + "resolv.conf", "(exec failed)", null));
        }

        // Check DNS resolution of an intercepted domain
        // A relayed domain, never one the proxy answers itself (mcp.isx.internal refuses a plain GET)
        var probeDomain = ProxyConfig.ANTHROPIC_DOMAINS.iterator().next();
        if (!gatewayIp.isEmpty()) {
            try {
                var result = GuestExec.in(incus, name).within(DNS_CHECK_LIMIT).root("sh", "-c",
                        "getent hosts " + probeDomain + " 2>/dev/null | cut -d' ' -f1")
                        .capture(CHECK_OUTPUT_BYTES).orThrow();
                if (result.success() && result.stdout().forParsing().strip().equals(gatewayIp)) {
                    findings.add(Finding.ok(prefix + "DNS interception", probeDomain + " -> gateway"));
                } else if (result.success()) {
                    findings.add(Finding.warn(prefix + "DNS interception",
                            probeDomain + " resolves to " + result.stdout()
                                    + " (expected " + gatewayIp + ")", null));
                } else {
                    findings.add(Finding.warn(prefix + "DNS interception", "(getent failed)", null));
                }
            } catch (ExecTimeLimitException e) {
                findings.add(Finding.warn(prefix + "DNS interception",
                        "(did not finish within " + DNS_CHECK_LIMIT.toSeconds() + " s)", null));
            } catch (Exception e) {
                findings.add(Finding.warn(prefix + "DNS interception", "(exec failed)", null));
            }
        }

        // Check TLS handshake through proxy (end-to-end probe)
        try {
            var result = GuestExec.in(incus, name).within(TLS_CHECK_LIMIT)
                    .root("curl", "-sf", "--max-time", "5", "-o", "/dev/null", "https://" + probeDomain)
                    .capture(CHECK_OUTPUT_BYTES).orThrow();
            if (result.success()) {
                findings.add(Finding.ok(prefix + "TLS proxy handshake", "successful"));
            } else {
                findings.add(Finding.warn(prefix + "TLS proxy handshake",
                        "(failed with exit " + result.exitCode() + ": the instance may not trust the CA, or the proxy may not have answered)", null));
            }
        } catch (ExecTimeLimitException e) {
            findings.add(Finding.warn(prefix + "TLS proxy handshake",
                    "(did not finish within " + TLS_CHECK_LIMIT.toSeconds() + " s)", null));
        } catch (Exception e) {
            findings.add(Finding.warn(prefix + "TLS proxy handshake", "(exec failed)", null));
        }

        return findings;
    }

    // ---- Bundle generation ----

    /**
     * Collects the support material once, then writes it as an archive ({@code --bundle}) and
     * sends it for a diagnosis ({@code --explain}), as asked; false once a failure is reported.
     */
    private boolean reportBundle(List<Finding> findings) throws Exception {
        SpawnConfig config;
        SupportBundle material;
        try {
            config = spawnConfig();
            material = SupportBundle.collect(config, formatFindings(findings, false), findingsToJson(findings),
                    instanceListing, proxyHealth);
        } catch (Exception e) {
            BuildOutput.error(format("could not collect the support material: %s", lines(failure(e))));
            return false;
        }
        boolean ok = !bundle || generateBundle(material);
        if (explain) ok &= DoctorExplain.run(material, config, account, Prompts::terminal);
        return ok;
    }

    /** Writes the support archive and says what to do with it; false once its failure is reported. */
    private boolean generateBundle(SupportBundle material) {
        SupportBundle.Result result;
        try {
            result = material.writeArchive();
        } catch (Exception e) {
            BuildOutput.error(format("could not generate the support archive: %s", lines(failure(e))));
            return false;
        }

        try (var group = BuildOutput.group(literal("Support archive"), line(result.archive()))) {
            BuildOutput.step(format("%s files: findings, versions, logs, proxy and"
                    + " instance state, and config.yaml with its secrets removed", number(result.fileCount())));
            BuildOutput.step(line(describeRedactions(result)));
        }
        try (var group = BuildOutput.group("What to do with it", null)) {
            // tar does not create the -C target, so the mkdir is part of the instruction, and the
            // archive path is quoted because a home directory may contain spaces.
            BuildOutput.step(format("1. Review it first:  mkdir -p /tmp/isx-bundle && tar xzf '%s' -C /tmp/isx-bundle",
                    line(result.archive())));
            BuildOutput.step("2. Open an issue at " + SupportBundle.ISSUE_URL);
            BuildOutput.step("3. Attach the archive. See REDACTIONS.txt inside for what was withheld.");
        }
        return true;
    }

    static String describeRedactions(SupportBundle.Result result) {
        int keys = result.redactedPaths().size();
        int scrubbed = result.scrubCount();
        if (keys == 0 && scrubbed == 0) {
            return "isx did not find any credential to remove.";
        }
        var parts = new ArrayList<String>();
        if (keys > 0) {
            parts.add(keys + (keys == 1 ? " config key" : " config keys")
                    + " (" + String.join(", ", result.redactedPaths()) + ")");
        }
        if (scrubbed > 0) {
            parts.add(scrubbed + (scrubbed == 1 ? " value" : " values") + " in the logs");
        }
        return "Redacted " + String.join(" and ", parts) + ".";
    }

    static String formatFindings(List<Finding> findings) {
        return formatFindings(findings, true);
    }

    /**
     * The findings as text safe to draw, each on one line: a detail can quote what a guest or a
     * program printed, whose second line would read as another finding, and the results stream
     * prints what it is given. Advice isx lays out over several lines ({@link Finding#laidOut}) keeps
     * them, indented under its finding. {@code offeredLater}: a note with something to run is offered
     * after the list, so its text is left out here.
     */
    static String formatFindings(List<Finding> findings, boolean offeredLater) {
        var sb = new StringBuilder();
        for (var f : findings) {
            var detail = f.detail() == null || f.detail().isBlank() ? "" : " " + f.detail();
            var shown = f.status().symbol + " " + f.label() + detail;
            sb.append(f.laidOut() ? lines(shown.replace("\n", "\n    ")) : line(shown)).append("\n");
            // A note's advice is shown here; a note with something to run is offered under
            // "What isx can change" after the list, with this text, so it is not repeated here
            if (f.status() == Status.NOTE && f.remediation() != null
                    && (!offeredLater || f.remediation().action() == null)) {
                sb.append("    ").append(lines(f.remediation().description())).append("\n");
            }
        }
        return sb.toString();
    }

    /**
     * The fields of {@code isx doctor --format=plain|json}, in order: add to the end, never
     * rename. {@code level} is {@code ok}, {@code note}, {@code warn} or {@code fail}, and
     * {@code remediation} what would fix it, when something can. {@code detail} and
     * {@code remediation} are free text for people, as docs/CLI.md says, and may be reworded.
     */
    static List<Map<String, Object>> findingRecords(List<Finding> findings) {
        var records = new ArrayList<Map<String, Object>>();
        for (var f : findings) {
            var record = new LinkedHashMap<String, Object>();
            record.put("level", f.status().name().toLowerCase(java.util.Locale.ROOT));
            record.put("label", f.label());
            record.put("detail", recordDetail(f.detail()));
            record.put("remediation", f.remediation() == null ? null : f.remediation().description());
            records.add(record);
        }
        return records;
    }

    /**
     * A finding's detail for {@code --format}: free text for people, so a script keys on
     * {@code level} and {@code label}. The parentheses the table wraps a whole detail in are
     * dropped; anything else is kept as written.
     */
    static String recordDetail(String detail) {
        if (detail == null || detail.isBlank()) return null;
        var d = detail.strip();
        if (d.length() >= 2 && d.charAt(0) == '(' && d.charAt(d.length() - 1) == ')'
                && d.indexOf(')') == d.length() - 1) {
            d = d.substring(1, d.length() - 1).strip();
        }
        return d.isEmpty() ? null : d;
    }

    static String findingsToJson(List<Finding> findings) {
        var root = io.hyperfoil.tools.jjq.value.JqArray.arrayBuilder();
        for (var f : findings) {
            var node = io.hyperfoil.tools.jjq.value.JqObject.builder(f.remediation() != null ? 4 : 3)
                    .put("status", f.status().name())
                    .put("label", f.label())
                    .put("detail", f.detail() != null ? f.detail() : "");
            if (f.remediation() != null) {
                node.put("remediation", f.remediation().description());
            }
            root.add(node.build());
        }
        return io.hyperfoil.tools.jjq.value.JqValues.toPrettyJsonString(root.build());
    }

}
