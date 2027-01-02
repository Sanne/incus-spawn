package dev.incusspawn.tui;

import dev.incusspawn.util.HostFile;
import dev.incusspawn.command.Aesh;
import dev.incusspawn.command.BaseCommand;
import dev.incusspawn.command.GuestRead;
import dev.incusspawn.command.KeptReads;
import dev.incusspawn.command.OverviewCommand;
import dev.incusspawn.command.WorkState;
import dev.incusspawn.command.WorkshopDesk;
import dev.incusspawn.proxy.EventLogReader;
import dev.incusspawn.command.RunCommand;
import dev.incusspawn.command.AskCommand;
import dev.incusspawn.command.Prompts;
import dev.incusspawn.command.BaseImageAge;
import dev.incusspawn.command.TemplateStaleness;
import dev.incusspawn.command.ListCommand;
import dev.incusspawn.command.TemplatesCommand;
import dev.incusspawn.command.CleanCommand;
import dev.incusspawn.command.BuildCommand;
import dev.incusspawn.ai.AiHelpClient;
import dev.incusspawn.ai.HelpContext;
import dev.incusspawn.BuildInfo;
import dev.incusspawn.Environment;
import dev.incusspawn.Platform;
import dev.incusspawn.Warnings;
import dev.incusspawn.config.BuildSource;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.git.AutoRemoteService;
import dev.incusspawn.git.GitRemoteUtils;
import dev.incusspawn.incus.BridgeRead;
import dev.incusspawn.incus.BridgeSubnetCheck;
import dev.incusspawn.incus.FirewallDetector;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.InstanceStatus;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.BranchFlow;
import dev.incusspawn.lifecycle.HostIntegration;
import dev.incusspawn.lifecycle.InstanceDestroyer;
import dev.incusspawn.lifecycle.InstanceLifecycle;
import dev.incusspawn.lifecycle.RuntimeSetup;
import dev.incusspawn.mcp.TaskJoin;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.UiThread;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.Report;
import dev.incusspawn.proxy.ProxyConfig;
import dev.incusspawn.proxy.ProxyHealthCheck;
import dev.incusspawn.proxy.ProxyLog;
import dev.incusspawn.lifecycle.ZmxSocketForward;
import dev.incusspawn.incus.ShellSession;
import dev.incusspawn.ssh.SshKeyManager;
import dev.incusspawn.tool.ActionContext;
import dev.incusspawn.tool.ActionResolver;
import dev.incusspawn.tool.ActionResult;
import dev.incusspawn.tool.ToolAction;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.tool.YamlToolAction;
import dev.incusspawn.tool.VscodeProfile;
import dev.tamboui.layout.Constraint;
import dev.tamboui.layout.Layout;
import dev.tamboui.style.Style;
import dev.tamboui.text.Line;
import dev.tamboui.text.Span;
import dev.tamboui.tui.TuiConfig;
import dev.tamboui.tui.TuiRunner;
import dev.tamboui.tui.event.Event;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import dev.tamboui.tui.event.TickEvent;
import dev.tamboui.widgets.block.Block;
import dev.tamboui.widgets.input.TextInputState;
import dev.tamboui.widgets.table.Row;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import dev.tamboui.widgets.table.TableState;
import dev.incusspawn.RuntimeServices;


import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

import static dev.incusspawn.tui.DiskUsageModel.hasDescendant;
import static dev.incusspawn.tui.UsageFormat.bar;
import static dev.incusspawn.tui.UsageFormat.diskCell;
import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;

import dev.incusspawn.command.InstanceListing.InstanceInfo;
import dev.incusspawn.command.InstanceListing.TemplateInfo;

/**
 * The TUI that bare {@code isx} opens: a templates panel and an instances panel, the dialogs that
 * act on them, and the event loop that hands the terminal to a shell or a build and takes it back.
 * {@code isx list} is {@link ListCommand}, which prints the listing and never opens this.
 */
public class Tui {
    private static final Pattern INSTANCE_NAME = Pattern.compile("[a-zA-Z][a-zA-Z0-9-]*");

    // What bare `isx` said before the TUI takes the terminal; handed over just before it does.
    private PreTuiOutput preTui;

    IncusClient incus;

    ToolDefLoader toolDefLoader;
    /** config.yaml as the last full reload read it, for the rows; null before the first. */
    dev.incusspawn.config.SpawnConfig definitionsConfig;
    java.util.List<ToolSetup> cdiTools;

    BackgroundTaskManager backgroundTasks;

    InstanceLockManager lockManager;

    final TuiTheme theme = TerminalThemeDetector.detect();
    /** What moves on screen; still until a runner starts it. */
    final Motion motion = new Motion(theme);
    private final ModalRenderer modal = new ModalRenderer(theme, motion);
    /** Warnings from any operation while the TUI runs; the status line holds only one. */
    final WarningLog warningLog = new WarningLog();
    /**
     * Where every warning goes while the TUI draws or reloads (#872, #1703): its log, and progress
     * nowhere, since a line printed under the TUI is drawn over. One output for the TUI's life, so
     * what {@link Warnings} reported is remembered across sessions, while a build run on the
     * released terminal still prints the same warning.
     */
    final Output drawing = Output.diagnosticsTo(warningLog::add);
    private final WarningsModal warningsModal = new WarningsModal(modal, theme, warningLog,
            () -> Warnings.forgetReported(drawing));
    /** Where the workshop sessions stage what their agents propose (#3340); a test's own directory. */
    dev.incusspawn.workshop.StagingStore workshopStore = new dev.incusspawn.workshop.StagingStore();
    /** Reads and writes the staging store for the workshop dialog and badge, off the UI thread; tests run it in place. */
    java.util.concurrent.Executor workshopWorker = r -> Thread.ofVirtual().name("tui-workshop").start(r);
    /** What the workshop sessions have waiting, as the last poll found it: the header's badge. */
    volatile WorkshopDesk.Summary workshopSummary = WorkshopDesk.Summary.EMPTY;
    /** How often the staging store is read for the badge and the open dialog. */
    static final long WORKSHOP_POLL_MS = 2_000;
    /** When the last poll started; a test sets it back to poll again at once. */
    long workshopPolledAt = Long.MIN_VALUE / 2;
    private final InFlight workshopPoll = new InFlight();
    /** The workshop dialog; made on its first opening, for the store a test may have set. */
    private WorkshopModal workshopModal;
    /** Set when the workshop dialog's save asked for a build: the event that ran the save's answer lends the terminal to it. */
    private boolean workshopBuildRequested;
    /** The save whose build has the terminal: once it succeeded, the dialog asks to end that workshop (#3488). */
    private WorkshopModal.AfterSave workshopAfterBuild;
    /** The template the workshop key named, for {@link PendingAction#WORKSHOP}; null for a new one. */
    private String pendingWorkshopTarget;
    /** The one-line message under the tables; a failure a key ended there is no action's any more. */
    final StatusLine statusLine = new StatusLine(this::failureSeen);
    /** Counts the TUI's sessions, so an action's result knows whether it lands in the one it started in. */
    private long session;
    // The host checkouts F3 on a template links its repos to, looked for off the UI thread (#3273)
    private final java.util.concurrent.atomic.AtomicReference<SpawnConfig> templateDetailConfig =
            new java.util.concurrent.atomic.AtomicReference<>();
    // Written by the reads, each answer with the F3 it was looked for in: one begun for an earlier F3 is not shown
    private final Map<String, HostRepoAnswer> templateDetailHostRepos = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<String> templateDetailHostRepoLooking = new java.util.HashSet<>();
    private volatile long templateDetailSession;
    private record HostRepoAnswer(long session, Optional<java.nio.file.Path> match) {}
    private final TemplateDetailView templateDetail = new TemplateDetailView(modal, theme,
            new TemplateDetailView.Source() {
                @Override public Map<String, dev.incusspawn.config.ImageDef> imageDefs() { return imageDefs; }
                @Override public List<String> autoDeps(List<String> explicitTools) { return instanceActions.collectAutoDeps(explicitTools); }
                @Override public Optional<java.nio.file.Path> hostRepoMatch(String cloneUrl) {
                    return lookForHostRepo(cloneUrl);
                }
                @Override public boolean definitionChanged(String template) { return templatesDefChanged.contains(template); }
                @Override public boolean parentRebuilt(String template) { return templatesParentRebuilt.contains(template); }
                @Override public String overriddenSource(String template) { return imageLayers.overriddenSource(template); }
                @Override public String builtFrom(String template) { return Tui.this.loader.builtFrom(template); }
                @Override public BuildSource buildSource(String template) { return Tui.this.loader.buildSource(template); }
                @Override public String currentVersion() { return Tui.this.currentVersion(); }
                @Override public dev.incusspawn.command.MissingDefinition missingDefinition(String template) {
                    return missingDefinitions.get(template);
                }
            }, java.time.LocalDateTime::now);

    private final InstanceDetailView instanceDetail = new InstanceDetailView(modal, theme, java.time.LocalDateTime::now);

    private final ActionsMenu actionsMenu = new ActionsMenu(modal, theme);

    private final TaskPicker taskPicker = new TaskPicker(modal, theme);

    private final AboutModal about = new AboutModal(modal, theme, new AboutModal.Source() {
        @Override public String version() { return Tui.this.displayVersion(); }
        @Override public String gitSha() { return BuildInfo.instance().gitSha(); }
        @Override public String incusClient() { return BuildInfo.instance().incusClient(); }
        @Override public String incusServer() { return BuildInfo.instance().incusServer(); }
        @Override public String runtime() { return BuildInfo.instance().runtime(); }
        @Override public String kernelInfo() { return BuildInfo.instance().kernelInfo(); }
        @Override public boolean isMacOS() { return Platform.isMacOS(); }
    });

    private final MainScreen mainScreen = new MainScreen(this);
    private final ShellLaunch shellLaunch = new ShellLaunch(this);
    final ListingLoader loader = new ListingLoader(this);
    final InstanceActions instanceActions =
            new InstanceActions(() -> this.imageDefs, () -> this.toolDefLoader, () -> this.cdiTools, this::definitionsConfig);

    // Background operation state
    final AtomicBoolean needsRefresh = new AtomicBoolean(false);
    /** An account change finished in the background; an open detail dialog re-reads its accounts. */
    final AtomicBoolean detailAccountsStale = new AtomicBoolean(false);
    /** Redraw on the next tick without reloading data -- for state that changed off the UI thread. */
    final AtomicBoolean needsRepaint = new AtomicBoolean(false);
    /** A background thread's message, and how the messages it ends begin. */
    private record PostedStatus(ActionResult result, List<String> ended) {}

    private final java.util.concurrent.ConcurrentLinkedQueue<PostedStatus> pendingStatusMessages =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final long REFRESH_DEBOUNCE_MS = 1000;

    // Live refresh: changes made outside this TUI (another terminal, a script, `incus` itself)
    // arrive through the Incus event feed and trigger a *light* refresh -- just the instance
    // listing (plus the pool gauge), fetched off the UI thread and swapped in on it. The TUI's
    // own background tasks use the same off-thread light refresh, so render() never runs
    // reloadData(). The heavy parts of reloadData() (definitions on disk, btrfs accounting probes)
    // run only on `r` (off the UI thread too) and TUI re-entry; the proxy and appliance checks also
    // run on a task's refresh.
    // See design/terminal.md "Keeping a long-lived TUI current".
    InstanceEventWatcher eventWatcher;
    // `tui-live-refresh: false` in config.yaml: no subscription and no polling -- only `r`,
    // TUI re-entry, and async listing refreshes for the TUI's own background tasks.
    boolean liveRefreshEnabled;
    final AtomicBoolean liveRefreshRequested = new AtomicBoolean(false);
    private final InFlight liveRefresh = new InFlight();
    private final AtomicReference<LiveSnapshot> pendingLiveSnapshot = new AtomicReference<>();
    // A refresh failed, so what it was asked to show is on screen only after the next listing
    volatile boolean listingMissedRefresh;
    // The full reload of `r`, Ctrl+L or a clean: read off the UI thread, applied by the tick
    private final InFlight fullReload = new InFlight();
    private final AtomicReference<FullReload> pendingFullReload = new AtomicReference<>();
    /** Runs a full reload's reads off the UI thread; tests swap this to reload synchronously. */
    java.util.function.Consumer<Runnable> fullReloadRunner =
            task -> Thread.ofVirtual().name("tui-full-reload").start(task);
    /** Runs a light listing fetch off the UI thread; tests swap this to drive refreshes synchronously. */
    java.util.function.Consumer<Runnable> liveRefreshRunner =
            task -> Thread.ofVirtual().name("tui-live-refresh").start(task);
    // Due times (epoch ms) of follow-up refreshes scheduled after a start: the instance's IPv4
    // shows up a few seconds after the start event, and nothing announces it.
    private final java.util.concurrent.ConcurrentSkipListSet<Long> followUpRefreshes =
            new java.util.concurrent.ConcurrentSkipListSet<>();
    private static final long[] START_FOLLOW_UP_DELAYS_MS = {3_000, 10_000};
    // Bumped by every full reload, so a light fetch that started before it can't overwrite it.
    long dataGeneration;
    // The dataGeneration the latest full reload began at: only a newer full reload overtakes one
    long fullReloadGeneration;
    long lastLiveRefreshMs;
    long lastDataLoadMs;
    // Only while the event feed is down (older daemon, flaky appliance): poll slowly instead.
    private static final long FALLBACK_POLL_MS = 60_000;
    private boolean liveRefreshErrorShown;
    // The minute the age column ("3h ago") was last rendered for -- see Metadata.ageRefreshKey.
    private java.time.LocalDateTime rowsAgeKey;
    /** The clock the age column is rendered for; tests move it on a minute. */
    java.util.function.Supplier<java.time.LocalDateTime> rowsClock = java.time.LocalDateTime::now;
    // Every instance name in the last listing (templates included): what "still exists" means
    // for the action guards and for closing a dialog whose target was deleted elsewhere.
    java.util.Set<String> liveInstanceNames = java.util.Set.of();
    // The instance the F3 detail dialog was opened on (it renders the current selection).
    private String detailInstanceName;
    /** The credential account dialog; null while it is closed. */
    private AccountsModal accountsModal;
    /** Mode to return to when it closes: it opens from the instance list and from its details. */
    private Mode accountsReturnMode = Mode.BROWSE;
    /** The detail dialog's "Credential accounts" section, resolved once per opening; package-private for tests. */
    List<dev.incusspawn.config.AccountUsage.Use> detailAccountUses = List.of();
    /** Read from host state when the details open, never while they draw. */
    private List<String> detailRegisteredWith = List.of();
    /** What the instance the details show may control over MCP, when it is a coordinator (#1812). */
    private dev.incusspawn.config.McpScope detailMcpScope;
    /**
     * Reads what the details need, {@code config.yaml}, the instance's stamps from Incus, the host
     * integrations' record files ({@code HostIntegration.registeredWith}) and for a coordinator the
     * trusted definitions and {@code mcp.yaml}, off the UI thread; tests queue or run it inline.
     */
    java.util.concurrent.Executor detailFilesReader = r -> Thread.ofVirtual().name("tui-detail-files").start(r);
    /** The latest read of the details' files: an earlier one that ends later is dropped. */
    private final java.util.concurrent.atomic.AtomicLong detailFilesReads = new java.util.concurrent.atomic.AtomicLong();
    private final AtomicReference<DetailFiles> pendingDetailFiles = new AtomicReference<>();

    /**
     * What the details read for {@code instance}: {@code config} null when config.yaml could not
     * be read, {@code stamps} null when Incus could not be asked for the instance's own stamps,
     * {@code trusted} and {@code mcpTemplates} null for an instance that is no coordinator, or
     * when the definitions or {@code mcp.yaml} could not be read. {@code coordinator} is whether
     * the listing showed a coordinator when the read began. {@code registeredWith} is what the host
     * integrations' record files name.
     */
    private record DetailFiles(long read, String instance, boolean coordinator, SpawnConfig config,
                               Map<String, String> stamps,
                               List<String> registeredWith,
                               Map<String, dev.incusspawn.config.ImageDef> trusted, List<String> mcpTemplates,
                               String rexTailscaleUrl) {}

    /** Result of a light refresh, produced off the UI thread. Exactly one of instances/error is set. */
    private record LiveSnapshot(long generation, List<InstanceInfo> instances,
                                IncusClient.PoolUsage poolUsage, RuntimeException error) {}
    private static final Duration TASK_DISPLAY_DURATION = Duration.ofSeconds(5);

    /**
     * What the TUI shows, and whether it reads digits itself: a text field takes them as text and the
     * build menu as its options' numbers. Elsewhere a digit is its F-key ({@link DigitKeys}, #1824).
     */
    enum Mode {
        BROWSE(false), CONFIRM_DELETE(false), CONFIRM_MARKED_STOP(false), CONFIRM_STOP_FOR_RENAME(false),
        CONFIRM_BUILD_FOR_BRANCH(false), CONFIRM_STORAGE_CLEAN(false), BUILD_MENU(true), BRANCH(true), EDIT(true),
        TEMPLATE_DETAIL(false), INSTANCE_DETAIL(false), ACCOUNTS(false), INFO(false), ERROR(false), ACTIONS(false),
        NEW_TEMPLATE(true), CLEAN_CONFIRM(false), CLEANING(false), CLEAN_RESULT(false), HELP_CHAT(true), WARNINGS(false),
        TASK_PICKER(false), WORKSHOP(false);

        private final boolean ownsDigits;

        Mode(boolean ownsDigits) {
            this.ownsDigits = ownsDigits;
        }

        /** Whether the mode reads digits itself, so they stay digits rather than F-keys. */
        boolean ownsDigits() {
            return ownsDigits;
        }
    }
    private Mode mode = Mode.BROWSE;
    private String errorMessage;
    /** The delete confirmation; set when it opens, and read again by the destroy it confirms. */
    private DeleteConfirm deleteConfirm;
    /** The confirmation before F7 / Shift+F7 on the marked instances; set when it opens. */
    private MarkedStopConfirm markedStopConfirm;
    /** The pool-cleanup dialog; set when 'c' finds a pool, and kept for the result it shows after the clean. */
    private CleanModal clean;
    /** The F5 build menu; set when it opens. */
    private BuildMenu buildMenu;
    private String[] pendingBuildArgs;
    // Branch modal state
    String branchSourceName;
    /** The branch dialog; set when it opens, and read once more to create the branch after it closes. */
    BranchModal branch;
    // Edit dialog state (#2621)
    /** The instance F6 or p edits, kept while the dialog is open and through the stop-first confirm. */
    private String renameSourceName;
    /** A rename made here whose new name no listing shown yet holds: the selection follows it there. */
    private record Renamed(String from, String to) {}
    private Renamed renamedSinceListing;
    /** The edit dialog: its name and purpose; set when it opens, kept through the stop-first confirm. */
    private EditDialog edit;
    /** The purpose when the dialog opened, to skip a write that changes nothing. */
    private String purposeBefore;
    /** Where the edit dialog returns: the table, or the details it was opened from. */
    private Mode editReturn = Mode.BROWSE;
    /** The new-template dialog; set when it opens, and read once more to create the template after it closes. */
    private NewTemplateModal newTemplate;
    private String progressMessage;
    // Search/filter state
    boolean searchActive = false;
    TextInputState searchInput;
    List<TemplateInfo> allTemplateEntries;
    List<InstanceInfo> allEntries;
    // AI Help modal state
    /** Kept after closing, so reopening preselects the account used last. */
    private volatile HelpChatModal helpChat;
    /** A question every account failed, to ask the one added outside the TUI; null otherwise. */
    private HelpRetry helpRetry;

    private record HelpRetry(String question, boolean attach, List<AiHelpClient.Target> failed) {}
    // Actions cache (computed once per data refresh, not per render)
    java.util.Map<String, java.util.List<ToolAction>> actionsCache = new java.util.HashMap<>();
    // Default action reference per instance (from ImageDef default-action field)
    java.util.Map<String, String> defaultActionRef = new java.util.HashMap<>();

    boolean deferredBuildForBranch;

    enum PendingAction { NONE, SHELL, SHELL_NEW_SESSION, SHELL_WITH_COMMAND, BRANCH, BUILD_TEMPLATE, BUILD_THEN_BRANCH, EDIT_TEMPLATE, NEW_TEMPLATE, EXECUTE_ACTION, ADD_AI_HELP_ACCOUNT, WORKSHOP }
    private PendingAction pendingAction = PendingAction.NONE;
    private ActionContext pendingActionTarget;
    private String pendingShellCommand;
    /** Whether {@link #pendingShellCommand} runs outside the instance's tmux or zmx session: a joined task's does. */
    private boolean pendingCommandOnly;
    private ToolAction pendingToolAction;
    /**
     * The instance the terminal was lent out for, with the instances table as it stood: its rows'
     * names in order (null for a row that is no instance) and the row to come back near when the
     * instance is not listed on return. {@code listed} is whether it was listed on leaving, which
     * a branch's new instance is not.
     */
    record Return(String name, List<String> rows, int row, boolean listed) {}

    private Return returning;
    /** The instance the last return put the cursor on, tinted once the runner draws; null otherwise. */
    String returnedTo;

    /** Whether the terminal lent out for {@code action} is for one instance, which the return selects again. */
    private static boolean returnsToInstance(PendingAction action) {
        return switch (action) {
            case SHELL, SHELL_NEW_SESSION, SHELL_WITH_COMMAND, BRANCH, EXECUTE_ACTION -> true;
            case NONE, BUILD_TEMPLATE, BUILD_THEN_BRANCH, EDIT_TEMPLATE, NEW_TEMPLATE, ADD_AI_HELP_ACCOUNT, WORKSHOP -> false;
        };
    }

    /** Remembers {@code instance} and where its row is, for the return from a terminal lent out for it. */
    void leaveFor(String instance) {
        var rows = new ArrayList<String>(rowToEntry.size());
        int row = -1;
        for (int i = 0; i < rowToEntry.size(); i++) {
            var entry = rowToEntry.get(i);
            rows.add(entry == null ? null : entry.name());
            if (entry != null && entry.name().equals(instance)) row = i;
        }
        // A search may hide its row: listed is about the instance, not the rows shown
        boolean listed = row >= 0
                || (allEntries != null && allEntries.stream().anyMatch(e -> e.name().equals(instance)));
        if (row < 0 && instanceTableState != null && instanceTableState.selected() != null) {
            row = instanceTableState.selected();
        }
        returning = new Return(instance, rows, row, listed);
    }
    String returnToTemplate;

    private static final int PAGE_SIZE = 10;

    // Two-panel focus
    enum Panel { TEMPLATES, INSTANCES }
    Panel focusedPanel = Panel.TEMPLATES;

    /**
     * The tabs of the main screen, in the order the tab bar shows them. Each names the panels it
     * draws: the overview both, stacked as before tabs existed, the others one at full height. A
     * view with rows of its own draws neither, and gets its own rendering and keys. Work is the
     * instance table with the overview's columns (#2241), so its rows, marks and F8 are the
     * table's own.
     */
    enum View {
        OVERVIEW("Overview", Panel.TEMPLATES, Panel.INSTANCES),
        TEMPLATES("Templates", Panel.TEMPLATES),
        INSTANCES("Instances", Panel.INSTANCES),
        WORK("Work", Panel.INSTANCES),
        STORAGE("Storage");

        final String label;
        private final List<Panel> panels;

        View(String label, Panel... panels) {
            this.label = label;
            this.panels = List.of(panels);
        }

        boolean shows(Panel panel) {
            return panels.contains(panel);
        }
    }

    /** The tab showing; every session of one TUI run keeps it. */
    View view = View.OVERVIEW;

    /** The Storage tab's view state and off-thread breakdown scanner. */
    final StorageView storageView = new StorageView();
    private final InFlight storageRead = new InFlight();
    private final java.util.concurrent.atomic.AtomicBoolean storageRescanNeeded = new java.util.concurrent.atomic.AtomicBoolean();
    java.util.concurrent.Executor storageExecutor = r -> Thread.ofVirtual().name("isx-storage").start(r);
    /** Replaces the scan in tests: given the host caches to show again, or null when they are to be measured. */
    java.util.function.Function<List<CleanCommand.HostCacheBucket>, StorageModel.Breakdown> storageReader;
    /** Whether the next scan walks the host caches, which hold many files. An Incus event does not change them. UI thread only. */
    private boolean hostCachesStale = true;
    /** The host caches as the last scan gave them, or null when it could not measure them: a scan that starts before the last one is shown needs them too. */
    private volatile List<CleanCommand.HostCacheBucket> measuredHostCaches;
    private StorageModel.StorageRow pendingStorageClean;
    /** Whether a failed reload emptied the rows ({@link #clearListingAfterError}) and none loaded since. UI thread only. */
    private boolean listingCleared;

    boolean storageReading() {
        return storageRead.running();
    }

    /** Scan pool + host caches off the UI thread and publish the breakdown to {@link #storageView}. */
    void readStorage() {
        if (incus == null && storageReader == null) return;
        // No rows to scan with: every instance would show as one isx does not manage. The refresh that loads them scans
        if (listingCleared) return;
        var custom = storageReader;
        var tpls = allTemplateEntries != null ? List.copyOf(allTemplateEntries)
                : templateEntries != null ? List.copyOf(templateEntries) : List.<TemplateInfo>of();
        var insts = allEntries != null ? List.copyOf(allEntries)
                : entries != null ? List.copyOf(entries) : List.<InstanceInfo>of();
        var defs = imageDefs != null ? Map.copyOf(imageDefs) : Map.<String, dev.incusspawn.config.ImageDef>of();
        var usage = poolUsage;
        var knownCaches = hostCachesStale ? null : measuredHostCaches;
        boolean started = storageRead.start(storageExecutor::execute, () -> {
            try {
                var next = custom != null ? custom.apply(knownCaches)
                        : StorageScanner.scan(incus, tpls, insts, defs, usage, knownCaches);
                measuredHostCaches = next == null ? null : next.hostCaches();
                onUiThread.add(() -> {
                    withdrawStorageFailure();
                    storageView.update(next);
                    if (next != null && next.poolUsage() != null) poolUsage = next.poolUsage();
                    needsRepaint.set(true);
                });
            } catch (RuntimeException | Error e) {
                var failure = ActionResult.error("Could not scan storage: " + BaseCommand.failure(e));
                if (knownCaches == null) measuredHostCaches = null;
                onUiThread.add(() -> {
                    // Every refresh scans again: the same failure is said once, until a scan succeeds
                    if (!failure.equals(storageFailure)) {
                        withdrawStorageFailure();
                        storageFailure = failure;
                        statusLine.show(failure);
                    }
                    needsRepaint.set(true);
                });
            }
        }, () -> {
            if (storageRescanNeeded.getAndSet(false)) {
                onUiThread.add(() -> {
                    if (view == View.STORAGE) readStorage();
                });
            }
            needsRepaint.set(true);
        });
        if (started) {
            hostCachesStale = false;
            return;
        }
        storageRescanNeeded.set(true);
        // The scan may have ended before it could see that
        if (!storageRead.running() && storageRescanNeeded.getAndSet(false)) readStorage();
    }

    /** The failed scan the status line said; null when none, or once one succeeded. UI thread only. */
    private ActionResult storageFailure;

    /** An earlier scan's failure is no longer true: no key shows it, and quitting does not print it. */
    private void withdrawStorageFailure() {
        if (storageFailure == null) return;
        statusLine.withdraw(storageFailure.message()::equals);
        storageFailure = null;
    }

    /** Switch to a tab. The focus follows when the tab does not draw the focused panel. */
    void show(View target) {
        // Entering the Work tab is asking for its columns: they are read then, as on o
        if (target == View.WORK && view != View.WORK) readOverview(OverviewRead.SHOWN);
        if (target == View.STORAGE && view != View.STORAGE) {
            hostCachesStale = true;
            withdrawStorageFailure();
            readStorage();
        }
        view = target;
        refilterIfStale();
        if (!target.panels.isEmpty() && !target.shows(focusedPanel)) focusedPanel = target.panels.get(0);
    }

    /**
     * Focus a panel. A tab that does not draw it gives way to the one that draws it alone, so the
     * focused panel is always on screen.
     */
    void focus(Panel panel) {
        focusedPanel = panel;
        if (!view.shows(panel)) {
            view = panel == Panel.TEMPLATES ? View.TEMPLATES : View.INSTANCES;
            refilterIfStale();
        }
    }

    /** {@link #focus} for a session that starts: the Storage tab draws neither panel, and stays. */
    private void focusOnReturn(Panel panel) {
        if (view == View.STORAGE) focusedPanel = panel;
        else focus(panel);
    }

    /** Tab and Shift+Tab: the other panel, which in a one-panel tab is the other such tab. */
    private void focusOtherPanel() {
        focus(focusedPanel == Panel.TEMPLATES ? Panel.INSTANCES : Panel.TEMPLATES);
    }

    /** Left and Right: the neighbouring tab, stopping at either end. */
    private void showNeighbour(int step) {
        var views = View.values();
        int target = view.ordinal() + step;
        if (target >= 0 && target < views.length) show(views[target]);
    }

    // Template panel data (top)
    Map<String, dev.incusspawn.config.ImageDef> imageDefs;
    List<TemplateInfo> templateEntries;
    List<Row> templateRows;
    boolean anyTemplateOutdated;
    boolean anyDefinitionChanged;
    boolean anyParentRebuilt;
    java.util.Set<String> templatesDefChanged = java.util.Set.of();
    /** Where each image definition came from, for what it overrides. */
    dev.incusspawn.config.LayeredDefinitions<dev.incusspawn.config.ImageDef> imageLayers =
            new dev.incusspawn.config.LayeredDefinitions<>("image");
    java.util.Set<String> templatesParentRebuilt = java.util.Set.of();
    private java.util.Set<String> templatesOutOfSync = java.util.Set.of();
    java.util.Set<String> storedSourceTemplates = java.util.Set.of();
    /** Why each built template with no loaded definition has none (#2057): its row says so, and nothing rebuilds it. */
    java.util.Map<String, dev.incusspawn.command.MissingDefinition> missingDefinitions = java.util.Map.of();
    /** Whether a row shows the ◌ of a template with no definition, which the legend then explains. */
    boolean anyMissingDefinition;
    /**
     * Templates marked with Space for one build from F5 (#1131), by name in the order marked: in
     * memory only, they outlive refreshes and the TUI's return from a build or a shell, lose a
     * template that is gone, and clear on Esc or once a build is launched from them.
     */
    private final java.util.SequencedSet<String> markedTemplates = new java.util.LinkedHashSet<>();
    /**
     * Instances marked with Space (#1482), kept like {@link #markedTemplates}: F8 destroys them, F7
     * stops and Shift+F7 restarts the running ones, and launching any of those clears them.
     */
    private final java.util.SequencedSet<String> markedInstances = new java.util.LinkedHashSet<>();
    TableState templateTableState;

    // Instance panel data (bottom)
    List<InstanceInfo> entries;
    List<Row> tableRows;
    private List<InstanceInfo> rowToEntry = List.of();
    private TableState instanceTableState;

    /**
     * Whether the instance table shows the overview's columns (#2241, {@code o}): last use, tokens,
     * active days and GitHub, from the proxy's event log, in place of IP, parent, runtime, age and
     * disk. The rows, the marks and F8 stay the table's own.
     */
    boolean overview;
    /** The event log the overview last read, or null until a read has finished; a refresh keeps it until the next is read. */
    volatile dev.incusspawn.proxy.EventLogReader.Log overviewLog;
    /**
     * The work states read in the guests, GitHub's answer and the merged summaries, each updated
     * as it arrives (#2625), or null before the first read started. A refresh keeps the last
     * read's values until each is read again.
     */
    volatile dev.incusspawn.command.OverviewCommand.Reading overviewReading;
    /** The running instances whose read of the latest refresh has not ended, by name. */
    volatile java.util.Set<String> overviewPending = java.util.Set.of();
    /** How many running instances the latest refresh reads: the title's {@code reading 3/12 instances}. */
    volatile int overviewReadingOf;
    /** The pull requests GitHub answered merged in this session, not asked about again. */
    final dev.incusspawn.command.PullRequestStates.Settled overviewSettled = new dev.incusspawn.command.PullRequestStates.Settled();
    /** GitHub, asked whether the pull requests were merged; tests answer for it. */
    dev.incusspawn.command.PullRequestStates.GitHub overviewGitHub = dev.incusspawn.command.PullRequestStates.api();
    /** The host's config, for each instance's GitHub account; tests give their own. */
    java.util.function.Supplier<SpawnConfig> overviewConfig = SpawnConfig::load;
    /** The model that merges several sessions' closing messages, on each instance's own account; tests answer for it. */
    dev.incusspawn.command.SessionMerge.Model overviewModel = dev.incusspawn.command.SessionMerge.api();
    /** Where merged summaries are kept on the host. */
    java.util.function.Supplier<dev.incusspawn.command.SessionMerge.Cache> overviewCache = dev.incusspawn.command.SessionMerge.Cache::host;
    /** Where the last reading of each guest is kept, shown while it is stopped and written before each stop (#2752). */
    java.util.function.Supplier<dev.incusspawn.command.KeptReads> overviewKept = dev.incusspawn.command.KeptReads::host;

    /** Whether the instance table shows the overview's columns: on {@code o}, or in the Work tab. */
    boolean overviewShown() {
        return overview || view == View.WORK;
    }
    /** Reads the event log; tests give their own. */
    java.util.function.Supplier<dev.incusspawn.proxy.EventLogReader.Log> eventLogReader = new java.util.function.Supplier<>() {
        /** Kept for the session, so a refresh parses only what the log gained (#2625). */
        private dev.incusspawn.proxy.EventLogReader.Incremental log;

        @Override
        public synchronized dev.incusspawn.proxy.EventLogReader.Log get() {
            if (log == null) log = new dev.incusspawn.proxy.EventLogReader.Incremental(dev.incusspawn.Environment.proxyEventLogFile());
            return log.read();
        }
    };
    /** The zone the overview's days and last use are shown in; tests fix it. */
    java.time.ZoneId overviewZone = java.time.ZoneId.systemDefault();
    /** Where the read runs: never the UI thread, which a large log would stall; tests run it in place. */
    java.util.concurrent.Executor overviewExecutor = r -> Thread.ofVirtual().name("isx-overview").start(r);
    /** Where the merge of the selected instance's sessions runs, one at a time; tests run it when they choose. */
    java.util.concurrent.Executor overviewMergeExecutor = r -> Thread.ofVirtual().name("isx-merge").start(r);
    /** The clock IDLE counts from; tests fix it. */
    java.util.function.Supplier<java.time.Instant> overviewClock = java.time.Instant::now;

    /**
     * The person's choice of the Work tab's preview, {@code p}: null for the default, which is the
     * preview beside the table from {@link WorkTable#SIDE_PREVIEW_MIN_WIDTH} columns and none
     * narrower.
     */
    Boolean previewChoice;
    /** The terminal's width at the last frame, for what the keys and the context line say of the preview. */
    volatile int lastWidth = 80;
    /** The first row of the instance table on screen at the last frame, whose offset counts lines (a Work row may take two). */
    volatile int instanceFirstRow;

    /** Whether the Work tab shows the preview on a terminal {@code width} columns wide. */
    boolean previewShown(int width) {
        return previewChoice != null ? previewChoice : width >= WorkTable.SIDE_PREVIEW_MIN_WIDTH;
    }

    /**
     * A merge the selected instance's preview may ask for (#2241): its read, the merger made
     * with that read's config, and the step the merger gave, whose call is not made until the
     * instance is selected with the preview showing. One the watch queued so soon after the last
     * model call for the instance waits until {@code notBefore} (#3290); null asks at once.
     */
    private record PendingMerge(long read, dev.incusspawn.command.SessionMerge.Merger merger, InstanceInfo instance,
                                dev.incusspawn.command.GuestRead guest, dev.incusspawn.command.SessionMerge.Step step,
                                java.time.Instant notBefore) {}

    /** Whether the merge may be asked for now. */
    private boolean due(PendingMerge pending) {
        return pending != null && (pending.notBefore() == null || !overviewClock.get().isBefore(pending.notBefore()));
    }

    /** The merges not asked for yet, by instance name. */
    private final java.util.Map<String, PendingMerge> pendingMerges = new java.util.concurrent.ConcurrentHashMap<>();
    /** The instance whose merge is being made: at most one at a time, so moving the cursor never piles up model calls. */
    private final java.util.concurrent.atomic.AtomicReference<String> mergingNow = new java.util.concurrent.atomic.AtomicReference<>();
    /** The instance whose merged summary is on screen: the preview's, or the open F3 details'. The only one a merge is asked for. */
    private volatile String previewed;
    /**
     * Whether the last frame had room for the Work tab's preview (beside the table, or at least
     * eight rows under it). With {@link #previewShown} it is the one predicate of whether the
     * preview is drawn, which the merge and the context line's hint follow.
     */
    volatile boolean previewFits = true;

    /** Whether the Work tab draws the preview: the person's choice, and room for it. */
    boolean previewDrawn() {
        return view == View.WORK && previewFits && previewShown(lastWidth);
    }

    /** How many sessions the preview says are being merged for {@code name}: waiting for its turn or asked; 0 for none. */
    int mergingSessions(String name) {
        var pending = pendingMerges.get(name);
        // One owed for later is not being merged yet: the summary shown stays
        if (due(pending)) return pending.step().sessions();
        var now = mergingNow.get();
        return name.equals(now) ? mergingCount : 0;
    }
    private volatile int mergingCount;

    /**
     * Notes, on the UI thread, which instance shows its merged summary: the one whose F3 details
     * are open, else the one the Work tab's preview shows. Then asks for its merge.
     */
    private void notePreviewed() {
        var selected = instanceTableState == null || entries == null ? null : selectedEntry(instanceTableState);
        var shown = previewDrawn() && selected != null ? selected.name() : null;
        if (!java.util.Objects.equals(shown, previewLanded)) {
            previewScroll = 0;
            // The cursor moved to another instance: the preview changed away from where the
            // person looks, so where it changed is lit. Opening the preview lights nothing
            if (shown != null && previewLanded != null) {
                motion.settle(PREVIEW_TITLE_KEY);
                motion.settle(PREVIEW_LINK_KEY);
            }
            previewLanded = shown;
        }
        if (mode == Mode.INSTANCE_DETAIL && detailInstanceName != null) previewed = detailInstanceName;
        else previewed = shown;
        mergePreviewed();
    }

    // --- What the Work tab's motion follows (design/visual-language.md "Motion") ---

    /** Where the preview names its instance, and where the divider meets the selected row: lit when the cursor lands on another instance. */
    static final String PREVIEW_TITLE_KEY = "preview:title";
    static final String PREVIEW_LINK_KEY = "preview:link";

    /**
     * The key of a part of {@code instance}'s preview, for the tint that says its value arrived or
     * changed. It names the instance, so a tint never goes on to the next instance's preview.
     */
    static String previewKey(String instance, String part) {
        return "preview:part:" + part + ":" + instance;
    }

    /** The key of a tab, for the tint that says its count changed. */
    static String tabKey(View view) {
        return "tab:" + view;
    }

    /** The instance the preview showed after the last event, or null for none. */
    private String previewLanded;
    /** How far down the preview is scrolled, in lines: J and K move it, and another instance starts at its top. */
    int previewScroll;
    /** The furthest the preview drawn in the last frame scrolls. */
    volatile int previewScrollMost;

    /** What each part of the preview said in the last frame, and of which instance. */
    private String previewSaidOf;
    private Map<String, String> previewSaid = Map.of();

    /**
     * The preview of {@code instance} is drawn with these parts. A part that says something else
     * than in the last frame, of the same instance, is tinted: its value arrived or a read
     * changed it. Another instance's preview tints nothing, since the cursor brought it.
     */
    void previewSays(String instance, List<WorkPreview.Block> blocks) {
        boolean same = instance.equals(previewSaidOf);
        var says = new java.util.HashMap<String, String>();
        for (var block : blocks) {
            says.put(block.key(), block.says());
            if (same && !block.says().equals(previewSaid.get(block.key()))) motion.flash(previewKey(instance, block.key()));
        }
        previewSaidOf = instance;
        previewSaid = says;
    }

    /** What the Work table last said of each instance, by {@code name/what}. */
    private final Map<String, String> workSaid = new java.util.HashMap<>();

    /**
     * The Work table says {@code says} of the instance's {@code what} (its clones, its pull
     * requests), from a finished read. When an earlier read said something else, the row is
     * tinted. The first read of a session tints nothing.
     */
    void workSays(String instance, String what, String says) {
        var before = workSaid.put(instance + "/" + what, says);
        if (before != null && !before.equals(says)) motion.flash(MainScreen.instanceKey(instance));
    }

    /** The counts the tab bar last showed, or null while a search narrows them. */
    private int[] tabCounts;

    /** Tints a tab whose count changed since the last frame, unless a search is what changed it. */
    private void noteTabCounts() {
        if (searchActive) {
            tabCounts = null;
            return;
        }
        var counts = new int[] {templateEntries.size(), entries.size()};
        if (tabCounts != null) {
            if (tabCounts[0] != counts[0]) motion.flash(tabKey(View.TEMPLATES));
            if (tabCounts[1] != counts[1]) motion.flash(tabKey(View.INSTANCES));
        }
        tabCounts = counts;
    }

    /**
     * Asks for the previewed instance's merge, when it needs one and no other is being made. When
     * that ends, the cache holds its answer even if the cursor moved on, and the instance then
     * previewed is asked for next.
     */
    private void mergePreviewed() {
        var name = previewed;
        if (name == null || !due(pendingMerges.get(name)) || !mergingNow.compareAndSet(null, name)) return;
        // Taken only while due: one owed for later is never removed and put back, which could
        // bring back an entry a read dropped in between
        PendingMerge taken;
        while (true) {
            taken = pendingMerges.get(name);
            if (!due(taken)) {
                mergingNow.set(null);
                return;
            }
            if (pendingMerges.remove(name, taken)) break;
        }
        var pending = taken;
        mergingCount = pending.step().sessions();
        mergeAskedAt.put(mergeKey(pending.instance()), overviewClock.get());
        needsRepaint.set(true);
        overviewMergeExecutor.execute(UiThread.leaving(() -> {
            try {
                var merged = pending.step().call().get();
                if (merged != null) publishMerge(name, pending.guest(), merged);
                // A later read may have queued the same question: its answer is in the cache now
                var later = pendingMerges.get(name);
                if (later != null) {
                    var again = later.merger().step(later.instance(), later.guest());
                    if (again.call() == null && pendingMerges.remove(name, later)) {
                        publishMerge(name, later.guest(), again.known());
                    }
                }
            } catch (RuntimeException | Error e) {
                warningLog.add("Could not merge " + name + "'s sessions: " + BaseCommand.failure(e));
            } finally {
                mergingNow.set(null);
                needsRepaint.set(true);
                mergePreviewed();
            }
        }));
    }

    // Storage-pool usage for the top gauge; refreshed in reloadData (not per-frame,
    // since it costs an API call). Null when no pool usage is available.
    IncusClient.PoolUsage poolUsage;
    // The root template that owns the base-image weight this reload — either folded into it
    // (foldBaseWeightIntoRootTemplate) or attributed via its own rfer (applyReferencedTemplateDeltas),
    // or null when it couldn't be attributed. Drives the CoW delete note and the ~ marker.
    String baseTemplateName;
    volatile ProxyHealthCheck.ProxyInfo proxyInfo;
    volatile String vmRestartMessage;
    /**
     * Bare {@code isx}: takes over the terminal until the user quits.
     * Returns false when it failed, having reported why, so the command exits non-zero (#1785).
     */
    public boolean run(PreTuiOutput preTui) {
        this.preTui = preTui;
        try {
            open();
            return true;
        } catch (Exception e) {
            BuildOutput.error(lines(BaseCommand.failure(e)));
            return false;
        }
    }

    private void open() {
        // Before anything else, so no failure here can skip the pause, and before the
        // first reload, so a pause for the user does not leave the listing stale.
        if (preTui != null) {
            preTui.handOver(warning -> Warnings.warn(drawing, lines(warning)), this::waitForUser);
            preTui = null;
        }
        try {
            loadServices();
        } catch (RuntimeException e) {
            // The hand-over moved the held warnings into the log, which nobody will now see
            printUnreadWarnings();
            throw e;
        }
        // The window shows it is isx's while the TUI holds it, and gets its own title back after
        var title = titleTerminal();
        title.pushWindowTitle(WINDOW_TITLE);
        try {
            runTuiLoop();
        } finally {
            title.popWindowTitle();
        }
    }

    /** The window's title while the TUI holds the terminal, a shell's {@code isx:<name>} aside. */
    static final String WINDOW_TITLE = "isx";

    /**
     * Where the TUI sets the window's title: the terminal itself, since the output bound while it
     * draws writes nothing there. Overridable so a test records it.
     */
    Output titleTerminal() {
        return BuildOutput.terminal();
    }

    /** Overridable so a test can fail here, after the hand-over and before the loop. */
    void loadServices() {
        this.incus = RuntimeServices.incus();
        this.toolDefLoader = RuntimeServices.toolDefLoader();
        this.cdiTools = RuntimeServices.toolSetups();
        this.backgroundTasks = RuntimeServices.backgroundTasks();
        this.lockManager = RuntimeServices.lockManager();
    }

    // --- TUI lifecycle ---

    /** Let the user read what was printed before the TUI opens; a seam for tests. */
    void waitForUser() {
        PreTuiOutput.waitForEnter();
    }

    /** The TUI's warnings, oldest first, read-only; for tests. */
    List<String> warningMessages() {
        return warningLog.entries().stream().map(WarningLog.Entry::message).toList();
    }

    /** The runner's settings, less its backend. */
    static TuiConfig.Builder runnerConfig() {
        return TuiConfig.builder()
                .keyboardProtocol(dev.tamboui.terminal.KeyboardProtocol.LEGACY)
                .tickRate(Duration.ofMillis(100));
    }

    /**
     * One session on {@code backend}: draws and handles keys until the runner quits. Every frame
     * ends in {@link ColorFit}, and {@link Motion} runs only here.
     */
    void drawUntilQuit(dev.tamboui.terminal.Backend backend) throws Exception {
        try (var runner = TuiRunner.create(runnerConfig().backend(backend)
                .postRenderProcessor(new ColorFit(theme.depth())).build())) {
            motion.start();
            // Says where the cursor landed after a shell, a branch or an action
            if (returnedTo != null) motion.flash(MainScreen.instanceKey(returnedTo));
            returnedTo = null;
            awake = runner;
            runner.run((event, tui) -> {
                boolean redraw = event == Motion.FrameEvent.NEXT ? motion.frameDue() : handleEvent(event, tui);
                motion.pump(tui);
                return redraw;
            }, this::render);
        } finally {
            awake = null;
            motion.stop();
        }
    }

    /**
     * Wakes the UI thread for what a read left on {@link #onUiThread}, so a key waiting on its
     * answer acts as soon as it lands rather than at the next tick, up to 100 ms later (#3363).
     */
    enum Wake implements dev.tamboui.tui.event.Event { LANDED }

    /** The runner drawing now, which {@link Wake#LANDED} is sent to; null between sessions and in tests. */
    volatile TuiRunner awake;

    /** Draws the TUI until the user quits; overridable so a test can stand in for the terminal. */
    void runTuiLoop() {
        try {
            runTuiLoopUntilQuit();
        } finally {
            // The TUI has quit, not handed the terminal to a shell: a read still running is
            // superseded, so its failure is not announced, and GitHub's client is closed
            overviewReads.incrementAndGet();
            overviewGitHub.close();
            printWaitingResults();
            finishRunningActions(ACTIONS_FINISH_LIMIT);
            printUnreadWarnings();
        }
    }

    /** What the status line says; null when it is free. */
    String statusMessage() {
        return statusLine.message();
    }

    /** A key ended the failure {@code message}, so no later failure in the same words is taken for this one. */
    private void failureSeen(String message) {
        failedActions.values().removeIf(message::equals);
    }

    /** Says how what the terminal was lent for ended, which nothing that ended meanwhile may hide (#3776). */
    void sayOnReturn(boolean worked, String message) {
        if (worked) statusLine.hold(message);
        else statusLine.fail(message);
    }

    /**
     * An edit left the template {@code name} valid: that row is selected on return, whatever the
     * template was called before the edit, and {@code warnings} go to the warning log, in the
     * loader's words where it has any, since the reload on return logs those too.
     */
    void endedValid(String name, List<TemplatesCommand.ValidWarning> warnings) {
        returnToTemplate = name;
        warnings.forEach(w -> drawing.warn(lines(w.inLog())));
    }

    /**
     * Says that the edited template {@code name} is valid, unless the edit raised a warning, such as
     * a missing credential or a changed name: the line is left free to announce that instead.
     * An override the edit created is said either way; a warning is then announced after the next key.
     */
    void announceValidEdit(String name, boolean createdOverride) {
        var override = " now overrides the built-in, and isx upgrades will not update it";
        if (!warningLog.hasUnannounced()) {
            sayOnReturn(true, name + " is valid" + (createdOverride ? "; it" + override : ""));
        } else if (createdOverride) {
            sayOnReturn(true, name + override);
        }
    }

    /** The TUI has closed: warnings nobody opened the dialog for must not vanish with it. */
    private void printUnreadWarnings() {
        for (var entry : warningLog.unreadEntries()) {
            BuildOutput.warn(lines(entry.message()));
        }
    }

    /** Overridable so a test can press keys here and quit. */
    void runTuiLoopUntilQuit() {
        liveRefreshEnabled = SpawnConfig.load().tuiLiveRefreshEnabled();
        if (!liveRefreshEnabled) {
            runTuiSessions();
            return;
        }
        // One subscription for the whole session, including while the TUI is suspended for a
        // shell: an event then just leaves a refresh request, which the full reload on the next
        // TUI entry clears (reloadData drops requests raised before it started).
        watchEvents(incus::openLifecycleEvents);
        try {
            runTuiSessions();
        } finally {
            eventWatcher.close();
            eventWatcher = null;
        }
    }

    /** Follow {@code opener}'s lifecycle events for the session; a test gives a scripted feed. */
    void watchEvents(java.util.function.Supplier<dev.incusspawn.incus.IncusEventStream> opener) {
        eventWatcher = new InstanceEventWatcher(opener, this::onInstanceEvent, () -> {
                    // Events may have been missed meanwhile, the branch source's among them
                    branchSourceTouched = true;
                    liveRefreshRequested.set(true);
                },
                () -> setStatusMessage("Live updates unavailable: refreshing every "
                        + FALLBACK_POLL_MS / 1000 + "s instead")).start();
    }

    private void onInstanceEvent(InstanceEventWatcher.Change change) {
        // A profile's devices and config are in the source's read too, and no instance event says it changed
        // A rename's event names the new name, so one renaming the source away counts as well
        if (change.isProfile() || "instance-renamed".equals(change.action())
                || change.name().equals(branchSourceWatched)) branchSourceTouched = true;
        liveRefreshRequested.set(true);
        if (change.isStart()) {
            long now = System.currentTimeMillis();
            for (long delay : START_FOLLOW_UP_DELAYS_MS) followUpRefreshes.add(now + delay);
        }
    }

    private void runTuiSessions() {
        while (true) {
            String reloadError = null;
            // Every warning goes to the log while the TUI reloads or draws; a build or a shell
            // on the released terminal binds its own output.
            try (var ignored = BuildOutput.bind(drawing)) {
                loader.reloadData();
            } catch (IncusException e) {
                reloadError = e.getMessage();
                clearListingAfterError();
            }
            enterSession(reloadError);

            ProxyLog.setSuppressStderr(true);
            try (var ignored = BuildOutput.bind(drawing)) {
                drawUntilQuit(new LegacyKeyboardBackend());
            } catch (Exception e) {
                // The runner is closed and the drawing binding with it: this reaches the terminal
                BuildOutput.warn(format("TUI unavailable: %s", lines(BaseCommand.failure(e))));
                ListCommand.printTable(entries, BuildOutput.results());
                return;
            } finally {
                ProxyLog.setSuppressStderr(false);
            }

            // Remember template selection for when we re-enter the TUI
            var tpl = selectedTemplate();
            if (tpl != null) returnToTemplate = tpl.name();

            // The terminal is lent out to the action, and the TUI redraws over whatever it prints
            // once it returns: every warning is printed and kept in the log (#1646, #1703).
            if (returnsToInstance(pendingAction)) leaveFor(pendingActionTarget.name());
            try (var released = BuildOutput.bind(Output.copying(BuildOutput.terminal(), drawing))) {
                switch (pendingAction) {
                    case SHELL -> {
                        shellLaunch.shellInto(pendingActionTarget);
                    }
                    case SHELL_NEW_SESSION -> {
                        shellLaunch.shellInto(pendingActionTarget, ShellSession.NEW);
                    }
                    case SHELL_WITH_COMMAND -> {
                        shellLaunch.shellInto(pendingActionTarget, pendingShellCommand, pendingCommandOnly);
                    }
                    case BRANCH -> {
                        try {
                            shellLaunch.createBranchFromModal(InstanceName.of(pendingActionTarget.name()));
                            sayOnReturn(true, "Created branch " + pendingActionTarget.name());
                        } catch (Exception e) {
                            sayOnReturn(false, "Failed to create branch " + pendingActionTarget.name() + ": " + e.getMessage());
                        }
                    }
                    case BUILD_TEMPLATE, BUILD_THEN_BRANCH -> {
                        var args = java.util.Arrays.copyOf(pendingBuildArgs, pendingBuildArgs.length + 1);
                        args[args.length - 1] = "--yes";
                        // The one template the build names, if just one: a batch has no report to show
                        var buildTarget = singleBuildTarget(pendingBuildArgs);
                        if (buildTarget != null) returnToTemplate = buildTarget;
                        try {
                            // Delete any stale report so freshFailureReport cannot mistake it for this build's.
                            // The build writes a new one on failure; on success no report should be shown.
                            // If the delete fails, suppress the report path entirely (buildStart = null)
                            // rather than risk showing a stale report from the same filesystem second.
                            java.time.Instant buildStart = null;
                            if (buildTarget != null) {
                                try {
                                    HostFile.delete(Environment.buildFailureLogFile(buildTarget)).insideOwnDirectory().ifPresent();
                                    buildStart = java.time.Instant.now();
                                } catch (Exception ignored) {}
                            } else {
                                buildStart = java.time.Instant.now();
                            }
                            // The build's warnings reach the log through the released terminal's binding
                            // (a deprecated parent, #1195; dropped tools)
                            var buildResult = Aesh.runner().command(BuildCommand.class).args(args).execute();
                            int exitCode = buildResult != null ? buildResult.getResultValue() : 1;
                            sayOnReturn(exitCode == 0, buildStatusMessage(pendingBuildArgs, exitCode == 0, buildStart));
                            if (exitCode != 0) {
                                pendingAction = PendingAction.BUILD_TEMPLATE;
                                // Its agent has the failure to fix, so its workshop goes on
                                workshopAfterBuild = null;
                            }
                        } catch (Exception e) {
                            workshopAfterBuild = null;
                            sayOnReturn(false, "Failed to build: " + e.getMessage());
                            pendingAction = PendingAction.BUILD_TEMPLATE;
                        }
                    }
                    case NEW_TEMPLATE -> {
                        returnToTemplate = pendingActionTarget.name();
                        // What the edit reports goes to the warning log alone, as for EDIT_TEMPLATE
                        try (var logged = BuildOutput.bind(drawing)) {
                            var parent = newTemplate.parent();
                            var dir = newTemplate.locationDir();
                            var targetPath = TemplatesCommand.createTemplateFile(pendingActionTarget.name(), parent, dir);
                            var valid = TemplatesCommand.editLoop(targetPath, pendingActionTarget.name(), false,
                                    this::endedValid);
                            // Not valid when the file was left broken, or the editor never started
                            sayOnReturn(valid, "Created template " + returnToTemplate
                                    + (valid ? "" : ", but its edit did not end with a valid file"));
                        } catch (Exception e) {
                            sayOnReturn(false, "Failed to create template: " + e.getMessage());
                        }
                    }
                    case EDIT_TEMPLATE -> {
                        returnToTemplate = pendingActionTarget.name();
                        // The TUI draws over the terminal as soon as the edit ends, so a warning printed there
                        // would be seen only above a later action's output: they go to the log alone.
                        // Only the findings a "Re-edit?" question is about are on the terminal.
                        try (var logged = BuildOutput.bind(drawing)) {
                            var editCmd = new TemplatesCommand.Edit();
                            editCmd.name = pendingActionTarget.name();
                            editCmd.onValid = this::endedValid;
                            // The edit loop ends invalid when the editor could not start or the file was left broken
                            if (editCmd.doExecute().getResultValue() != 0) {
                                sayOnReturn(false, "Editing template " + pendingActionTarget.name() + " did not end with a valid file");
                            } else {
                                // Renamed in the editor, it overrides nothing, which a warning says
                                announceValidEdit(returnToTemplate, editCmd.createdOverride
                                        && returnToTemplate.equals(pendingActionTarget.name()));
                            }
                        } catch (Exception e) { sayOnReturn(false, "Failed to edit the template: " + e.getMessage()); }
                    }
                    case EXECUTE_ACTION -> {
                        // As isx run reports it: a failure is an error, which the log keeps too
                        boolean succeeded = RunCommand.report(
                                RunCommand.executeAction(pendingToolAction, pendingActionTarget, Prompts.terminal()));
                        if (!succeeded || (pendingToolAction instanceof YamlToolAction yamlAction && !yamlAction.shouldAutoReturn())) {
                            // Its output stays on screen until the user is ready
                            PreTuiOutput.waitForEnter("Press Enter to continue...");
                        }
                    }
                    case ADD_AI_HELP_ACCOUNT -> {
                        try {
                            var config = SpawnConfig.load();
                            var added = helpRetry == null ? AskCommand.answering(config, Prompts.terminal())
                                    : AskCommand.answeringInstead(config, Prompts.terminal(), helpRetry.failed());
                            if (added == null) {
                                // The offer said why and the log keeps its error: the TUI waits,
                                // or it would draw over the offer's last lines at once
                                PreTuiOutput.waitForEnter("Press Enter to continue...");
                            }
                        } catch (Exception e) {
                            // Said where the offer was, and kept in the log, before the TUI draws over it
                            BuildOutput.error(format("could not add an account for AI Help: %s", lines(BaseCommand.failure(e))));
                            PreTuiOutput.waitForEnter("Press Enter to continue...");
                        }
                    }
                    case WORKSHOP -> {
                        if (pendingWorkshopTarget != null) returnToTemplate = pendingWorkshopTarget;
                        try {
                            int code = dev.incusspawn.command.WorkshopCommand.launch(pendingWorkshopTarget);
                            // The TUI draws over the terminal on return, and a workshop ends by naming
                            // its session and the commands that return to it, or its error: read first
                            PreTuiOutput.waitForEnter("Press Enter to continue...");
                            if (code != 0) sayOnReturn(false, "The workshop ended with an error");
                        } catch (Exception e) {
                            BuildOutput.error(format("the workshop did not start: %s", lines(BaseCommand.failure(e))));
                            PreTuiOutput.waitForEnter("Press Enter to continue...");
                        }
                    }
                    case NONE -> { return; }
                }
                // An action that failed mid-step (a branch whose copy or start threw) must not leave the
                // step animating over the TUI we are about to redraw, nor System.out/err guarded.
                BuildOutput.abandonStep();
            }
            // An action's pop (a shell's) left no title on a terminal without a title stack: set the TUI's again
            titleTerminal().windowTitle(WINDOW_TITLE);
        }
    }

    /**
     * Empties every list the panels and the search read after a reload failed, so a session that
     * shows the error can still browse and search; definitions a failed first load never set are empty.
     */
    void clearListingAfterError() {
        listingCleared = true;
        templateEntries = List.of();
        entries = List.of();
        allTemplateEntries = List.of();
        allEntries = List.of();
        templateRows = List.of();
        tableRows = List.of();
        rowToEntry = List.of();
        // The legend under the templates describes rows that are gone
        anyTemplateOutdated = false;
        anyDefinitionChanged = false;
        anyParentRebuilt = false;
        anyMissingDefinition = false;
        if (imageDefs == null) imageDefs = Map.of();
    }

    /**
     * The state a TUI session starts in, after a reload: browse mode (or the error, if the reload
     * failed), nothing pending, and the selection restored to what the last session left.
     */
    void enterSession(String reloadError) {
        var previousAction = pendingAction;
        session++;
        // A key's answer still out from an earlier session does nothing here: its screen is gone (#3363)
        dialogOpenings++;
        // A search left open by a task joined from it would hide rows on return, the instance's own included
        if (searchActive) deactivateSearch();
        mode = Mode.BROWSE;
        if (reloadError != null) {
            errorMessage = reloadError;
            mode = Mode.ERROR;
        }
        pendingAction = PendingAction.NONE;
        if (reloadError == null) refreshSucceeded();

        templateTableState = new TableState();
        instanceTableState = new TableState();

        // Restore template selection by name
        boolean templateRestored = false;
        if (returnToTemplate != null) {
            for (int i = 0; i < templateEntries.size(); i++) {
                if (templateEntries.get(i).name().equals(returnToTemplate)) {
                    templateTableState.select(i);
                    templateRestored = true;
                    break;
                }
            }
        }
        if (!templateRestored) {
            if (!templateEntries.isEmpty()) templateTableState.select(0);
        }
        returnToTemplate = null;

        // The question to ask again belongs to this return alone, whether or not the reload worked
        var retry = previousAction == PendingAction.ADD_AI_HELP_ACCOUNT ? helpRetry : null;
        if (previousAction == PendingAction.ADD_AI_HELP_ACCOUNT) helpRetry = null;
        if (previousAction == PendingAction.ADD_AI_HELP_ACCOUNT && reloadError == null) {
            var config = SpawnConfig.load();
            var targets = AiHelpClient.targets(config);
            if (retry == null) {
                if (!targets.isEmpty()) openHelpChat(config);
            } else {
                // The account added answers the question the others failed, as isx ask asks it
                targets.stream().filter(t -> !retry.failed().contains(t)).findFirst().ifPresent(added -> {
                    openHelpChat(config);
                    helpChat.askAgain(retry.question(), retry.attach(), added, retry.failed());
                });
            }
        }
        if (previousAction == PendingAction.BUILD_THEN_BRANCH) {
            var tpl = templateEntries.stream()
                    .filter(t -> t.name().equals(branchSourceName))
                    .findFirst().orElse(null);
            if (tpl != null && !"not built".equals(tpl.buildStatus())) {
                openBranchModal(tpl.name());
            }
        }

        // Returning from a shell, a branch or an action: the cursor goes back to its instance
        returnedTo = null;
        if (returning != null) {
            var back = returning;
            returning = null;
            focusOnReturn(Panel.INSTANCES);
            if (selectInstanceNamed(instanceTableState, back.name())) {
                returnedTo = back.name();
            } else {
                // A branch that made nothing had no row: the cursor stays on the instance it was on.
                // An instance gone while the terminal was away: its nearest neighbour still listed,
                // as for a deleted row
                var at = back.row() >= 0 && back.row() < back.rows().size() ? back.rows().get(back.row()) : null;
                boolean stayed = at != null && selectInstanceNamed(instanceTableState, at);
                if (!stayed && !selectNeighbour(instanceTableState, back.rows(), back.row())) {
                    selectFirstDataRow(instanceTableState);
                }
                if (back.listed() && reloadError == null) sayGone(back.name());
            }
        } else {
            selectFirstDataRow(instanceTableState);
            focusOnReturn(Panel.TEMPLATES);
        }
        if (view == View.STORAGE) {
            // A build fills the host caches
            hostCachesStale = true;
            // A failed reload left no rows to scan with: the tab keeps its tree until a refresh succeeds
            if (reloadError == null) {
                withdrawStorageFailure();
                readStorage();
            }
        }

        var afterBuild = workshopAfterBuild;
        workshopAfterBuild = null;
        if (afterBuild != null && reloadError == null) {
            workshopModal().openAfterBuild(workshopSummary, afterBuild);
            mode = Mode.WORKSHOP;
        }
    }

    void publishRows() {
        var names = templateEntries.stream().map(TemplateInfo::name).collect(java.util.stream.Collectors.toSet());
        markedTemplates.retainAll(names);
        markedInstances.retainAll(entries.stream().map(InstanceInfo::name).collect(java.util.stream.Collectors.toSet()));
        allTemplateEntries = new ArrayList<>(templateEntries);
        allEntries = new ArrayList<>(entries);
        listingCleared = false;
        templateDetail.invalidate();
        rebuildRowData();
        // Only here, after a listing that loaded: the one a failed reload left empty forgets nothing
        forgetGoneFromOverview(allEntries);
    }

    static final long PROXY_AUTH_CHECK_INTERVAL_MS = 30_000;

    // --- Event handling ---

    private boolean handleEvent(Event event, TuiRunner tui, TableState tableState) {
        var lineBefore = statusMessage();
        // A key that does nothing else still brings up what waited, which must be drawn to be seen
        boolean handled = dispatchEvent(event, tui, tableState) | !java.util.Objects.equals(lineBefore, statusMessage());
        // After the key moved the cursor or changed the tab: the merge follows the previewed instance
        notePreviewed();
        return handled;
    }

    /** Ends this drawing session, so the build the workshop dialog asked for gets the terminal. */
    private boolean lendToWorkshopBuild(TuiRunner tui) {
        workshopBuildRequested = false;
        tui.quit();
        return true;
    }

    private boolean dispatchEvent(Event event, TuiRunner tui, TableState tableState) {
        if (event == Wake.LANDED) {
            boolean ran = runUiTasks();
            return workshopBuildRequested ? lendToWorkshopBuild(tui) : ran;
        }
        if (event instanceof TickEvent) {
            // Not over the workshop dialog, whose question after a build would be lost: it waits for the close.
            // Nor beside a clean, which may delete the image the build starts from
            if (deferredBuildForBranch && !proxyRestart.running() && mode != Mode.WORKSHOP && mode != Mode.CLEANING) {
                var status = proxyRestartStatus;
                if (status != null) {
                    deferredBuildForBranch = false;
                    proxyRestartStatus = null;
                    if (status == ProxyHealthCheck.ProxyStatus.RUNNING) {
                        // A restart that gave up waiting before the proxy was ready must not be said after the build
                        endProxyRestartLines();
                        pendingAction = PendingAction.BUILD_THEN_BRANCH;
                        pendingBuildArgs = new String[]{branchSourceName};
                        returnToTemplate = branchSourceName;
                        tui.quit();
                        return true;
                    }
                    // The restart's own words when it said why, so one failure takes one key
                    var said = proxyRestartFailure;
                    setFailureMessage(said != null ? said : PROXY_RESTART_FAILED + "'isx proxy status' says why");
                } else {
                    var client = incus;
                    deferredBuildCheck.start(r -> Thread.ofVirtual().name("tui-proxy-check").start(r), () -> {
                        try {
                            proxyRestartStatus = ProxyHealthCheck.check(client);
                        } catch (RuntimeException | Error e) {
                            proxyRestartStatus = ProxyHealthCheck.ProxyStatus.NOT_RUNNING;
                        }
                    }, () -> needsRepaint.set(true));
                }
            }
            pollWorkshop();
            boolean repaint = needsRepaint.getAndSet(false);
            repaint |= backgroundTasks.cleanupCompleted(TASK_DISPLAY_DURATION);
            repaint |= backgroundTasks.consumeCompletedNotification();
            // The event log read off the UI thread may find more for the Work tab's search
            refilterIfStale();
            repaint |= runUiTasks();
            if (workshopBuildRequested) return lendToWorkshopBuild(tui);
            repaint |= tickLiveRefresh(tableState);
            watchOverview();
            // An account change that ended while another dialog covered the details reads them again
            refreshDetailAccountsIfStale();
            repaint |= applyDetailFiles();
            return repaint || !pendingStatusMessages.isEmpty()
                    || (warningLog.hasUnannounced() && statusLine.canAnnounce());
        }
        if (!(event instanceof KeyEvent key)) return false;
        // Browse mode releases the hold itself, before the key sets its own message. An action's failure
        // and text to copy stay while keys go to a dialog or the search, which would take them at the first letter typed.
        if (statusLine.stays() && !statusLine.showsKept() && (searchActive || mode != Mode.BROWSE)) statusLine.release();
        // Ctrl+L redraws the whole screen in any mode, wiping anything else that wrote to the
        // terminal (#1681). In browse mode it also starts a reload; the rows on screen are redrawn meanwhile.
        if (key.hasCtrl() && key.isCharIgnoreCase('l')) {
            if (!searchActive && mode == Mode.BROWSE) handleBrowseEvent(key, tui, tableState);
            tui.terminal().clear();
            return true;
        }
        // The task picker opened from the search keeps the filter under it, and takes its own keys
        if (searchActive && mode == Mode.BROWSE) return handleSearchEvent(key, tui, tableState);
        if (!mode.ownsDigits()) key = DigitKeys.asFunctionKey(key);
        return switch (mode) {
            case BROWSE -> handleBrowseEvent(key, tui, tableState);
            case CONFIRM_DELETE -> handleConfirmDeleteEvent(key, tui, tableState);
            case CONFIRM_MARKED_STOP -> handleConfirmMarkedStopEvent(key);
            case BUILD_MENU -> handleBuildMenuEvent(key, tui);
            case CONFIRM_STOP_FOR_RENAME -> handleConfirmStopForRenameEvent(key, tui, tableState);
            case CONFIRM_BUILD_FOR_BRANCH -> handleConfirmBuildForBranchEvent(key, tui);
            case CONFIRM_STORAGE_CLEAN -> handleConfirmStorageCleanEvent(key);
            case BRANCH -> handleBranchEvent(key, tui, tableState);
            case EDIT -> handleEditEvent(key, tableState);
            case NEW_TEMPLATE -> handleNewTemplateEvent(key, tui);
            case TEMPLATE_DETAIL -> handleTemplateDetailEvent(key, tui);
            case INSTANCE_DETAIL -> handleInstanceDetailEvent(key, tui);
            case ACCOUNTS -> handleAccountsEvent(key);
            case INFO -> handleInfoEvent(key, tui);
            case WARNINGS -> {
                if (!warningsModal.handleKey(key)) mode = Mode.BROWSE;
                yield true;
            }
            case WORKSHOP -> {
                if (!workshopModal.handleKey(key)) mode = Mode.BROWSE;
                yield true;
            }
            case HELP_CHAT -> {
                if (!helpChat.handleKey(key)) {
                    mode = Mode.BROWSE;
                    if (helpChat.addRequested()) {
                        // Every account failed the question: add one outside the TUI, then ask it again (#2605)
                        helpRetry = new HelpRetry(helpChat.question(), helpChat.attached(), helpChat.failed());
                        pendingAction = PendingAction.ADD_AI_HELP_ACCOUNT;
                        tui.quit();
                    }
                }
                yield true;
            }
            case ERROR -> { mode = Mode.BROWSE; yield true; }
            case CLEAN_CONFIRM -> handleCleanConfirmEvent(key, tableState);
            case CLEANING -> {
                // Nothing starts beside a clean; quitting stays possible, or a wedged Incus would hold the TUI
                if (key.isCtrlC()) tui.quit();
                yield true;
            }
            case CLEAN_RESULT -> { mode = Mode.BROWSE; yield true; }
            case ACTIONS -> handleActionsEvent(key, tui);
            case TASK_PICKER -> handleTaskPickerEvent(key, tui);
        };
    }

    private boolean handleBrowseEvent(KeyEvent key, TuiRunner tui, TableState tableState) {
        // Global keys (both panels)
        if (key.isKey(KeyCode.F10) || key.isCtrlC() || (key.hasCtrl() && key.isChar('d'))
                || key.isChar('q') || (key.hasCtrl() && key.isCharIgnoreCase('q'))) {
            tui.quit();
            return true;
        }
        // The line has been seen now: what waited behind it takes it, until this key sets its own.
        statusLine.key();

        // Esc has no other meaning in browse mode: it drops the marks on both tables
        int marks = markedTemplates.size() + markedInstances.size();
        if (key.isKey(KeyCode.ESCAPE) && marks > 0) {
            // Said, since the other table's marks are easy to miss
            statusLine.answer("Cleared " + marks + (marks == 1 ? " mark" : " marks"));
            markedTemplates.clear();
            markedInstances.clear();
            return true;
        }
        if (key.isKey(KeyCode.F1)) {
            about.open();
            mode = Mode.INFO;
            return true;
        }
        // Tab or Shift+Tab: switch panels
        if (key.isKey(KeyCode.TAB) || ShiftTabBindings.isShiftTab(key)) {
            focusOtherPanel();
            return true;
        }
        // Left and Right (h and l, beside j and k): switch tabs
        boolean plain = !key.hasCtrl() && !key.hasAlt();
        if (key.isKey(KeyCode.LEFT) || (plain && key.isChar('h'))) {
            showNeighbour(-1);
            return true;
        }
        if (key.isKey(KeyCode.RIGHT) || (plain && key.isChar('l'))) {
            showNeighbour(1);
            return true;
        }
        // Refresh data. 'r' is the TUI-idiomatic binding (k9s/lazygit/btop);
        // Ctrl+L is kept as an alias for the terminal "redraw screen" reflex; handleEvent clears.
        if ((!key.hasCtrl() && key.isCharIgnoreCase('r')) || (key.hasCtrl() && key.isCharIgnoreCase('l'))) {
            // An explicit reload reports definition problems again, so a warning that is still
            // true is announced again rather than silently deduplicated.
            Warnings.forgetReported(drawing);
            // The Storage tab is scanned once this reload is on screen, since it shows the same listing
            hostCachesStale = true;
            // Asked for again, so a scan that still fails says so again
            withdrawStorageFailure();
            refreshData(tableState);
            if (overviewShown()) readOverview();
            return true;
        }
        if (!key.hasCtrl() && key.isChar(WarningsModal.KEY.charAt(0))) {
            warningsModal.open();
            mode = Mode.WARNINGS;
            return true;
        }
        if (!key.hasCtrl() && key.isCharIgnoreCase('c')) {
            // Scanned off the UI thread under its progress line, which goes when the scan ends (#3363)
            progressMessage = "Scanning the storage pool";
            actWhenRead(() -> {
                try {
                    return java.util.Optional.ofNullable(CleanCommand.scanPool(incus));
                } finally {
                    onUiThread.add(() -> progressMessage = null);
                }
            }, cleanScan -> {
                if (cleanScan.isEmpty()) {
                    statusLine.answer(NO_POOL_TO_CLEAN);
                } else {
                    clean = new CleanModal(modal, theme, cleanScan.get());
                    mode = Mode.CLEAN_CONFIRM;
                }
            }, "Failed to clean the pool: ");
            return true;
        }
        if (key.isChar('/') && view != View.STORAGE) {
            activateSearch();
            return true;
        }
        if (!key.hasCtrl() && !key.hasAlt() && key.isChar(WorkshopModal.KEY.charAt(0))) {
            openWorkshopReview();
            return true;
        }
        // N: a workshop for a new template, so it needs no selected one
        if (key.isChar(NEW_WORKSHOP_KEY.charAt(0)) && !key.hasCtrl() && !key.hasAlt()) {
            startWorkshop(null, tui);
            return true;
        }
        if (!key.hasCtrl() && key.isChar('?')) {
            openWhenRead(SpawnConfig::load, config -> openHelpChat(config, tui));
            return true;
        }

        if (view == View.STORAGE) {
            return handleStorageBrowseEvent(key, tui);
        }
        return (focusedPanel == Panel.TEMPLATES)
                ? handleTemplateBrowseEvent(key, tui, tableState)
                : handleInstanceBrowseEvent(key, tui, tableState);
    }

    InstanceInfo findInstance(String name) {
        if (name == null) return null;
        var list = allEntries != null ? allEntries : entries;
        if (list == null) return null;
        for (var e : list) if (name.equals(e.name())) return e;
        return null;
    }

    private TemplateInfo findTemplate(String name) {
        if (name == null) return null;
        var list = allTemplateEntries != null ? allTemplateEntries : templateEntries;
        if (list == null) return null;
        for (var t : list) if (name.equals(t.name())) return t;
        return null;
    }

    /** Opens the details of {@code selected}, which must be the instance table's selected row. */
    private void openInstanceDetail(InstanceInfo selected) {
        instanceDetail.open();
        detailInstanceName = selected.name();
        // Shown once their files are read, off the UI thread
        detailAccountUses = List.of();
        detailMcpScope = null;
        detailRegisteredWith = List.of();
        instanceDetail.rexTailscaleUrl = null;
        instanceDetail.filesRead = false;
        // This read covers an account change that ended while the details were closed
        detailAccountsStale.set(false);
        readDetailFiles(selected);
        mode = Mode.INSTANCE_DETAIL;
    }

    private boolean handleStorageBrowseEvent(KeyEvent key, TuiRunner tui) {
        if (key.isKey(KeyCode.DOWN) || key.isChar('j')) { storageView.move(1); return true; }
        if (key.isKey(KeyCode.UP) || key.isChar('k')) { storageView.move(-1); return true; }
        if (key.isKey(KeyCode.PAGE_DOWN)) { storageView.move(PAGE_SIZE); return true; }
        if (key.isKey(KeyCode.PAGE_UP)) { storageView.move(-PAGE_SIZE); return true; }
        if (key.isKey(KeyCode.HOME) || key.isChar('g')) { storageView.selectFirst(); return true; }
        if (key.isKey(KeyCode.END) || key.isChar('G')) { storageView.selectLast(); return true; }

        var row = storageView.selectedRow();
        if (row == null) return false;

        if (key.isKey(KeyCode.F3)) {
            if (row.kind() == StorageModel.RowKind.TEMPLATE) {
                var tpl = findTemplate(row.targetName());
                if (tpl != null) {
                    int idx = templateEntries.indexOf(tpl);
                    if (idx < 0 && searchActive) {
                        deactivateSearch();
                        idx = templateEntries.indexOf(tpl);
                    }
                    if (idx >= 0) {
                        templateTableState.select(idx);
                        templateDetailConfig.set(null);
                        templateDetailHostRepos.clear();
                        templateDetailHostRepoLooking.clear();
                        templateDetailSession++;
                        templateDetail.open();
                        mode = Mode.TEMPLATE_DETAIL;
                        return true;
                    }
                }
            } else if (row.kind() == StorageModel.RowKind.INSTANCE) {
                var inst = findInstance(row.targetName());
                if (inst != null) {
                    // The details and their keys act on the instance table's selected row
                    boolean selected = selectInstanceNamed(instanceTableState, inst.name());
                    if (!selected && searchActive) {
                        deactivateSearch();
                        selected = selectInstanceNamed(instanceTableState, inst.name());
                    }
                    if (selected) {
                        openInstanceDetail(inst);
                        return true;
                    }
                }
            }
            return false;
        }

        if (key.isKey(KeyCode.F2) && row.kind() == StorageModel.RowKind.INSTANCE) {
            var inst = findInstance(row.targetName());
            if (inst == null) return false;
            if (isBusy(inst)) { statusLine.answer(busy(inst)); return true; }
            whenPresent(inst.name(), () -> actOnInstance(key, inst, tui));
            return true;
        }

        if (key.isKey(KeyCode.F4)) {
            if (row.kind() == StorageModel.RowKind.TEMPLATE && row.targetName() != null) {
                var tpl = findTemplate(row.targetName());
                if (tpl != null && isBusy(tpl)) { statusLine.answer(busy(tpl)); return true; }
                whenPresent(row.targetName(), () -> openBranchModal(row.targetName()));
                return true;
            }
            if (row.kind() == StorageModel.RowKind.INSTANCE && row.targetName() != null) {
                var inst = findInstance(row.targetName());
                if (inst != null && isBusy(inst)) { statusLine.answer(busy(inst)); return true; }
                whenPresent(row.targetName(), () -> openBranchModal(row.targetName()));
                return true;
            }
            return false;
        }

        if (key.isKey(KeyCode.F7) && row.kind() == StorageModel.RowKind.INSTANCE) {
            var inst = findInstance(row.targetName());
            if (inst == null || !isRunning(inst)) return false;
            if (isBusy(inst)) { statusLine.answer(busy(inst)); return true; }
            whenPresent(inst.name(), () -> actOnInstance(key, inst, tui));
            return true;
        }

        if (key.isKey(KeyCode.ENTER)) {
            if (StorageView.isCleanableBucket(row)) {
                pendingStorageClean = row;
                mode = Mode.CONFIRM_STORAGE_CLEAN;
                return true;
            }
            if (row.kind() == StorageModel.RowKind.INSTANCE) {
                var inst = findInstance(row.targetName());
                if (inst != null) {
                    if (isBusy(inst)) { statusLine.answer(busy(inst)); return true; }
                    whenPresent(inst.name(), () -> actOnInstance(key, inst, tui));
                    return true;
                }
            }
            return false;
        }

        if (isDestroyKey(key) && !key.hasShift()) {
            switch (row.kind()) {
                case TEMPLATE -> {
                    var tpl = findTemplate(row.targetName());
                    if (tpl != null && isBusy(tpl)) { statusLine.answer(busy(tpl)); return true; }
                    whenPresent(row.targetName(), () -> openDeleteConfirm(row.targetName()));
                    return true;
                }
                case INSTANCE, FAILED_BUILD -> {
                    var inst = findInstance(row.targetName());
                    if (inst != null && isBusy(inst)) { statusLine.answer(busy(inst)); return true; }
                    whenPresent(row.targetName(), () -> openDeleteConfirm(row.targetName()));
                    return true;
                }
                case GHOST -> {
                    if (row.destroyNames().isEmpty()) {
                        statusLine.answer(StorageView.keptByText(row));
                        return true;
                    }
                    // One left out would keep the deleted parent, so none is destroyed
                    var busy = row.destroyNames().stream().map(this::findInstance)
                            .filter(i -> i != null && isBusy(i)).findFirst();
                    if (busy.isPresent()) {
                        statusLine.answer(busy(busy.get()));
                        return true;
                    }
                    var ordered = derivedFirst(row.destroyNames());
                    whenAllPresent(ordered, () -> {
                        deleteConfirm = DeleteConfirm.ofSeveral(modal, ordered, DeleteConfirm.Kind.INSTANCE);
                        mode = Mode.CONFIRM_DELETE;
                    });
                    return true;
                }
                case UNUSED_IMAGES, BASE_IMAGES, DNF_CACHE, HOST_CACHE_ROOT, HOST_CACHE_DIR -> {
                    if (!StorageView.isCleanableBucket(row)) {
                        statusLine.answer("Clean loose files from ~/.cache/incus-spawn.");
                        return true;
                    }
                    pendingStorageClean = row;
                    mode = Mode.CONFIRM_STORAGE_CLEAN;
                    return true;
                }
                case ORPHAN -> {
                    statusLine.answer("Orphaned subvolume is not in Incus — run 'isx doctor' to remove it.");
                    return true;
                }
                default -> {
                    return false;
                }
            }
        }
        return false;
    }

    private boolean handleConfirmStorageCleanEvent(KeyEvent key) {
        var target = pendingStorageClean;
        if (key.isCharIgnoreCase('y') || key.isKey(KeyCode.ENTER)) {
            mode = Mode.BROWSE;
            pendingStorageClean = null;
            if (target != null) runStorageClean(target);
            return true;
        }
        // Any other key cancels, as the dialog says
        mode = Mode.BROWSE;
        pendingStorageClean = null;
        return true;
    }

    /**
     * Every clean runs behind a dialog that keeps a build from starting beside it: images and the DNF
     * cache as the {@code c} dialog cleans them ({@link #cleanPool}), and a host cache too, since its
     * own check for a build using the cache runs only once, before the delete.
     */
    private void runStorageClean(StorageModel.StorageRow row) {
        switch (row.kind()) {
            case UNUSED_IMAGES, BASE_IMAGES, DNF_CACHE -> {
                clean = CleanModal.ofOne(modal, theme, row.kind());
                cleanPool(instanceTableState);
            }
            case HOST_CACHE_ROOT, HOST_CACHE_DIR -> cleanHostCache(row);
            default -> {}
        }
    }

    private void cleanHostCache(StorageModel.StorageRow row) {
        clean = CleanModal.ofHostCache(modal, theme);
        mode = Mode.CLEANING;
        readForDialog(() -> {
            Throwable failure = null;
            try {
                CleanCommand.cleanHostCache(row.cachePath());
            } catch (Exception | Error e) {
                // An Error too, or the dialog would say the clean is under way for ever
                failure = e;
            }
            var failed = failure;
            onUiThread.add(() -> {
                mode = Mode.BROWSE;
                if (failed == null) {
                    setStatusMessage("Cleaned " + row.name());
                } else {
                    var why = failed.getMessage() != null ? failed.getMessage() : failed.toString();
                    setFailureMessage("Failed to clean " + row.name() + ": " + why);
                }
                // A clean that failed may have deleted a part of it
                hostCachesStale = true;
                if (view == View.STORAGE) readStorage();
            });
            landed();
        });
        // A reader that ran it already, as the tests' does, shows it now
        runUiTasks();
    }

    private String storageCleanConfirmMessage(StorageModel.StorageRow row) {
        var size = row.totalReclaimBytes() > 0 ? " (" + row.formattedReclaim() + ")" : "";
        return switch (row.kind()) {
            case UNUSED_IMAGES -> "Delete all unused images" + size + "?";
            case BASE_IMAGES -> "Delete cached base images" + size + "? The next build downloads them again.";
            case DNF_CACHE -> "Delete the DNF build cache volume" + size + "? The next build downloads its packages again.";
            case HOST_CACHE_ROOT -> "Delete host caches in ~/.cache/incus-spawn" + size + "? Lock files stay.";
            case HOST_CACHE_DIR -> "Delete host cache '" + row.name() + "'" + size + "?";
            default -> "Clean " + row.name() + "?";
        };
    }

    private boolean handleTemplateBrowseEvent(KeyEvent key, TuiRunner tui, TableState tableState) {
        // Navigation within template panel
        if (key.isKey(KeyCode.DOWN) || key.isChar('j')) {
            var idx = templateTableState.selected();
            if (idx != null && idx < templateEntries.size() - 1) templateTableState.select(idx + 1);
            return true;
        }
        if (key.isKey(KeyCode.UP) || key.isChar('k')) {
            var idx = templateTableState.selected();
            if (idx != null && idx > 0) templateTableState.select(idx - 1);
            return true;
        }
        if (key.isKey(KeyCode.PAGE_DOWN)) {
            var idx = templateTableState.selected();
            if (idx != null) templateTableState.select(Math.min(idx + PAGE_SIZE, templateEntries.size() - 1));
            return true;
        }
        if (key.isKey(KeyCode.PAGE_UP)) {
            var idx = templateTableState.selected();
            if (idx != null) templateTableState.select(Math.max(idx - PAGE_SIZE, 0));
            return true;
        }
        if (key.isKey(KeyCode.HOME) || key.isChar('g')) {
            if (!templateEntries.isEmpty()) templateTableState.select(0);
            return true;
        }
        if (key.isKey(KeyCode.END) || key.isChar('G')) {
            if (!templateEntries.isEmpty()) templateTableState.select(templateEntries.size() - 1);
            return true;
        }

        var template = selectedTemplate();
        if (template == null) return false;

        // Space: mark or unmark the template for a build of several from F5
        if (key.isChar(' ')) {
            if (!markedTemplates.remove(template.name())) markedTemplates.add(template.name());
            return true;
        }

        // F3: Show template details
        if (key.isKey(KeyCode.F3)) {
            templateDetailConfig.set(null);
            templateDetailHostRepos.clear();
            templateDetailHostRepoLooking.clear();
            templateDetailSession++;
            templateDetail.open();
            mode = Mode.TEMPLATE_DETAIL;
            return true;
        }

        // F5 with marks: the row under the cursor may not be built at all, so each option checks
        // the templates it builds instead
        if (key.isKey(KeyCode.F5) && !markedTemplates.isEmpty()) {
            whenProxyServes(() -> openBuildMenu(template));
            return true;
        }

        // F8 with marks: destroy the marked built templates, whatever the row under the cursor
        if (isDestroyKey(key) && !key.hasShift() && !markedTemplates.isEmpty()) {
            confirmDestroyMarkedTemplates();
            return true;
        }

        // Block all actions if there's a pending operation
        if (isBusy(template)) {
            statusLine.answer(busy(template));
            return true;
        }

        // F5: Open build menu
        if (key.isKey(KeyCode.F5)) {
            whenProxyServes(() -> openBuildMenu(template));
            return true;
        }

        // Enter/F4: Branch from template (only if built)
        if (key.isKey(KeyCode.ENTER) || key.isKey(KeyCode.F4)) {
            if ("not built".equals(template.buildStatus())) {
                branchSourceName = template.name();
                mode = Mode.CONFIRM_BUILD_FOR_BRANCH;
                return true;
            }
            whenPresent(template.name(), () -> openBranchModal(template.name()));
            return true;
        }

        // Shift+F8 or Shift+Delete: Destroy all built templates
        if (isDestroyKey(key) && key.hasShift()) {
            var anyBuilt = templateEntries.stream()
                    .anyMatch(t -> !"not built".equals(t.buildStatus()));
            if (!anyBuilt) {
                statusLine.answer("There is no built template to destroy.");
                return true;
            }
            openDeleteConfirm("--all");
            return true;
        }

        // F8 or Delete: Destroy template
        if (isDestroyKey(key)) {
            if ("not built".equals(template.buildStatus())) {
                statusLine.answer("Template " + template.name() + " is not built, so there is nothing to destroy.");
                return true;
            }
            whenPresent(template.name(), () -> openDeleteConfirm(template.name()));
            return true;
        }

        // n: New child template
        if (key.isChar('n')) {
            openNewTemplateModal(template.name());
            return true;
        }

        // W: a workshop that improves the selected template, on the terminal the TUI lends it
        if (key.isChar(WORKSHOP_KEY.charAt(0)) && !key.hasCtrl() && !key.hasAlt()) {
            startWorkshop(template.name(), tui);
            return true;
        }

        return false;
    }

    private boolean handleInstanceBrowseEvent(KeyEvent key, TuiRunner tui, TableState tableState) {
        // Navigation within instance panel
        if (key.isKey(KeyCode.DOWN) || key.isChar('j')) { selectNextDataRow(tableState, 1); return true; }
        if (key.isKey(KeyCode.UP) || key.isChar('k'))   { selectNextDataRow(tableState, -1); return true; }
        if (key.isKey(KeyCode.PAGE_DOWN))                { for (int n = 0; n < PAGE_SIZE; n++) selectNextDataRow(tableState, 1); return true; }
        if (key.isKey(KeyCode.PAGE_UP))                  { for (int n = 0; n < PAGE_SIZE; n++) selectNextDataRow(tableState, -1); return true; }
        if (key.isKey(KeyCode.HOME) || key.isChar('g'))    { selectFirstDataRow(tableState); return true; }
        if (key.isKey(KeyCode.END) || key.isChar('G'))   { selectLastDataRow(tableState); return true; }

        var selected = selectedEntry(tableState);
        if (selected == null) return false;

        // Space: mark or unmark the instance for F8, F7 or Shift+F7 on several
        if (key.isChar(' ')) {
            if (!markedInstances.remove(selected.name())) markedInstances.add(selected.name());
            return true;
        }
        // o: the overview's columns, or the table's own again (#2241)
        if (key.isChar('o') && !key.hasCtrl()) {
            if (view == View.WORK) {
                show(View.INSTANCES);
                overview = false;
                return true;
            }
            overview = !overview;
            if (overview) readOverview(OverviewRead.SHOWN);
            return true;
        }
        // p: on the Work tab, the preview of the selected instance, shown or hidden, whatever the
        // instance is doing; F6 edits the purpose there
        if (key.isChar('p') && !key.hasCtrl() && view == View.WORK) {
            previewChoice = !previewShown(lastWidth);
            return true;
        }
        // J and K: the preview's text, a line down or up, where it does not all fit
        if (view == View.WORK && previewDrawn() && !key.hasCtrl() && (key.isChar('J') || key.isChar('K'))) {
            int to = previewScroll + (key.isChar('J') ? 1 : -1);
            previewScroll = Math.max(0, Math.min(previewScrollMost, to));
            return true;
        }
        // With marks, F8, F7 and Shift+F7 act on the marked instances and leave the cursor row alone
        if (!markedInstances.isEmpty() && ((isDestroyKey(key) && !key.hasShift()) || key.isKey(KeyCode.F7))) {
            actOnMarkedInstances(key);
            return true;
        }

        // F3: Show instance details (always accessible, even during operations)
        if (key.isKey(KeyCode.F3)) {
            openInstanceDetail(selected);
            return true;
        }

        // Shift+F8 or Shift+Delete: Destroy all instances
        if (isDestroyKey(key) && key.hasShift()) {
            if (entries.isEmpty()) {
                statusLine.answer("There are no instances to destroy.");
                return true;
            }
            openDeleteConfirm("--all-instances");
            return true;
        }
        // Block actions that mutate the selected instance if there's a pending operation
        if (isBusy(selected)) {
            statusLine.answer(busy(selected));
            return true;
        }
        if (isInstanceActionKey(key, selected)) {
            whenPresent(selected.name(), () -> actOnInstance(key, selected, tui));
            return true;
        }
        return actOnInstance(key, selected, tui);
    }

    /** What {@code key} does to the selected instance, once one that acts knows it exists; whether it does anything. */
    private boolean actOnInstance(KeyEvent key, InstanceInfo selected, TuiRunner tui) {
        // F8 or Delete: Destroy instance
        if (isDestroyKey(key)) {
            openDeleteConfirm(selected.name());
            return true;
        }
        if (key.isKey(KeyCode.F2) && key.hasShift()) {
            joinTask(selected, tui::quit);
            return true;
        }
        // F2: a shell; n: a shell in a new session, independent of the others (#2059)
        if (key.isKey(KeyCode.F2) || key.isChar('n')) {
            var target = new ActionContext(selected.name(), selected.machineType());
            var session = key.isChar('n') ? PendingAction.SHELL_NEW_SESSION : PendingAction.SHELL;
            whenShellReady(target, () -> {
                pendingAction = session;
                pendingActionTarget = target;
                tui.quit();
            });
            return true;
        }
        if (key.isChar('a')) {
            openAccountsModal(selected.name(), Mode.BROWSE);
            return true;
        }
        if (key.isKey(KeyCode.ENTER)) {
            whenShellReady(new ActionContext(selected.name(), selected.machineType()), () -> {
                dispatchDefaultAction(selected, () -> tui.quit());
            });
            return true;
        }
        if (key.isKey(KeyCode.F4)) {
            openBranchModal(selected.name());
            return true;
        }
        if (key.isKey(KeyCode.F7) && isRunning(selected)) {
            if (key.hasShift()) restartInBackground(selected);
            else stopInBackground(selected);
            return true;
        }
        if (key.isChar('p') && !key.hasCtrl()) {
            openEdit(selected, EditDialog.Field.PURPOSE, Mode.BROWSE);
            return true;
        }
        if (key.isKey(KeyCode.F6)) {
            openEdit(selected, EditDialog.Field.NAME, Mode.BROWSE);
            return true;
        }
        if (key.isKey(KeyCode.F9)) {
            var all = getActionsForInstance(selected);
            var actions = all.stream()
                    .filter(a -> !a.requiresRunning() || isRunning(selected))
                    .toList();
            if (actions.isEmpty()) {
                // A stopped instance's actions may all need it running, which is not having none
                statusLine.answer(all.isEmpty() ? selected.name() + " has no tool actions"
                        : selected.name() + "'s tool actions need it running");
                return true;
            }
            var context = instanceActions.buildActionContext(selected);
            openWhenRead(() -> ActionsMenu.allowSystemVscode(Environment.strippedEnv("WSL_DISTRO_NAME")), allowSystemVscode -> {
                actionsMenu.open(actions, context, allowSystemVscode);
                mode = Mode.ACTIONS;
            });
            return true;
        }
        return false;
    }

    private static boolean isDestroyKey(KeyEvent key) {
        return key.isKey(KeyCode.F8) || key.isKey(KeyCode.DELETE);
    }

    /**
     * {@code names} with each one after everything derived from it, by the parents the rows record
     * (a template's, or the template or instance an instance was branched from), so a CoW source is
     * destroyed after its copies; otherwise in the order given.
     */
    List<String> derivedFirst(List<String> names) {
        var parentOf = new java.util.HashMap<String, String>();
        for (var t : allTemplateEntries != null ? allTemplateEntries : templateEntries) parentOf.put(t.name(), t.parent());
        for (var i : allEntries != null ? allEntries : entries) parentOf.put(i.name(), i.parent());
        var depth = new java.util.HashMap<String, Integer>();
        for (var name : names) {
            var ancestors = new java.util.HashSet<String>();
            var parent = parentOf.get(name);
            while (parent != null && !parent.isEmpty() && ancestors.add(parent)) parent = parentOf.get(parent);
            depth.put(name, ancestors.size());
        }
        var ordered = new ArrayList<>(names);
        ordered.sort(java.util.Comparator.comparing(depth::get, java.util.Comparator.reverseOrder()));
        return ordered;
    }

    /** Opens the destroy confirmation for the marked built templates, derived ones first. */
    private void confirmDestroyMarkedTemplates() {
        var templates = allTemplateEntries != null ? allTemplateEntries : templateEntries;
        var marked = templates.stream().filter(t -> markedTemplates.contains(t.name())).toList();
        var busy = marked.stream().filter(this::isBusy).findFirst();
        if (busy.isPresent()) {
            statusLine.answer(busy(busy.get()));
            return;
        }
        var built = marked.stream().filter(TemplateInfo::isBuilt).map(TemplateInfo::name).toList();
        if (built.isEmpty()) {
            statusLine.answer(marked.size() == 1 ? "The marked template is not built" : "The marked templates are not built");
            return;
        }
        deleteConfirm = DeleteConfirm.ofSeveral(modal, derivedFirst(built), DeleteConfirm.Kind.TEMPLATE);
        mode = Mode.CONFIRM_DELETE;
    }

    /** F8, F7 or Shift+F7 on the marked instances; refused while any of them has an operation under way. */
    private void actOnMarkedInstances(KeyEvent key) {
        var marked = markedInstanceEntries();
        var busy = marked.stream()
                .filter(this::isBusy)
                .findFirst();
        if (busy.isPresent()) {
            statusLine.answer(busy(busy.get()));
            return;
        }
        whenAllPresent(marked.stream().map(InstanceInfo::name).toList(), () -> actOnMarked(key, marked));
    }

    /** {@link #actOnMarkedInstances} once the marked instances are known to exist. */
    private void actOnMarked(KeyEvent key, List<InstanceInfo> marked) {
        if (isDestroyKey(key)) {
            deleteConfirm = DeleteConfirm.ofSeveral(modal, derivedFirst(marked.stream().map(InstanceInfo::name).toList()),
                    DeleteConfirm.Kind.INSTANCE);
            mode = Mode.CONFIRM_DELETE;
            return;
        }
        var running = marked.stream().filter(Tui::isRunning).toList();
        if (running.isEmpty()) {
            statusLine.answer(marked.size() == 1 ? "The marked instance is not running" : "The marked instances are not running");
            return;
        }
        // Asked first (Sanne, #1482): the marks may be out of sight, and a stop ends what runs there
        markedStopConfirm = new MarkedStopConfirm(modal, running.stream().map(InstanceInfo::name).toList(),
                marked.stream().filter(e -> !isRunning(e)).map(InstanceInfo::name).toList(), key.hasShift());
        mode = Mode.CONFIRM_MARKED_STOP;
    }

    /** y stops or restarts the instances the confirmation lists, those still running; any other key cancels. */
    private boolean handleConfirmMarkedStopEvent(KeyEvent key) {
        mode = Mode.BROWSE;
        if (markedStopConfirm.handleKey(key) != MarkedStopConfirm.Outcome.CONFIRM) return true;
        // Checked again: a refresh may have changed them while the dialog was open
        var names = markedStopConfirm.names();
        var targets = markedInstanceEntries().stream().filter(e -> names.contains(e.name()) && isRunning(e)).toList();
        var busy = targets.stream().filter(this::isBusy).findFirst();
        if (busy.isPresent()) {
            statusLine.answer(busy(busy.get()));
            return true;
        }
        // The user confirmed a longer list: say which of it is left out, on the status line until the
        // next key, and in the warning log
        var targetNames = targets.stream().map(InstanceInfo::name).collect(java.util.stream.Collectors.toSet());
        var dropped = names.stream().filter(n -> !targetNames.contains(n)).toList();
        if (!dropped.isEmpty()) {
            warningLog.add((markedStopConfirm.restart() ? "Not restarted" : "Not stopped") + ", "
                    + dropped.size() + " no longer running or gone: " + String.join(", ", dropped));
            // Announced now and held until the next key, so the stops' own messages wait behind it
            var announced = WarningLog.statusLine(warningLog.takeUnannounced());
            if (announced != null) statusLine.hold(announced);
        }
        if (targets.isEmpty()) return true;   // the marks stay, for another try
        markedInstances.clear();
        for (var instance : targets) {
            if (markedStopConfirm.restart()) restartInBackground(instance);
            else stopInBackground(instance);
        }
        return true;
    }

    private void stopInBackground(InstanceInfo instance) {
        execInBackground(stopping(instance.name()),
                "Stopped " + instance.name(),
                instance.name(),
                "Stopped " + instance.name(),
                Metadata.OP_STOPPING,
                () -> HostIntegration.stopAll(incus, InstanceName.of(instance.name()), drawing, () -> {
                    var incarnation = dev.incusspawn.command.OverviewCommand.incarnation(instance);
                    var kept = overviewKept.get();
                    kept.beforeStop(incus, instance.name(), incarnation, lastUsedAt(instance));
                    stopOrAdvise(instance.name());
                    showKept(kept, instance.name(), incarnation);
                }));
    }

    /**
     * Shows the reading kept of {@code name}, which this isx just stopped, in place of the live
     * read shown while it ran: that one says it may have changed before the stop, which the read
     * before the stop answers.
     */
    private void showKept(dev.incusspawn.command.KeptReads kept, String name, String incarnation) {
        var read = kept.get(name, incarnation);
        if (read == null) return;
        synchronized (overviewLock) {
            if (overviewReading == null) return;
            overviewReading = overviewReading.withGuests(java.util.Map.of(name, read));
        }
        needsRepaint.set(true);
    }

    private void restartInBackground(InstanceInfo instance) {
        execInBackground("Restarting " + instance.name(),
                "Restarted " + instance.name(),
                instance.name(),
                "Restarted " + instance.name(),
                Metadata.OP_RESTARTING,
                // Its warnings (a dropped inbox, spoofing protection the host refused) to the log
                () -> InstanceLifecycle.restartForUse(incus, InstanceName.of(instance.name()), instance.machineType(),
                        instance.mcpCaller(), instance.metadata(), drawing));
    }

    /** Keys that act on the selected instance (as opposed to navigating or viewing it). */
    private boolean isInstanceActionKey(KeyEvent key, InstanceInfo selected) {
        return isDestroyKey(key) || key.isKey(KeyCode.F2) || key.isChar('n')
                || key.isKey(KeyCode.ENTER) || key.isKey(KeyCode.F4) || key.isKey(KeyCode.F6)
                || key.isKey(KeyCode.F9) || key.isChar('a') || (key.isChar('p') && !key.hasCtrl() && view != View.WORK) || (key.isKey(KeyCode.F7) && isRunning(selected));
    }

    private void openNewTemplateModal(String parentName) {
        // config.yaml names the search paths: read off the UI thread like every dialog's reads
        openWhenRead(() -> SpawnConfig.load().getSearchPaths(), searchPaths -> showNewTemplateModal(parentName, searchPaths));
    }

    private void showNewTemplateModal(String parentName, List<String> searchPaths) {
        var locations = new ArrayList<NewTemplateModal.TemplateLocation>();
        for (var sp : searchPaths) {
            var expanded = dev.incusspawn.config.HostResourceSetup.expandHostTilde(sp);
            var dir = java.nio.file.Path.of(expanded).resolve("images");
            locations.add(new NewTemplateModal.TemplateLocation(sp + "/images/", dir));
        }
        locations.add(new NewTemplateModal.TemplateLocation("Project (.incus-spawn/images/)",
                dev.incusspawn.config.ImageDef.projectImagesDir()));
        locations.add(new NewTemplateModal.TemplateLocation("User (~/.config/incus-spawn/images/)",
                dev.incusspawn.config.ImageDef.userImagesDir()));
        newTemplate = new NewTemplateModal(modal, theme, parentName, locations);
        mode = Mode.NEW_TEMPLATE;
    }

    /**
     * What the branch dialog reads off the UI thread before it opens: the source, config.yaml, and
     * for a VM the host figures its limits come from ({@code vmHost}, null for a container), which
     * are a {@code sysctl} process each on macOS.
     */
    private record BranchRead(io.hyperfoil.tools.jjq.value.JqValue source, IncusException failure, SpawnConfig config,
                              dev.incusspawn.incus.ResourceLimits.VmHost vmHost, String swapMark) {}

    private void openBranchModal(String sourceName) {
        watchBranchSource(sourceName);
        openWhenRead(() -> {
            SpawnConfig config = null;
            try {
                config = SpawnConfig.load();
            } catch (RuntimeException e) {
                // The dialog is still worth opening without the account rows
            }
            // Before the source's read: a swap after it moves the mark, so the branch reads it again
            var swapMark = dev.incusspawn.lifecycle.TemplateLock.swapMark(sourceName);
            try {
                // One read of the source serves the defaults and the account rows
                var source = incus.instanceMetadataOrThrow(sourceName);
                var vmHost = source != null && IncusClient.machineType(source) == MachineType.VM
                        ? dev.incusspawn.incus.ResourceLimits.VmHost.read() : null;
                return new BranchRead(source, null, config, vmHost, swapMark);
            } catch (IncusException e) {
                return new BranchRead(null, e, config, null, null);
            }
        }, read -> showBranchModal(sourceName, read));
    }

    private void showBranchModal(String sourceName, BranchRead read) {
        branchSourceName = sourceName;
        var suggestedName = suggestBranchName(sourceName);
        if (read.failure() != null) {
            errorMessage = "Cannot reach Incus: " + read.failure().getMessage();
            mode = Mode.ERROR;
            return;
        }
        var source = read.source();
        if (source == null) {
            mode = Mode.BROWSE;
            sayGone(sourceName);
            return;
        }
        branchSourceRead = source;
        branchSourceSwapMark = read.swapMark();
        // BranchFlow's own defaults, so the dialog offers what 'isx branch' would do (#869)
        var defaults = BranchFlow.defaultsFor(sourceName, source, imageDefs);
        var refusal = BranchFlow.vmUnsupportedOnMacOs(sourceName, defaults.machineType());
        if (refusal != null) {
            mode = Mode.BROWSE;
            refuseAtLength(refusal);
            return;
        }
        // The host's figures as the read found them: on macOS working them out here runs sysctl
        var limits = read.vmHost() == null ? BranchModal.VmLimits.NONE : BranchModal.VmLimits.of(defaults, read.vmHost());
        branch = new BranchModal(modal, theme, sourceName, suggestedName, defaults,
                branchAccountChoicesFor(sourceName, source, read.config()), limits);
        mode = Mode.BRANCH;
    }

    /** Runs what a dialog reads before it opens, off the UI thread; tests swap this to open at once. */
    java.util.concurrent.Executor dialogReader = r -> Thread.ofVirtual().name("tui-dialog-read").start(r);

    /**
     * Hands a dialog's read to {@link #dialogReader}. It counts as off the UI thread even where a
     * test's reader runs it in place, as it is for a person (#3359), so every read goes through here.
     */
    private void readForDialog(Runnable read) {
        dialogReader.execute(UiThread.leaving(read));
    }

    /** Bumped by each dialog that reads before it opens: only the latest opens. */
    private long dialogOpenings;

    /**
     * Read what a dialog needs off the UI thread, so Incus and config.yaml never freeze a key
     * (#3273), then open it on the UI thread. It opens only while the screen is still where the key
     * was pressed and no later dialog was asked for. {@code read} reports its own failures in what it
     * returns.
     */
    private <T> void openWhenRead(java.util.function.Supplier<T> read, java.util.function.Consumer<T> open) {
        actWhenRead(read, open, "Failed to open the dialog: ");
    }

    /**
     * {@link #openWhenRead} for a key that acts rather than opens: an action key's last checks read
     * Incus, the proxy or the guest off the UI thread, and it acts when they land (#3363). A failed
     * read says {@code failed} and why on the status line.
     */
    private <T> void actWhenRead(java.util.function.Supplier<T> read, java.util.function.Consumer<T> act, String failed) {
        long opening = ++dialogOpenings;
        var from = mode;
        withdrawReadFailure();
        readForDialog(() -> {
            try {
                var value = read.get();
                onUiThread.add(() -> {
                    if (opening == dialogOpenings && mode == from) act.accept(value);
                });
            } catch (RuntimeException | Error e) {
                // A key that does nothing still says why
                onUiThread.add(() -> {
                    if (opening == dialogOpenings && mode == from) readFailed(failed + BaseCommand.failure(e));
                });
            } finally {
                landed();
            }
        });
        // A reader that ran it already, as the tests' does, opens it now
        runUiTasks();
    }

    /** What the last key that reads before it acts could not read, until such a key is pressed again. UI thread only. */
    private String readFailure;

    private void readFailed(String message) {
        readFailure = message;
        statusLine.fail(message);
    }

    /** The key is pressed again, in a dialog perhaps, whose keys end no failure: the earlier try's says nothing now. */
    private void withdrawReadFailure() {
        if (readFailure == null) return;
        statusLine.withdraw(readFailure::equals);
        readFailure = null;
    }

    /** After a read left its answer on {@link #onUiThread}: repaint, and wake the UI thread for it. */
    private void landed() {
        needsRepaint.set(true);
        var runner = awake;
        if (runner != null) runner.dispatch(Wake.LANDED);
    }

    private boolean handleBranchEvent(KeyEvent key, TuiRunner tui, TableState tableState) {
        return switch (branch.handleKey(key)) {
            case HANDLED -> true;
            case CLOSE -> {
                mode = Mode.BROWSE;
                yield true;
            }
            case CONFIRM -> confirmBranch(tui);
        };
    }

    /** The branch dialog's source, as it read it when it opened. */
    private io.hyperfoil.tools.jjq.value.JqValue branchSourceRead;
    /** {@link dev.incusspawn.lifecycle.TemplateLock#swapMark} of the source, from just before that read. */
    private String branchSourceSwapMark;
    /** The source the open branch dialog read, whose lifecycle events {@link #branchSourceTouched} records. */
    private volatile String branchSourceWatched;
    /** Whether an event for {@link #branchSourceWatched} arrived, or may have been missed, since its read. */
    private volatile boolean branchSourceTouched = true;
    /** The bridge as the branch dialog's confirm read it for its proxy check, which the branch shares. */
    BridgeRead branchBridge;

    /** From before the dialog reads {@code sourceName}, so no event after that read is missed. */
    private void watchBranchSource(String sourceName) {
        branchSourceRead = null;
        branchSourceSwapMark = null;
        branchSourceWatched = sourceName;
        // Events from before a subscription opens are lost: without one, no read is known current
        var watcher = eventWatcher;
        branchSourceTouched = watcher == null || !watcher.isConnected();
    }

    /**
     * The dialog's read of {@code source} while it is still current, for the branch's preflight to
     * take as the CLI takes its own (#3378), else null. Called under the template's
     * {@code TemplateLock.reading}. Current means no rebuild swapped the template in since that read
     * ({@code TemplateLock.swapMark} has not moved), and the lifecycle event feed has been connected
     * since and brought nothing for {@code source} or any profile, such as an update, a start or a stop. An update
     * whose event is still in transit is the only gap.
     */
    io.hyperfoil.tools.jjq.value.JqValue branchSourceIfCurrent(String source) {
        var watcher = eventWatcher;
        if (watcher == null || !watcher.isConnected() || branchSourceTouched
                || !source.equals(branchSourceWatched) || branchSourceSwapMark == null
                || !branchSourceSwapMark.equals(dev.incusspawn.lifecycle.TemplateLock.swapMark(source))) return null;
        return branchSourceRead;
    }

    /** Enter in the branch dialog: what must hold before the TUI releases the terminal to create it. */
    private boolean confirmBranch(TuiRunner tui) {
        if (branch.name().isEmpty()) return false;
        // config.yaml as it is now, read off the UI thread; the dialog stays open meanwhile, and
        // what it holds when the read lands is what is checked and branched
        openWhenRead(SpawnConfig::load, config -> confirmBranch(config, tui));
        return true;
    }

    /** The branch dialog's Enter, with config.yaml read: every check on the dialog as it is now, then the branch. */
    private void confirmBranch(SpawnConfig config, TuiRunner tui) {
        var checked = checkedBranch();
        var name = checked.name();
        if (name.isEmpty()) return;
        var validation = validateInstanceName(name);
        if (validation != null) {
            statusLine.answer(validation);
            mode = Mode.BROWSE;
            return;
        }
        // As preflight would, but before the terminal is handed back, like the credential check below
        var refusal = BranchFlow.kvmUnsupportedOnMacOs(branch.kvm());
        if (refusal != null) {
            refuseAtLength(refusal);
            mode = Mode.BROWSE;
            return;
        }
        // Read for the proxy check, then shared with the branch, as isx branch reads it once
        if (branch.branchNetworkMode() == NetworkMode.AIRGAP) {
            confirmBranch(config, checked, null, tui);
            return;
        }
        var bridge = BridgeRead.of(incus);
        // The proxy is read off the UI thread too (#3363), and the dialog stays open meanwhile
        actWhenRead(() -> proxyRead(bridge, config), proxy -> {
            // A field changed while the proxy was read is checked again, so the dialog's is what is branched
            if (!checked.equals(checkedBranch())) confirmBranch(config, tui);
            else if (!proxyBlocks(proxy)) confirmBranch(config, checked, bridge, tui);
        }, "Failed to check the proxy: ");
    }

    /** The branch dialog's Enter, past the proxy: {@code bridge} is null for an airgapped branch, which needs no proxy. */
    private void confirmBranch(SpawnConfig config, BranchChecked checked, BridgeRead bridge, TuiRunner tui) {
        if (bridge != null) {
            // With the accounts chosen above, and the source's as the dialog read them when it
            // opened: no Incus round trip. BranchFlow.preflight re-checks live state.
            var credError = branchInherited == null ? "" : BranchFlow.credentialProblem(
                    config, branchInherited, branch.accountOverrides(), imageDefs, toolDefLoader);
            if (!credError.isEmpty()) {
                refuseAtLength(credError);
                mode = Mode.BROWSE;
                return;
            }
        }
        var purposeProblem = branch.purpose().isEmpty() ? null : Metadata.purposeProblem(branch.purpose());
        if (purposeProblem != null) {
            statusLine.answer(refusal(purposeProblem));
            mode = Mode.BROWSE;
            return;
        }
        whenPresent(branchSourceName, () -> {
            if (!checked.equals(checkedBranch())) {
                confirmBranch(config, tui);
                return;
            }
            branchBridge = bridge;
            pendingAction = PendingAction.BRANCH;
            pendingActionTarget = new ActionContext(checked.name(), null);
            tui.quit();
        });
    }

    /** What the branch dialog's Enter checks; one that changed while a check read is checked again (#3363). */
    private record BranchChecked(String name, String purpose, List<String> accountOverrides, boolean kvm, NetworkMode network) {}

    private BranchChecked checkedBranch() {
        return new BranchChecked(branch.name(), branch.purpose(), List.copyOf(branch.accountOverrides()), branch.kvm(),
                branch.branchNetworkMode());
    }

    /**
     * A refusal longer than the one-line status bar holds, such as a missing credential's remedy and
     * tool note (#1759) or a branch macOS cannot make: its first sentence on the status bar, all of
     * it in the warning log.
     */
    private void refuseAtLength(String message) {
        // Announced by this line, so not again, cut off, after the next key
        warningLog.addAnnounced(message);
        int end = message.indexOf(". ");
        statusLine.answer(end < 0 ? message
                : message.substring(0, end + 1) + " Press " + WarningsModal.KEY + " for the rest.");
    }

    /**
     * The account rows for a branch of {@code source}: what it would inherit, and every account
     * each credential its template's tools use could be pinned to instead. Best effort -- the
     * dialog is still worth opening without them, and {@code BranchFlow} validates what it gets.
     */
    /** What the open branch dialog's source inherits, or null when it could not be read. */
    private BranchFlow.Inherited branchInherited;

    private BranchAccountChoices branchAccountChoicesFor(String source, io.hyperfoil.tools.jjq.value.JqValue sourceInstance,
                                                         SpawnConfig config) {
        List<BranchAccountChoices.Row> rows;
        branchInherited = null;
        try {
            if (config == null) throw new IllegalStateException("config.yaml could not be read");
            // The TUI's own loader: a fresh one would re-read the tool definitions from disk.
            var setups = dev.incusspawn.config.AccountSelection.namespaceSetups(config, toolDefLoader);
            var inherited = BranchFlow.inheritedAccounts(sourceInstance, source, imageDefs);
            branchInherited = inherited;
            // allToolSetups, not find(): find() knows only YAML tools, and claude and gh are Java.
            var namespaces = dev.incusspawn.config.AccountSelection.templateNamespaces(
                    imageDefs.get(inherited.template()), imageDefs, toolDefLoader.allToolSetups()::get);
            rows = BranchAccountChoices.rowsFor(config, setups, namespaces, inherited,
                    IncusClient.configByPrefix(sourceInstance, Metadata.ACCOUNT_IDENTITY_PREFIX));
        } catch (RuntimeException e) {
            rows = List.of();
        }
        return new BranchAccountChoices(modal, theme, rows);
    }

    private boolean handleNewTemplateEvent(KeyEvent key, TuiRunner tui) {
        return switch (newTemplate.handleKey(key)) {
            case HANDLED -> true;
            case UNHANDLED -> false;
            case CLOSE -> {
                mode = Mode.BROWSE;
                yield true;
            }
            case CONFIRM -> confirmNewTemplate(tui);
        };
    }

    /** Enter in the new-template dialog: check the name and parent, then leave the creation pending. */
    private boolean confirmNewTemplate(TuiRunner tui) {
        // The name is used as typed: 'tpl-' is a convention, never added
        var name = newTemplate.name();
        if (name.isEmpty()) return false;
        var invalid = TemplatesCommand.newTemplateNameProblem(name);
        if (invalid != null) {
            statusLine.answer(invalid);
            mode = Mode.BROWSE;
            return true;
        }
        if (imageDefs.containsKey(name)) {
            statusLine.answer("Template '" + name + "' already exists.");
            mode = Mode.BROWSE;
            return true;
        }
        var parent = newTemplate.parent();
        if (!parent.isEmpty() && !imageDefs.containsKey(parent)) {
            statusLine.answer("Parent template '" + parent + "' not found.");
            mode = Mode.BROWSE;
            return true;
        }
        pendingAction = PendingAction.NEW_TEMPLATE;
        pendingActionTarget = new ActionContext(name, null);
        mode = Mode.BROWSE;
        tui.quit();
        return true;
    }

    /** Open the edit dialog on {@code selected}'s name or purpose; Esc or Enter go back to {@code back}. */
    private void openEdit(InstanceInfo selected, EditDialog.Field field, Mode back) {
        renameSourceName = selected.name();
        purposeBefore = selected.purpose();
        editReturn = back;
        edit = new EditDialog(modal, theme, selected.name(), selected.purpose(), field);
        mode = Mode.EDIT;
    }

    private boolean handleEditEvent(KeyEvent key, TableState tableState) {
        switch (edit.handleKey(key)) {
            case HANDLED -> { }
            case CLOSE -> mode = editReturn;
            case CONFIRM -> confirmEdit(tableState);
        }
        return true;
    }

    /** A {@code Metadata.purposeProblem} as a status sentence. */
    private static String refusal(String problem) {
        return problem.substring(0, 1).toUpperCase() + problem.substring(1) + ".";
    }

    /**
     * Enter in the edit dialog: check the name and the purpose, then apply both, or ask to stop
     * the instance first when a new name is for a running one. Nothing is written before both
     * pass, and a purpose alone never stops the instance (#2621).
     */
    private void confirmEdit(TableState tableState) {
        var newName = edit.name();
        var purpose = edit.purpose();
        mode = editReturn;
        var problem = purpose.isEmpty() ? null : Metadata.purposeProblem(purpose);
        if (problem != null) {
            statusLine.answer(refusal(problem));
            return;
        }
        boolean renaming = editRenames();
        if (renaming) {
            var validation = validateInstanceName(newName);
            if (validation != null) {
                statusLine.answer(validation);
                return;
            }
        }
        if (!renaming && !editChangesPurpose()) return;
        var source = renameSourceName;
        whenPresent(source, () -> {
            if (renaming && isRunning(source)) mode = Mode.CONFIRM_STOP_FOR_RENAME;
            else startEdit(false);
        });
    }

    /** Whether the edit dialog holds a new name: Enter and the stop-first confirm ask the same. */
    private boolean editRenames() {
        return !edit.name().isEmpty() && !edit.name().equals(renameSourceName);
    }

    /** Whether the edit dialog's purpose differs from the one it opened with. */
    private boolean editChangesPurpose() {
        return !edit.purpose().equals(purposeBefore == null ? "" : purposeBefore);
    }

    /** Whether the listing shows {@code name} running. */
    private boolean isRunning(String name) {
        var entries = allEntries != null ? allEntries : this.entries;
        return entries != null && entries.stream().anyMatch(e -> e.name().equals(name) && isRunning(e));
    }

    /**
     * Write the edit dialog's purpose, when it changed, then rename the instance, when its name
     * changed; a rename needs it stopped, which {@code stopFirst} does before either. One metadata
     * write for the purpose, none when unchanged (#2239). A failed purpose write is reported and the
     * rename still made, so a stop is never wasted. It all runs as a background task, so the table
     * stays live through the stop (#3273); what it changed on screen is put there on the UI thread.
     */
    private void startEdit(boolean stopFirst) {
        var source = renameSourceName;
        var newName = editRenames() ? edit.name() : null;
        var purpose = editChangesPurpose() ? edit.purpose() : null;
        // As any stop isx makes, the kept reading is taken before it, from the listing on screen
        var listed = stopFirst ? listedInstance(source) : null;
        var incarnation = listed == null ? "" : dev.incusspawn.command.OverviewCommand.incarnation(listed);
        var lastUsed = listed == null ? "" : lastUsedAt(listed);
        if (!backgroundTasks.tryClaim(source)) {
            statusLine.answer(busy(source));
            return;
        }
        // Before the task runs: a light refresh an Incus event starts may land before it ends, and
        // must already move the cursor to the new name and close the details on the old one quietly
        if (newName != null) {
            renamedSinceListing = new Renamed(source, newName);
            renaming.add(source);
        }
        var doing = stopFirst ? "Stopping and renaming " : newName != null ? "Renaming " : "Setting the purpose of ";
        var done = stopFirst ? "Stopped and renamed " : newName != null ? "Renamed " : "Set the purpose of ";
        backgroundTasks.submit(doing + source, done + source, source, () -> {
            try {
                var outcome = edit(source, stopFirst, incarnation, lastUsed, newName, purpose);
                onUiThread.add(() -> finishEdit(source, stopFirst, newName, purpose, outcome));
                // The tasks panel shows a failed edit as failed, not as done
                if (outcome.stopFailed() != null) throw new IllegalStateException(outcome.stopFailed());
                if (newName != null && !outcome.renamed()) throw new IllegalStateException(outcome.renameMessage());
                if (newName == null && outcome.purposeFailed() != null) throw new IllegalStateException(outcome.purposeFailed());
            } finally {
                backgroundTasks.releaseClaim(source);
                landed();
            }
        });
        // A runner that ran it already, as the tests' does, is shown now
        runUiTasks();
    }

    /** What an edit did: a failed stop, or each half's message, null for a half not asked for. */
    private record EditOutcome(String stopFailed, String purposeDone, String purposeFailed,
                               String renameMessage, boolean renamed) {}

    private static String stopping(String target) {
        return "Stopping " + target;
    }

    private static String stopFailed(String source) {
        return "Failed to stop " + source + ": ";
    }

    /** Stops {@code name}; a failure names the forced stop first, since the status line cuts a long reason (#3902). */
    private void stopOrAdvise(String name) {
        try {
            incus.stop(name);
        } catch (RuntimeException e) {
            throw new IncusException("'isx stop --force " + name + "' stops it at once, but loses unsaved work. "
                    + BaseCommand.failure(e), e);
        }
    }

    private static String purposeFailed(String source) {
        return "Failed to set the purpose of " + source + ": ";
    }

    private static String renameFailed(String source) {
        return "Failed to rename " + source + ": ";
    }

    /**
     * Whether {@code message} is the failure of an earlier edit of {@code source} that this one tried
     * again, as from the details, where no key ends it. One that also failed at something this edit did
     * not try stays.
     */
    private static boolean endedByEdit(String message, String source, boolean triedStop, boolean triedPurpose,
                                       boolean triedRename) {
        if (message == null) return false;
        if (triedStop && beginsWithAny(message, stopFailures(source))) return true;
        boolean ofPurpose = message.startsWith(purposeFailed(source));
        boolean ofRename = message.startsWith(stopFailed(source)) || message.contains(renameFailed(source));
        return (ofPurpose || ofRename) && (triedPurpose || !ofPurpose) && (triedRename || !ofRename);
    }

    /** The I/O of an edit, off the UI thread: the stop, the purpose and the rename. */
    private EditOutcome edit(String source, boolean stopFirst, String incarnation, String lastUsed,
                             String newName, String purpose) {
        if (stopFirst) {
            try {
                // As any stop isx makes: an open herdr must not start it again before the rename (#2041)
                HostIntegration.stopAll(incus, InstanceName.of(source), drawing, () -> {
                    overviewKept.get().beforeStop(incus, source, incarnation, lastUsed);
                    stopOrAdvise(source);
                });
            } catch (Exception | Error e) {
                return new EditOutcome(stopFailed(source) + BaseCommand.failure(e), null, null, null, false);
            }
        }
        String purposeDone = null;
        String purposeFailed = null;
        if (purpose != null) {
            try {
                if (purpose.isEmpty()) incus.configUnset(source, Metadata.PURPOSE);
                else incus.configSet(source, Metadata.PURPOSE, purpose);
                purposeDone = (purpose.isEmpty() ? "Cleared the purpose of " : "Set the purpose of ") + source;
            } catch (Exception | Error e) {
                // The rename still goes ahead: a stop the person agreed to must not be for nothing
                purposeFailed = purposeFailed(source) + BaseCommand.failure(e);
            }
        }
        if (newName == null) return new EditOutcome(null, purposeDone, purposeFailed, null, false);
        try {
            rename(source, newName);
            return new EditOutcome(null, purposeDone, purposeFailed, "Renamed " + source + " to " + newName, true);
        } catch (Exception | Error e) {
            return new EditOutcome(null, purposeDone, purposeFailed, renameFailed(source) + BaseCommand.failure(e), false);
        }
    }

    /** Show what an edit did, on the UI thread, and refresh the listing it changed. */
    private void finishEdit(String source, boolean stopFirst, String newName, String purpose, EditOutcome outcome) {
        renaming.remove(source);
        if (!outcome.renamed() && renamedSinceListing != null && renamedSinceListing.from().equals(source)) {
            renamedSinceListing = null;
        }
        // A failed stop ended the edit before it tried the purpose
        boolean triedPurpose = purpose != null && outcome.stopFailed() == null;
        java.util.function.Predicate<String> ended =
                message -> endedByEdit(message, source, stopFirst, triedPurpose, newName != null);
        if (outcome.stopFailed() != null) {
            statusLine.show(ActionResult.error(outcome.stopFailed()), ended);
            return;
        }
        if (newName != null) {
            // The details followed the old name, which is gone once the rename succeeded
            if (outcome.renamed() && mode == Mode.INSTANCE_DETAIL && source.equals(detailInstanceName)) {
                mode = Mode.BROWSE;
            }
            var message = outcome.renameMessage();
            if (outcome.purposeFailed() != null) {
                message = outcome.purposeFailed() + ". " + message;
            } else if (outcome.purposeDone() != null && outcome.renamed()) {
                message += (purpose.isEmpty() ? ", and cleared its purpose" : ", and set its purpose");
            } else if (outcome.purposeDone() != null) {
                message = outcome.purposeDone() + ". " + message;
            }
            boolean done = outcome.renamed() && outcome.purposeFailed() == null;
            statusLine.show(done ? ActionResult.ok(message) : ActionResult.error(message), ended);
        } else {
            statusLine.show(outcome.purposeFailed() != null ? ActionResult.error(outcome.purposeFailed())
                    : ActionResult.ok(outcome.purposeDone()), ended);
        }
        // No definition on disk changed: the light refresh, off the UI thread, shows the new name or purpose.
        // It skips the debounce, since until it lands the row names an instance a rename removed.
        // A listing fetched before the edit, still in flight, is dropped, as the full reload this replaced did
        dataGeneration++;
        lastLiveRefreshMs = 0;
        refreshAfterBackground();
    }

    /** The instances this TUI is renaming: the old name going away is no news to announce. */
    private final java.util.Set<String> renaming = new java.util.HashSet<>();

    /** What a background task left for the UI thread to do, run in order as soon as {@link #landed} wakes it. */
    private final java.util.concurrent.ConcurrentLinkedQueue<Runnable> onUiThread =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

    /** Run what background tasks left for the UI thread; whether there was any. */
    boolean runUiTasks() {
        boolean ran = false;
        for (Runnable task; (task = onUiThread.poll()) != null; ) {
            task.run();
            ran = true;
        }
        return ran;
    }

    /** Rename the stopped instance {@code source} to {@code newName}, off the UI thread; throws when Incus did not. */
    private void rename(String source, String newName) {
        var instance = incus.rename(source, newName);
        // Renamed from here on: nothing below may end the edit as a rename that failed, an Error included
        try {
            // Its kept reading follows it, or it would show none until it runs again (#2752)
            overviewKept.get().renamed(source, newName, instance.pathText("created_at", "").strip());
        } catch (RuntimeException | Error ignore) {
            // Only the reading is lost
        }
        try {
            InstanceLifecycle.removeHostIntegration(InstanceName.of(source), drawing);
            var config = instance.path("config");
            var buildSource = config.pathText(Metadata.BUILD_SOURCE, "");
            // First, so a failure below cannot leave the instance without the block
            // removeHostIntegration just deleted.
            if (SshKeyManager.exists()
                    && RuntimeSetup.hasSshCapability(config.pathText(Metadata.SSH_SETUP, ""), buildSource)) {
                // The instance is stopped, so its address is the one it is stamped with.
                // Gateway resolves Hostname before it runs the ProxyCommand (#211, #1612).
                SshKeyManager.addHostEntry(newName, config.pathText(Metadata.STATIC_IP, ""));
            }
            AutoRemoteService.addRemotes(InstanceName.of(newName), instance, drawing);
            // The zmx device still points at the old name's directory,
            // which removeHostIntegration just deleted — re-point it.
            ZmxSocketForward.configureIfShared(incus, InstanceName.of(newName), IncusClient.machineType(instance),
                    buildSource, drawing);
        } catch (Exception | Error ignore) {
            // best-effort: instance is renamed, host integration may partially fail
        }
    }

    private boolean handleConfirmDeleteEvent(KeyEvent key, TuiRunner tui, TableState tableState) {
        if (deleteConfirm.handleKey(key) == DeleteConfirm.Outcome.CONFIRM) {
            // Read the target now: the destroy runs later, after another delete dialog may have
            // replaced deleteConfirm (#1248).
            var target = deleteConfirm.name();
            mode = Mode.BROWSE;
            if (!deleteConfirm.several().isEmpty()) {
                if (deleteConfirm.kind() == DeleteConfirm.Kind.TEMPLATE) markedTemplates.clear();
                // A deleted parent's instances on the Storage tab are not the marked ones, whose marks stay
                else deleteConfirm.several().forEach(markedInstances::remove);
                destroyBatch(deleteConfirm.several(), deleteConfirm.kind());
            } else if ("--all".equals(target)) {
                var allNames = new java.util.ArrayList<>(imageDefs.keySet());
                java.util.Collections.reverse(allNames);
                destroyBatch(allNames, DeleteConfirm.Kind.TEMPLATE);
            } else if ("--all-instances".equals(target)) {
                destroyBatch(entries.stream().map(InstanceInfo::name).toList(), DeleteConfirm.Kind.INSTANCE);
            } else {
                whenPresentConfirmed(target, () -> destroyInBackground(target, () -> { }, () -> { }, () -> { }, why -> { }));
            }
        }
        mode = Mode.BROWSE;
        return true;
    }

    private static String destroyFailed(String target) {
        return "Failed to destroy " + target + ": ";
    }

    private static String lockFailed(String target) {
        return "Failed to take the lock of " + target + ": ";
    }

    private static String destroying(String target) {
        return "Destroying " + target;
    }

    private static String notDestroyed(String target) {
        return target + " was not destroyed: ";
    }

    /** How the failure to destroy {@code target} begins, whichever way it was tried: the next try ends them all. */
    private static String[] destroyFailures(String target) {
        return new String[]{failedStatus(destroying(target)), destroyFailed(target), lockFailed(target), notDestroyed(target)};
    }

    /** {@link #destroyFailures} for a stop: its own key's, or the one a rename makes first. */
    private static String[] stopFailures(String target) {
        return new String[]{failedStatus(stopping(target)), stopFailed(target)};
    }

    /**
     * Destroys {@code target} in a background task. {@code before} runs in it just before the
     * delete, which it stops by throwing, {@code deleted} right after it, and {@code after} once
     * everything is done. {@code ended} gets null, or why the instance was not destroyed, on whichever thread found out.
     */
    private void destroyInBackground(String target, Runnable before, Runnable deleted, Runnable after,
                                     java.util.function.Consumer<String> ended) {
        execInBackground(destroying(target), "Destroyed " + target, target, "Destroyed " + target,
                Metadata.OP_DELETING,
                () -> {
                    before.run();
                    incus.delete(target, true);
                    deleted.run();
                    InstanceLifecycle.removeHostIntegration(InstanceName.of(target), drawing);
                    InstanceDestroyer.refreshProxy();
                    HostIntegration.removeDeletedAll(incus, List.of(target), drawing);
                    after.run();
                }, ended);
    }

    /**
     * Destroys {@code names} in order in one background task, skipping any that are gone or locked
     * and stopping at the first failure, which the summary keeps; the proxy is refreshed once at the end.
     */
    private void destroyBatch(List<String> names, DeleteConfirm.Kind what) {
        int count = names.size();
        var kind = what.noun;
        backgroundTasks.submit("Destroying " + Report.count(count, kind),
                "Destroyed " + Report.count(count, kind), null, () -> {
            var destroyed = new ArrayList<String>();
            int busyHere = 0;
            int lockedElsewhere = 0;
            String failure = null;
            // How an earlier try's failure on what this one tried again begins
            var ended = new ArrayList<String>();
            // One settle of the pool's accounting at the end, not one per instance (#2061)
            try (var batch = incus.deleteBatch()) {
                for (var name : names) {
                    if (!backgroundTasks.tryClaim(name)) {
                        busyHere++;
                        continue;
                    }
                    Optional<InstanceLockManager.LockHandle> lockOpt;
                    try {
                        lockOpt = lockManager.tryAcquire(name, Metadata.OP_DELETING);
                    } catch (java.io.UncheckedIOException e) {
                        backgroundTasks.releaseClaim(name);
                        failure = lockFailed(name) + e.getCause().getMessage();
                        ended.addAll(List.of(destroyFailures(name)));
                        break;
                    }
                    if (lockOpt.isEmpty()) {
                        backgroundTasks.releaseClaim(name);
                        lockedElsewhere++;
                        continue;
                    }
                    ended.addAll(List.of(destroyFailures(name)));
                    try (var lock = lockOpt.get()) {
                        if (incus.exists(name)) {
                            incus.setPendingOperation(name, Metadata.OP_DELETING);
                            refreshAfterBackground();
                            try {
                                incus.delete(name, true);
                                InstanceLifecycle.removeHostIntegration(InstanceName.of(name), drawing);
                                destroyed.add(name);
                            } catch (Exception e) {
                                failure = destroyFailed(name) + e.getMessage();
                                try {
                                    incus.clearPendingOperation(name);
                                } catch (RuntimeException clearing) {
                                    // The summary below is not reached
                                    setFailureMessage(failure);
                                    throw clearing;
                                }
                                refreshAfterBackground();
                                break;
                            }
                        }
                    } finally {
                        backgroundTasks.releaseClaim(name);
                    }
                }
            }
            if (!destroyed.isEmpty()) {
                InstanceDestroyer.refreshProxy();
                HostIntegration.removeDeletedAll(incus, destroyed, drawing);
            }
            var msg = destroyBatchSummary(kind, destroyed.size(), busyHere, lockedElsewhere, failure);
            if (msg != null) {
                var beginnings = ended.toArray(String[]::new);
                if (failure != null || busyHere > 0 || lockedElsewhere > 0) setFailureMessage(msg, beginnings);
                else setStatusMessage(msg, beginnings);
            }
            refreshAfterBackground();
        });
    }

    /**
     * What a batch destroy did, or null when it neither destroyed nor skipped anything: a name this
     * TUI's own task still holds is busy here, one whose lock another process holds is in use there.
     * The skip leads when nothing was destroyed, and the {@code failure} that stopped the batch, when
     * there was one, leads all: the line then reads as an error and says why the rest was not destroyed.
     */
    static String destroyBatchSummary(String kind, int destroyed, int busyHere, int lockedElsewhere,
                                      String failure) {
        var done = destroyBatchSummary(kind, destroyed, busyHere, lockedElsewhere);
        if (failure == null) return done;
        if (done == null) return failure;
        var lead = failure.stripTrailing();
        return (lead.endsWith(".") ? lead.substring(0, lead.length() - 1) : lead) + ". " + done;
    }

    static String destroyBatchSummary(String kind, int destroyed, int busyHere, int lockedElsewhere) {
        var skips = new java.util.ArrayList<String>();
        if (busyHere > 0) skips.add(Report.count(busyHere, kind) + " busy with another change");
        if (lockedElsewhere > 0) skips.add(Report.count(lockedElsewhere, kind) + " in use by another isx process");
        if (skips.isEmpty()) return destroyed > 0 ? "Destroyed " + Report.count(destroyed, kind) : null;
        var skipped = "skipped " + String.join(" and ", skips);
        return destroyed > 0
                ? "Destroyed " + Report.count(destroyed, kind) + "; " + skipped
                : "S" + skipped.substring(1);
    }

    private void openBuildMenu(TemplateInfo template) {
        buildMenu = new BuildMenu(modal, theme, template, imageDefs, templateEntries, templatesOutOfSync,
                List.copyOf(markedTemplates), missingDefinitions);
        mode = Mode.BUILD_MENU;
    }

    private boolean handleBuildMenuEvent(KeyEvent key, TuiRunner tui) {
        return switch (buildMenu.handleKey(key)) {
            case HANDLED -> true;
            case IGNORED -> false;
            case CLOSE -> {
                mode = Mode.BROWSE;
                yield true;
            }
            case BUILD -> {
                executeBuildOption(buildMenu.selected(), tui);
                yield true;
            }
        };
    }

    private void executeBuildOption(BuildMenu.BuildMenuOption option, TuiRunner tui) {
        // An option for the marks checks what it rebuilds; any other also the row under the cursor,
        // which F5 checks only while nothing is marked
        var checked = new java.util.HashSet<>(option.rebuilds());
        var cursor = selectedTemplate();
        if (!option.marked() && cursor != null) checked.add(cursor.name());
        var busy = (allTemplateEntries != null ? allTemplateEntries : templateEntries).stream()
                .filter(t -> checked.contains(t.name()))
                .filter(this::isBusy)
                .findFirst();
        if (busy.isPresent()) {
            statusLine.answer(busy(busy.get()));
            mode = Mode.BROWSE;
            return;
        }
        pendingAction = PendingAction.BUILD_TEMPLATE;
        pendingBuildArgs = option.buildArgs();
        if (option.marked()) markedTemplates.clear();
        mode = Mode.BROWSE;
        tui.quit();
    }

    private boolean handleCleanConfirmEvent(KeyEvent key, TableState tableState) {
        return switch (clean.handleKey(key)) {
            case HANDLED -> true;
            case CLOSE -> {
                mode = Mode.BROWSE;
                yield true;
            }
            case CLEAN -> {
                cleanPool(tableState);
                yield true;
            }
        };
    }

    /**
     * The template panel's height where both panels show: half of what there is, so the screen is
     * split in its middle whatever the lists hold. Only a list that does not fit in its half
     * takes rows from the other, and only rows the other leaves empty but for one, so neither panel
     * is ever squeezed below what it needs or below its half (design/terminal.md "The main screen's tabs").
     */
    static int templatePanelHeight(int templateIdeal, int instanceIdeal, int available) {
        int half = available / 2;
        int otherHalf = available - half;
        boolean templatesFit = templateIdeal <= half;
        boolean instancesFit = instanceIdeal <= otherHalf;
        if (templatesFit == instancesFit) return half;
        // The lighter panel keeps one empty row under its list, which says the list ends there
        if (instancesFit) return Math.max(half, Math.min(templateIdeal, available - instanceIdeal - 1));
        return Math.min(half, Math.max(templateIdeal + 1, available - instanceIdeal));
    }

    private static final String NO_POOL_TO_CLEAN = "There is no copy-on-write storage pool to clean.";

    private static final String CLEAN_FAILED = "Failed to clean the pool: ";

    /**
     * Enter in the cleanup dialog with something checked: clean it off the UI thread, so a slow Incus
     * never freezes the TUI (#3448), while the dialog says so, and then show what it did.
     */
    private void cleanPool(TableState tableState) {
        var dialog = clean;
        var client = incus;
        mode = Mode.CLEANING;
        readForDialog(() -> {
            try {
                var result = dialog.clean(client);
                onUiThread.add(() -> {
                    statusLine.withdraw(message -> beginsWithAny(message, CLEAN_FAILED));
                    if (result == null) {
                        mode = Mode.BROWSE;
                        setStatusMessage(NO_POOL_TO_CLEAN);
                        return;
                    }
                    mode = Mode.CLEAN_RESULT;
                    if (result.found()) refreshDataAfterChange(tableState);
                });
            } catch (RuntimeException | Error e) {
                // An Error too, or the dialog would say the clean is under way for ever
                var why = e instanceof RuntimeException failed ? BaseCommand.failure(failed) : e.toString();
                onUiThread.add(() -> {
                    mode = Mode.BROWSE;
                    setFailureMessage(CLEAN_FAILED + why, CLEAN_FAILED);
                });
            } finally {
                landed();
            }
        });
        // A reader that ran it already, as the tests' does, shows it now
        runUiTasks();
    }

    /** Whether {@code read}, shown for an instance of {@code row}'s name, was made of this instance: after it was created. */
    static boolean sameIncarnation(dev.incusspawn.command.GuestRead read, InstanceInfo row) {
        if (read.at() == null) return false;
        try {
            return !read.at().isBefore(java.time.Instant.parse(dev.incusspawn.command.OverviewCommand.incarnation(row)));
        } catch (java.time.format.DateTimeParseException e) {
            return false;
        }
    }

    /** The listed instance {@code name}, whose stamps name its kept reading; null when it is not listed. */
    private InstanceInfo listedInstance(String name) {
        var listed = searchActive && allEntries != null ? allEntries : entries;
        if (listed == null) return null;
        return listed.stream().filter(i -> i.name().equals(name)).findFirst().orElse(null);
    }

    /** The listing's {@code last_used_at} of {@code instance}, as Incus gave it, kept with the reading before a stop. */
    private static String lastUsedAt(InstanceInfo instance) {
        return dev.incusspawn.command.KeptReads.lastUsed(instance);
    }

    private boolean handleConfirmStopForRenameEvent(KeyEvent key, TuiRunner tui, TableState tableState) {
        // Back where the edit was opened from: the table, or the details (#2621)
        mode = editReturn;
        if (key.isChar('y') || key.isChar('Y')) whenPresent(renameSourceName, () -> startEdit(true));
        return true;
    }

    private boolean handleConfirmBuildForBranchEvent(KeyEvent key, TuiRunner tui) {
        if (key.isChar('y') || key.isChar('Y') || key.isKey(KeyCode.ENTER)) {
            // The confirmation stays up while the proxy is read, off the UI thread (#3363)
            var source = branchSourceName;
            actWhenRead(() -> proxyRead(BridgeRead.of(incus), null), proxy -> {
                if (proxyBlocks(proxy)) {
                    if (mode == Mode.ERROR) return;
                    if (proxyRestart.running()) deferredBuildForBranch = true;
                    mode = Mode.BROWSE;
                    return;
                }
                pendingAction = PendingAction.BUILD_THEN_BRANCH;
                pendingBuildArgs = new String[]{source};
                returnToTemplate = source;
                mode = Mode.BROWSE;
                tui.quit();
            }, "Failed to check the proxy: ");
        } else {
            mode = Mode.BROWSE;
        }
        return true;
    }

    // --- Rendering ---

    private void render(dev.tamboui.terminal.Frame frame, TableState tableState) {
        motion.beginFrame();
        // Apply background task state BEFORE layout/rendering so this frame uses fresh data
        backgroundTasks.cleanupCompleted(TASK_DISPLAY_DURATION);
        showPendingStatus();
        // Announce warnings that arrived since the last frame, from whichever thread raised them.
        // Unless the dialog is open, which shows them already.
        if (mode != Mode.WARNINGS) {
            if (statusLine.canAnnounce()) {
                var announced = WarningLog.statusLine(warningLog.takeUnannounced());
                if (announced != null) statusLine.announce(announced);
            }
        } else {
            warningLog.markRead();
            warningLog.takeUnannounced();
        }

        noteTabCounts();
        var area = frame.area();
        lastWidth = area.width();
        boolean hasStatus = statusMessage() != null;
        // A rule ends the last panel, so the messages and keys under it are not read as its rows
        int footerHeight = (hasStatus ? 3 : 2) + (area.height() >= MainScreen.FOOTER_RULE_MIN_HEIGHT ? 1 : 0);
        // The header band is always present — it anchors the app identity (brand chip) and
        // carries the storage gauge on the right when pool usage is available.
        int headerHeight = 1;
        boolean showLegend = anyTemplateOutdated || anyDefinitionChanged || anyParentRebuilt || anyMissingDefinition;
        int legendHeight = showLegend ? 1 : 0;
        // A panel's own rows: its title rule and the table's header
        int templateIdeal = templateEntries.size() + MainScreen.PANEL_ROWS + legendHeight;
        int instanceIdeal = entries.size() + MainScreen.PANEL_ROWS;
        int tabsHeight = 1;
        int available = area.height() - footerHeight - headerHeight - tabsHeight;
        int templatePanelHeight;
        if (view == View.STORAGE) {
            templatePanelHeight = 0;
        } else if (!view.shows(Panel.INSTANCES)) {
            templatePanelHeight = available;
        } else if (!view.shows(Panel.TEMPLATES)) {
            templatePanelHeight = 0;
        } else {
            templatePanelHeight = templatePanelHeight(templateIdeal, instanceIdeal, available);
        }
        var chunks = Layout.vertical()
                .constraints(
                        Constraint.length(headerHeight),
                        Constraint.length(tabsHeight),
                        Constraint.length(templatePanelHeight),
                        Constraint.fill(),
                        Constraint.length(footerHeight))
                .split(area);

        mainScreen.renderHeader(frame, chunks.get(0));
        mainScreen.renderTabs(frame, chunks.get(1));
        if (view == View.STORAGE) {
            storageView.render(frame, chunks.get(3), theme, motion, storageReading());
        } else {
            if (view.shows(Panel.TEMPLATES)) mainScreen.renderTemplateTable(frame, chunks.get(2));
            if (view.shows(Panel.INSTANCES)) mainScreen.renderInstanceTable(frame, chunks.get(3), tableState);
        }
        mainScreen.renderToolbar(frame, chunks.get(4), tableState, hasStatus);
        if (mode == Mode.BROWSE) statusLine.drawn();

        // Before a dialog is drawn: what moves on the main screen is never drawn across it
        motion.process(frame.buffer());
        if (mode != Mode.BROWSE) {
            renderModal(frame, area, tableState);
        }

        // Progress overlay — rendered on top of everything else, regardless of mode
        if (progressMessage != null) {
            modal.renderProgressOverlay(frame, area, progressMessage);
        }
        motion.process(frame.buffer());
    }

    /**
     * A copy-on-write caveat appended to a single-target delete confirmation:
     * because a branch (or a template built from a parent template) shares blocks
     * with its parent, deleting it may reclaim far less than its reported size.
     * Searches instances first, then templates. Returns "" when the target isn't a
     * CoW child we have usage for.
     */
    /**
     * Open the delete-confirmation modal for {@code name}, computing the CoW caveat note once now
     * rather than on every frame the modal is rendered (it depends only on {@code name} and the row
     * data, both fixed while the dialog is up).
     */
    private void openDeleteConfirm(String name) {
        deleteConfirm = new DeleteConfirm(modal, name, cowDeleteNote(name));
        mode = Mode.CONFIRM_DELETE;
    }

    private String cowDeleteNote(String name) {
        if (name == null) return "";
        // The root template carries the folded shared base image (see foldBaseWeightIntoRootTemplate):
        // most of its reported size is shared with everything derived from it and won't come back.
        if (name.equals(baseTemplateName)) {
            return " Most of this is the shared base image; deleting frees little while instances"
                    + " or templates derived from it remain.";
        }
        // The target has its own CoW descendants — e.g. another instance was branched from this
        // instance. Its exclusive usage reads ~0 because the shared blocks live in the descendants,
        // so deleting it now reclaims little; the space comes back only once they are gone too.
        // (Deletion is still safe: the survivors read live exclusive usage, so their rows absorb
        // these blocks on the next reload.) Checked before the parent note because being depended
        // upon is the more consequential caveat when deleting.
        if (hasDescendant(name, rowParentNames())) {
            return " Branches were derived from " + name + "; deleting it frees little now —"
                    + " those blocks are reclaimed only once the derived instances or templates are gone.";
        }
        String parent = null;
        long diskUsage = -1;
        var pool = allEntries != null ? allEntries : entries;
        if (pool != null) {
            for (var inst : pool) {
                if (inst.name().equals(name)) { parent = inst.parent(); diskUsage = inst.diskUsage(); break; }
            }
        }
        if (parent == null) {
            var templates = allTemplateEntries != null ? allTemplateEntries : templateEntries;
            if (templates != null) {
                for (var t : templates) {
                    if (t.name().equals(name)) { parent = t.parent(); diskUsage = t.diskUsage(); break; }
                }
            }
        }
        if (parent == null) return "";
        var hasParent = !parent.isEmpty() && !"-".equals(parent);
        if (!hasParent || diskUsage < 0) return "";
        return " Space reclaimed may be less than " + diskCell(diskUsage)
                + " — blocks shared with " + OutputFormat.oneLine(parent)
                + " stay until the parent is removed.";
    }

    /** The recorded parent name of every currently-listed instance and template (blanks included). */
    private java.util.List<String> rowParentNames() {
        var parents = new java.util.ArrayList<String>();
        var insts = allEntries != null ? allEntries : entries;
        if (insts != null) for (var i : insts) parents.add(i.parent());
        var tpls = allTemplateEntries != null ? allTemplateEntries : templateEntries;
        if (tpls != null) for (var t : tpls) parents.add(t.parent());
        return parents;
    }


    // --- Modal dialogs (centered overlay) ---

    private void renderModal(dev.tamboui.terminal.Frame frame, dev.tamboui.layout.Rect screen,
                              TableState tableState) {
        // Full-screen template details overwrite the entire buffer, so scrimming under it is wasted work.
        if (!(mode == Mode.TEMPLATE_DETAIL && selectedTemplate() != null)) {
            modal.renderScrim(frame, screen);
        }
        switch (mode) {
            case CONFIRM_DELETE -> deleteConfirm.render(frame, screen);
            case CONFIRM_MARKED_STOP -> markedStopConfirm.render(frame, screen);
            case BUILD_MENU -> buildMenu.renderBuildMenu(frame, screen);
            case CONFIRM_BUILD_FOR_BRANCH -> {
                modal.renderConfirmModal(frame, screen,
                        " Branch from '" + branchSourceName + "' ",
                        "Template is not built yet. Build it first?", modal.border(),
                        "Build", "y/Enter");
            }
            case CONFIRM_STORAGE_CLEAN -> {
                if (pendingStorageClean != null) {
                    modal.renderConfirmModal(frame, screen,
                            " Clean '" + pendingStorageClean.name() + "' ",
                            storageCleanConfirmMessage(pendingStorageClean), modal.warn(),
                            "Clean", "y/Enter");
                }
            }
            case CONFIRM_STOP_FOR_RENAME -> {
                modal.renderConfirmModal(frame, screen,
                        " Rename '" + renameSourceName + "' ",
                        "Instance is running. Stop it to rename it?", modal.border(),
                        "Stop & rename");
            }
            case BRANCH -> branch.render(frame, screen);
            case EDIT -> edit.render(frame, screen);
            case NEW_TEMPLATE -> newTemplate.render(frame, screen);
            case TEMPLATE_DETAIL -> {
                var template = selectedTemplate();
                if (template != null) templateDetail.render(frame, screen, template);
            }
            case INSTANCE_DETAIL -> {
                var selected = selectedEntry(instanceTableState);
                // The overview's last read, if there was one (#2241): pure, from the parked reading
                var reading = overviewReading;
                var log = overviewLog;
                // Assessed from the same snapshot as its tag row: pure, and a few map lookups
                if (selected != null) {
                    var effort = log == null ? null : dev.incusspawn.command.OverviewCommand.effortOf(log, selected);
                    var github = InstanceDetailView.githubRows(effort, effort == null || reading == null ? List.of()
                            : dev.incusspawn.command.OverviewCommand.statesOf(reading, selected, effort));
                    instanceDetail.merging = mergingSessions(selected.name());
                    instanceDetail.render(frame, screen, selected, detailAccountUses,
                            detailRegisteredWith, BaseImageAge.assess(selected.metadata(), imageDefs), detailMcpScope,
                            github, reading == null ? null : reading.summaryOf(selected));
                }
            }
            case ACCOUNTS -> accountsModal.render(frame, screen);
            case INFO -> about.render(frame, screen);
            case WARNINGS -> warningsModal.render(frame, screen);
            case WORKSHOP -> workshopModal.render(frame, screen);
            case HELP_CHAT -> helpChat.render(frame, screen);
            case ACTIONS -> actionsMenu.render(frame, screen);
            case TASK_PICKER -> taskPicker.render(frame, screen);
            case ERROR -> modal.renderErrorModal(frame, screen, errorMessage);
            case CLEAN_CONFIRM -> clean.renderCleanConfirmModal(frame, screen);
            case CLEANING -> clean.renderCleaningModal(frame, screen);
            case CLEAN_RESULT -> clean.renderCleanResultModal(frame, screen);
            default -> {}
        }
    }

    // --- Template detail modal ---

    private boolean handleTemplateDetailEvent(KeyEvent key, TuiRunner tui) {
        if (key.isKey(KeyCode.ESCAPE) || key.isCtrlC() || key.isKey(KeyCode.F3)) {
            mode = Mode.BROWSE;
            return true;
        }
        if (key.isKey(KeyCode.F4)) {
            var template = selectedTemplate();
            if (template != null) {
                pendingAction = PendingAction.EDIT_TEMPLATE;
                pendingActionTarget = new ActionContext(template.name(), null);
                mode = Mode.BROWSE;
                tui.quit();
            }
            return true;
        }
        if (key.isChar('n')) {
            var template = selectedTemplate();
            if (template != null) {
                openNewTemplateModal(template.name());
            }
            return true;
        }
        return templateDetail.handleKey(key);
    }

    // --- Instance detail modal ---

    private boolean handleInstanceDetailEvent(KeyEvent key, TuiRunner tui) {
        var outcome = instanceDetail.handleKey(key);
        return switch (outcome) {
            case HANDLED -> true;
            case UNHANDLED -> false;
            case CLOSE -> {
                mode = Mode.BROWSE;
                yield true;
            }
            case ACCOUNTS -> {
                if (refusedAsBusy()) yield true;
                whenSelectedPresent(selected -> {
                    if (isBusy(selected)) statusLine.answer(busy(selected));
                    else openAccountsModal(selected.name(), Mode.INSTANCE_DETAIL);
                });
                yield true;
            }
            case PURPOSE -> {
                if (refusedAsBusy()) yield true;
                whenSelectedPresent(selected -> {
                    if (isBusy(selected)) statusLine.answer(busy(selected));
                    else openEdit(selected, EditDialog.Field.PURPOSE, Mode.INSTANCE_DETAIL);
                });
                yield true;
            }
            case JOIN_TASK -> {
                if (refusedAsBusy()) yield true;
                whenSelectedPresent(selected -> {
                    if (isBusy(selected)) statusLine.answer(busy(selected));
                    else joinTask(selected, () -> {
                        mode = Mode.BROWSE;
                        tui.quit();
                    });
                });
                yield true;
            }
            case SHELL, SHELL_NEW_SESSION -> {
                if (refusedAsBusy()) yield true;
                var session = outcome == InstanceDetailView.Outcome.SHELL_NEW_SESSION
                        ? PendingAction.SHELL_NEW_SESSION : PendingAction.SHELL;
                whenSelectedPresent(selected -> {
                    var target = new ActionContext(selected.name(), selected.machineType());
                    whenShellReady(target, () -> {
                        pendingAction = session;
                        pendingActionTarget = target;
                        mode = Mode.BROWSE;
                        tui.quit();
                    });
                });
                yield true;
            }
            case DEFAULT_ACTION -> {
                if (refusedAsBusy()) yield true;
                whenSelectedPresent(selected -> whenShellReady(new ActionContext(selected.name(), selected.machineType()), () -> {
                    mode = Mode.BROWSE;
                    dispatchDefaultAction(selected, () -> tui.quit());
                }));
                yield true;
            }
        };
    }

    /**
     * Whether the instance the details show is busy, saying so: checked before a key's reads, as
     * the table does, so a key pressed while a shell's repairs run leaves that shell alone.
     */
    private boolean refusedAsBusy() {
        var selected = selectedEntry(instanceTableState);
        if (selected == null || !isBusy(selected)) return false;
        statusLine.answer(busy(selected));
        return true;
    }

    /** {@link #whenPresent} for the instance the details show: the table's selection, when there is one. */
    private void whenSelectedPresent(java.util.function.Consumer<InstanceInfo> act) {
        var selected = selectedEntry(instanceTableState);
        if (selected != null) whenPresent(selected.name(), () -> act.accept(selected));
    }

    private boolean handleInfoEvent(KeyEvent key, TuiRunner tui) {
        switch (about.handleKey(key)) {
            case HANDLED -> {}
            case CLOSE -> mode = Mode.BROWSE;
            case HELP_CHAT -> openWhenRead(SpawnConfig::load, config -> openHelpChat(config, tui));
        }
        return true;
    }

    /**
     * Opens AI Help, or, when no configured account can answer, leaves the TUI to ask for one
     * where the person needs it, and opens AI Help on return once one can (#2541).
     */
    private void openHelpChat(SpawnConfig config, TuiRunner tui) {
        if (AiHelpClient.targets(config).isEmpty()) {
            pendingAction = PendingAction.ADD_AI_HELP_ACCOUNT;
            mode = Mode.BROWSE;
            tui.quit();
            return;
        }
        openHelpChat(config);
    }

    private void openHelpChat(SpawnConfig config) {
        var targets = AiHelpClient.targets(config);
        // Reading every definition takes a moment, so build them once, off the UI thread: the
        // same string sizes the checkbox and is what gets sent when it is ticked.
        var definitions = java.util.concurrent.CompletableFuture.supplyAsync(
                HelpContext::definitions, Thread::startVirtualThread);
        var previous = helpChat;
        // The account chosen last in this TUI while it can still answer, else the one that last answered (#2607)
        var initial = previous != null && targets.contains(previous.target()) ? previous.target()
                : dev.incusspawn.ai.AiHelpChoice.preferred(targets).orElse(null);
        var chat = new HelpChatModal(modal, theme, targets, initial,
                AiHelpClient.subscriptionAccounts(config),
                (target, question, attach) -> {
                    var response = dev.incusspawn.ai.AiHelpToolLoop.ask(question, attach
                            ? dev.incusspawn.ai.AiHelpToolLoop.systemBlocks(definitions.join())
                            : dev.incusspawn.ai.AiHelpToolLoop.systemBlocks(false), config, target);
                    // Only an answer with text makes this the account asked first next time
                    if (!response.content().isBlank()) dev.incusspawn.ai.AiHelpChoice.answered(target);
                    return response;
                },
                Thread::startVirtualThread, () -> needsRepaint.set(true));
        definitions.thenAccept(text -> {
            chat.setAttachmentBytes(text.getBytes(StandardCharsets.UTF_8).length);
            needsRepaint.set(true);
        });
        helpChat = chat;
        mode = Mode.HELP_CHAT;
    }

    /**
     * Shift+F2: join the delegated task in {@code selected} (#1509), as {@code isx shell --task}
     * does. One task leaves its conversation pending and runs {@code pending}, which quits the
     * runner, several open the picker, and anything else says why on the status line. The tasks are
     * read on the keypress, off the UI thread, never while rendering the table.
     */
    private void joinTask(InstanceInfo selected, Runnable pending) {
        if (selected.mcp() == null) {
            statusLine.answer(selected.name() + " was not made by isx mcp: it has no delegated task to join");
            return;
        }
        if (!isRunning(selected)) {
            statusLine.answer(selected.name() + " is stopped; isx shell " + selected.name() + " --task starts it and joins its task");
            return;
        }
        var target = new ActionContext(selected.name(), selected.machineType());
        whenTasksRead(selected.name(), tasks -> {
            var outcome = TaskJoin.resolve(tasks, null);
            if (outcome instanceof TaskJoin.Outcome.Join join) {
                joinPending(join.entry(), target, pending);
            } else if (outcome instanceof TaskJoin.Outcome.Several several) {
                taskPicker.open(several.entries(), target, mode);
                mode = Mode.TASK_PICKER;
            } else {
                statusLine.answer(TaskJoin.refusal(outcome, selected.name()));
            }
        });
    }

    /** The instance's tasks, read off the UI thread, then {@code act} on them; a failed read says why (#3363). */
    private void whenTasksRead(String instance, java.util.function.Consumer<List<TaskJoin.Entry>> act) {
        actWhenRead(() -> TaskJoin.read(incus, instance), act, "");
    }

    /**
     * Leave {@code entry}'s conversation pending in {@code target}, once the proxy check passes
     * (only now: a refusal needs no proxy), then run {@code pending}.
     */
    private void joinPending(TaskJoin.Entry entry, ActionContext target, Runnable pending) {
        // Again here, for the picker: a stop or destroy may have started since it opened.
        var instance = (allEntries != null ? allEntries : entries).stream()
                .filter(e -> e.name().equals(target.instanceName())).findFirst().orElse(null);
        if (instance != null && isBusy(instance)) {
            statusLine.answer(busy(instance));
            return;
        }
        whenShellReady(target, () -> {
            pendingAction = PendingAction.SHELL_WITH_COMMAND;
            pendingShellCommand = entry.guestCommand();
            pendingCommandOnly = true;
            pendingActionTarget = target;
            pending.run();
        });
    }

    private boolean handleTaskPickerEvent(KeyEvent key, TuiRunner tui) {
        return switch (taskPicker.handleKey(key)) {
            case HANDLED -> true;
            case UNHANDLED -> false;
            case CLOSE -> {
                mode = taskPicker.returnMode();
                yield true;
            }
            case JOIN -> {
                var target = taskPicker.target();
                var chosen = taskPicker.selected().id();
                whenPresent(target.instanceName(), () -> {
                    mode = taskPicker.returnMode();
                    // Read again: a turn may have started since the picker opened.
                    whenTasksRead(target.instanceName(), tasks -> {
                        var outcome = TaskJoin.resolve(tasks, chosen);
                        if (outcome instanceof TaskJoin.Outcome.Join join) {
                            joinPending(join.entry(), target, () -> {
                                mode = Mode.BROWSE;
                                tui.quit();
                            });
                        } else {
                            statusLine.answer(TaskJoin.refusal(outcome, target.instanceName()));
                        }
                    });
                });
                yield true;
            }
        };
    }

    private boolean handleActionsEvent(KeyEvent key, TuiRunner tui) {
        return switch (actionsMenu.handleKey(key)) {
            case HANDLED -> true;
            case UNHANDLED -> false;
            case CLOSE -> {
                mode = Mode.BROWSE;
                yield true;
            }
            case RUN -> {
                var actionsContext = actionsMenu.context();
                var action = actionsMenu.selectedAction();
                whenPresent(actionsContext.instanceName(), () -> {
                    mode = Mode.BROWSE;
                    runAction(action, actionsContext, Environment.strippedEnv("WSL_DISTRO_NAME"), () -> tui.quit());
                });
                yield true;
            }
        };
    }

    /**
     * The one template a build names: the cursor goes to it afterwards, and its failure report is
     * the one to show. A batch of several (marked templates, #1131) or a flag-only build has none,
     * so the cursor stays where it was.
     */
    static String singleBuildTarget(String[] args) {
        var names = buildTargetNames(args);
        return names.size() == 1 ? names.getFirst() : null;
    }

    /** The templates {@code isx build} arguments name, without the flags. */
    private static List<String> buildTargetNames(String[] args) {
        return java.util.Arrays.stream(args).filter(a -> !a.startsWith("--")).toList();
    }

    static String buildStatusMessage(String[] args, boolean success, java.time.Instant buildStart) {
        var firstArg = args[0];
        // isx build takes several templates (#1130): name them all.
        var targets = String.join(", ", buildTargetNames(args));
        boolean hasWithParents = java.util.Arrays.asList(args).contains("--with-parents");
        boolean hasWithDescendants = java.util.Arrays.asList(args).contains("--with-descendants");
        if (firstArg.equals("--all")) {
            return success ? "Rebuilt all templates successfully" : "Some templates failed to build";
        } else if (firstArg.equals("--out-of-sync")) {
            return success ? "Rebuilt out of sync templates successfully" : "Some templates failed to build";
        } else if (firstArg.equals("--missing")) {
            return success ? "Built missing templates successfully" : "Some templates failed to build";
        } else if (hasWithParents || hasWithDescendants) {
            var with = hasWithParents ? " with parents" : " with descendants";
            return success ? "Rebuilt " + targets + with + " successfully" : "Failed to build " + targets + with;
        } else {
            if (success) return "Built " + targets + " successfully";
            // A report is per template: with several, which one failed is in the build output.
            var report = targets.equals(firstArg) ? freshFailureReport(firstArg, buildStart) : null;
            return "Failed to build " + targets + (report != null ? ". Details: " + report : ".");
        }
    }

    /**
     * The template's host failure report, but only if this build wrote it. The build runs through
     * AeshRuntimeRunner, so all that comes back is an exit code -- and a non-zero exit need not
     * come from a failure that writes a report (conflicting definitions, a missing parent). An
     * older report left from an unrelated failure would then be named as the explanation.
     * {@code since} is floored to the second so a coarse-mtime filesystem cannot hide a report
     * written in the same second the build started.
     */
    static java.nio.file.Path freshFailureReport(String template, java.time.Instant since) {
        if (since == null) return null;
        var report = Environment.buildFailureLogFile(template);
        try {
            var written = java.nio.file.Files.getLastModifiedTime(report).toInstant();
            return written.isBefore(since.truncatedTo(java.time.temporal.ChronoUnit.SECONDS)) ? null : report;
        } catch (java.io.IOException e) {
            return null; // no report at all
        }
    }

    /**
     * Read what the details of {@code selected} need off the UI thread; the next tick shows what
     * it gives ({@link #applyDetailFiles}). The pins are asked of Incus here rather than taken
     * from the listing, which a refresh fetched before an account change ended may still hold.
     */
    private void readDetailFiles(InstanceInfo selected) {
        long read = detailFilesReads.incrementAndGet();
        var name = selected.name();
        boolean coordinator = selected.mcpCaller() && selected.metadata() != null;
        var instanceConfig = selected.metadata() == null ? null : selected.metadata().path("config");
        detailFilesReader.execute(UiThread.leaving(() -> {
            SpawnConfig config = null;
            Map<String, String> stamps = null;
            Map<String, dev.incusspawn.config.ImageDef> trusted = null;
            List<String> templates = null;
            try {
                config = SpawnConfig.load();
            } catch (RuntimeException | Error e) {
                // The details are worth showing without their accounts
            }
            try {
                // One instance read for the pins and who chose them
                stamps = incus.configByPrefix(name, Metadata.PREFIX);
            } catch (RuntimeException | Error e) {
                // As config.yaml: the details go without their accounts
            }
            // The host integrations' record files, such as herdr's and Rex's, are files on the host too
            List<String> registeredWith = List.of();
            try {
                registeredWith = dev.incusspawn.lifecycle.HostIntegration.registeredWith(name);
            } catch (RuntimeException | Error e) {
                // The details go without the section rather than without their read
            }
            if (coordinator) {
                try {
                    trusted = dev.incusspawn.config.ImageDef.loadTrusted();
                    templates = dev.incusspawn.config.McpConfig.load().templates();
                } catch (RuntimeException | Error e) {
                    // mcp.yaml unusable or a load failing: the details go without the scope
                    trusted = null;
                }
            }
            // Its Rex over Tailscale (#3394): what the proxy published, a file on the host too
            String rexUrl = null;
            try {
                if (instanceConfig != null) rexUrl = dev.incusspawn.lifecycle.RexIntegration.tailscaleUrl(instanceConfig).orElse(null);
            } catch (RuntimeException | Error e) {
                // The details go without the URL
            }
            var files = new DetailFiles(read, name, coordinator, config, stamps, registeredWith, trusted, templates, rexUrl);
            // Each read runs on its own thread: an older one that ends later never replaces a newer one
            pendingDetailFiles.accumulateAndGet(files,
                    (held, now) -> held == null || now.read() > held.read() ? now : held);
            needsRepaint.set(true);
        }));
    }

    /** Show what the latest read of the details' files gave, when the details still show its instance. */
    private boolean applyDetailFiles() {
        var files = pendingDetailFiles.getAndSet(null);
        if (files == null || files.read() != detailFilesReads.get()
                || !files.instance().equals(detailInstanceName)) return false;
        var selected = instanceTableState == null ? null : selectedEntry(instanceTableState);
        if (selected == null || !selected.name().equals(files.instance())) return false;
        detailAccountUses = accountUsesFor(selected, files.config(), files.stamps());
        detailMcpScope = mcpScopeFor(selected, files);
        detailRegisteredWith = files.registeredWith();
        instanceDetail.rexTailscaleUrl = files.rexTailscaleUrl();
        // A refresh since the read began shows a coordinator the read did not cover: read its files
        // rather than call them unreadable, and leave MCP control out until then
        boolean coordinatorNow = selected.mcpCaller() && selected.metadata() != null;
        instanceDetail.filesRead = files.coordinator() || !coordinatorNow;
        if (!instanceDetail.filesRead) readDetailFiles(selected);
        return true;
    }

    /**
     * What a coordinator may control, judged as {@code isx mcp} judges it: its lineage from the
     * listing, its template's definition and {@code mcp.yaml} as they are now; null for an instance
     * that is no coordinator, or when {@code mcp.yaml} or the definitions cannot be read.
     */
    private dev.incusspawn.config.McpScope mcpScopeFor(InstanceInfo info, DetailFiles files) {
        if (!info.mcpCaller() || info.metadata() == null || files.trusted() == null || files.mcpTemplates() == null) {
            return null;
        }
        try {
            var configs = new java.util.HashMap<String, io.hyperfoil.tools.jjq.value.JqValue>();
            for (var entry : allEntries == null ? List.<InstanceInfo>of() : allEntries) {
                if (entry.metadata() != null) configs.put(entry.name(), entry.metadata().path("config"));
            }
            var lineage = dev.incusspawn.proxy.InstanceRegistry.lineageOf(info.metadata().path("config"), configs);
            return dev.incusspawn.config.McpScope.coordinator(lineage, files.trusted(), files.mcpTemplates());
        } catch (RuntimeException e) {
            // As accountUsesFor: the details are worth showing without it (mcp.yaml unusable, a load failing)
            return null;
        }
    }

    /**
     * What {@code isx account show} reports for this instance, for the detail dialog. Best effort:
     * the dialog is worth opening without it, so a failure leaves the section out.
     */
    private List<dev.incusspawn.config.AccountUsage.Use> accountUsesFor(InstanceInfo info, SpawnConfig config,
                                                                         Map<String, String> metadata) {
        if (config == null || metadata == null) return List.of();
        try {
            var template = InstanceActions.resolveTemplateName(info);
            var templateDef = template == null ? null : imageDefs.get(template);
            var templateAccounts = templateDef == null ? Map.<String, String>of()
                    : dev.incusspawn.config.ImageDef.resolveAccounts(templateDef, imageDefs);
            var pins = new java.util.LinkedHashMap<String, String>();
            var pinPrefix = Metadata.ACCOUNT_PREFIX.substring(Metadata.PREFIX.length());
            metadata.forEach((k, v) -> {
                if (k.startsWith(pinPrefix) && v != null && !v.isBlank()) pins.put(k.substring(pinPrefix.length()), v.strip());
            });
            return dev.incusspawn.config.AccountUsage.of(config,
                    dev.incusspawn.config.AccountSelection.namespaceSetups(config, toolDefLoader),
                    pins, dev.incusspawn.config.AccountSelection.originsFromMetadata(metadata), templateAccounts,
                    info.name(), identities(metadata));
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static Map<String, String> identities(Map<String, String> metadata) {
        var prefix = Metadata.ACCOUNT_IDENTITY_PREFIX.substring(Metadata.PREFIX.length());
        var identities = new java.util.LinkedHashMap<String, String>();
        metadata.forEach((k, v) -> {
            if (k.startsWith(prefix) && v != null && !v.isBlank()) identities.put(k.substring(prefix.length()), v.strip());
        });
        return identities;
    }

    /** What the accounts dialog reads off the UI thread before it opens, or why it could not. */
    private record AccountsRead(SpawnConfig config, Map<String, String> selected,
                                RuntimeException failure) {}

    private void openAccountsModal(String instance, Mode returnTo) {
        openWhenRead(() -> {
            try {
                return new AccountsRead(SpawnConfig.load(), dev.incusspawn.config.AccountSelection.read(incus, instance), null);
            } catch (RuntimeException e) {
                return new AccountsRead(null, null, e);
            }
        }, read -> showAccountsModal(instance, returnTo, read));
    }

    private void showAccountsModal(String instance, Mode returnTo, AccountsRead read) {
        List<AccountsModal.Row> rows;
        try {
            if (read.failure() != null) throw read.failure();
            var config = read.config();
            rows = AccountsModal.rowsFor(config, dev.incusspawn.config.AccountSelection.namespaceSetups(config, toolDefLoader),
                    read.selected());
        } catch (RuntimeException e) {
            readFailed("Failed to read the credential accounts: " + e.getMessage());
            return;
        }
        if (rows.isEmpty()) {
            statusLine.answer("There are no credential accounts yet. Run 'isx account add' to add one.");
            return;
        }
        accountsModal = new AccountsModal(modal, theme, instance, rows);
        accountsReturnMode = returnTo;
        mode = Mode.ACCOUNTS;
    }

    /** What Enter in the accounts dialog reads off the UI thread before the change is checked, or why it could not. */
    private record AccountsCheck(SpawnConfig config, io.hyperfoil.tools.jjq.value.JqValue instanceMeta,
                                 RuntimeException failure) {}

    private boolean handleAccountsEvent(KeyEvent key) {
        switch (accountsModal.handleKey(key)) {
            case STAY -> { return true; }
            case CLOSE -> {
                closeAccountsModal();
                return true;
            }
            case APPLY -> { }
        }
        var dialog = accountsModal;
        var instance = dialog.instance();
        var changes = dialog.changes();
        // Read off the UI thread, so a slow Incus never freezes the key (#3354); the dialog stays
        // and says so, and Esc still closes it.
        dialog.setChecking();
        readForDialog(() -> {
            AccountsCheck read;
            try {
                read = new AccountsCheck(SpawnConfig.load(), InstanceLifecycle.readForAccountChange(incus, instance), null);
            } catch (RuntimeException e) {
                read = new AccountsCheck(null, null, e);
            } catch (Error e) {
                // Said in the dialog, which would otherwise say it checks until it is closed
                read = new AccountsCheck(null, null, new IllegalStateException(BaseCommand.failure(e), e));
            }
            var checked = read;
            onUiThread.add(() -> {
                // A dialog closed meanwhile asked for nothing more
                if (mode == Mode.ACCOUNTS && accountsModal == dialog) applyAccountChange(dialog, changes, checked);
            });
            landed();
        });
        // A reader that ran it already, as the tests' does, checks it now
        runUiTasks();
        return true;
    }

    /**
     * Check the change on what was read, then apply it in the background. Checked on the UI
     * thread, since the setups come from the shared tool loader, and while the dialog is still on
     * screen, so a refusal is read there while the user is still choosing; applying, which may
     * re-derive the git identity inside the instance, runs in the background.
     */
    private void applyAccountChange(AccountsModal dialog, Map<String, String> changes, AccountsCheck read) {
        var instance = dialog.instance();
        SpawnConfig config;
        Map<String, dev.incusspawn.tool.ToolSetup> setups;
        try {
            if (read.failure() != null) throw read.failure();
            config = read.config();
            // The TUI's own loader: a fresh one would re-read the tool definitions from disk, on
            // this thread and again on the background one.
            setups = dev.incusspawn.config.AccountSelection.namespaceSetups(config, toolDefLoader);
            InstanceLifecycle.checkAccountChange(instance, read.instanceMeta(), config, setups, changes);
        } catch (dev.incusspawn.config.AccountSelection.InvalidSelectionException
                 | dev.incusspawn.config.AccountResolver.UnknownAccountException e) {
            dialog.setError(e.getMessage());
            return;
        } catch (RuntimeException e) {
            dialog.setError("Couldn't check the change: " + BaseCommand.failure(e));
            return;
        }
        closeAccountsModal();
        if (!backgroundTasks.tryClaim(instance)) {
            statusLine.answer(busy(instance));
            return;
        }
        // Names the change, so that another change of this instance does not end this failure
        var failed = "Failed to change the accounts of " + instance + " (" + describeAccountChanges(changes) + "): ";
        backgroundTasks.submit("Switching accounts of " + instance, "Switched accounts of " + instance,
                instance, () -> {
                    try {
                        var change = InstanceLifecycle.changeAccounts(incus, InstanceName.of(instance), config, setups, changes,
                                drawing);
                        // A program already running inside keeps what a re-derive rewrote (agy's mode)
                        change.restarts().forEach(restart -> drawing.warn(lines(restart)));
                        // Codex takes a ChatGPT session up only at a start (#3348)
                        if (!change.stopped()) change.atStart().values().forEach(note -> drawing.warn(lines(note)));
                        setStatusMessage(accountChangeStatus(instance, changes, change), failed);
                    } catch (RuntimeException e) {
                        setFailureMessage(failed + e.getMessage(), failed);
                        throw e;
                    } finally {
                        backgroundTasks.releaseClaim(instance);
                        detailAccountsStale.set(true);
                        refreshAfterBackground();
                    }
                });
    }

    private void closeAccountsModal() {
        mode = accountsReturnMode;
        if (mode == Mode.INSTANCE_DETAIL) {
            var selected = selectedEntry(instanceTableState);
            if (selected != null) readDetailFiles(selected);
        }
        accountsModal = null;
    }

    /**
     * The status line of a change that went through. One row, cut at the terminal's width, so a
     * stopped instance's note comes first, and a running one's is left to the warnings.
     */
    static String accountChangeStatus(String instance, Map<String, String> changes,
                                      InstanceLifecycle.AccountChange change) {
        if (change.stopped() && !change.atStart().isEmpty()) {
            var rest = new LinkedHashMap<>(changes);
            rest.keySet().removeAll(change.atStart().keySet());
            var notes = String.join(" ", change.atStart().values());
            return rest.isEmpty() ? notes : notes + " Also changed: " + describeAccountChanges(rest);
        }
        var described = instance + ": " + describeAccountChanges(changes);
        return change.restarts().isEmpty() && change.atStart().isEmpty() ? described
                : described + " (a warning says what to restart)";
    }

    static String describeAccountChanges(Map<String, String> changes) {
        var parts = new ArrayList<String>();
        changes.forEach((ns, account) -> parts.add(account == null ? ns + " follows the default" : ns + "=" + account));
        return String.join(", ", parts);
    }

    /**
     * The host checkout F3 on a template links {@code cloneUrl} to, empty when the host has none,
     * or null while a read off the UI thread looks for it: config.yaml and the host's git
     * checkouts. Its answer is shown as soon as it lands.
     */
    private Optional<java.nio.file.Path> lookForHostRepo(String cloneUrl) {
        long session = templateDetailSession;
        if (templateDetailHostRepoLooking.add(cloneUrl)) {
            detailFilesReader.execute(UiThread.leaving(() -> {
                Optional<java.nio.file.Path> found = Optional.empty();
                try {
                    var config = templateDetailConfig.updateAndGet(held -> held != null ? held : SpawnConfig.load());
                    found = Optional.ofNullable(resolveHostRepoMatch(cloneUrl, config));
                } catch (RuntimeException e) {
                    // Shown as no checkout, as it was when this ran on the UI thread
                } finally {
                    // A read begun for an earlier F3 that ends last must not replace this F3's answer
                    templateDetailHostRepos.merge(cloneUrl, new HostRepoAnswer(session, found),
                            (held, read) -> read.session() >= held.session() ? read : held);
                    // The view keeps the lines it drew while it looked
                    onUiThread.add(templateDetail::invalidate);
                    landed();
                }
            }));
        }
        var answer = templateDetailHostRepos.get(cloneUrl);
        return answer != null && answer.session() == session ? answer.match() : null;
    }

    private static java.nio.file.Path resolveHostRepoMatch(String cloneUrl, SpawnConfig config) {
        try {
            var repoName = GitRemoteUtils.repoNameFromUrl(cloneUrl);
            if (repoName.isEmpty()) return null;
            var hostPath = GitRemoteUtils.resolveHostRepoPath(repoName, cloneUrl, config);
            if (hostPath == null || !java.nio.file.Files.isDirectory(hostPath) || !GitRemoteUtils.isGitRepo(hostPath))
                return null;
            return GitRemoteUtils.anyRemoteMatches(hostPath, cloneUrl) ? hostPath : null;
        } catch (IllegalStateException e) {
            return null;
        }
    }

    boolean hasActionsForInstance(InstanceInfo instance) {
        return getActionsForInstance(instance).stream()
                .anyMatch(a -> !a.requiresRunning() || isRunning(instance));
    }

    private java.util.List<ToolAction> getActionsForInstance(InstanceInfo instance) {
        return actionsCache.getOrDefault(instance.name(), java.util.List.of());
    }

    private Optional<ToolAction> findDefaultAction(String ref, InstanceInfo instance) {
        var actions = getActionsForInstance(instance);
        var result = ActionResolver.findActionByRef(ref, actions);
        if (result.isEmpty()) statusLine.answer(ActionResolver.unresolvedReason(ref, actions));
        return result;
    }

    private void dispatchDefaultAction(InstanceInfo selected, Runnable quit) {
        var ref = defaultActionRef.get(selected.name());
        if (ref == null || ref.isBlank()) {
            pendingAction = PendingAction.SHELL;
            pendingActionTarget = new ActionContext(selected.name(), selected.machineType());
            quit.run();
            return;
        }
        findDefaultAction(ref, selected).ifPresent(action -> runAction(action,
                instanceActions.buildActionContext(selected), Environment.strippedEnv("WSL_DISTRO_NAME"), quit));
    }

    /** The definitions and tools {@link #doExecute} would load, for tests that drive action resolution. */
    void useDefinitions(Map<String, dev.incusspawn.config.ImageDef> imageDefs, ToolDefLoader toolDefLoader,
                        java.util.List<ToolSetup> cdiTools) {
        this.imageDefs = imageDefs;
        this.toolDefLoader = toolDefLoader;
        this.cdiTools = cdiTools;
    }

    /**
     * The TUI as a session starts on {@code instances}, with its services given rather than taken
     * from {@code RuntimeServices}, and without a terminal: what the characterisation tests (#959)
     * render and drive keys into. It enters the session through {@link #enterSession}, as every
     * real session does after its reload. Call {@link #useDefinitions} first.
     */
    void startSession(IncusClient incus, BackgroundTaskManager backgroundTasks, InstanceLockManager lockManager,
                      List<InstanceInfo> instances) {
        this.incus = incus;
        this.backgroundTasks = backgroundTasks;
        this.lockManager = lockManager;
        loader.mergeInstances(instances);
        publishRows();
        enterSession(null);
    }

    /** One frame, as the runner draws it on the instances table's state. */
    void render(dev.tamboui.terminal.Frame frame) {
        // The UI's work: a test fails when a frame reaches a seam that blocks (#3359)
        UiThread.within(() -> {
            render(frame, instanceTableState);
            return null;
        });
    }

    /** One event, as the runner hands it over; {@code tui} is only asked to quit or draw. */
    boolean handleEvent(Event event, TuiRunner tui) {
        // The UI's work: a test fails when a key or a tick reaches a seam that blocks (#3359)
        return UiThread.within(() -> handleEvent(event, tui, instanceTableState));
    }

    Mode mode() {
        return mode;
    }

    /** The delete confirmation last opened, for a test to read what it is for. */
    DeleteConfirm deleteConfirm() {
        return deleteConfirm;
    }

    /**
     * The POM version templates are judged outdated against; overridable so a test can give
     * one that no build changes.
     */
    String currentVersion() {
        return BuildInfo.instance().version();
    }

    /** The version shown in the header and About dialog, including a snapshot's commit count. */
    String displayVersion() {
        return BuildInfo.instance().displayVersion();
    }

    PendingAction pendingAction() {
        return pendingAction;
    }

    /** The instance or template a pending action is for, for a test to read. */
    ActionContext pendingActionTarget() {
        return pendingActionTarget;
    }

    /** The command a pending {@link PendingAction#SHELL_WITH_COMMAND} runs, for a test to read. */
    String pendingShellCommand() {
        return pendingShellCommand;
    }

    /** The {@code isx build} arguments a build left pending will run with, for a test to read. */
    String[] pendingBuildArgs() {
        return pendingBuildArgs;
    }

    /** The marked templates, which the context line counts and a test reads. */
    java.util.SequencedSet<String> markedTemplates() {
        return markedTemplates;
    }

    /** The marked instances, which the context line counts and a test reads. */
    java.util.SequencedSet<String> markedInstances() {
        return markedInstances;
    }

    /** Whether F7 on the marked instances would stop or restart any: one of them is running. */
    boolean anyMarkedInstanceRunning() {
        return markedInstanceEntries().stream().anyMatch(Tui::isRunning);
    }

    /** The rows of the marked instances, whether the search shows them or not. */
    private List<InstanceInfo> markedInstanceEntries() {
        return (allEntries != null ? allEntries : entries).stream()
                .filter(e -> markedInstances.contains(e.name())).toList();
    }

    /** Whether the template on row {@code row} of the templates table is marked. */
    boolean templateRowMarked(int row) {
        return row < templateEntries.size() && markedTemplates.contains(templateEntries.get(row).name());
    }

    /** Whether the instance on row {@code row} of the instances table is marked. */
    boolean instanceRowMarked(int row) {
        return row < rowToEntry.size() && rowToEntry.get(row) != null
                && markedInstances.contains(rowToEntry.get(row).name());
    }

    /** A first WSL editor launch gets the terminal for its question; later ones run in the TUI. */
    void runAction(ToolAction action, ActionContext context, String distro, Runnable quit) {
        if (!distro.isEmpty() && action instanceof YamlToolAction yaml && YamlToolAction.isVscodeSshUrl(yaml.resolveUrl(context))) {
            actWhenRead(() -> {
                try {
                    return VscodeProfile.needsChoice(distro);
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e.getMessage(), e);
                }
            }, needsChoice -> {
                if (needsChoice) {
                    deferAction(action, context);
                    quit.run();
                } else {
                    runInTui(action, context);
                }
            }, "Could not read the VS Code profile: ");
        } else if (dispatchAction(action, context)) {
            quit.run();
        }
    }

    private void deferAction(ToolAction action, ActionContext context) {
        pendingAction = PendingAction.EXECUTE_ACTION;
        pendingToolAction = action;
        pendingActionTarget = context;
    }

    boolean dispatchAction(ToolAction action, ActionContext context) {
        var cmd = action.shellCommand(context);
        if (cmd.isPresent()) {
            pendingAction = PendingAction.SHELL_WITH_COMMAND;
            pendingShellCommand = cmd.get();
            pendingCommandOnly = false;
            pendingActionTarget = context;
            return true;
        }
        if (action.needsDeferredExecution()) {
            deferAction(action, context);
            return true;
        }
        // The TUI still owns the terminal: an action that would ask on stdin says what to do instead
        runInTui(action, context);
        return false;
    }

    /** An action on an instance, told apart from the copies {@code expand: repos} makes of it. */
    private record RunningAction(String instance, String tool, Optional<String> id, String label, Optional<String> repo) {
        /** What runs where, as a person reads it. */
        String what() {
            return "'" + label + "' on " + instance;
        }

        String progress() {
            return "Running " + what();
        }

        String stillRunning() {
            return "Still running " + what();
        }

        /** Whether {@code message} is this action's own line saying that it runs. */
        boolean isNamedBy(String message) {
            return progress().equals(message) || stillRunning().equals(message);
        }
    }

    /**
     * The actions whose result nobody has seen yet, in the order they were started. Touched only by
     * the UI thread, and by {@link #finishRunningActions} once the TUI has quit.
     */
    private final Map<RunningAction, java.util.concurrent.CompletableFuture<ActionResult>> runningActions =
            new java.util.LinkedHashMap<>();

    /** How long quitting waits for the actions still running; one asks VS Code for up to 10 s, then opens it. */
    private static final Duration ACTIONS_FINISH_LIMIT = Duration.ofSeconds(20);

    /**
     * Run {@code action} off the UI thread, since it may start host processes and wait on them, and
     * say so on the status line until its result replaces that. The same action on the same instance
     * does not start again meanwhile.
     */
    private void runInTui(ToolAction action, ActionContext context) {
        var running = new RunningAction(context.instanceName(), action.toolName(), action.id(), action.label(), action.repoPath());
        if (runningActions.containsKey(running)) {
            statusLine.show(ActionResult.ok(running.stillRunning()));
            return;
        }
        var finished = new java.util.concurrent.CompletableFuture<ActionResult>();
        runningActions.put(running, finished);
        statusLine.show(ActionResult.ok(running.progress()));
        long startedIn = session;
        readForDialog(() -> {
            ActionResult result;
            try {
                result = action.executeWithoutPrompting(context);
            } catch (Exception e) {
                result = ActionResult.error("Action failed: " + BaseCommand.failure(e));
            } catch (Throwable t) {
                // Always an answer, or the action would count as running for as long as the TUI is open
                result = ActionResult.error("Action failed: " + t);
            }
            finished.complete(result);
            var landed = result;
            onUiThread.add(() -> {
                runningActions.remove(running);
                showActionResult(landed, running, startedIn);
            });
            landed();
        });
        // A reader that ran it already, as the tests' does, shows its result now
        runUiTasks();
    }

    /** What each action's last try failed with, while that is shown or waits: its next try ends it. UI thread only. */
    private final Map<RunningAction, String> failedActions = new java.util.HashMap<>();

    /**
     * Show what an action did. In a later session than the one it started in, a line that is
     * already taken says what the person just came back from, so it stays: a failure goes to the
     * warning log, which is announced once the line is free. Text to copy waits for the next key
     * instead, since the log would redact it.
     */
    private void showActionResult(ActionResult result, RunningAction ended, long startedIn) {
        var earlier = failedActions.remove(ended);
        // Another instance's action may have failed in the same words, which stay true
        var over = earlier == null || failedActions.containsValue(earlier) ? null : earlier;
        if (!result.success() && result.message() != null) failedActions.put(ended, result.message());
        if (statusLine.replace(result, message -> ended.isNamedBy(message) || (over != null && over.equals(message)))) return;
        if (startedIn == session || statusLine.isFree()) statusLine.show(result);
        else if (result.toCopy()) statusLine.waitForKey(result);
        else if (!result.success()) {
            failedActions.remove(ended);
            warningLog.add(result.message());
        }
    }

    private static boolean beginsWithAny(String message, String... beginnings) {
        return message != null && java.util.Arrays.stream(beginnings).anyMatch(message::startsWith);
    }

    /** The TUI has quit: a failure or text to copy that still waited for a key must not vanish with it. */
    private void printWaitingResults() {
        showPendingStatus();
        statusLine.takeUnseen().forEach(RunCommand::report);
    }

    /**
     * The TUI has quit, and isx exits next, which would end an action between two of its host
     * processes: let each finish, within {@code limit} for all of them, and say what failed.
     */
    private void finishRunningActions(Duration limit) {
        long deadline = System.nanoTime() + limit.toNanos();
        runningActions.forEach((running, finished) -> {
            var what = line(running.what());
            BuildOutput.liveStep(format("Finishing %s", what), () -> {
                try {
                    return finished.get(Math.max(0, deadline - System.nanoTime()), java.util.concurrent.TimeUnit.NANOSECONDS).success();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
                    return false;
                }
            });
            var result = finished.getNow(null);
            if (result == null) BuildOutput.warn(format("%s did not finish before isx exited", what));
            else if (StatusLine.mustBeSeen(result)) RunCommand.report(result);
        });
        runningActions.clear();
    }

    private String suggestBranchName(String sourceName) {
        var base = sourceName.startsWith("tpl-") ? sourceName.substring(4) : sourceName;
        var existingNames = entries.stream().map(e -> e.name()).collect(java.util.stream.Collectors.toSet());
        for (int i = 1; ; i++) {
            var candidate = base + "-" + i;
            if (!existingNames.contains(candidate)) return candidate;
        }
    }


    // --- Helpers ---

    static boolean isRunning(InstanceInfo entry) {
        return InstanceStatus.isRunning(entry.status());
    }

    private static boolean hasPendingOp(InstanceInfo entry) {
        return entry != null && !entry.pendingOp().isEmpty();
    }

    private static boolean hasPendingOp(TemplateInfo template) {
        return template != null && !template.pendingOp().isEmpty();
    }

    /** The status line for {@code name} while a change to it is under way. */
    static String busy(String name) {
        return busy(name, "");
    }

    private static String busy(InstanceInfo instance) {
        return busy(instance.name(), instance.pendingOp());
    }

    private static String busy(TemplateInfo template) {
        return busy(template.name(), template.pendingOp());
    }

    /**
     * {@code name} is refused while an operation is under way: what is being done to it when its mark
     * ({@code op}, a {@code Metadata.OP_*}) says, as {@code isx mcp} words it, else that it is busy.
     */
    static String busy(String name, String op) {
        var done = Metadata.opDone(op);
        return name + (done == null ? " is busy with another change." : " is being " + done + ".")
                + " Try again when it is done.";
    }

    /** Whether an operation on {@code template} is under way, here or in another isx, so it must not be built now. */
    private boolean isBusy(TemplateInfo template) {
        return hasPendingOp(template) || backgroundTasks.hasRunningTask(template.name())
                || destroysChecking.contains(template.name());
    }

    private boolean isBusy(InstanceInfo instance) {
        return hasPendingOp(instance) || backgroundTasks.hasRunningTask(instance.name())
                || destroysChecking.contains(instance.name());
    }

    /** How the failure of the background task {@code displayName} begins, which its next try ends. */
    private static String failedStatus(String displayName) {
        return displayName + " failed: ";
    }

    /**
     * Execute an operation in the background using a virtual thread.
     * Two coordination layers:
     * 1. In-process: {@code backgroundTasks.tryClaim} (immediate, on event thread)
     * 2. Cross-process: {@code lockManager.tryAcquire} (flock, inside virtual thread)
     * Incus metadata is set/cleared under the cross-process lock for display only.
     */
    private void execInBackground(String displayName, String completedDisplayName,
                                  String targetName, String successMessage, String pendingOp,
                                  Runnable action) {
        execInBackground(displayName, completedDisplayName, targetName, successMessage, pendingOp, action, why -> { });
    }

    /** {@code ended} gets null once {@code action} succeeded, else why it did not run or failed, on whichever thread found out. */
    private void execInBackground(String displayName, String completedDisplayName,
                                  String targetName, String successMessage, String pendingOp,
                                  Runnable action, java.util.function.Consumer<String> ended) {
        if (!backgroundTasks.tryClaim(targetName)) {
            statusLine.answer(busy(targetName));
            ended.accept(busy(targetName));
            return;
        }

        var failed = failedStatus(displayName);
        var earlier = Metadata.OP_DELETING.equals(pendingOp) ? destroyFailures(targetName)
                : Metadata.OP_STOPPING.equals(pendingOp) ? stopFailures(targetName) : new String[]{failed};
        backgroundTasks.submit(displayName, completedDisplayName, targetName, () -> {
            Optional<InstanceLockManager.LockHandle> lockOpt;
            try {
                lockOpt = lockManager.tryAcquire(targetName, pendingOp);
            } catch (java.io.UncheckedIOException e) {
                backgroundTasks.releaseClaim(targetName);
                var why = lockFailed(targetName) + e.getCause().getMessage();
                setFailureMessage(failed + why, earlier);
                ended.accept(why);
                refreshAfterBackground();
                throw e;
            }
            if (lockOpt.isEmpty()) {
                backgroundTasks.releaseClaim(targetName);
                var why = targetName + " is in use by another isx process. Try again when it is done.";
                setFailureMessage(failed + why, earlier);
                ended.accept(why);
                refreshAfterBackground();
                throw new IllegalStateException("In use by another isx process");
            }

            try (var lock = lockOpt.get()) {
                try {
                    // Inside the try: an instance gone since fails here, and its caller waits for the outcome
                    if (pendingOp != null) {
                        incus.setPendingOperation(targetName, pendingOp);
                        refreshAfterBackground();
                    }
                    action.run();
                    setStatusMessage(successMessage, earlier);
                    ended.accept(null);
                } catch (Throwable t) {
                    var why = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                    setFailureMessage(failed + why, earlier);
                    ended.accept(why);
                    throw t;
                } finally {
                    incus.clearPendingOperation(targetName);
                    refreshAfterBackground();
                }
            } finally {
                backgroundTasks.releaseClaim(targetName);
                refreshAfterBackground();
            }
        });
    }

    /**
     * Signal that the listing should refresh off the UI thread for a background task: a pending
     * marker it set or its completion. Handled by {@link #tickLiveRefresh} (debounced) so {@code render()} never blocks on Incus.
     */
    void refreshAfterBackground() {
        needsRefresh.set(true);
    }

    /**
     * Set a status message from a background thread.
     * The message will be applied in the render loop.
     *
     * @param ended how the messages begin that this one makes untrue, which no key may show any more:
     *              its own progress, and the failure of an earlier try
     */
    void setStatusMessage(String msg, String... ended) {
        pendingStatusMessages.add(new PostedStatus(ActionResult.ok(msg), List.of(ended)));
    }

    /** {@link #setStatusMessage} for a failure, which stays until seen as an action's does. */
    void setFailureMessage(String msg, String... ended) {
        pendingStatusMessages.add(new PostedStatus(ActionResult.error(msg), List.of(ended)));
    }

    /** Puts what background threads posted on the status line, or behind a held one; each frame does. */
    void showPendingStatus() {
        for (var next = pendingStatusMessages.poll(); next != null; next = pendingStatusMessages.poll()) {
            var ended = next.ended().toArray(String[]::new);
            statusLine.show(next.result(), message -> beginsWithAny(message, ended));
        }
    }

    private static String validateInstanceName(String name) {
        if (name.length() > 63) return "Invalid name: longer than 63 characters";
        if (!INSTANCE_NAME.matcher(name).matches())
            return "Invalid name: start it with a letter, and use only letters, digits and hyphens";
        return null;
    }

    // --- Search / filter ---

    private void activateSearch() {
        searchActive = true;
        searchInput = new TextInputState();
    }

    private void deactivateSearch() {
        var selectedTpl = selectedTemplate();
        var selectedTplName = selectedTpl != null ? selectedTpl.name() : null;
        var selectedInst = selectedEntry(instanceTableState);
        var selectedInstName = selectedInst != null ? selectedInst.name() : null;

        searchActive = false;
        searchInput = null;
        templateEntries = allTemplateEntries;
        entries = allEntries;
        buildTemplateRowData();
        buildRowData();

        if (selectedTplName != null) {
            for (int i = 0; i < templateEntries.size(); i++) {
                if (templateEntries.get(i).name().equals(selectedTplName)) {
                    templateTableState.select(i);
                    break;
                }
            }
        }
        if (selectedInstName != null) {
            for (int i = 0; i < rowToEntry.size(); i++) {
                if (rowToEntry.get(i) != null && rowToEntry.get(i).name().equals(selectedInstName)) {
                    instanceTableState.select(i);
                    break;
                }
            }
        }
    }

    private boolean handleSearchEvent(KeyEvent key, TuiRunner tui, TableState tableState) {
        // Shift+F2 or Alt+2 joins the task of the row the filter found, so a person goes from an
        // issue's number to its worker's conversation without leaving the search (#2736)
        var asFunction = DigitKeys.asFunctionKey(key);
        if (asFunction.isKey(KeyCode.F2) && asFunction.hasShift()) {
            var selected = focusedPanel == Panel.INSTANCES ? selectedEntry(instanceTableState) : null;
            if (selected == null) return true;
            if (isBusy(selected)) {
                statusLine.answer(busy(selected));
                return true;
            }
            whenPresent(selected.name(), () -> joinTask(selected, tui::quit));
            return true;
        }
        if (key.isKey(KeyCode.ENTER) || key.isKey(KeyCode.ESCAPE) || key.isCtrlC()) {
            deactivateSearch();
            return true;
        }
        if (key.isKey(KeyCode.BACKSPACE)) { searchInput.deleteBackward(); applySearchFilter(); return true; }
        if (key.isKey(KeyCode.DELETE))    { searchInput.deleteForward(); applySearchFilter(); return true; }
        if (key.isKey(KeyCode.LEFT))      { searchInput.moveCursorLeft(); return true; }
        if (key.isKey(KeyCode.RIGHT))     { searchInput.moveCursorRight(); return true; }
        if (key.isKey(KeyCode.HOME))      { searchInput.moveCursorToStart(); return true; }
        if (key.isKey(KeyCode.END))       { searchInput.moveCursorToEnd(); return true; }
        if (key.isKey(KeyCode.DOWN)) {
            if (focusedPanel == Panel.TEMPLATES) {
                var idx = templateTableState.selected();
                if (idx != null && idx < templateEntries.size() - 1) templateTableState.select(idx + 1);
            } else {
                selectNextDataRow(tableState, 1);
            }
            return true;
        }
        if (key.isKey(KeyCode.UP)) {
            if (focusedPanel == Panel.TEMPLATES) {
                var idx = templateTableState.selected();
                if (idx != null && idx > 0) templateTableState.select(idx - 1);
            } else {
                selectNextDataRow(tableState, -1);
            }
            return true;
        }
        if (key.isKey(KeyCode.TAB) || ShiftTabBindings.isShiftTab(key)) {
            focusOtherPanel();
            return true;
        }
        if (key.code() == KeyCode.CHAR && !key.hasCtrl() && !key.hasAlt()) {
            searchInput.insert(key.character());
            applySearchFilter();
            return true;
        }
        return true;
    }

    static boolean matchesSearch(String query, String... fields) {
        if (query == null || query.isEmpty()) return true;
        if (fields == null) return false;
        var lower = query.toLowerCase(java.util.Locale.ROOT);
        for (var field : fields) {
            if (field != null && field.toLowerCase(java.util.Locale.ROOT).contains(lower)) return true;
        }
        return false;
    }

    private void applySearchFilter() {
        var query = searchInput != null ? searchInput.text() : "";
        templateEntries = allTemplateEntries.stream()
                .filter(t -> matchesSearch(query, t.name(), t.description()))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        // The Work tab also finds an instance by what it shows of its work (#2736)
        var log = view == View.WORK ? overviewLog : null;
        filteredWith = log;
        lastFilteredView = view;
        entries = allEntries.stream()
                .filter(e -> view == View.WORK
                        ? WorkTable.matchesSearch(query, e, log == null ? null : dev.incusspawn.command.OverviewCommand.effortOf(log, e))
                        : matchesSearch(query, e.name(), e.parent(), e.ipv4()))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        buildTemplateRowData();
        buildRowData();
        if (templateTableState.selected() == null || templateTableState.selected() >= templateEntries.size()) {
            if (!templateEntries.isEmpty()) templateTableState.select(0);
        }
        if (instanceTableState.selected() == null || instanceTableState.selected() >= rowToEntry.size()) {
            selectFirstDataRow(instanceTableState);
        }
    }

    /** The event log the instance filter last read, null when it read none: a newer one filters again. */
    private dev.incusspawn.proxy.EventLogReader.Log filteredWith;
    /** The tab the instance filter last matched for: another tab matches other fields. */
    private View lastFilteredView;

    /** Filters again when the tab or the event log changed what the search finds, keeping the selected row when it still matches. */
    private void refilterIfStale() {
        if (!searchActive || allTemplateEntries == null || allEntries == null) return;
        var log = view == View.WORK ? overviewLog : null;
        if (log == filteredWith && lastFilteredView == view) return;
        var selected = instanceTableState == null ? null : selectedEntry(instanceTableState);
        applySearchFilter();
        if (selected != null) {
            for (int i = 0; i < rowToEntry.size(); i++) {
                if (rowToEntry.get(i) != null && rowToEntry.get(i).name().equals(selected.name())) {
                    instanceTableState.select(i);
                    break;
                }
            }
        }
    }

    private void rebuildRowData() {
        rowsAgeKey = Metadata.ageRefreshKey(rowsClock.get());
        if (searchActive && allTemplateEntries != null) {
            applySearchFilter();
        } else {
            buildTemplateRowData();
            buildRowData();
        }
    }

    // --- Navigation ---

    private void selectNextDataRow(TableState state, int direction) {
        var current = state.selected();
        if (current == null) { selectFirstDataRow(state); return; }
        int i = current + direction;
        while (i >= 0 && i < rowToEntry.size()) {
            if (rowToEntry.get(i) != null) { state.select(i); return; }
            i += direction;
        }
    }

    private void selectFirstDataRow(TableState state) {
        for (int i = 0; i < rowToEntry.size(); i++)
            if (rowToEntry.get(i) != null) { state.select(i); return; }
    }

    private void selectLastDataRow(TableState state) {
        for (int i = rowToEntry.size() - 1; i >= 0; i--)
            if (rowToEntry.get(i) != null) { state.select(i); return; }
    }

    /** The instance under the cursor, or null. */
    InstanceInfo selectedInstance() {
        return selectedEntry(instanceTableState);
    }

    InstanceInfo selectedEntry(TableState state) {
        var idx = state.selected();
        if (idx == null || idx < 0 || idx >= rowToEntry.size()) return null;
        return rowToEntry.get(idx);
    }

    TemplateInfo selectedTemplate() {
        var idx = templateTableState != null ? templateTableState.selected() : null;
        if (idx == null || idx < 0 || idx >= templateEntries.size()) return null;
        return templateEntries.get(idx);
    }

    /** Why the overview's columns are read, which says what a read may leave as it was (#3290). */
    enum OverviewRead {
        /** {@code r}: everything is read again. */
        ASKED,
        /** Entering the Work tab, or {@code o}: what is older than {@link #OVERVIEW_FRESH}, or changed since, is read again. */
        SHOWN,
        /** The watch while the overview is shown: only what the event log or the listing says changed. */
        WATCH
    }

    /** How long a running guest's reading, and GitHub's answer, are shown without being read again when the overview is shown again. */
    static final java.time.Duration OVERVIEW_FRESH = java.time.Duration.ofMinutes(2);
    /** How often the event log is looked at while the overview is shown; tests set it. */
    long overviewWatchMs = 5_000;
    /**
     * How long after a guest read the watch waits before it reads that guest again, however often
     * the log says its agent called since; tests set it. One read costs a few tenths of a second of
     * the guest's CPU (docs/dev/PERFORMANCE-NOTES.md "The Work tab's watch against a working agent").
     */
    java.time.Duration overviewGuestGap = java.time.Duration.ofSeconds(20);
    private long lastOverviewWatchMs;
    /** The latest read whose every part has ended: the watch starts no read while one is under way. */
    private final java.util.concurrent.atomic.AtomicLong overviewEnded = new java.util.concurrent.atomic.AtomicLong();

    /** When a running guest was last read well, and of which incarnation and start. */
    private record GuestFresh(String incarnation, String lastUsed, java.time.Instant at, boolean good) {}
    private final java.util.Map<String, GuestFresh> guestFresh = new java.util.concurrent.ConcurrentHashMap<>();
    /** What the event log said of each running instance when its guest was read: a change says it worked since. */
    private final java.util.Map<String, EventLogReader.Effort> effortAtRead = new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * The stopped rows whose kept reading is shown, by the incarnation and start it was loaded
     * for. One not {@code complete} (its merged summary was not in the cache, or its reading could
     * not be loaded) is loaded again when the overview is shown again, never by the watch.
     */
    private record KeptShown(String key, boolean complete) {}
    private final java.util.Map<String, KeptShown> keptShown = new java.util.concurrent.ConcurrentHashMap<>();
    /** When the model was last asked to merge each instance, by name and incarnation: the watch queues a merge at most every {@link #OVERVIEW_FRESH}. */
    private final java.util.Map<String, java.time.Instant> mergeAskedAt = new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * The reading a watch read showed of an instance whose merge it did not queue, so soon after
     * the last: the merge asked of an older reading is shown beside it until a newer one is queued.
     */
    private final java.util.Map<String, GuestRead> mergeStandsIn = new java.util.concurrent.ConcurrentHashMap<>();
    /** The overview's failures already said, by what failed: each is said once until that part works again, or {@code r}. */
    private final java.util.Set<String> overviewFailing = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Drops what the overview recorded of instances no longer listed, which would otherwise grow
     * for as long as the TUI stays open, the reading shown included; one that takes a gone one's
     * name starts afresh, and a merge asked or owed of an earlier incarnation is forgotten too.
     */
    private void forgetGoneFromOverview(List<InstanceInfo> rows) {
        var listed = rows.stream().map(InstanceInfo::name).collect(java.util.stream.Collectors.toSet());
        guestFresh.keySet().retainAll(listed);
        effortAtRead.keySet().retainAll(listed);
        keptShown.keySet().retainAll(listed);
        mergeStandsIn.keySet().retainAll(listed);
        var incarnations = rows.stream().map(Tui::mergeKey).collect(java.util.stream.Collectors.toSet());
        mergeAskedAt.keySet().retainAll(incarnations);
        pendingMerges.values().removeIf(pending -> !incarnations.contains(mergeKey(pending.instance())));
        synchronized (overviewLock) {
            var shown = overviewReading;
            if (shown != null && !(listed.containsAll(shown.guests().keySet()) && listed.containsAll(shown.merged().keySet()))) {
                var guests = new java.util.HashMap<>(shown.guests());
                guests.keySet().retainAll(listed);
                var merged = new java.util.HashMap<>(shown.merged());
                merged.keySet().retainAll(listed);
                overviewReading = new OverviewCommand.Reading(shown.log(), Map.copyOf(guests), shown.pulls(), Map.copyOf(merged));
            }
        }
        overviewFailing.removeIf(what -> what.startsWith(MERGE_FAILED) && !listed.contains(what.substring(MERGE_FAILED.length())));
    }

    /** What {@link #warnOnce} calls a failed merge of an instance, before its name. */
    private static final String MERGE_FAILED = "merge ";

    /** The instances the overview's own records name; for tests. */
    java.util.Set<String> overviewRemembers() {
        var names = new java.util.TreeSet<String>();
        names.addAll(guestFresh.keySet());
        names.addAll(effortAtRead.keySet());
        names.addAll(keptShown.keySet());
        names.addAll(mergeStandsIn.keySet());
        mergeAskedAt.keySet().forEach(key -> names.add(key.substring(0, key.indexOf(' '))));
        names.addAll(pendingMerges.keySet());
        var shown = overviewReading;
        if (shown != null) {
            names.addAll(shown.guests().keySet());
            names.addAll(shown.merged().keySet());
        }
        return names;
    }

    /** Says {@code message} unless the failure {@code what} was already said and has not ended since. */
    private void warnOnce(String what, String message) {
        if (overviewFailing.add(what)) warningLog.add(message);
    }

    /** The part {@code what} worked: its next failure is said again. */
    private void worked(String what) {
        overviewFailing.remove(what);
    }

    /** When GitHub last answered, and for which pull requests; null until it has. */
    private volatile java.time.Instant pullsAskedAt;
    private volatile java.util.Map<String, List<EventLogReader.PullRequest>> pullsAskedFor;
    /** The pull requests GitHub was last asked about, answered or not: the watch never asks again for the same ones. */
    private volatile java.util.Map<String, List<EventLogReader.PullRequest>> pullsTriedFor;

    /**
     * Looks at the event log every {@link #overviewWatchMs} while the overview is shown, and
     * reads again only the guests it says worked since their read (#3290). Never while a read is
     * under way or the instance table is not drawn, and not with {@code tui-live-refresh: false}.
     */
    private void watchOverview() {
        // o stays set on a tab without the instance table, where nobody sees its columns
        if (!liveRefreshEnabled || !overviewShown() || !view.shows(Panel.INSTANCES)) return;
        // A merge the watch owes the previewed instance is asked once it is due, read or no read
        mergePreviewed();
        long now = System.currentTimeMillis();
        if (now - lastOverviewWatchMs < overviewWatchMs) return;
        long started = overviewReads.get();
        if (started == 0 || overviewEnded.get() != started) return;
        lastOverviewWatchMs = now;
        readOverview(OverviewRead.WATCH);
    }

    /** Reads everything again: {@code r}. */
    private void readOverview() {
        readOverview(OverviewRead.ASKED);
    }

    /**
     * Reads the overview's columns off the UI thread (#2625). The event log, the running guests
     * and the host's config are read at once; GitHub is asked as soon as the log is in, and each
     * guest's row, with its cached merged summary, is shown as soon as that guest answers, while a
     * merge the model must make is asked for then. A stopped instance's row is shown at once.
     * Until a value is read again the table keeps the last read's, and the title counts the
     * guests still being read. Everything is read on {@code r}; otherwise a guest read since its
     * start is read again only when its reading is old or the log says it worked since, and
     * GitHub only when its answer is old or the log names other pull requests (#3290).
     */
    private void readOverview(OverviewRead why) {
        var reader = eventLogReader;
        var client = incus;
        var github = overviewGitHub;
        var settled = overviewSettled;
        var kept = overviewKept;
        var setup = new LazySetup(overviewConfig, overviewModel, overviewCache);
        boolean all = why == OverviewRead.ASKED;
        boolean aged = why != OverviewRead.WATCH;
        // r says again every failure that is still true
        if (all) overviewFailing.clear();
        var now = overviewClock.get();
        // Every instance, not only those a search left: the search may find more once the log is in
        var listed = searchActive && allEntries != null ? allEntries : entries;
        var rows = listed == null ? List.<InstanceInfo>of() : List.copyOf(listed);
        var running = rows.stream().filter(Tui::isRunning).toList();
        // A guest an earlier read had not finished is read by this one
        var unfinished = overviewPending;
        var guests = viewportFirst(running.stream()
                .filter(i -> all || unfinished.contains(i.name()) || !guestFresh(i, now, aged)).toList());
        // The others are read once the log is in, if it says they worked since their read
        // Ordered here, on the UI thread: the table's rows are rebuilt by it, never safely read off it
        var others = viewportFirst(running.stream().filter(i -> !guests.contains(i)).toList());
        var stopped = new java.util.HashMap<String, GuestRead>();
        var shown = overviewReading;
        for (var row : rows) {
            if (isRunning(row)) {
                keptShown.remove(row.name());
                continue;
            }
            // A kept reading changes only at a stop, which a start or another incarnation follows
            var loaded = keptShown.get(row.name());
            if (!all && loaded != null && loaded.key().equals(keptKey(row)) && (loaded.complete() || !aged)) continue;
            // What was shown stays until the kept reading is read, which is that one or newer, but
            // only when it was read of this incarnation: the readings are by name, and a reading
            // older than the instance is of one destroyed before it was made
            var before = shown == null ? null : shown.guests().get(row.name());
            stopped.put(row.name(), before != null && sameIncarnation(before, row) ? before : GuestRead.NOT_READ);
        }
        boolean quiet = guests.isEmpty() && stopped.isEmpty();
        // What the guests read now are later compared with: the log read before they started, and
        // the newer one only for an instance it says nothing of since they started
        var began = overviewLog != null ? overviewLog : EventLogReader.Log.EMPTY;
        var guestsStarted = java.time.Instant.now();
        // Only the latest read is kept: an earlier one that ends later would show older values
        long read;
        var pending = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
        synchronized (overviewLock) {
            read = overviewReads.incrementAndGet();
            // A merge waiting for a guest this read reads again is asked again by this one, if it is still needed
            var reread = guests.stream().map(InstanceInfo::name).collect(java.util.stream.Collectors.toSet());
            // Nor is one kept for an instance no longer listed, or listed as another incarnation:
            // its merge would spend a model call on sessions no row shows
            var incarnations = new java.util.HashMap<String, String>();
            rows.forEach(i -> incarnations.put(i.name(), OverviewCommand.incarnation(i)));
            // A merge the watch owes stays while the watch reads its guest again: a read that fails
            // would otherwise drop it, and the watch does not read that guest again
            pendingMerges.entrySet().removeIf(e -> stopped.containsKey(e.getKey())
                    || (reread.contains(e.getKey()) && !(why == OverviewRead.WATCH && e.getValue().notBefore() != null))
                    || !incarnations.containsKey(e.getKey())
                    || !java.util.Objects.equals(incarnations.get(e.getKey()), OverviewCommand.incarnation(e.getValue().instance())));
            guests.forEach(i -> pending.add(i.name()));
            overviewPending = pending;
            overviewReadingOf = guests.size();
            var base = overviewReading != null ? overviewReading : new OverviewCommand.Reading(
                    overviewLog != null ? overviewLog : EventLogReader.Log.EMPTY,
                    java.util.Map.of(), java.util.Map.of());
            overviewReading = stopped.isEmpty() ? base : base.withGuests(stopped);
        }
        // A watch that finds nothing changed draws nothing
        if (!quiet) needsRepaint.set(true);
        overviewExecutor.execute(UiThread.leaving(() -> {
            try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                // The config is for GitHub and the merges alone: neither the log nor a guest waits for it
                if (why != OverviewRead.WATCH) pool.submit(setup::get);
                pool.submit(() -> {
                    EventLogReader.Log log;
                    boolean failed = false;
                    try {
                        log = reader.get();
                    } catch (RuntimeException e) {
                        warnOnce("log", "Could not read the proxy's event log: " + e.getMessage());
                        // The watch keeps what is shown
                        if (why == OverviewRead.WATCH) return;
                        log = EventLogReader.Log.EMPTY;
                        failed = true;
                    }
                    if (!failed) worked("log");
                    var got = log;
                    boolean changed;
                    synchronized (overviewLock) {
                        if (overviewReads.get() != read) return;
                        changed = got != overviewLog;
                        overviewLog = got;
                        if (changed) overviewReading = overviewReading.withLog(got);
                    }
                    if (changed) needsRepaint.set(true);
                    if (failed) return;
                    // The guests read now are compared with what the log says of them now
                    guests.forEach(i -> effortAtRead.put(i.name(), baseline(i, got, began, guestsStarted)));
                    // The watch leaves a guest it read less than the gap ago, and reads it once
                    // the gap has passed, since the log still says it worked since its read
                    var worked = others.stream().filter(i -> workedSince(i, got)
                            && !(why == OverviewRead.WATCH && readWithinGap(i, now))).toList();
                    Thread later = null;
                    if (!worked.isEmpty()) {
                        synchronized (overviewLock) {
                            if (overviewReads.get() != read) return;
                            worked.forEach(i -> {
                                pending.add(i.name());
                                // A merge the watch owes stays, as in the read's own guests
                                var waiting = pendingMerges.get(i.name());
                                if (waiting != null && !(why == OverviewRead.WATCH && waiting.notBefore() != null)) {
                                    pendingMerges.remove(i.name(), waiting);
                                }
                            });
                            overviewReadingOf += worked.size();
                        }
                        worked.forEach(i -> effortAtRead.put(i.name(), OverviewCommand.effortOf(got, i)));
                        needsRepaint.set(true);
                        later = Thread.ofVirtual().name("isx-overview-worked").start(() -> readGuests(read, client, worked, kept, setup, now, !aged));
                    }
                    try {
                        var asking = pullsOf(rows, got);
                        var asked = pullsAskedAt;
                        boolean old = asked == null || (aged && !now.isBefore(asked.plus(OVERVIEW_FRESH)));
                        if (!all && !old && asking.equals(pullsAskedFor)) return;
                        // A watch does not ask again, every few seconds, for what GitHub could not answer
                        if (why == OverviewRead.WATCH && asking.equals(pullsTriedFor)) return;
                        pullsTriedFor = asking;
                        var config = setup.get().config();
                        if (config == null) return;
                        try {
                            var pulls = dev.incusspawn.command.PullRequestStates.read(rows, got, config, github,
                                    message -> { if (overviewReads.get() == read) warningLog.add(message); }, settled);
                            worked("github");
                            if (publishOverview(read, r -> r.withPulls(pulls))) {
                                pullsAskedAt = now;
                                pullsAskedFor = asking;
                            }
                        } catch (RuntimeException e) {
                            if (overviewReads.get() == read) warnOnce("github", "Could not ask GitHub whether pull requests were merged: " + BaseCommand.failure(e));
                        }
                    } finally {
                        if (later != null) joinQuietly(later);
                    }
                });
                if (!guests.isEmpty()) pool.submit(() -> readGuests(read, client, guests, kept, setup, now, !aged));
                // A stopped instance's last reading and merged summary are on disk: shown without waiting for any guest
                if (!stopped.isEmpty()) pool.submit(() -> {
                    var readings = new java.util.HashMap<String, GuestRead>();
                    KeptReads store;
                    try {
                        store = kept.get();
                        worked("kept");
                    } catch (RuntimeException e) {
                        // Tried again when the overview is shown again, not by every watch
                        warnOnce("kept", "Could not read the stopped instances' kept work: " + e.getMessage());
                        for (var row : rows) {
                            if (stopped.containsKey(row.name())) keptShown.put(row.name(), new KeptShown(keptKey(row), false));
                        }
                        return;
                    }
                    for (var row : rows) {
                        if (!stopped.containsKey(row.name())) continue;
                        var last = store.get(row.name(), OverviewCommand.incarnation(row));
                        readings.put(row.name(), last == null ? GuestRead.NOT_READ : last);
                    }
                    if (!publishOverview(read, r -> r.withGuests(readings))) return;
                    var merger = setup.get().merger();
                    // The rows whose merged summary is known: a merge that ends after the stop fills the cache, and is shown on the next entry
                    var complete = new java.util.HashSet<String>();
                    // With no merger (the config or the cache could not be read) none is complete: the next entry tries again
                    if (merger != null) {
                        // One publication for every stopped row, each replacing only its own merge
                        var merges = new java.util.HashMap<String, dev.incusspawn.command.SessionMerge.Merged>();
                        for (var row : rows) {
                            if (!readings.containsKey(row.name())) continue;
                            // One row that cannot be merged keeps what it showed, and the others are still published
                            try {
                                var step = merger.step(row, readings.get(row.name()));
                                merges.put(row.name(), step.known());
                                if (step.call() == null) complete.add(row.name());
                            } catch (RuntimeException e) {
                                warnOnce(MERGE_FAILED + row.name(), "Could not merge " + row.name() + "'s sessions: " + BaseCommand.failure(e));
                            }
                        }
                        if (!merges.isEmpty() && !publishOverview(read, r -> r.withMerges(merges))) return;
                    }
                    // Counted as shown only once its merged summary is: a read started meanwhile loads it again
                    for (var row : rows) {
                        if (readings.containsKey(row.name())) {
                            keptShown.put(row.name(), new KeptShown(keptKey(row), complete.contains(row.name())));
                        }
                    }
                });
            } finally {
                overviewEnded.accumulateAndGet(read, Math::max);
            }
        }));
    }

    /**
     * Reads these running guests, showing each as it answers, with its merged summary when the
     * cache holds it; a merge the model must make waits until the preview shows the instance.
     * A guest stays in {@link #overviewPending} until its merge is shown or queued, so a read that
     * starts meanwhile reads it again rather than taking it as done. A failure is a warning, and
     * its guests are no longer counted as being read.
     */
    private void readGuests(long read, IncusClient client, List<InstanceInfo> running,
                            java.util.function.Supplier<KeptReads> kept, LazySetup setup, java.time.Instant now,
                            boolean watched) {
        try {
            readEachGuest(read, client, running, kept, setup, now, watched);
            worked("guests");
        } catch (RuntimeException | Error e) {
            warnOnce("guests", "Could not read the instances' work: " + BaseCommand.failure(e));
            // Read again when the overview is shown again, but a failure that lasts is not retried
            // by every watch: every guest of this read is marked read, not well
            // A later read may have read them well since, so only the latest read marks them
            synchronized (overviewLock) {
                if (overviewReads.get() == read) {
                    for (var i : running) {
                        guestFresh.put(i.name(), new GuestFresh(OverviewCommand.incarnation(i), KeptReads.lastUsed(i), now, false));
                        overviewPending.remove(i.name());
                    }
                }
            }
            needsRepaint.set(true);
        }
    }

    private void readEachGuest(long read, IncusClient client, List<InstanceInfo> running,
                               java.util.function.Supplier<KeptReads> kept, LazySetup setup, java.time.Instant now,
                               boolean watched) {
        var byName = new java.util.HashMap<String, InstanceInfo>();
        running.forEach(i -> byName.put(i.name(), i));
        GuestRead.readEach(client, running, kept.get(), (name, guest) -> {
            var row = byName.get(name);
            synchronized (overviewLock) {
                if (overviewReads.get() != read) {
                    // A later read may have started without this guest: the watch reads it again
                    // rather than taking what the log said of it as read
                    effortAtRead.remove(name);
                    return;
                }
                overviewReading = overviewReading.withGuests(java.util.Map.of(name, guest));
                // A merge asked of an older reading and not yet answered is shown beside this one,
                // which the watch queues no merge of so soon
                if (watched && recentlyAsked(row, now)) mergeStandsIn.put(name, guest);
                // A guest that did not answer is read again when the overview is shown again, but the
                // watch waits for the log to say it worked, so a clone that never reads is not read every few seconds
                guestFresh.put(name, new GuestFresh(OverviewCommand.incarnation(row), KeptReads.lastUsed(row), now,
                        guest.work().state() != WorkState.State.UNKNOWN));
            }
            needsRepaint.set(true);
            Runnable done = () -> overviewPending.remove(name);
            // The guest answered: a merge owed of an older reading goes, to spare a model call on
            // sessions older than these, unless this read queues one again. Its answer could still
            // stand in beside this reading, so the summary then waits for the agent's next call,
            // the next entry to the tab or r. A read that failed, in the guest or before, keeps it
            Runnable doneDroppingOwed = guest.work().state() == WorkState.State.UNKNOWN ? done : () -> {
                var waiting = pendingMerges.get(name);
                if (waiting != null && waiting.notBefore() != null) pendingMerges.remove(name, waiting);
                done.run();
            };
            try {
                var merger = setup.get().merger();
                if (merger == null) {
                    finishGuest(read, doneDroppingOwed);
                    return;
                }
                var step = merger.step(row, guest);
                worked(MERGE_FAILED + name);
                if (step.call() == null) {
                    // A cache hit: nothing waits for a call any more
                    finishGuest(read, () -> {
                        var waiting = pendingMerges.get(name);
                        if (waiting != null && waiting.read() <= read) pendingMerges.remove(name, waiting);
                        mergeStandsIn.remove(name);
                        overviewReading = overviewReading.withMerge(name, step.known());
                        done.run();
                    });
                } else if (watched && recentlyAsked(row, now)) {
                    // A working agent's sessions change at every read, so the watch would ask the
                    // model again every few seconds: the merge is owed, and the watch's tick asks
                    // it once OVERVIEW_FRESH has passed since the last, the summary shown staying until then
                    // A listing that no longer shows this incarnation may have forgotten when it was asked
                    var asked = mergeAskedAt.get(mergeKey(row));
                    var notBefore = (asked != null ? asked : now).plus(OVERVIEW_FRESH);
                    finishGuest(read, () -> {
                        pendingMerges.put(name, new PendingMerge(read, merger, row, guest, step, notBefore));
                        done.run();
                    });
                } else {
                    // Only the latest read queues: an older one's entry would outlive the refresh
                    finishGuest(read, () -> {
                        pendingMerges.put(name, new PendingMerge(read, merger, row, guest, step, null));
                        mergeStandsIn.remove(name);
                        done.run();
                    });
                    mergePreviewed();
                }
            } catch (RuntimeException | Error e) {
                warnOnce(MERGE_FAILED + name, "Could not merge " + name + "'s sessions: " + BaseCommand.failure(e));
                finishGuest(read, doneDroppingOwed);
            }
        });
    }

    /**
     * Runs {@code change} under {@link #overviewLock} if read {@code read} is still the latest. A
     * later read that started first found the guest still pending, and so reads it again itself.
     */
    private void finishGuest(long read, Runnable change) {
        synchronized (overviewLock) {
            if (overviewReads.get() != read) return;
            change.run();
        }
        needsRepaint.set(true);
    }

    /** Whether the model was asked to merge this incarnation of the instance less than {@link #OVERVIEW_FRESH} before {@code now}. */
    private boolean recentlyAsked(InstanceInfo row, java.time.Instant now) {
        var asked = mergeAskedAt.get(mergeKey(row));
        return asked != null && now.isBefore(asked.plus(OVERVIEW_FRESH));
    }

    /** The key of {@link #mergeAskedAt}: an instance's name and incarnation. */
    private static String mergeKey(InstanceInfo row) {
        return row.name() + " " + OverviewCommand.incarnation(row);
    }

    /** Waits for {@code thread}; an interrupt ends the wait and is kept. */
    private static void joinQuietly(Thread thread) {
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Whether the running guest was read since its start, and, when {@code aged}, read well within {@link #OVERVIEW_FRESH} of {@code now}. */
    private boolean guestFresh(InstanceInfo row, java.time.Instant now, boolean aged) {
        var fresh = guestFresh.get(row.name());
        return fresh != null
                && java.util.Objects.equals(fresh.incarnation(), OverviewCommand.incarnation(row))
                && java.util.Objects.equals(fresh.lastUsed(), KeptReads.lastUsed(row))
                && (!aged || fresh.good() && now.isBefore(fresh.at().plus(OVERVIEW_FRESH)));
    }

    /**
     * What the log says of the instance as of its guest read, which started at {@code started}:
     * {@code got}'s count when its last line is older, else {@code began}'s, read before the guest
     * read started. A call that ends after the read started then counts as not read, and the watch
     * reads the guest again; a line's time is when the proxy wrote it.
     */
    private static EventLogReader.Effort baseline(InstanceInfo row, EventLogReader.Log got, EventLogReader.Log began,
                                                  java.time.Instant started) {
        var now = OverviewCommand.effortOf(got, row);
        return now.last() == null || now.last().isBefore(started) ? now : OverviewCommand.effortOf(began, row);
    }

    /** Whether the guest's last read started less than {@link #overviewGuestGap} before {@code now}. */
    private boolean readWithinGap(InstanceInfo row, java.time.Instant now) {
        var fresh = guestFresh.get(row.name());
        return fresh != null && now.isBefore(fresh.at().plus(overviewGuestGap));
    }

    /** Whether the event log says more of the instance than it did when its guest was read. */
    private boolean workedSince(InstanceInfo row, EventLogReader.Log log) {
        return !OverviewCommand.effortOf(log, row).equals(effortAtRead.get(row.name()));
    }

    /** What a stopped row's kept reading was loaded for. */
    private static String keptKey(InstanceInfo row) {
        return OverviewCommand.incarnation(row) + " " + KeptReads.lastUsed(row);
    }

    /** The pull requests the log names, by instance: GitHub is asked again when they differ from those it answered for. */
    private static java.util.Map<String, List<EventLogReader.PullRequest>> pullsOf(List<InstanceInfo> rows, EventLogReader.Log log) {
        var pulls = new java.util.HashMap<String, List<EventLogReader.PullRequest>>();
        for (var row : rows) {
            var opened = OverviewCommand.effortOf(log, row).pullRequests();
            if (!opened.isEmpty()) pulls.put(row.name(), opened);
        }
        return pulls;
    }

    /** The host's config for one read of the overview, and the merger made with it; both null when it could not be read. */
    private record OverviewSetup(SpawnConfig config, dev.incusspawn.command.SessionMerge.Merger merger) {}

    /** One read's {@link OverviewSetup}, made by whichever part needs it first, once. */
    private final class LazySetup {
        private final java.util.function.Supplier<SpawnConfig> configs;
        private final dev.incusspawn.command.SessionMerge.Model model;
        private final java.util.function.Supplier<dev.incusspawn.command.SessionMerge.Cache> caches;
        private OverviewSetup made;

        LazySetup(java.util.function.Supplier<SpawnConfig> configs, dev.incusspawn.command.SessionMerge.Model model,
                  java.util.function.Supplier<dev.incusspawn.command.SessionMerge.Cache> caches) {
            this.configs = configs;
            this.model = model;
            this.caches = caches;
        }

        synchronized OverviewSetup get() {
            if (made == null) made = make();
            return made;
        }

        private OverviewSetup make() {
            try {
                var host = configs.get();
                worked("config");
                if (host == null) return new OverviewSetup(null, null);
                // A cache that cannot be opened costs the merges alone: GitHub is still asked
                dev.incusspawn.command.SessionMerge.Merger merger = null;
                try {
                    merger = new dev.incusspawn.command.SessionMerge.Merger(host, model, caches.get(),
                            message -> warnOnce("merger " + message, message));
                    worked("cache");
                } catch (RuntimeException e) {
                    warnOnce("cache", "Could not merge the instances' sessions: " + BaseCommand.failure(e));
                }
                return new OverviewSetup(host, merger);
            } catch (RuntimeException e) {
                warnOnce("config", "Could not read the host's config: " + e.getMessage());
                return new OverviewSetup(null, null);
            }
        }
    }

    /** Changes the shown reading, unless a later read has started since read {@code read} did; says whether it did. */
    private boolean publishOverview(long read,
                                    java.util.function.UnaryOperator<OverviewCommand.Reading> change) {
        synchronized (overviewLock) {
            if (overviewReads.get() != read) return false;
            overviewReading = change.apply(overviewReading);
        }
        needsRepaint.set(true);
        return true;
    }

    /** Shows a merged summary, if the reading it was made of is still the one shown of the instance. */
    private void publishMerge(String name, GuestRead of, dev.incusspawn.command.SessionMerge.Merged merged) {
        synchronized (overviewLock) {
            if (overviewReading == null) return;
            var shown = overviewReading.guests().get(name);
            if (shown != of && (shown == null || mergeStandsIn.get(name) != shown)) return;
            overviewReading = overviewReading.withMerge(name, merged);
        }
        needsRepaint.set(true);
    }

    /**
     * {@code running} in the table's order from its first visible row, then the rows above it,
     * then those the table does not show, so the rows on screen take the first read slots.
     */
    private List<InstanceInfo> viewportFirst(List<InstanceInfo> running) {
        var wanted = new java.util.LinkedHashSet<>(running);
        var ordered = new java.util.LinkedHashSet<InstanceInfo>();
        int size = rowToEntry == null ? 0 : rowToEntry.size();
        int first = Math.max(0, Math.min(instanceFirstRow, size));
        for (int k = 0; k < size; k++) {
            var instance = rowToEntry.get((first + k) % size);
            if (instance != null && wanted.contains(instance)) ordered.add(instance);
        }
        ordered.addAll(wanted);
        return List.copyOf(ordered);
    }

    /**
     * Whether the instance's guest is still being read with nothing worth showing yet: no
     * earlier read, or one from before it started. Its WORK and DONE cells then say {@code …}.
     */
    boolean overviewAwaits(InstanceInfo instance) {
        if (!overviewPending.contains(instance.name())) return false;
        var reading = overviewReading;
        var guest = reading == null ? null : reading.guests().get(instance.name());
        return guest == null || guest.work().state() == dev.incusspawn.command.WorkState.State.NOT_READ;
    }

    /** Guards the read-modify-write of {@link #overviewReading} by the reads' threads. */
    private final Object overviewLock = new Object();

    /** How many reads of the event log were started, so a read that ends after a later one is dropped. */
    private final java.util.concurrent.atomic.AtomicLong overviewReads = new java.util.concurrent.atomic.AtomicLong();

    /** The instance on this row of the table, or null. */
    InstanceInfo instanceOnRow(int row) {
        return rowToEntry != null && row < rowToEntry.size() ? rowToEntry.get(row) : null;
    }

    /** The key on the templates table that starts a workshop on the selected template. */
    static final String WORKSHOP_KEY = "W";
    /** The key that starts a workshop for a new template, as {@code isx workshop} alone does. */
    static final String NEW_WORKSHOP_KEY = "N";

    /** Lends the terminal to a workshop on {@code template}, or for a new one when null. */
    private void startWorkshop(String template, TuiRunner tui) {
        pendingWorkshopTarget = template;
        pendingAction = PendingAction.WORKSHOP;
        pendingActionTarget = new ActionContext(template, null);
        tui.quit();
    }

    /**
     * Reads what the workshop sessions have waiting every {@link #WORKSHOP_POLL_MS}, off the UI
     * thread, for the header's badge and the open dialog (#3340). A session that cannot be read is
     * a warning, once.
     */
    void pollWorkshop() {
        long now = System.currentTimeMillis();
        if (now - workshopPolledAt < WORKSHOP_POLL_MS || workshopPoll.running()) return;
        workshopPolledAt = now;
        var store = workshopStore;
        // From the last listing, so the poll asks Incus nothing
        var instances = (allEntries != null ? allEntries : entries).stream()
                .filter(e -> e.workshopSession() != null).map(InstanceInfo::metadata).toList();
        workshopPoll.start(workshopWorker::execute, () -> {
            var summary = WorkshopDesk.waiting(store, instances);
            onUiThread.add(() -> {
                summary.unreadable().forEach(why -> Warnings.warn(drawing, lines(why)));
                if (!summary.equals(workshopSummary)) {
                    workshopSummary = summary;
                    needsRepaint.set(true);
                }
                if (mode == Mode.WORKSHOP) workshopModal.update(summary);
            });
        }, this::landed);
    }

    /** The {@code v} dialog, over what the last poll found; the next tick polls again at once. */
    private void openWorkshopReview() {
        workshopModal().open(workshopSummary);
        workshopPolledAt = Long.MIN_VALUE / 2;
        mode = Mode.WORKSHOP;
    }

    /**
     * Ends the workshop of session {@code id}: destroys {@code instance} while it still holds the
     * session, as F8 destroys one, then removes the session. {@code done} runs on the UI thread
     * with how it went.
     */
    private void endWorkshop(String instance, String id, String recordedId, java.util.function.Consumer<WorkshopModal.End> done) {
        var store = workshopStore;
        var sessionKept = new AtomicBoolean();
        var renamedTo = new AtomicReference<String>();
        var destroyed = new AtomicBoolean();
        var deleting = new AtomicBoolean();
        var deleted = new AtomicBoolean();
        java.util.function.Consumer<String> ended = why -> {
            onUiThread.add(() -> {
                destroysChecking.remove(instance);
                done.accept(new WorkshopModal.End(why, renamedTo.get(), destroyed.get(), sessionKept.get()));
                workshopPolledAt = Long.MIN_VALUE / 2;
            });
            landed();
        };
        Runnable removeSession = () -> {
            try {
                sessionKept.set(!WorkshopDesk.endSession(store, id));
            } catch (java.io.IOException | RuntimeException | Error e) {
                Warnings.warn(drawing, format("The session of %s could not be removed: %s."
                        + " 'isx workshop review --discard %s' removes it.", line(instance), lines(BaseCommand.failure(e)),
                        line(dev.incusspawn.workshop.StagingStore.shortId(id))));
            }
        };
        Runnable refuseWhileWaiting = () -> {
            boolean waiting;
            try {
                waiting = WorkshopDesk.hasWaiting(store, id);
            } catch (java.io.IOException | RuntimeException e) {
                throw new IllegalStateException("its session could not be read: " + BaseCommand.failure(e));
            }
            if (waiting) throw new IllegalStateException("the agent has proposed or asked for something since.");
        };
        // Busy while it checks, as for F8, so no key starts something in an instance about to be destroyed
        destroysChecking.add(instance);
        workshopWorker.execute(UiThread.leaving(() -> {
            try {
                refuseWhileWaiting.run();
            } catch (IllegalStateException refused) {
                ended.accept(refused.getMessage());
                return;
            } catch (RuntimeException | Error e) {
                ended.accept(BaseCommand.failure(e));
                return;
            }
            String now;
            try {
                now = WorkshopDesk.instanceNowOrThrow(incus, instance, id, recordedId);
            } catch (RuntimeException | Error e) {
                ended.accept("Incus could not say whether it still runs this workshop: " + BaseCommand.failure(e));
                return;
            }
            if (now == null) {
                removeSession.run();
                ended.accept(null);
                return;
            }
            if (!now.equals(instance)) {
                // The yes was to the old name, and the session is what still leads to the instance
                renamedTo.set(now);
                ended.accept("it is now named " + now + ".");
                return;
            }
            // Checked again under the instance's lock: another process may have given the name away meanwhile
            Runnable stillThisWorkshop = () -> {
                refuseWhileWaiting.run();
                if (!WorkshopDesk.holdsSessionOrThrow(incus, instance, id, recordedId)) {
                    throw new IllegalStateException("it no longer runs this workshop.");
                }
                deleting.set(true);
            };
            java.util.function.Consumer<String> afterDestroy = why -> {
                if (why == null) {
                    ended.accept(null);
                    return;
                }
                // Gone all the same, such as ended in another terminal meanwhile: the workshop is over
                workshopWorker.execute(UiThread.leaving(() -> {
                    // Once the delete succeeded, another instance with the id is a backup. After one that
                    // failed it may be this one, renamed just before
                    var still = deleted.get() ? null : WorkshopDesk.instanceNow(incus, instance, id, recordedId);
                    if (still != null) {
                        renamedTo.set(still);
                        ended.accept(why);
                    } else {
                        // A step after the delete, such as the SSH config's, may be what failed
                        destroyed.set(deleting.get());
                        removeSession.run();
                        ended.accept(null);
                    }
                }));
            };
            onUiThread.add(() -> {
                // The background task claims the instance itself from here
                destroysChecking.remove(instance);
                destroyInBackground(instance, stillThisWorkshop, () -> deleted.set(true), () -> {
                    destroyed.set(true);
                    removeSession.run();
                }, afterDestroy);
            });
            landed();
        }));
    }

    /** The workshop dialog, made on its first use. */
    private WorkshopModal workshopModal() {
        if (workshopModal == null) {
            workshopModal = new WorkshopModal(modal, theme, new WorkshopDesk(workshopStore),
                    new WorkshopModal.Host() {
                        @Override public void work(Runnable task) {
                            workshopWorker.execute(UiThread.leaving(task));
                        }
                        @Override public void onUi(Runnable task) {
                            onUiThread.add(task);
                            landed();
                        }
                        @Override public void definitionsChanged() {
                            refreshDataAfterChange(instanceTableState);
                            workshopPolledAt = Long.MIN_VALUE / 2;
                        }
                        @Override public String instanceNow(String instance, String id, String recordedId) {
                            return WorkshopDesk.instanceNow(incus, instance, id, recordedId);
                        }
                        @Override public void endWorkshop(String instance, String id, String recordedId, java.util.function.Consumer<WorkshopModal.End> done) {
                            Tui.this.endWorkshop(instance, id, recordedId, done);
                        }
                        @Override public void endFailed(String instance, String why) {
                            // In place of what the background destroy posted, or one failure would take two keys
                            setFailureMessage(notDestroyed(instance) + why, destroyFailures(instance));
                        }
                        @Override public void build(List<String> templates, WorkshopModal.AfterSave after) {
                            if (mode != Mode.WORKSHOP) {
                                buildNotStarted(templates);
                                return;
                            }
                            pendingBuildArgs = templates.toArray(String[]::new);
                            pendingAction = PendingAction.BUILD_TEMPLATE;
                            mode = Mode.BROWSE;
                            workshopBuildRequested = true;
                            workshopAfterBuild = after;
                        }
                        @Override public void buildNotStarted(List<String> templates) {
                            // The person asked for it, and is told what to run instead
                            statusLine.show(ActionResult.error("Saved, not built: the workshop dialog closed first. Run 'isx build "
                                    + String.join(" ", templates) + "'"));
                            needsRepaint.set(true);
                        }
                    });
        }
        return workshopModal;
    }

    /**
     * The full reload `r`, Ctrl+L and a clean that freed something ask for (#3273). Its reads run
     * off the UI thread, so the screen stays live while it reloads the definitions, the listing,
     * the pool and the accounting status; the tick puts the result on screen. A press while one
     * runs is served by it.
     */
    private void refreshData(TableState tableState) {
        if (fullReload.running()) return;
        startFullReload(tableState);
    }

    /**
     * A full reload after a change made here, such as a clean: one already running read from
     * before it, so another follows it.
     */
    private void refreshDataAfterChange(TableState tableState) {
        if (fullReload.running()) {
            fullReloadAgain = true;
            return;
        }
        startFullReload(tableState);
    }

    /** Set when a change asked for a full reload while one from before it ran: the tick starts it. */
    private boolean fullReloadAgain;

    private void startFullReload(TableState tableState) {
        fullReloadAgain = false;
        var request = loader.beginReload();
        fullReload.start(fullReloadRunner, () -> {
            FullReload done = null;
            try {
                done = new FullReload(request.generation(), loader.readReload(request), null);
            } catch (RuntimeException e) {
                done = new FullReload(request.generation(), null, e);
            } finally {
                // An Error leaves nothing to apply
                if (done != null) pendingFullReload.set(done);
                else listingMissedRefresh = true;
            }
        }, () -> needsRepaint.set(true));
        // A runner that ran it already, as the tests' does, is applied now
        applyFullReload(tableState);
    }

    /** A full reload's read, or why it failed before Incus was asked, with the generation it began at. */
    private record FullReload(long generation, ListingLoader.ReloadRead read, RuntimeException failure) {}

    /** Put a finished full reload on screen; false when none is waiting. */
    private boolean applyFullReload(TableState tableState) {
        var done = pendingFullReload.getAndSet(null);
        if (done == null) return false;
        RuntimeException failure = done.failure();
        // A reload begun after this one (re-entry after a shell) holds data at least as new, and its
        // failure is no longer true. An edit's light refresh bumps only dataGeneration, and must not
        // drop the `r` that was pressed
        if (done.generation() != fullReloadGeneration) return false;
        if (failure == null) {
            try {
                preservingSelection(tableState, () -> loader.applyReload(done.read()));
            } catch (RuntimeException e) {
                failure = e;
            }
        }
        if (failure != null) {
            listingMissedRefresh = true;
            var message = failure instanceof IncusException ? failure.getMessage() : BaseCommand.failure(failure);
            // Pressed on the table, it says so as it did; a dialog opened meanwhile is not taken away
            if (mode == Mode.BROWSE) {
                errorMessage = message;
                mode = Mode.ERROR;
            } else {
                refreshFailed(message);
            }
            return true;
        }
        refreshSucceeded();
        closeDialogIfTargetVanished();
        refreshDetailAccountsIfStale();
        if (view == View.STORAGE) readStorage();
        return true;
    }

    /** The failed refresh the status line shows or holds back; null when none, or once one succeeded. UI thread only. */
    private ActionResult refreshFailure;

    private void refreshFailed(String why) {
        withdrawRefreshFailure();
        refreshFailure = ActionResult.error("Failed to refresh from Incus: " + why);
        statusLine.show(refreshFailure);
    }

    /** Incus answered, a reload or a live refresh alike: an earlier failure is over, and the next one is said again. */
    private void refreshSucceeded() {
        liveRefreshErrorShown = false;
        withdrawRefreshFailure();
    }

    /** An earlier refresh's failure is no longer true: no key shows it, and quitting does not print it. */
    private void withdrawRefreshFailure() {
        if (refreshFailure == null) return;
        statusLine.withdraw(refreshFailure.message()::equals);
        refreshFailure = null;
    }

    /** The proxy and appliance checks, off the UI thread; tests override it to count calls. */
    void refreshHealth() {
        loader.refreshHealth();
    }

    private void refreshDetailAccountsIfStale() {
        // Kept while another dialog covers the details, so a refresh after it still re-reads them
        if (mode == Mode.INSTANCE_DETAIL && detailAccountsStale.getAndSet(false)) {
            var selected = selectedEntry(instanceTableState);
            if (selected != null) readDetailFiles(selected);
        }
    }

    /**
     * Run a data reload while keeping both panels' selections on the same names. When the selected
     * instance disappeared, as a deleted one does, the cursor goes to its nearest neighbour still
     * listed: the next one, or the previous one when it was the last (#2622). A rename made here
     * is the exception: the cursor on the old name follows it to the new one.
     */
    private void preservingSelection(TableState tableState, Runnable reload) {
        var selectedInstance = selectedEntry(tableState);
        var selectedInstanceName = selectedInstance != null ? selectedInstance.name() : null;
        // A reload builds a new row list, so this one still holds the rows as they were
        var rowsBefore = rowToEntry;
        var rowBefore = tableState.selected();
        var selectedTpl = selectedTemplate();
        var selectedTplName = selectedTpl != null ? selectedTpl.name() : null;

        reload.run();

        // Restore template selection
        if (selectedTplName != null) {
            for (int i = 0; i < templateEntries.size(); i++) {
                if (templateEntries.get(i).name().equals(selectedTplName)) {
                    templateTableState.select(i);
                    break;
                }
            }
        }

        // Restore instance selection, else the nearest neighbour still listed: below it, then above
        // A rename made here: the first listing that holds the new name takes the selection to it.
        // Forgotten once the cursor is off the old name, so a name the listing never shows, deleted
        // or hidden by a search, cannot move the cursor later
        var renamed = renamedSinceListing;
        if (renamed != null && (selectedInstanceName == null || !selectedInstanceName.equals(renamed.from()))) {
            renamedSinceListing = null;
            renamed = null;
        }
        if (selectedInstanceName == null) {
            selectFirstDataRow(tableState);
            return;
        }
        if (renamed != null && selectInstanceNamed(tableState, renamed.to())) {
            renamedSinceListing = null;
            return;
        }
        if (selectInstanceNamed(tableState, selectedInstanceName)) return;
        var namesBefore = new ArrayList<String>(rowsBefore.size());
        for (var entry : rowsBefore) namesBefore.add(entry == null ? null : entry.name());
        if (!selectNeighbour(tableState, namesBefore, rowBefore)) selectFirstDataRow(tableState);
    }

    /**
     * Selects the instance nearest to {@code row} of {@code rowsBefore}, an earlier listing's names,
     * that is still listed: the rows below it first, then those above. False when none is.
     */
    private boolean selectNeighbour(TableState tableState, List<String> rowsBefore, int row) {
        for (int i = row + 1; i < rowsBefore.size(); i++) {
            if (rowsBefore.get(i) != null && selectInstanceNamed(tableState, rowsBefore.get(i))) return true;
        }
        for (int i = Math.min(row, rowsBefore.size()) - 1; i >= 0; i--) {
            if (rowsBefore.get(i) != null && selectInstanceNamed(tableState, rowsBefore.get(i))) return true;
        }
        return false;
    }

    private boolean selectInstanceNamed(TableState tableState, String name) {
        for (int i = 0; i < rowToEntry.size(); i++) {
            if (rowToEntry.get(i) != null && rowToEntry.get(i).name().equals(name)) {
                tableState.select(i);
                return true;
            }
        }
        return false;
    }

    // --- Live refresh ---

    /**
     * Tick-time upkeep for a long-lived session: re-render ages when the minute moves on, turn
     * due follow-ups and (while the event feed is down) the fallback poll into refresh requests,
     * start a light refresh when one is requested, and swap in any finished one.
     * Returns true when the screen needs redrawing.
     */
    private boolean tickLiveRefresh(TableState tableState) {
        boolean repaint = false;
        var ageKey = Metadata.ageRefreshKey(rowsClock.get());
        if (rowsAgeKey != null && !ageKey.equals(rowsAgeKey)) {
            rebuildRowData();
            repaint = true;
        }

        long now = System.currentTimeMillis();
        if (!followUpRefreshes.isEmpty()) {
            var due = followUpRefreshes.headSet(now, true);
            if (!due.isEmpty()) {
                due.clear();
                liveRefreshRequested.set(true);
            }
        }
        if (liveRefreshEnabled && eventWatcher != null && !eventWatcher.isConnected()
                && now - lastDataLoadMs >= FALLBACK_POLL_MS) {
            liveRefreshRequested.set(true);
        }
        // Debounced so a burst of events or background-task completions collapses into one listing.
        // Background-task completions (`needsRefresh`) run off-thread even when `tui-live-refresh`
        // is disabled, so `render()` never blocks the UI thread on Incus I/O.
        boolean wanted = (liveRefreshEnabled && liveRefreshRequested.get()) || needsRefresh.get();
        // A full reload in flight reads the listing too, and is newer: requests wait for it
        if (wanted && !liveRefresh.running() && !fullReload.running() && now - lastLiveRefreshMs >= REFRESH_DEBOUNCE_MS) {
            liveRefreshRequested.set(false);
            // A task's own refresh also re-checks the proxy and the appliance, as its full
            // reload did: nothing else does between presses of `r`.
            if (needsRefresh.getAndSet(false)) refreshHealth();
            lastLiveRefreshMs = now;
            startLiveRefresh();
        }

        if (applyFullReload(tableState)) repaint = true;
        if (fullReloadAgain && !fullReload.running()) startFullReload(tableState);
        var snapshot = pendingLiveSnapshot.getAndSet(null);
        if (snapshot != null) {
            applyLiveSnapshot(snapshot, tableState);
            repaint = true;
        }
        return repaint;
    }

    /** Fetch the instance listing and pool usage off the UI thread; the tick applies the result. */
    private void startLiveRefresh() {
        long generation = dataGeneration;
        var pool = loader.usagePoolName;
        liveRefresh.start(liveRefreshRunner, () -> {
            LiveSnapshot snapshot = null;
            try {
                var instances = loader.clearStalePendingOps(loader.collectEntries());
                IncusClient.PoolUsage usage = null;
                if (pool != null) {
                    try { usage = incus.getPoolUsageBytes(pool); } catch (Exception ignored) {}
                }
                snapshot = new LiveSnapshot(generation, instances, usage, null);
            } catch (RuntimeException e) {
                snapshot = new LiveSnapshot(generation, null, null, e);
            } finally {
                // An Error leaves nothing to apply
                if (snapshot != null) pendingLiveSnapshot.set(snapshot);
                else listingMissedRefresh = true;
            }
        }, () -> needsRepaint.set(true));
    }

    private void applyLiveSnapshot(LiveSnapshot snapshot, TableState tableState) {
        // A full reload ran while this was in flight: its data is at least as new, keep it.
        if (snapshot.generation() != dataGeneration) return;
        if (snapshot.error() != null) {
            listingMissedRefresh = true;
            // Automatic refreshes stay quiet: no error dialog every minute while Incus is down,
            // just one status line until a refresh succeeds again.
            lastDataLoadMs = System.currentTimeMillis();
            if (!liveRefreshErrorShown) {
                refreshFailed(snapshot.error().getMessage());
                liveRefreshErrorShown = true;
            }
            return;
        }
        refreshSucceeded();
        preservingSelection(tableState, () -> loader.applyLiveInstances(snapshot.instances(), snapshot.poolUsage()));
        closeDialogIfTargetVanished();
        refreshDetailAccountsIfStale();
        if (view == View.STORAGE) readStorage();
    }

    /**
     * The instance an open dialog acts on, or null for dialogs that aren't about one. The
     * detail and actions dialogs follow the table selection, which a refresh moves off a
     * deleted row -- so without this they would silently switch to showing another instance.
     */
    private String dialogTarget() {
        return switch (mode) {
            case CONFIRM_DELETE -> deleteConfirm.name() != null && !deleteConfirm.name().startsWith("--")
                    ? deleteConfirm.name() : null;
            case CONFIRM_STOP_FOR_RENAME, EDIT -> renameSourceName;
            case BRANCH -> branchSourceName;
            case INSTANCE_DETAIL -> detailInstanceName;
            case ACCOUNTS -> accountsModal != null ? accountsModal.instance() : null;
            case ACTIONS -> actionsMenu.context() != null ? actionsMenu.context().instanceName() : null;
            case TASK_PICKER -> taskPicker.target() != null ? taskPicker.target().instanceName() : null;
            default -> null;
        };
    }

    /** Close a dialog whose instance no longer exists, saying why rather than acting on nothing. */
    private void closeDialogIfTargetVanished() {
        var target = dialogTarget();
        if (target == null || liveInstanceNames.contains(target)) return;
        mode = Mode.BROWSE;
        // Renamed here: the edit says so when it ends
        if (!renaming.contains(target)) sayGone(target);
    }

    /**
     * Whether the listing on screen reflects every event received: subscribed, and no refresh
     * requested, running, waiting to be applied or failed since. Then it can answer
     * "does X exist" itself.
     */
    boolean listIsCurrent() {
        return eventWatcher != null && eventWatcher.isConnected()
                && !listingMissedRefresh
                && !liveRefreshRequested.get() && !needsRefresh.get()
                && !liveRefresh.running()
                && !fullReload.running() && pendingFullReload.get() == null
                && pendingLiveSnapshot.get() == null;
    }

    /**
     * Last-moment check before acting on an instance: {@code act} runs on the UI thread once it is
     * known to exist. While {@link #listIsCurrent()} the listing answers at once, with no Incus call
     * (the only gap left is an event still in transit, which the action's own error handling -- and
     * shellInto's re-check -- cover). Otherwise one existence check, off the UI thread, so a wedged
     * daemon never freezes a key (#3363); the action follows when it lands, while the screen is
     * still where the key was pressed. On a vanished instance, say so and refresh instead of letting
     * the action fail with a raw Incus error. A failed check lets the action proceed, so an Incus
     * hiccup never blocks it.
     */
    private void whenPresent(String name, Runnable act) {
        if (listIsCurrent()) {
            // A key answered at once still drops an earlier key's answer, and its failed read, as one that reads does
            dialogOpenings++;
            withdrawReadFailure();
            actIfPresent(name, liveInstanceNames.contains(name), act);
            return;
        }
        actWhenRead(() -> {
            try {
                return incus.exists(name);
            } catch (RuntimeException e) {
                return true;
            }
        }, exists -> actIfPresent(name, exists, act), "Failed to act: ");
    }

    /**
     * {@link #whenPresent} for an action the person already confirmed, such as a destroy: it follows
     * its check whatever the screen does meanwhile, since a key pressed after the confirmation does
     * not take it back.
     */
    private void whenPresentConfirmed(String name, Runnable act) {
        if (listIsCurrent()) {
            actIfPresent(name, liveInstanceNames.contains(name), act);
            return;
        }
        // Busy while it reads, so no key starts something on an instance about to be destroyed
        destroysChecking.add(name);
        readForDialog(() -> {
            boolean exists;
            try {
                exists = incus.exists(name);
            } catch (RuntimeException | Error e) {
                exists = true;
            }
            boolean found = exists;
            onUiThread.add(() -> {
                destroysChecking.remove(name);
                actIfPresent(name, found, act);
            });
            landed();
        });
        runUiTasks();
    }

    /** The instances whose confirmed destroy is waiting on its existence check: busy meanwhile. */
    final java.util.Set<String> destroysChecking = new java.util.HashSet<>();

    private void actIfPresent(String name, boolean exists, Runnable act) {
        if (exists) act.run();
        else sayVanished(name);
    }

    /**
     * {@link #whenPresent} for several instances, the first one gone said. When the listing cannot
     * answer, several are checked with one listing request rather than one check each.
     */
    private void whenAllPresent(List<String> names, Runnable act) {
        if (names.size() < 2) {
            if (names.isEmpty()) act.run();
            else whenPresent(names.getFirst(), act);
            return;
        }
        if (listIsCurrent()) {
            dialogOpenings++;
            withdrawReadFailure();
            actIfAllPresent(names, liveInstanceNames, act);
            return;
        }
        actWhenRead(() -> {
            try {
                return incus.instanceNames();
            } catch (RuntimeException e) {
                return java.util.Set.copyOf(names);
            }
        }, existing -> actIfAllPresent(names, existing, act), "Failed to act: ");
    }

    private void actIfAllPresent(List<String> names, java.util.Set<String> existing, Runnable act) {
        var gone = names.stream().filter(name -> !existing.contains(name)).findFirst();
        if (gone.isPresent()) sayVanished(gone.get());
        else act.run();
    }

    /** Says the instance no longer exists and refreshes the listing. */
    private void sayVanished(String name) {
        // A confirmed destroy's late check must not close the dialog that keeps a build from starting beside a clean
        if (mode != Mode.CLEANING) mode = Mode.BROWSE;
        sayGone(name);
        needsRefresh.set(true);
    }

    /** Why a dialog closed by itself, or a key did nothing: said until the next key, whatever ends meanwhile. */
    void sayGone(String name) {
        statusLine.hold(name + " no longer exists");
    }

    // --- Data ---

    /** config.yaml as the last full reload read it, off the UI thread. */
    private SpawnConfig definitionsConfig() {
        if (definitionsConfig != null) return definitionsConfig;
        return UiThread.allowBlocking("a session enters with a reload, which reads it, so only a test gets here",
                SpawnConfig::load);
    }

    void buildTemplateRowData() {
        templateRows = new ArrayList<>();
        anyTemplateOutdated = false;
        anyDefinitionChanged = false;
        anyParentRebuilt = false;
        anyMissingDefinition = false;
        var defChanged = new java.util.HashSet<String>();
        var parentRebuilt = new java.util.HashSet<String>();
        var outOfSync = new java.util.LinkedHashSet<String>();

        // Every template's row is made, the search's or not: the columns are as wide as the widest
        // cell of them all, so they hold still while a search narrows the list (review of #2511)
        var every = new ArrayList<TemplateInfo>(allTemplateEntries != null ? allTemplateEntries : templateEntries);
        var known = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<TemplateInfo, Boolean>());
        known.addAll(every);
        for (var t : templateEntries) if (known.add(t)) every.add(t);
        var rows = new java.util.IdentityHashMap<TemplateInfo, Row>();
        var natural = new int[TEMPLATE_COLUMNS];

        var built = every.stream().filter(TemplateInfo::isBuilt)
                .map(t -> new TemplateStaleness.Built(t.name(), t.buildStatus(), t.buildVersion(), t.definitionSha(),
                        MachineType.fromIncus(t.runtime())))
                .toList();
        var staleness = TemplateStaleness.assess(built, imageDefs, storedSourceTemplates,
                () -> TemplateStaleness.toolFingerprints(imageDefs.values(), toolDefLoader, definitionsConfig()),
                currentVersion());

        for (var t : every) {
            var statusDisplay = "not built".equals(t.buildStatus()) ? "not built" : Metadata.ageDescription(t.buildStatus());
            var statusStyle = Style.EMPTY.fg("not built".equals(t.buildStatus()) ? theme.textFaint() : theme.textDim());
            var rowStyle = Style.EMPTY;
            var stale = staleness.get(t.name());
            if (stale != null) {
                var symbols = new StringBuilder();
                if (stale.versionOutdated()) {
                    symbols.append('!');
                    anyTemplateOutdated = true;
                }
                if (stale.definitionChanged()) {
                    symbols.append('△');
                    anyDefinitionChanged = true;
                    defChanged.add(t.name());
                }
                if (stale.parentRebuilt()) {
                    symbols.append('↑');
                    anyParentRebuilt = true;
                    parentRebuilt.add(t.name());
                }
                // Nothing rebuilds a template with no definition, so --out-of-sync does not count it
                if (stale.outOfSync() && !missingDefinitions.containsKey(t.name())) outOfSync.add(t.name());
                if (missingDefinitions.containsKey(t.name())) {
                    symbols.append('◌');
                    anyMissingDefinition = true;
                }
                if (!symbols.isEmpty()) {
                    statusDisplay += " " + symbols;
                    statusStyle = Style.EMPTY.fg(theme.statusWarning());
                }
            }
            var desc = t.description() == null ? "" : t.description();

            // Apply pending operation visual indicators
            if (Metadata.OP_DELETING.equals(t.pendingOp())) {
                rowStyle = rowStyle.addModifier(dev.tamboui.style.Modifier.DIM)
                        .addModifier(dev.tamboui.style.Modifier.ITALIC);
            } else if (Metadata.OP_STOPPING.equals(t.pendingOp()) || Metadata.OP_RESTARTING.equals(t.pendingOp())) {
                rowStyle = rowStyle.addModifier(dev.tamboui.style.Modifier.DIM);
            }

            boolean isBuilt = !"not built".equals(t.buildStatus());
            var quiet = Style.EMPTY.fg(theme.textDim());
            var row = Row.from(cell(t.name(), isBuilt ? rowStyle : rowStyle.fg(theme.textDim())),
                    cell(statusDisplay, statusStyle), cell(diskCell(t.diskUsage()), quiet), cell(desc, quiet)).style(rowStyle);
            rows.put(t, row);
            for (int c = 0; c < natural.length; c++) natural[c] = Math.max(natural[c], row.cells().get(c).width());
        }
        for (var t : templateEntries) templateRows.add(rows.get(t));
        templateNatural = natural;
        templatesDefChanged = defChanged;
        templatesParentRebuilt = parentRebuilt;
        templatesOutOfSync = outOfSync;
    }

    /** Whether any instance is owned, by an isx mcp session, a workshop or another tool (#1720): then the table may show OWNER. */
    volatile boolean anyOwner;

    /** Whether any instance has a purpose, a person's (#2239) or its agent's (#3895): then the table may show PURPOSE. */
    volatile boolean anyPurpose;

    private void buildRowData() {
        tableRows = new ArrayList<>();
        rowToEntry = new ArrayList<>();
        // From every instance, not the search's: the column must not come and go, and every other
        // column reflow, as a search narrows the list (review of #1820)
        anyPurpose = (allEntries != null ? allEntries : entries).stream()
                .anyMatch(e -> e.purpose() != null || e.mcp() != null && e.mcp().purpose() != null);
        anyOwner = (allEntries != null ? allEntries : entries).stream()
                .anyMatch(e -> e.mcp() != null || e.owner() != null || e.workshopSession() != null);

        // Sort: running first, then stopped, alphabetically within each group
        var sorted = new ArrayList<>(entries);
        sorted.sort((a, b) -> {
            var aRunning = isRunning(a);
            var bRunning = isRunning(b);
            if (aRunning != bRunning) return aRunning ? -1 : 1;
            return a.name().compareToIgnoreCase(b.name());
        });

        // The widths come from every instance, not the search's, for the same reason: a column
        // must not change its width as a search narrows the list
        var rows = new java.util.IdentityHashMap<InstanceInfo, Row>();
        for (var entry : allEntries != null ? allEntries : entries) rows.put(entry, instanceRow(entry));
        for (var entry : entries) rows.computeIfAbsent(entry, this::instanceRow);
        var natural = new int[INSTANCE_COLUMNS];
        int widest = 0;
        for (var measured : rows.entrySet()) {
            var row = measured.getValue();
            for (int c = 1; c < natural.length; c++) natural[c] = Math.max(natural[c], row.cells().get(c).width());
            natural[0] = Math.max(natural[0], nameCellWidth(measured.getKey()));
            widest = Math.max(widest, nameWidth(measured.getKey()));
        }
        widestName = widest;
        instanceNatural = natural;
        measuredRows = rows;

        for (var entry : sorted) {
            var before = statusSeen.put(entry.name(), entry.status() + "/" + entry.pendingOp());
            if (statusBaseline && !(entry.status() + "/" + entry.pendingOp()).equals(before)) {
                motion.flash(MainScreen.instanceKey(entry.name()));
            }

            tableRows.add(rows.get(entry));
            rowToEntry.add(entry);
        }
        // An instance that is gone is forgotten: one that takes its name starts with a first read
        var listed = (allEntries != null ? allEntries : entries).stream().map(InstanceInfo::name)
                .collect(java.util.stream.Collectors.toSet());
        workSaid.keySet().removeIf(key -> !listed.contains(key.substring(0, key.lastIndexOf('/'))));
        statusSeen.keySet().retainAll(listed);
        statusBaseline = true;
    }

    /** The widest cell of each template column over every template, the search's or not (see {@link ColumnFit}). */
    static final int TEMPLATE_COLUMNS = 4;
    volatile int[] templateNatural = new int[TEMPLATE_COLUMNS];

    /** Every instance's row, the search's or not: what the Work tab measures its columns over. */
    volatile java.util.Map<InstanceInfo, Row> measuredRows = Map.of();

    /** The cells of an instance's row, and the widest of each over every instance (see {@link ColumnFit}). */
    static final int INSTANCE_COLUMNS = 8;
    volatile int[] instanceNatural = new int[INSTANCE_COLUMNS];

    /** An instance's row: OWNER and PURPOSE last, since MainScreen keeps the cells of the columns it has room for. */
    private Row instanceRow(InstanceInfo entry) {
        var age = entry.created().isEmpty() ? "-" : Metadata.ageDescription(entry.created());
        var parent = entry.parent().isEmpty() ? "-" : OutputFormat.oneLine(entry.parent());
        boolean running = isRunning(entry);
        // A row's own style holds only what an operation under way adds; each cell has its colour
        var rowStyle = Style.EMPTY;
        if (Metadata.OP_DELETING.equals(entry.pendingOp())) {
            rowStyle = rowStyle.addModifier(dev.tamboui.style.Modifier.DIM)
                    .addModifier(dev.tamboui.style.Modifier.ITALIC);
        } else if (Metadata.OP_STOPPING.equals(entry.pendingOp()) || Metadata.OP_RESTARTING.equals(entry.pendingOp())) {
            rowStyle = rowStyle.addModifier(dev.tamboui.style.Modifier.DIM);
        }
        var name = Line.from(stateGlyph(entry), Span.styled(entry.name(), running ? Style.EMPTY : Style.EMPTY.fg(theme.textDim())));
        var word = unusualState(entry);
        if (word != null) name = Line.from(name.spans().getFirst(), name.spans().get(1), Span.styled(" " + word, Style.EMPTY.fg(theme.textDim())));
        var quiet = Style.EMPTY.fg(theme.textDim());

        // OWNER and PURPOSE last: MainScreen keeps the cells of the columns it has room for
        return Row.from(dev.tamboui.widgets.table.Cell.from(name), cell(entry.ipv4(), quiet),
                cell(parent, quiet), cell(entry.runtime(), quiet), cell(age, quiet),
                cell(diskCell(entry.diskUsage()), quiet),
                cell(dev.incusspawn.command.ListCommand.ownerCell(entry), quiet),
                cell(dev.incusspawn.command.ListCommand.purposeCell(entry), quiet)).style(rowStyle);
    }

    /**
     * The state glyph before an instance's name, and the space after it, in the state's colour
     * (design/visual-language.md "Glyphs"): its shape says the state where there is no colour.
     */
    Span stateGlyph(InstanceInfo entry) {
        boolean busy = !entry.pendingOp().isEmpty();
        boolean running = isRunning(entry);
        boolean stopped = "STOPPED".equalsIgnoreCase(entry.status());
        var color = busy ? theme.statusWarning() : running ? theme.statusRunning()
                : stopped ? theme.statusStopped() : theme.statusWarning();
        var glyph = busy ? Motion.SPINNER_STILL : running ? Glyphs.RUNNING : stopped ? Glyphs.STOPPED : Glyphs.BETWEEN;
        return Span.styled(glyph + " ", Style.EMPTY.fg(color));
    }

    /**
     * The word after an instance's name, only for a state the glyph alone does not say: the
     * operation under way ({@code stopping}), or a status neither running nor stopped
     * ({@code frozen}, {@code error}). Null for a running or a stopped instance.
     */
    static String unusualState(InstanceInfo entry) {
        if (!entry.pendingOp().isEmpty()) return entry.pendingOp();
        if (isRunning(entry) || "STOPPED".equalsIgnoreCase(entry.status())) return null;
        return OutputFormat.oneLine(entry.status()).toLowerCase(java.util.Locale.ROOT);
    }

    /** The cells an instance's name takes with its glyph, the word after it left out, so an operation starting moves no column. */
    static int nameWidth(InstanceInfo entry) {
        return 2 + dev.tamboui.text.CharWidth.of(entry.name());
    }

    /**
     * The cells the Instances table's NAME needs for this instance: its name and glyph, and the
     * word of a lasting state ({@code error}, {@code frozen}), which stays until someone acts. The
     * word of an operation under way is left out, so a stop moves no column; NAME reserves
     * room for the longest of those ({@link #OPERATION_WORD}) instead.
     */
    static int nameCellWidth(InstanceInfo entry) {
        var word = unusualState(entry);
        boolean lasting = word != null && entry.pendingOp().isEmpty();
        return nameWidth(entry) + (lasting ? 1 + dev.tamboui.text.CharWidth.of(word) : 0);
    }

    /** The cells of the longest operation word after a name, with the space before it. */
    static final int OPERATION_WORD = 1 + java.util.stream.Stream.of(Metadata.OP_STARTING, Metadata.OP_STOPPING,
            Metadata.OP_RESTARTING, Metadata.OP_DELETING).mapToInt(String::length).max().orElse(0);

    /** The widest name of the instances, glyph included, words left out: what NAME reserves an operation word beside. */
    volatile int widestName;

    /** Each instance's status and operation as the rows last showed them: a change flashes its row. */
    private final Map<String, String> statusSeen = new java.util.HashMap<>();
    /** False until the rows were built once: the first listing flashes nothing. */
    private boolean statusBaseline;

    private static dev.tamboui.widgets.table.Cell cell(String text, Style style) {
        return dev.tamboui.widgets.table.Cell.from(dev.tamboui.text.Span.styled(text == null ? "" : text, style));
    }

    private final InFlight proxyRestart = new InFlight();
    volatile ProxyHealthCheck.ProxyStatus proxyRestartStatus;
    /** What the status line said of the last restart's failure; null when it has not failed. */
    volatile String proxyRestartFailure;
    private final InFlight deferredBuildCheck = new InFlight();
    /** Whether the bridge's DNS overrides were checked this session; package-private for a test that starts after it. */
    volatile boolean dnsVerified;
    private static final String UPDATING_DNS = "Updating the bridge DNS overrides";
    private static final String DNS_FAILED = "Failed to update the bridge DNS overrides: ";
    private static final String RESTARTING_PROXY = "Restarting the proxy";
    private static final String PROXY_ON_OLD_ADDRESS = "Proxy on an old bridge address: restarting its service";
    private static final String PROXY_NOT_RUNNING = "Proxy not running: restarting its service";
    private static final String PROXY_ANSWERS = "Proxy answers, waiting to set up DNS";
    private static final String PROXY_WAITING = "Proxy running, waiting to set up DNS";
    private static final String PROXY_NOT_READY = "Proxy is not ready: ";
    private static final String PROXY_NOT_RESTARTED = "Proxy not restarted: ";
    private static final String PROXY_RESTART_FAILED = "Failed to restart the proxy: ";
    /** How every line begins that says a restart is under way or failed: each step of one ends them all. */
    private static final String[] PROXY_RESTART_LINES = {RESTARTING_PROXY, PROXY_ON_OLD_ADDRESS, PROXY_NOT_RUNNING,
            PROXY_ANSWERS, PROXY_WAITING, PROXY_NOT_READY, PROXY_NOT_RESTARTED, PROXY_RESTART_FAILED};

    /**
     * Once a session, rewrite the bridge's DNS overrides when they are stale. Off the UI thread,
     * as part of the proxy's read: it asks Incus, and may read config.yaml. Package-private for
     * the test of a repair that fails.
     *
     * @param config config.yaml as the caller read it, or null to read it here
     */
    void tryFixStaleDns(SpawnConfig config) {
        if (dnsVerified) return;
        dnsVerified = true;
        try {
            var loaded = config != null ? config : SpawnConfig.load();
            try {
                if (ProxyConfig.isBridgeDnsComplete(incus, loaded)) return;
            } catch (Exception e) {
                // Unreadable is not incomplete: a write would fail the same way.
                return;
            }
            setStatusMessage(UPDATING_DNS, DNS_FAILED);
            Thread.ofPlatform().daemon().name("dns-auto-heal").start(() -> {
                try {
                    ProxyConfig.writeBridgeDns(incus, loaded);
                    setStatusMessage("Bridge DNS overrides updated", UPDATING_DNS, DNS_FAILED);
                } catch (Exception | Error e) {
                    dnsRepairFailed(e);
                }
            });
        } catch (Error e) {
            // Running out of memory in the check, or with no thread left to start
            dnsRepairFailed(e);
        }
    }

    /** Says why the DNS repair failed, and lets the next read of the proxy try it again. */
    private void dnsRepairFailed(Throwable e) {
        setFailureMessage(DNS_FAILED + BaseCommand.failure(e), UPDATING_DNS, DNS_FAILED);
        dnsVerified = false;
    }

    /**
     * The proxy's status, from the caller's read of the bridge, and the stale-DNS repair once a
     * session when it runs. Off the UI thread, since it asks Incus and the proxy (#3363); {@code
     * config} is config.yaml as the caller read it, or null to read it here when needed.
     * Package-private so the characterisation tests can stand in for the host's proxy (#959).
     */
    ProxyHealthCheck.ProxyStatus proxyStatus(BridgeRead bridge, SpawnConfig config) {
        var proxyStatus = ProxyHealthCheck.check(incus, bridge);
        if (proxyStatus == ProxyHealthCheck.ProxyStatus.RUNNING) tryFixStaleDns(config);
        return proxyStatus;
    }

    /** The proxy's status, and whether restarting its service can help, which may ask the service manager. */
    private record ProxyRead(ProxyHealthCheck.ProxyStatus status, boolean restartCanHelp) {}

    /** {@link #proxyStatus} and what {@link #proxyBlocks} needs beside it, off the UI thread. */
    private ProxyRead proxyRead(BridgeRead bridge, SpawnConfig config) {
        var status = proxyStatus(bridge, config);
        return new ProxyRead(status, status != ProxyHealthCheck.ProxyStatus.RUNNING
                && ProxyHealthCheck.serviceRestartCanHelp(status));
    }

    /**
     * Reads the proxy off the UI thread, then on it runs {@code act} when the proxy lets an action
     * go ahead, or says why not, as {@link #proxyBlocks} does.
     */
    private void whenProxyServes(Runnable act) {
        actWhenRead(() -> proxyRead(BridgeRead.of(incus), null), proxy -> {
            if (!proxyBlocks(proxy)) act.run();
        }, "Failed to check the proxy: ");
    }

    /**
     * Whether the proxy keeps an action from going ahead, saying why; on the UI thread, from
     * {@link #proxyRead}'s read. A proxy that is down is restarted in the background.
     */
    private boolean proxyBlocks(ProxyRead proxy) {
        var proxyStatus = proxy.status();
        if (proxyStatus == ProxyHealthCheck.ProxyStatus.RUNNING) {
            endProxyRestartLines();
            return false;
        }
        if (proxyStatus == ProxyHealthCheck.ProxyStatus.WAITING_FOR_DNS) {
            setStatusMessage(PROXY_WAITING, PROXY_RESTART_LINES);
            return true;
        }
        if (proxyRestart.running()) {
            setStatusMessage(RESTARTING_PROXY, PROXY_RESTART_LINES);
            return true;
        }
        if (proxy.restartCanHelp()) {
            proxyRestartStatus = null;
            proxyRestartFailure = null;
            setStatusMessage(proxyStatus == ProxyHealthCheck.ProxyStatus.STALE_GATEWAY
                    ? PROXY_ON_OLD_ADDRESS : PROXY_NOT_RUNNING, PROXY_RESTART_LINES);
            proxyRestart.start(r -> Thread.ofPlatform().daemon().name("proxy-auto-restart").start(r), () -> {
                try {
                    // Why a restart failed to the log; the status line says that it did
                    if (ProxyHealthCheck.tryAutoRestart(incus, drawing)) {
                        setStatusMessage(PROXY_ANSWERS, PROXY_RESTART_LINES);
                        // It answers before its DNS is set up, and a deferred build starts only on a proxy that is ready
                        if (ProxyHealthCheck.waitForDns(incus, drawing)) {
                            setStatusMessage("Proxy is running again", PROXY_RESTART_LINES);
                        } else {
                            proxyRestartFailed(PROXY_NOT_READY + "'isx proxy status' says why");
                        }
                    } else if (!Environment.hasBeenInitialized()) {
                        // The restart was refused, not failed: it would only start a proxy that refuses to (#1048).
                        proxyRestartFailed(PROXY_NOT_RESTARTED + "run 'isx init' first.");
                    } else {
                        proxyRestartFailed(PROXY_RESTART_FAILED + "'isx proxy status' says why");
                    }
                } catch (RuntimeException | Error e) {
                    proxyRestartFailed(PROXY_RESTART_FAILED + BaseCommand.failure(e));
                }
                try {
                    proxyRestartStatus = ProxyHealthCheck.check(incus);
                } catch (RuntimeException | Error e) {
                    proxyRestartStatus = ProxyHealthCheck.ProxyStatus.NOT_RUNNING;
                }
            }, () -> needsRepaint.set(true));
            return true;
        }
        // The same words as the refusal of a command, which the dialog wraps to its width
        errorMessage = String.join("\n", ProxyHealthCheck.explanation(proxyStatus));
        mode = Mode.ERROR;
        return true;
    }

    /** The proxy serves: what a restart said of it, posted but not yet shown included, is no longer true. */
    private void endProxyRestartLines() {
        showPendingStatus();
        statusLine.withdraw(message -> beginsWithAny(message, PROXY_RESTART_LINES));
    }

    private void proxyRestartFailed(String why) {
        proxyRestartFailure = why;
        setFailureMessage(why, PROXY_RESTART_LINES);
    }

    /**
     * What a shell needs before the TUI lends it the terminal, off the UI thread (#3363), in two
     * steps. First the instance's network mode and, unless it is airgapped, the proxy. Then, only
     * when the key still goes ahead, the firewall and subnet advisories and the repairs {@code isx
     * shell} makes, so a key dropped meanwhile repairs nothing. On the UI thread after each, {@code
     * act} runs, or an error, the proxy's state or why the instance is busy is shown instead.
     */
    private void whenShellReady(ActionContext target, Runnable act) {
        actWhenRead(() -> shellReadiness(target), ready -> {
            if (!shellMayGo(target, ready)) return;
            if (ready.proxy() == null) {
                act.run();
            } else if (!proxyBlocks(ready.proxy())) {
                // Claimed while its repairs may start it, as a stop or destroy claims it, so none races them
                var name = target.instanceName();
                if (!backgroundTasks.tryClaim(name)) {
                    statusLine.answer(busy(name));
                    return;
                }
                actWhenRead(() -> {
                    try {
                        return prepareShell(target);
                    } finally {
                        // Before the answer, which a later key may drop
                        backgroundTasks.releaseClaim(name);
                    }
                }, prepared -> {
                    if (shellMayGo(target, prepared)) act.run();
                }, "Failed to prepare the instance: ");
            }
        }, "Failed to check the instance: ");
    }

    /** Whether the shell still goes ahead after a step of its checks, saying why not: Incus failed, or a change to the instance began meanwhile. */
    private boolean shellMayGo(ActionContext target, ShellReadiness ready) {
        var instance = (allEntries != null ? allEntries : entries).stream()
                .filter(e -> e.name().equals(target.instanceName())).findFirst().orElse(null);
        if (instance != null && isBusy(instance)) {
            statusLine.answer(busy(instance));
            return false;
        }
        if (ready.gone()) {
            // Destroyed while its checks read: said as any action says it, not as an Incus failure
            sayVanished(target.instanceName());
            return false;
        }
        if (ready.incusFailure() != null) {
            errorMessage = "Cannot reach Incus: " + ready.incusFailure();
            mode = Mode.ERROR;
            return false;
        }
        return true;
    }

    /**
     * What a step of {@link #whenShellReady} found: the proxy's status (the first step's; null for an
     * airgapped instance), or why Incus failed, or that the instance no longer exists.
     */
    private record ShellReadiness(ProxyRead proxy, String incusFailure, boolean gone) {
        static final ShellReadiness READY = new ShellReadiness(null, null, false);

        static ShellReadiness of(ProxyRead proxy) {
            return new ShellReadiness(proxy, null, false);
        }
    }

    /**
     * Off the UI thread: a failed step, or one whose instance is gone, which one more request tells
     * apart. Gone only when the listing answers without it: {@code exists} would read any refusal,
     * a 500 included, as missing.
     */
    private ShellReadiness failed(ActionContext target, IncusException e) {
        boolean gone;
        try {
            gone = !incus.instanceNames().contains(target.instanceName());
        } catch (RuntimeException ignored) {
            gone = false;
        }
        return new ShellReadiness(null, e.getMessage(), gone);
    }

    private ShellReadiness shellReadiness(ActionContext target) {
        try {
            var networkModeStr = incus.configGet(target.name(), Metadata.NETWORK_MODE);
            if (NetworkMode.AIRGAP.name().equals(networkModeStr)) return ShellReadiness.READY;
            return ShellReadiness.of(proxyRead(BridgeRead.of(incus), null));
        } catch (IncusException e) {
            return failed(target, e);
        }
    }

    /**
     * {@link #whenShellReady}'s second step, off the UI thread: the advisories and the repairs. The
     * instance's claim, taken before it, keeps two of them apart.
     */
    private ShellReadiness prepareShell(ActionContext target) {
        try {
            // As isx shell warns, but into the log: the TUI still owns the terminal here
            warnIfFirewallStopped((title, diagnostic) -> warningLog.add(title + "\n" + diagnostic));
            shellLaunch.repairBeforeUse(InstanceName.of(target.name()), target.machineType());
            showSubnetWarning();
            return ShellReadiness.READY;
        } catch (IncusException e) {
            return failed(target, e);
        }
    }

    /** The host-firewall advisory {@code isx shell} prints; its own method so a test need not ask the host. */
    void warnIfFirewallStopped(BiConsumer<String, String> banner) {
        FirewallDetector.warnIfNotRunning(banner);
    }

    /** Whether the Incus bridge's subnet overlaps a host network; its own method so a test need not ask the host. */
    boolean bridgeSubnetConflicts() {
        return BridgeSubnetCheck.detectConflictDiagnostic(incus) != null;
    }

    private void showSubnetWarning() {
        try {
            // Into the log, which the next key does not clear and w lists
            if (bridgeSubnetConflicts()) {
                drawing.warn("The Incus bridge's subnet overlaps a network of this host",
                        "Run " + (Platform.isLinux() ? "'isx doctor'" : "'isx init'") + " to fix it.");
            }
        } catch (Exception ignored) {
        }
    }

}
