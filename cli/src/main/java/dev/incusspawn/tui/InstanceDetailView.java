package dev.incusspawn.tui;

import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.command.BaseImageAge;
import dev.incusspawn.mcp.McpStanding;
import dev.tamboui.layout.Constraint;
import dev.tamboui.layout.Layout;
import dev.tamboui.style.Style;
import dev.tamboui.text.Line;
import dev.tamboui.text.Span;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import dev.tamboui.widgets.block.Block;
import dev.tamboui.widgets.block.BorderType;
import dev.tamboui.widgets.block.Borders;
import dev.tamboui.widgets.paragraph.Paragraph;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import dev.incusspawn.command.InstanceListing.InstanceInfo;

import static dev.incusspawn.tui.UsageFormat.gib;
import static dev.incusspawn.tui.Tui.isRunning;

/**
 * The F3 instance details dialog: status, type, network, limits, disk, how an isx mcp session
 * holds it, and its credential accounts. It owns its scroll position, its scroll keys and its
 * rendering; the {@link Tui} acts on the keys it hands back (close, the shell, the accounts
 * dialog, the default action), and resolves the credential accounts it shows.
 */
public final class InstanceDetailView {

    /** What a key did: a scroll key, one the view does not own, or one the TUI must act on. */
    enum Outcome { HANDLED, UNHANDLED, CLOSE, ACCOUNTS, PURPOSE, SHELL, SHELL_NEW_SESSION, JOIN_TASK, DEFAULT_ACTION }

    private final ModalRenderer modal;
    private final TuiTheme theme;

    /** Now, for the "Created:" row's age; given, so a test can pin it. */
    private final java.util.function.Supplier<java.time.LocalDateTime> clock;

    private int instanceDetailScrollOffset;

    InstanceDetailView(ModalRenderer modal, TuiTheme theme, java.util.function.Supplier<java.time.LocalDateTime> clock) {
        this.modal = modal;
        this.theme = theme;
        this.clock = clock;
    }

    /** Back at the top, as each F3 opens it. */
    void open() {
        instanceDetailScrollOffset = 0;
    }

    Outcome handleKey(KeyEvent key) {
        if (key.isKey(KeyCode.ESCAPE) || key.isCtrlC() || key.isKey(KeyCode.F3)) {
            return Outcome.CLOSE;
        }
        if (key.isChar('a')) {
            return Outcome.ACCOUNTS;
        }
        if (key.isChar('p') && !key.hasCtrl()) {
            return Outcome.PURPOSE;
        }
        if (key.isKey(KeyCode.F2)) {
            return key.hasShift() ? Outcome.JOIN_TASK : Outcome.SHELL;
        }
        if (key.isChar('n') && !key.hasCtrl()) {
            return Outcome.SHELL_NEW_SESSION;
        }
        if (key.isKey(KeyCode.ENTER)) {
            return Outcome.DEFAULT_ACTION;
        }
        if (key.isKey(KeyCode.DOWN) || key.isChar('j')) {
            instanceDetailScrollOffset++;
            return Outcome.HANDLED;
        }
        if (key.isKey(KeyCode.UP) || key.isChar('k')) {
            if (instanceDetailScrollOffset > 0) instanceDetailScrollOffset--;
            return Outcome.HANDLED;
        }
        if (key.isKey(KeyCode.HOME) || key.isChar('g')) {
            instanceDetailScrollOffset = 0;
            return Outcome.HANDLED;
        }
        if (key.isKey(KeyCode.END) || key.isChar('G')) {
            instanceDetailScrollOffset = Integer.MAX_VALUE; // capped during render
            return Outcome.HANDLED;
        }
        return Outcome.UNHANDLED;
    }

    /**
     * Render the details of {@code selected}, with the credential accounts the TUI resolved for it,
     * and what the overview's last read said it did on GitHub and in its agent sessions.
     */
    /** How many sessions are being merged for the instance shown, or wait their turn; 0 for none. */
    int merging;
    /** Whether the TUI's read of the details' files has landed: until then the MCP control row is left out, not called unreadable. */
    boolean filesRead = true;
    /** Where the host owner's other devices reach the instance's Rex over Tailscale (#3394), or null. */
    String rexTailscaleUrl;
    private String cachedRexTailscaleUrl;

    private List<Line> cachedLines;
    private InstanceInfo cachedSelected;
    private boolean cachedAutoAttaches;
    private List<dev.incusspawn.config.AccountUsage.Use> cachedAccounts;
    private List<String> cachedRegistered;
    private BaseImageAge.Assessment cachedBaseImage;
    private dev.incusspawn.config.McpScope cachedMcpScope;
    private List<DetailRow> cachedGithub;
    private dev.incusspawn.command.AgentSessions.Summary cachedSummary;
    private int cachedWrapWidth;
    private int cachedMerging;
    private boolean cachedFilesRead;
    private String cachedSpinner;
    private long cachedEpochSecond = Long.MIN_VALUE;

    void render(dev.tamboui.terminal.Frame frame, dev.tamboui.layout.Rect screen, InstanceInfo selected,
                List<dev.incusspawn.config.AccountUsage.Use> detailAccountUses, List<String> registeredWith,
                BaseImageAge.Assessment baseImage, dev.incusspawn.config.McpScope mcpScope,
                List<DetailRow> github, dev.incusspawn.command.AgentSessions.Summary summary) {
        // The widest a line can be: the screen less the margin, the borders, the padding and a scrollbar
        int wrapWidth = screen.width() - 9;
        // Ask the spinner only while it is shown, for a merge or an operation under way, or an
        // idle F3 modal spins at 25 FPS; a turning frame changes the key, so the lines are rebuilt
        var spinner = merging > 0 || !selected.pendingOp().isEmpty() ? modal.spinner() : "";
        // Ages are counted from their own second, so a cached line is good for one second alone
        long epochSecond = clock.get().toEpochSecond(java.time.ZoneOffset.UTC);
        var contentLines = cachedLines;
        if (contentLines == null
                || !Objects.equals(cachedSelected, selected)
                || !Objects.equals(cachedAccounts, detailAccountUses)
                || !Objects.equals(cachedRegistered, registeredWith)
                || !Objects.equals(cachedBaseImage, baseImage)
                || !Objects.equals(cachedMcpScope, mcpScope)
                || !Objects.equals(cachedGithub, github)
                || !Objects.equals(cachedSummary, summary)
                || cachedWrapWidth != wrapWidth
                || cachedMerging != merging
                || cachedFilesRead != filesRead
                || !Objects.equals(cachedRexTailscaleUrl, rexTailscaleUrl)
                || !Objects.equals(cachedSpinner, spinner)
                || cachedEpochSecond != epochSecond) {
            contentLines = buildInstanceDetailLines(selected, detailAccountUses, registeredWith, baseImage, mcpScope,
                    github, summary, wrapWidth, spinner);
            cachedLines = contentLines;
            if (!Objects.equals(cachedSelected, selected)) {
                cachedAutoAttaches = IncusClient.ShellPrep.autoAttachesSession(selected.buildSourceJson());
            }
            cachedSelected = selected;
            cachedAccounts = detailAccountUses;
            cachedRegistered = registeredWith;
            cachedBaseImage = baseImage;
            cachedMcpScope = mcpScope;
            cachedGithub = github;
            cachedSummary = summary;
            cachedWrapWidth = wrapWidth;
            cachedMerging = merging;
            cachedFilesRead = filesRead;
            cachedRexTailscaleUrl = rexTailscaleUrl;
            cachedSpinner = spinner;
            cachedEpochSecond = epochSecond;
        }
        var hintSpans = detailHints(cachedAutoAttaches, selected.mcp() != null, screen.width() - 8);

        // As wide as the widest line, the key hints included (without the padding after the last),
        // so a narrow view does not cut them off.
        int maxLineWidth = ModalRenderer.hintWidth(hintSpans);
        for (var line : contentLines) {
            int w = line.width();
            if (w > maxLineWidth) maxLineWidth = w;
        }
        int maxHeight = screen.height() - 2;
        int modalHeight = Math.min(contentLines.size() + 4, maxHeight);
        // A dialog that scrolls (its frame and key row take three rows) gives its scrollbar a column
        // of its own, so the text keeps its width
        boolean scrolls = contentLines.size() > modalHeight - 3;
        int modalWidth = Math.min(maxLineWidth + 4 + (scrolls ? 1 : 0), screen.width() - 4);

        var modalArea = ModalRenderer.centerRect(screen, modalWidth, modalHeight);
        var block = Block.builder()
                .borders(Borders.ALL).borderType(BorderType.ROUNDED)
                .title(modal.styledTitle(" " + selected.name() + " ", modal.border()))
                .borderStyle(Style.EMPTY.fg(modal.border()))
                .style(Style.EMPTY.bg(modal.bg()))
                .padding(dev.tamboui.layout.Padding.horizontal(1))
                .build();
        modal.renderBlock(frame, block, modalArea);
        var inner = block.inner(modalArea);

        var rows = Layout.vertical()
                .constraints(Constraint.fill(), Constraint.length(1))
                .split(inner);

        instanceDetailScrollOffset = modal.renderScrollableContent(frame, rows.get(0), contentLines, instanceDetailScrollOffset);

        frame.renderWidget(Paragraph.from(Line.from(hintSpans)), rows.get(1));
    }

    /**
     * The dialog's bottom key row. Pair {@code n New shell} with {@code F2 Shell} when the instance
     * auto-attaches to zmx or tmux; drop only the {@code n} hint when it would otherwise clip
     * {@code F3/Esc Close} on a narrow terminal.
     */
    private List<Span> detailHints(boolean showNewShell, boolean showJoinTask, int maxInnerWidth) {
        var spans = buildDetailHints(showNewShell, showJoinTask);
        if (showNewShell && ModalRenderer.hintWidth(spans) > maxInnerWidth) {
            return buildDetailHints(false, showJoinTask);
        }
        return spans;
    }

    private List<Span> buildDetailHints(boolean showNewShell, boolean showJoinTask) {
        var spans = new ArrayList<Span>();
        modal.addKey(spans, "F2", "Shell");
        if (showNewShell) modal.addKey(spans, "n", "New shell");
        if (showJoinTask) modal.addKey(spans, "⇧F2", "Join task");
        modal.addKey(spans, "a", "Accounts");
        modal.addKey(spans, "p", "Purpose");
        modal.addKey(spans, "F3/Esc", "Close");
        return spans;
    }

    /**
     * A row of the detail pane, its value a link to {@code url} when there is one. A null label
     * explains the row above, dimmed; an empty one goes on with the value above, and with an
     * empty value it is a blank line between sections.
     */
    public record DetailRow(String label, String value, String url) {
        public DetailRow(String label, String value) {
            this(label, value, null);
        }
    }

    /** The blank line between two sections of rows. */
    static final DetailRow BLANK = new DetailRow("", "");

    /** The width of a row's label, where every value starts. */
    static final int LABEL_WIDTH = 16;

    /**
     * The detail pane's rows for what the proxy's event log says the instance did on GitHub
     * (#2292): each pull request it opened, linked to its page with what became of it when GitHub
     * said, and the branches it pushed; none before the overview has read the log, or when there
     * is nothing to show.
     */
    public static List<DetailRow> githubRows(dev.incusspawn.proxy.EventLogReader.Effort effort,
                                             List<dev.incusspawn.command.PullRequestStates.State> states) {
        var rows = new ArrayList<DetailRow>();
        if (effort == null) return rows;
        var pulls = effort.pullRequests();
        for (int i = 0; i < pulls.size(); i++) {
            var url = pulls.get(i).url();
            var shown = url == null ? OutputFormat.oneLine(pulls.get(i).toString()) : url;
            rows.add(new DetailRow(i == 0 ? "Pull requests:" : "",
                    dev.incusspawn.command.PullRequestStates.labelled(shown, states, i), url));
        }
        var branches = effort.branches();
        for (int i = 0; i < branches.size(); i++) {
            rows.add(new DetailRow(i == 0 ? "Pushed:" : "", OutputFormat.oneLine(branches.get(i).toString())));
        }
        return rows;
    }

    /** The detail pane's rows for an instance an external tool controls (#1720); none for any other. */
    public static List<DetailRow> ownerDetailRows(String owner, String ownerId) {
        var rows = new ArrayList<DetailRow>();
        if (owner == null) return rows;
        rows.add(new DetailRow("Owner:", OutputFormat.oneLine(owner)
                + (ownerId == null ? "" : " (" + OutputFormat.oneLine(ownerId) + ")")));
        rows.add(new DetailRow(null, "that tool made it; 'drivers:' in config.yaml says whether it may destroy it"));
        rows.add(new DetailRow(null, "a branch of it is yours, not the tool's"));
        return rows;
    }

    /**
     * The detail pane's rows for the tools a host integration registered the instance with (#1720),
     * such as herdr's machine list; none when there are none.
     */
    public static List<DetailRow> registrationRows(List<String> tools) {
        var rows = new ArrayList<DetailRow>();
        if (tools.isEmpty()) return rows;
        rows.add(new DetailRow("Registered:", String.join(", ", tools)));
        rows.add(new DetailRow(null, "isx added it there from the host, and removes it on destroy"));
        return rows;
    }

    /** The most lines of a closing message the detail pane shows. */
    static final int CLOSING_LINES = 20;

    /**
     * The detail pane's rows for what the overview read of the instance's agent sessions (#2241):
     * what the person asked first and the newest closing message, with how many sessions there
     * were and how old the newest is, and a model's merge of several, its pending work labelled
     * inferred; none before the overview has read the instance. All of it is
     * the guest's text, already scrubbed and bounded, shown a line at a time through
     * {@link OutputFormat#oneLine}.
     */
    public static List<DetailRow> summaryRows(dev.incusspawn.command.AgentSessions.Summary summary, java.time.LocalDateTime now) {
        return summaryRows(summary, now, 0, "");
    }

    /**
     * As {@link #summaryRows(dev.incusspawn.command.AgentSessions.Summary, java.time.LocalDateTime)},
     * saying {@code merging N sessions} after {@code spinner} while a merge of {@code merging}
     * sessions is under way or waits its turn.
     */
    static List<DetailRow> summaryRows(dev.incusspawn.command.AgentSessions.Summary summary, java.time.LocalDateTime now,
                                       int merging, String spinner) {
        var rows = new ArrayList<DetailRow>();
        if (summary == null) return rows;
        // Every label at the same indent, and a blank line between the sections (#2292)
        rows.add(new DetailRow("Done:", OutputFormat.oneLine(summary.cell())));
        var merge = summary.merged();
        if (merge == null && merging > 0) rows.add(new DetailRow(null, spinner + " merging " + merging + " sessions"));
        if (merge != null) {
            rows.add(BLANK);
            rows.add(new DetailRow(null, "a model's merge of the agents' own words, " + merge.sources(now)));
            rows.add(new DetailRow("Finished:", OutputFormat.oneLine(merge.done())));
            rows.add(new DetailRow("State:", OutputFormat.oneLine(merge.current())));
            rows.add(new DetailRow("Pending:", OutputFormat.oneLine(merge.pending()) + " (inferred)"));
        }
        if (summary.newest() == null) return rows;
        var at = java.time.LocalDateTime.ofInstant(summary.newest(), java.time.ZoneId.systemDefault());
        rows.add(BLANK);
        rows.add(new DetailRow(null, "the agent's own words, from " + summary.sessions()
                + (summary.sessions() == 1 ? " session" : " sessions, the newest") + " "
                + Metadata.ageDescription(at.format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME), now)));
        if (summary.ask() != null) rows.add(new DetailRow("Asked:", OutputFormat.oneLine(summary.ask())));
        if (summary.closing() != null) {
            var lines = summary.closing().lines().filter(l -> !l.isBlank()).toList();
            if (summary.ask() != null && !lines.isEmpty()) rows.add(BLANK);
            for (int i = 0; i < Math.min(lines.size(), CLOSING_LINES); i++) {
                rows.add(new DetailRow(i == 0 ? "Closing:" : "", OutputFormat.oneLine(lines.get(i))));
            }
            if (lines.size() > CLOSING_LINES) rows.add(new DetailRow(null, "… " + (lines.size() - CLOSING_LINES) + " more lines in isx overview --format=json"));
        }
        return rows;
    }

    /** The detail pane's rows for an instance an isx mcp session made; none for any other. */
    public static List<DetailRow> mcpDetailRows(McpStanding mcp) {
        var rows = new ArrayList<DetailRow>();
        if (mcp == null) return rows;
        var holder = holderDetail(mcp);
        switch (mcp.state()) {
            case HELD -> rows.add(new DetailRow("MCP:", "held by " + (holder == null ? "an unknown isx mcp session" : holder)));
            case ORPHANED -> {
                rows.add(new DetailRow("MCP:", "orphaned"
                        + (mcp.orphanedSince() == null ? "" : " since " + mcp.orphanedSince())
                        + (mcp.dormantSince() == null ? "" : ", stopped as dormant since " + mcp.dormantSince())));
                if (holder != null) rows.add(new DetailRow(null, "last held by " + holder));
                if (mcp.dormantSince() == null) {
                    rows.add(new DetailRow(null, "its session ended: another session may adopt it, or destroys it"));
                    rows.add(new DetailRow(null, "after 'orphan-grace-hours' in mcp.yaml unless someone is working in it"));
                } else {
                    rows.add(new DetailRow(null, "its delegate never finished and stopped moving: another session"));
                    rows.add(new DetailRow(null, "may adopt it, or destroys it after 'dormant-grace-hours' in mcp.yaml"));
                }
            }
            case KEPT -> {
                rows.add(new DetailRow("MCP:", "kept" + (holder == null ? "" : " by " + holder)));
                rows.add(new DetailRow(null, "an agent handed it to you: sessions do not adopt or destroy it"));
            }
        }
        if (mcp.purpose() != null) rows.add(new DetailRow("  Purpose:", OutputFormat.oneLine(mcp.purpose())));
        if (mcp.cwd() != null) rows.add(new DetailRow("  Session cwd:", OutputFormat.oneLine(mcp.cwd())));
        return rows;
    }

    /** The OWNER cell's holder, with the agent that ran in a coordinator instance; null when nobody is named. */
    private static String holderDetail(McpStanding mcp) {
        var text = dev.incusspawn.command.ListCommand.holderText(mcp);
        if (text == null || mcp.holder().instance() == null) return text;
        return "instance " + text + (mcp.client() == null ? "" : " (" + OutputFormat.oneLine(mcp.client()) + " in it)");
    }

    /**
     * The detail pane's row for a coordinator (#1812): what it may control, and any template its
     * definition lists that {@code mcp.yaml} does not approve; none for any other instance.
     */
    public static List<DetailRow> mcpControlRows(boolean mcpCaller, dev.incusspawn.config.McpScope scope) {
        if (!mcpCaller) return List.of();
        return List.of(new DetailRow("MCP control:", scope == null ? "unknown: mcp.yaml or the definitions could not be read" : scope.summary()));
    }

    /**
     * The detail pane's rows for the base image release an instance runs (#1657), and whether a
     * rebuild would change it; none when Incus recorded no release and there is nothing to say.
     */
    public static List<DetailRow> baseImageRows(String tag, BaseImageAge.Assessment age) {
        var rows = new ArrayList<DetailRow>();
        if (tag == null && (age == null || age.standing() != BaseImageAge.Standing.UNKNOWN)) return rows;
        rows.add(new DetailRow("Base image:", tag == null ? "unknown" : OutputFormat.oneLine(tag)));
        if (age != null && (age.standing() == BaseImageAge.Standing.OLDER || age.standing() == BaseImageAge.Standing.OTHER_LINE)) {
            // Its template may be current already: doctor, which sees the listing, says what to do
            rows.add(new DetailRow(null, (age.standing() == BaseImageAge.Standing.OLDER ? "older than " : "on another line than ")
                    + OutputFormat.oneLine(age.expectedTag())
                    + ": 'isx doctor' says what to rebuild to pick up image fixes"));
            for (var known : BaseImageAge.missingFixes(age)) {
                rows.add(new DetailRow(null, "before " + known.release() + " " + known.problem()));
            }
        } else if (age != null && age.standing() == BaseImageAge.Standing.CURRENT && tag != null
                && !tag.equals(age.expectedTag())) {
            // A release that re-published an unchanged asset: the image keeps its first tag
            rows.add(new DetailRow(null, "the same file as " + OutputFormat.oneLine(age.expectedTag())));
        }
        return rows;
    }

    private List<Line> buildInstanceDetailLines(InstanceInfo info,
                                             List<dev.incusspawn.config.AccountUsage.Use> detailAccountUses,
                                             List<String> registeredWith,
                                             BaseImageAge.Assessment baseImage,
                                             dev.incusspawn.config.McpScope mcpScope,
                                             List<DetailRow> github,
                                             dev.incusspawn.command.AgentSessions.Summary summary,
                                             int wrapWidth,
                                             String spinner) {
        var lines = new ArrayList<Line>();
        var lineStyle = Style.EMPTY.fg(modal.fg()).bg(modal.bg());
        // A label is quieter than its value: the accent is for a key and for where the person is
        var labelStyle = Style.EMPTY.fg(theme.textDim()).bg(modal.bg());
        var dimStyle = Style.EMPTY.fg(theme.textDim()).bg(modal.bg());

        boolean stopped = "STOPPED".equalsIgnoreCase(info.status());
        // What the STATUS column shows, an operation under way before the state, so the two
        // never disagree and the state reads without colour here too
        boolean busy = !info.pendingOp().isEmpty();
        var statusColor = busy ? theme.statusWarning() : isRunning(info) ? theme.statusRunning()
                : stopped ? theme.statusStopped() : theme.statusWarning();
        var glyph = busy ? spinner : isRunning(info) ? Glyphs.RUNNING : stopped ? Glyphs.STOPPED : Glyphs.BETWEEN;
        lines.add(Line.from(List.of(
                Span.styled("Status:         ", labelStyle),
                Span.styled(glyph + " " + (busy ? info.pendingOp() : info.status()),
                        Style.EMPTY.fg(statusColor).bg(modal.bg())))));

        lines.add(Line.from(List.of(
                Span.styled("Type:           ", labelStyle),
                Span.styled(info.runtime(), lineStyle))));

        if (!"virtual-machine".equals(info.runtime())) {
            lines.add(Line.from(List.of(
                    Span.styled("KVM:            ", labelStyle),
                    Span.styled(info.kvmEnabled() ? "enabled (/dev/kvm passed through)" : "disabled", lineStyle))));
        }

        if (!info.architecture().isEmpty()) {
            lines.add(Line.from(List.of(
                    Span.styled("Architecture:   ", labelStyle),
                    Span.styled(info.architecture(), lineStyle))));
        }

        lines.add(Line.from(List.of(
                Span.styled("Parent:         ", labelStyle),
                Span.styled(info.parent().isEmpty() ? "-" : OutputFormat.oneLine(info.parent()), lineStyle))));

        if (!info.created().isEmpty()) {
            var age = Metadata.ageDescription(info.created(), clock.get());
            lines.add(Line.from(List.of(
                    Span.styled("Created:        ", labelStyle),
                    Span.styled(OutputFormat.oneLine(info.created()), lineStyle),
                    Span.styled("  (" + age + ")", dimStyle))));
        }

        var rows = new ArrayList<>(baseImageRows(BaseImageAge.tag(info.metadata()), baseImage));
        // #2239: what a person wrote it is for. Shown when unset too, so a person finds where it goes (#2621)
        rows.add(new DetailRow("Purpose:", info.purpose() == null ? "-" : OutputFormat.oneLine(info.purpose())));
        // #1053: no column for it in the instance table, which has no width to spare.
        rows.addAll(mcpDetailRows(info.mcp()));
        if (filesRead) rows.addAll(mcpControlRows(info.mcpCaller(), mcpScope));
        rows.addAll(ownerDetailRows(info.owner(), info.ownerId()));
        rows.addAll(registrationRows(registeredWith));
        // What it did on GitHub and in its agent sessions, each a section of its own (#2292)
        if (!github.isEmpty()) {
            rows.add(BLANK);
            rows.addAll(github);
        }
        var sessions = summaryRows(summary, clock.get(), merging, spinner);
        if (!sessions.isEmpty()) {
            rows.add(BLANK);
            rows.addAll(sessions);
        }
        for (var row : rows) lines.addAll(rowLines(row, wrapWidth - LABEL_WIDTH, labelStyle, lineStyle, dimStyle));

        lines.add(Line.styled("", lineStyle));

        var networkLabel = info.networkMode().isEmpty() ? "Full internet"
                : formatNetworkMode(info.networkMode());
        lines.add(Line.from(List.of(
                Span.styled("Network:        ", labelStyle),
                Span.styled(networkLabel, lineStyle))));

        lines.add(Line.from(List.of(
                Span.styled("IP address:     ", labelStyle),
                Span.styled(info.ipv4().isEmpty() ? "-" : info.ipv4(), lineStyle))));

        if (rexTailscaleUrl != null) {
            // From the proxy's published state alone: a URL with no terminal control in it
            lines.add(Line.from(List.of(
                    Span.styled("Rex, Tailscale: ", labelStyle),
                    Span.styled(OutputFormat.oneLine(rexTailscaleUrl), lineStyle))));
        }

        lines.add(Line.styled("", lineStyle));
        lines.add(Line.from(List.of(Span.styled("Resource limits:", labelStyle))));

        lines.add(Line.from(List.of(
                Span.styled("  CPU:          ", labelStyle),
                Span.styled(info.limitsCpu().isEmpty() ? "-" : info.limitsCpu(), lineStyle))));

        lines.add(Line.from(List.of(
                Span.styled("  Memory:       ", labelStyle),
                Span.styled(info.limitsMemory().isEmpty() ? "-" : info.limitsMemory(), lineStyle))));

        lines.add(Line.from(List.of(
                Span.styled("  Disk limit:   ", labelStyle),
                Span.styled(info.rootSize().isEmpty() ? "-" : info.rootSize(), lineStyle))));

        if (info.diskUsage() >= 0) {
            lines.add(Line.from(List.of(
                    Span.styled("  Disk used:    ", labelStyle),
                    Span.styled(gib(info.diskUsage()), lineStyle),
                    Span.styled("  (approx)", dimStyle))));
            var hasParent = !info.parent().isEmpty() && !"-".equals(info.parent());
            lines.add(Line.from(List.of(Span.styled(
                    hasParent
                        ? "    thin-provisioned; shares blocks with " + OutputFormat.oneLine(info.parent())
                        : "    thin-provisioned; copy-on-write",
                    dimStyle))));
        }

        lines.add(Line.styled("", lineStyle));

        if (!detailAccountUses.isEmpty()) {
            lines.add(Line.from(List.of(Span.styled("Credential accounts:", labelStyle),
                    Span.styled("  (a to change)", dimStyle))));
            int nsWidth = detailAccountUses.stream().mapToInt(u -> u.namespace().length()).max().orElse(0);
            for (var use : detailAccountUses) {
                var ns = use.namespace() + " ".repeat(nsWidth - use.namespace().length());
                var spans = new ArrayList<Span>();
                spans.add(Span.styled("  " + ns + "  ", labelStyle));
                spans.add(Span.styled(use.account().isEmpty() ? "(none)" : use.account(),
                        use.problem().isEmpty() ? lineStyle : Style.EMPTY.fg(theme.modalWarn()).bg(modal.bg())));
                if (!use.description().isEmpty()) spans.add(Span.styled(" -- " + use.description(), dimStyle));
                lines.add(Line.from(spans));
                var template = InstanceActions.resolveTemplateName(info);
                // Wrapped, never cut at the dialog's edge
                for (var text : ModalRenderer.wrapText("    " + dev.incusspawn.config.AccountUsage.explainSource(
                        use, template == null ? "-" : template, info.name().equals(template)), wrapWidth)) {
                    lines.add(Line.from(List.of(Span.styled(text, dimStyle))));
                }
                // Wrapped like the line above, never cut at the dialog's edge
                var note = "";
                var noteStyle = dimStyle;
                if (!use.problem().isEmpty()) {
                    note = "not configured: requests fail until it is, or it is changed";
                    noteStyle = Style.EMPTY.fg(theme.modalWarn()).bg(modal.bg());
                } else if (!use.refusal().isEmpty()) {
                    note = "refused: built for another auth mode; press a to pin one it can use";
                    noteStyle = Style.EMPTY.fg(theme.modalWarn()).bg(modal.bg());
                } else if (!use.templateProblem().isEmpty()) {
                    note = "the template names '" + use.templateAccount() + "', which is not configured";
                } else if (use.differsFromTemplate()) {
                    note = "the template now names '" + use.templateAccount() + "'";
                }
                if (!note.isEmpty()) {
                    for (var text : ModalRenderer.wrapText("    " + note, wrapWidth)) {
                        lines.add(Line.from(List.of(Span.styled(text, noteStyle))));
                    }
                }
            }
            lines.add(Line.styled("", lineStyle));
        }

        lines.add(Line.from(List.of(
                Span.styled("Project:        ", labelStyle),
                Span.styled(info.project(), lineStyle))));

        lines.add(Line.from(List.of(
                Span.styled("Profile:        ", labelStyle),
                Span.styled(info.profile(), lineStyle))));

        return lines;
    }

    /**
     * The lines of one row: its label, then its value wrapped at {@code valueWidth} cells, each
     * line after the first under the value's start (#2292), so a long message stays visible and
     * aligned. A link stays whole, and a click on it opens its page.
     */
    static List<Line> rowLines(DetailRow row, int valueWidth, Style labelStyle, Style lineStyle, Style dimStyle) {
        var style = row.label() == null ? dimStyle : lineStyle;
        var segments = new ArrayList<dev.incusspawn.util.TerminalLink.Segment>();
        if (row.url() != null && row.value().startsWith(row.url())) {
            segments.add(new dev.incusspawn.util.TerminalLink.Segment.Link(row.url(), row.url()));
            var rest = row.value().substring(row.url().length());
            if (!rest.isEmpty()) segments.add(new dev.incusspawn.util.TerminalLink.Segment.Text(rest));
        } else {
            segments.add(new dev.incusspawn.util.TerminalLink.Segment.Text(row.value()));
        }
        var wrapped = SegmentWrap.wrap(segments, Math.max(20, valueWidth));
        if (wrapped.isEmpty()) wrapped = List.of(List.of());
        var lines = new ArrayList<Line>();
        for (int i = 0; i < wrapped.size(); i++) {
            var spans = new ArrayList<Span>();
            spans.add(i == 0 && row.label() != null && !row.label().isEmpty()
                    ? Span.styled(String.format("%-" + LABEL_WIDTH + "s", row.label()), labelStyle)
                    : Span.styled(" ".repeat(LABEL_WIDTH), lineStyle));
            for (var segment : wrapped.get(i)) {
                spans.add(switch (segment) {
                    case dev.incusspawn.util.TerminalLink.Segment.Link link ->
                            Span.styled(link.label(), style.underlined().hyperlink(link.url()));
                    case dev.incusspawn.util.TerminalLink.Segment.Text text -> Span.styled(text.text(), style);
                });
            }
            lines.add(Line.from(spans));
        }
        return lines;
    }

    private static String formatNetworkMode(String mode) {
        try {
            return NetworkMode.valueOf(mode).label();
        } catch (IllegalArgumentException e) {
            return mode;
        }
    }
}
