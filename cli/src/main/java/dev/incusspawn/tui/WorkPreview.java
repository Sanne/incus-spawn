package dev.incusspawn.tui;

import dev.incusspawn.command.InstanceListing.InstanceInfo;
import dev.incusspawn.command.OverviewCommand;
import dev.incusspawn.command.PullRequestStates;
import dev.incusspawn.command.WorkState;
import dev.incusspawn.proxy.EventLogReader;
import dev.incusspawn.util.OutputFormat;
import dev.tamboui.style.Style;
import dev.tamboui.text.CharWidth;
import dev.tamboui.text.Line;
import dev.tamboui.text.Span;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The Work tab's preview of the selected instance (design/terminal.md "The overview of what each
 * instance did"): everything the table's row shortens, in words and whole. Its state, the purpose,
 * how long it has been idle, the tokens, the clones' work, every pull request and pushed branch,
 * and what its agent sessions said they did, the closing message in full.
 */
final class WorkPreview {
    private WorkPreview() {}

    /** The cells of a row's label, {@code Purpose}, before its value. */
    static final int LABEL = 9;

    /**
     * What the preview is drawn from.
     *
     * @param effort what the event log holds of it, null until the log is read
     * @param reading the overview's last read, null before the first
     * @param awaits whether its guest is still being read with nothing to show yet
     * @param merging how many sessions are being merged for it, or 0 when none are
     */
    record Subject(InstanceInfo instance, Span glyph, String state, EventLogReader.Effort effort,
                   OverviewCommand.Reading reading, boolean awaits, int merging, String spinner,
                   Instant now, ZoneId zone) {}

    /** Coding agents by the name a session reader gives them, as a person knows them. */
    private static final Map<String, String> AGENTS = Map.of(
            "claude", "Claude Code", "codex", "Codex", "pi", "Pi", "opencode", "opencode",
            "antigravity", "Antigravity CLI", "gemini-cli", "Gemini CLI", "copilot", "Copilot", "bob", "Bob");

    static String agentName(String agent) {
        return AGENTS.getOrDefault(agent, OutputFormat.oneLine(agent));
    }

    /**
     * One labelled part of the preview, for the tint that says its value just arrived or changed:
     * its label, the lines it takes ({@code from} to {@code to}, the last excluded) and what it
     * says, less what the clock or the spinner alone change.
     */
    record Block(String key, int from, int to, String says) {}

    /** The preview's lines and the parts they are made of. */
    record Preview(List<Line> lines, List<Block> blocks) {}

    /** The preview's lines, each within {@code width} cells; the caller shows as many as fit. */
    static List<Line> lines(Subject s, int width, TuiTheme theme) {
        return preview(s, width, theme).lines();
    }

    /** The preview: its lines, each within {@code width} cells, and its parts. Idle is no part, since the clock alone changes it. */
    static Preview preview(Subject s, int width, TuiTheme theme) {
        var out = new ArrayList<Line>();
        var blocks = new ArrayList<Block>();
        var dim = Style.EMPTY.fg(theme.textDim());
        var faint = Style.EMPTY.fg(theme.textFaint());
        var instance = s.instance();
        boolean running = Tui.isRunning(instance) && instance.pendingOp().isEmpty();
        var head = new ArrayList<Span>(List.of(Span.raw(" "), s.glyph(),
                Span.styled(s.state(), running ? Style.EMPTY.fg(theme.statusRunning()) : dim)));
        if (!instance.parent().isEmpty() && !"-".equals(instance.parent())) {
            head.add(Span.styled("   from " + OutputFormat.oneLine(instance.parent()), dim));
        }
        if (!instance.ipv4().isEmpty()) head.add(Span.styled("   " + instance.ipv4(), dim));
        out.add(Line.from(head));
        out.add(Line.from(""));

        int from = out.size();
        if (instance.purpose() != null && !instance.purpose().isBlank()) {
            row(out, "Purpose", OutputFormat.oneLine(instance.purpose()), Style.EMPTY, width, theme);
        }
        from = block(blocks, "Purpose", out, from);
        var effort = s.effort();
        row(out, "Idle", idle(instance, effort, s.now()), Style.EMPTY, width, theme);
        from = out.size();
        if (effort != null && effort.any()) {
            row(out, "Active", OverviewCommand.activeCell(effort, s.zone()), Style.EMPTY, width, theme);
        }
        from = block(blocks, "Active", out, from);
        if (effort == null) {
            row(out, "Tokens", ColumnFit.ELLIPSIS, faint, width, theme);
        } else if (effort.modelCalls() == 0) {
            row(out, "Tokens", "the proxy has not logged any model calls", faint, width, theme);
        } else {
            row(out, "Tokens", OverviewCommand.tokensCell(effort) + " in " + effort.modelCalls()
                    + (effort.modelCalls() == 1 ? " model call" : " model calls"), Style.EMPTY, width, theme);
        }
        from = block(blocks, "Tokens", out, from);
        var readAge = work(out, s, width, theme);
        from = block(blocks, "Work", out, from, readAge);

        if (effort != null) {
            var pulls = effort.pullRequests();
            var states = s.reading() == null ? List.<PullRequestStates.State>of()
                    : OverviewCommand.statesOf(s.reading(), instance, effort);
            for (int i = 0; i < pulls.size(); i++) {
                var pull = pulls.get(i);
                var state = i < states.size() ? states.get(i) : PullRequestStates.State.UNKNOWN;
                var spans = new ArrayList<Span>(label(i == 0 ? "GitHub" : "", theme));
                var link = Style.EMPTY.fg(state == PullRequestStates.State.OPEN || state == PullRequestStates.State.UNKNOWN
                        ? theme.accent() : theme.textFaint()).underlined();
                if (pull.url() != null) link = link.hyperlink(pull.url());
                spans.add(Span.styled(OutputFormat.oneLine(pull.toString()), link));
                if (state != PullRequestStates.State.UNKNOWN) {
                    spans.add(Span.styled("  " + state.field, Style.EMPTY.fg(switch (state) {
                        case OPEN -> theme.statusRunning();
                        case MERGED -> theme.accent();
                        default -> theme.textFaint();
                    })));
                }
                out.add(Line.from(spans));
            }
            from = block(blocks, "GitHub", out, from);
            var branches = effort.branches();
            for (int i = 0; i < branches.size(); i++) {
                row(out, i == 0 ? "Pushed" : "", Glyphs.PUSHED + " " + OutputFormat.oneLine(branches.get(i).name()), dim, width, theme);
            }
            from = block(blocks, "Pushed", out, from);
        }
        out.add(Line.from(""));
        from = out.size();
        var passing = done(out, s, width, theme);
        // The spinner's glyph is in the part only while a merge is under way
        block(blocks, "Done", out, from, passing, s.merging() > 0 ? s.spinner() : null);
        return new Preview(out, blocks);
    }

    /**
     * Notes the lines added since {@code from} as the part {@code key}, when there are any, and
     * returns where the next part starts. What the part says is its text with no white space, so
     * a new width's wrapping changes nothing, and less each of {@code passing}.
     */
    private static int block(List<Block> blocks, String key, List<Line> out, int from, String... passing) {
        if (out.size() == from) return from;
        var says = new StringBuilder();
        for (var line : out.subList(from, out.size())) {
            for (var span : line.spans()) says.append(span.content());
        }
        var text = unspaced(says.toString());
        for (var part : passing) {
            if (part != null && !part.isBlank()) text = text.replace(unspaced(part), "");
        }
        blocks.add(new Block(key, from, out.size(), text));
        return out.size();
    }

    private static String unspaced(String text) {
        int len = text.length();
        var kept = new StringBuilder(len);
        for (int i = 0; i < len; ) {
            int cp = text.codePointAt(i);
            if (!Character.isWhitespace(cp)) kept.appendCodePoint(cp);
            i += Character.charCount(cp);
        }
        return kept.toString();
    }

    /** How long it has been idle, in words, and since what. */
    static String idle(InstanceInfo instance, EventLogReader.Effort effort, Instant now) {
        var started = OverviewCommand.lastUsed(instance);
        var active = WorkTable.lastActive(instance, effort);
        if (active == null) return "never started";
        var since = WorkTable.idleWords(Duration.between(active, now));
        if (started == null || active.isAfter(started)) {
            return since + " since its last logged activity"
                    + (started == null ? "" : ", last start " + WorkTable.idleWords(Duration.between(started, now)) + " ago");
        }
        return since + " since its last start";
    }

    /** The WORK part; returns the text in it that the clock alone changes, or null. */
    private static String work(List<Line> out, Subject s, int width, TuiTheme theme) {
        var warn = Style.EMPTY.fg(theme.statusWarning());
        var faint = Style.EMPTY.fg(theme.textFaint());
        if (s.reading() == null || s.awaits()) {
            row(out, "Work", "reading the clones" + ColumnFit.ELLIPSIS, faint, width, theme);
            return null;
        }
        var work = s.reading().workOf(s.instance());
        switch (work.state()) {
            case NOT_READ -> row(out, "Work", "not read: the instance is stopped", faint, width, theme);
            case UNKNOWN -> row(out, "Work", "unknown" + (work.why() == null ? "" : ": " + work.why()), warn, width, theme);
            case NO_REPOS -> row(out, "Work", "it has no Git clones", Style.EMPTY.fg(theme.textDim()), width, theme);
            case CLEAN -> row(out, "Work", "clean, " + work.repos().size()
                    + (work.repos().size() == 1 ? " clone" : " clones"), Style.EMPTY.fg(theme.statusSuccess()), width, theme);
            case UNSAVED -> {
                row(out, "Work", work.cell(), warn, width, theme);
                for (var repo : work.repos()) {
                    if (repo.uncommitted() == 0 && repo.unpushed() == 0 && repo.stashes() == 0) continue;
                    row(out, "", OutputFormat.oneLine(repo.path()) + ": " + counts(repo), Style.EMPTY.fg(theme.textDim()), width, theme);
                }
            }
        }
        return readAge(out, s, width, theme);
    }

    /**
     * A stopped instance's kept reading says how old it is (#2752), and that it may be out of date
     * when the instance started again after it, or when a read while it ran made it rather than
     * the read before a stop; returns the age, which the clock changes.
     */
    private static String readAge(List<Line> out, Subject s, int width, TuiTheme theme) {
        var guest = s.reading().guestOf(s.instance());
        if (guest.at() == null || "running".equalsIgnoreCase(s.instance().status())) return null;
        var age = WorkTable.idleWords(Duration.between(guest.at(), s.now()));
        var started = dev.incusspawn.command.KeptReads.beforeLastStart(guest, s.instance());
        var stale = dev.incusspawn.command.KeptReads.mayHaveChanged(guest, s.instance());
        row(out, "", "read " + age + " ago, " + (started ? "before its last start, so it may have changed"
                        : stale ? "while it ran, so it may have changed before it stopped" : "before it stopped"),
                Style.EMPTY.fg(stale ? theme.statusWarning() : theme.textFaint()), width, theme);
        return age;
    }

    private static String counts(WorkState.Repo repo) {
        var parts = new ArrayList<String>();
        if (repo.uncommitted() != 0) parts.add(number(repo.uncommitted()) + " uncommitted");
        if (repo.unpushed() != 0) parts.add(number(repo.unpushed()) + " unpushed");
        if (repo.stashes() != 0) parts.add(number(repo.stashes()) + (repo.stashes() == 1 ? " stash" : " stashes"));
        return String.join(", ", parts);
    }

    private static String number(int n) {
        return n < 0 ? "unknown" : Integer.toString(n);
    }

    /** The DONE part; returns the text in it that the clock alone changes, or null. */
    private static String done(List<Line> out, Subject s, int width, TuiTheme theme) {
        var faint = Style.EMPTY.fg(theme.textFaint());
        var dim = Style.EMPTY.fg(theme.textDim());
        var reading = s.reading();
        var summary = reading == null || s.awaits() ? null : reading.summaryOf(s.instance());
        // Only the event log can say an instance with no session was not untouched
        if (summary == null || s.effort() == null && "untouched".equals(summary.from())) {
            row(out, "Done", "reading the sessions" + ColumnFit.ELLIPSIS, faint, width, theme);
            return null;
        }
        if ("untouched".equals(summary.from())) {
            row(out, "Done", "untouched: it has no agent session", faint, width, theme);
            return null;
        }
        var sessions = reading.sessionsOf(s.instance());
        var merge = summary.merged();
        if (summary.sessions() == null) {
            // A stopped instance may still have its last merged summary on the host
            if (merge == null) {
                row(out, "Done", "not read".equals(summary.cell()) ? "not read: the instance is stopped" : OutputFormat.oneLine(summary.cell()),
                        faint, width, theme);
                return null;
            }
        } else if (summary.sessions() == 0) {
            row(out, "Done", OutputFormat.oneLine(summary.cell()), faint, width, theme);
            return null;
        }
        int total = summary.sessions() == null ? merge.total() : summary.sessions();
        var head = (total == 1 ? "1 session" : total + " sessions");
        if (!sessions.sessions().isEmpty()) head += ", " + agentName(sessions.sessions().getFirst().agent());
        row(out, "Done", head, dim, width, theme);
        if (!sessions.otherAgents().isEmpty()) {
            row(out, "", String.join(", ", sessions.otherAgents().stream().map(WorkPreview::agentName).toList())
                    + " not read", Style.EMPTY.fg(theme.statusWarning()), width, theme);
        }
        if (s.merging() > 0) {
            out.add(Line.from(Span.raw("   "), Span.styled(s.spinner() + " merging " + s.merging() + " sessions",
                    Style.EMPTY.fg(theme.statusWarning()))));
            return null;
        }
        if (merge != null) {
            // The model's answer is the guest's text at one remove: one line each, as F3 shows it
            var label = merge.label(s.now(), s.zone());
            paragraph(out, label, dim, width);
            paragraph(out, OutputFormat.oneLine(merge.headline()), Style.EMPTY.bold(), width);
            // The labels F3's details give the same fields
            paragraph(out, "Finished: " + OutputFormat.oneLine(merge.done()), Style.EMPTY, width);
            paragraph(out, "State: " + OutputFormat.oneLine(merge.current()), Style.EMPTY, width);
            paragraph(out, "Pending: " + OutputFormat.oneLine(merge.pending()) + " (inferred)", Style.EMPTY, width);
            return label;
        }
        var newest = sessions.sessions().isEmpty() ? null : sessions.sessions().getFirst();
        if (newest == null || !newest.closingReadable() || newest.closing() == null || newest.closing().isBlank()) {
            var why = newest != null && !newest.closingReadable() ? "closing message not readable" : "no closing message found";
            paragraph(out, why, faint, width);
            return null;
        }
        if (total > 1) paragraph(out, "the newest of " + total + " said:", dim, width);
        for (var line : newest.closing().lines().toList()) {
            if (line.isBlank()) continue;
            paragraph(out, OutputFormat.oneLine(line), Style.EMPTY, width);
        }
        return null;
    }

    /**
     * The last row of a preview that does not all fit: how many lines are below and above what is
     * shown, and the keys that move it, unless {@code keys} is false: while the search bar is open
     * it takes every letter.
     */
    static Line cutLine(int below, int above, boolean keys, TuiTheme theme) {
        var faint = Style.EMPTY.fg(theme.textFaint());
        var says = below > 0
                ? below + (below == 1 ? " more line" : " more lines") + (above > 0 ? ", " + above + " above" : "")
                : above + (above == 1 ? " line above" : " lines above");
        if (!keys) return Line.from(Span.raw(" "), Span.styled(says, faint));
        return Line.from(Span.raw(" "), Span.styled(says, faint),
                Span.styled("   J/K", Style.EMPTY.bold().fg(theme.accent())),
                Span.styled(" Scroll", Style.EMPTY.fg(theme.textDim())));
    }

    /** Text wrapped under the labels' column, from the third cell. */
    private static void paragraph(List<Line> out, String text, Style style, int width) {
        for (var line : wrap(text, width - 4)) out.add(Line.from(Span.raw("   "), Span.styled(line, style)));
    }

    /** A labelled row, its value wrapped under the value's start. */
    private static void row(List<Line> out, String label, String value, Style style, int width, TuiTheme theme) {
        var wrapped = wrap(value, width - LABEL - 1);
        for (int i = 0; i < wrapped.size(); i++) {
            var spans = new ArrayList<Span>(label(i == 0 ? label : "", theme));
            spans.add(Span.styled(wrapped.get(i), style));
            out.add(Line.from(spans));
        }
    }

    private static List<Span> label(String label, TuiTheme theme) {
        var padded = label + " ".repeat(Math.max(0, LABEL - 1 - label.length()));
        return List.of(Span.raw(" "), Span.styled(padded, Style.EMPTY.fg(theme.textFaint())), Span.raw(" "));
    }

    /** {@code text} wrapped to {@code width} cells; a word wider than the line is cut into pieces. */
    static List<String> wrap(String text, int width) {
        var result = new ArrayList<String>();
        if (width <= 0) return result;
        for (var line : ModalRenderer.wrapWords(text, width)) {
            while (CharWidth.of(line) > width) {
                var piece = CharWidth.substringByWidth(line, width);
                if (piece.isEmpty()) break;
                result.add(piece);
                line = line.substring(piece.length());
            }
            result.add(line);
        }
        return result;
    }

    /** The cells {@code line} takes. */
    static int width(Line line) {
        int w = 0;
        for (var span : line.spans()) w += CharWidth.of(span.content());
        return w;
    }
}
