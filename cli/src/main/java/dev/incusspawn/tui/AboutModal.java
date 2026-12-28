package dev.incusspawn.tui;

import dev.incusspawn.BuildInfo;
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

/**
 * The F1 dialog: what this build is and runs on, and the keyboard shortcuts. It owns its scroll
 * position, its keys and its rendering; the {@link Tui} closes it and opens AI Help from it.
 * What it says about the host comes through {@link Source}, so it can be rendered headlessly.
 */
final class AboutModal {

    /** What a key did: nothing the TUI must act on, close the dialog, or open AI Help. */
    enum Outcome { HANDLED, CLOSE, HELP_CHAT }

    /** What the dialog reads about this build and the host: {@link BuildInfo} and the platform. */
    interface Source {
        String version();

        String gitSha();

        String incusClient();

        String incusServer();

        String runtime();

        String kernelInfo();

        boolean isMacOS();
    }

    private final ModalRenderer modal;
    private final TuiTheme theme;
    private final Source source;

    private int infoScrollOffset;
    private List<Line> cachedLines;

    AboutModal(ModalRenderer modal, TuiTheme theme, Source source) {
        this.modal = modal;
        this.theme = theme;
        this.source = source;
    }

    /** Back at the top, as each F1 (or 1) opens it. */
    void open() {
        infoScrollOffset = 0;
        cachedLines = null;
    }

    Outcome handleKey(KeyEvent key) {
        if (key.isKey(KeyCode.ESCAPE) || key.isCtrlC() || key.isKey(KeyCode.F1)) {
            return Outcome.CLOSE;
        }
        if (key.isKey(KeyCode.DOWN) || key.isChar('j')) {
            infoScrollOffset++;
            return Outcome.HANDLED;
        }
        if (key.isKey(KeyCode.UP) || key.isChar('k')) {
            if (infoScrollOffset > 0) infoScrollOffset--;
            return Outcome.HANDLED;
        }
        if (key.isKey(KeyCode.HOME) || key.isChar('g')) {
            infoScrollOffset = 0;
            return Outcome.HANDLED;
        }
        if (key.isKey(KeyCode.END) || key.isChar('G')) {
            infoScrollOffset = Integer.MAX_VALUE;
            return Outcome.HANDLED;
        }
        if (key.isChar('?')) {
            return Outcome.HELP_CHAT;
        }
        return Outcome.HANDLED;
    }

    void render(dev.tamboui.terminal.Frame frame, dev.tamboui.layout.Rect screen) {
        var lines = contentLines();

        // Paragraph does not wrap, and centerRect clamps the width to the screen: so every line stays
        // within 63 columns, what a 70-column pane leaves inside the border beside a scrollbar.
        int width = 76;
        int maxHeight = screen.height() - 2;
        int modalHeight = Math.min(lines.size() + 4, maxHeight);

        var modalArea = ModalRenderer.centerRect(screen, width, modalHeight);
        var block = Block.builder()
                .borders(Borders.ALL).borderType(BorderType.ROUNDED)
                .title(modal.styledTitle(" About incus-spawn ", modal.border()))
                .borderStyle(Style.EMPTY.fg(modal.border()))
                .style(Style.EMPTY.bg(modal.bg()))
                .padding(dev.tamboui.layout.Padding.horizontal(1))
                .build();
        modal.renderBlock(frame, block, modalArea);
        var inner = block.inner(modalArea);

        var rows = Layout.vertical()
                .constraints(Constraint.fill(), Constraint.length(1))
                .split(inner);

        infoScrollOffset = modal.renderScrollableContent(frame, rows.get(0), lines, infoScrollOffset);

        var hintSpans = new ArrayList<Span>();
        modal.addKey(hintSpans, "F1/Esc", "Close");
        modal.addKey(hintSpans, "?", "AI Help");
        frame.renderWidget(Paragraph.from(Line.from(hintSpans)), rows.get(1));
    }

    private List<Line> contentLines() {
        if (cachedLines != null) return cachedLines;
        var info = source;
        var server = info.incusServer();
        var lines = new ArrayList<>(List.of(
                Line.from(List.of(
                        Span.styled("incus-spawn", Style.EMPTY.bold().fg(modal.accent()).bg(modal.bg())),
                        Span.styled(" (isx) ", Style.EMPTY.fg(modal.fg()).bg(modal.bg())),
                        Span.styled(info.version(), Style.EMPTY.fg(theme.statusSuccess()).bg(modal.bg())))),
                Line.styled("Commit " + info.gitSha(),
                        Style.EMPTY.fg(theme.textDim()).bg(modal.bg())),
                Line.styled("Incus  client " + info.incusClient() + ", server " + server,
                        Style.EMPTY.fg(theme.textDim()).bg(modal.bg())),
                Line.styled(info.runtime(),
                        Style.EMPTY.fg(theme.textDim()).bg(modal.bg()))));
        // An Incus that just gave no version is not asked again: this is the UI thread, and a silent socket takes seconds
        var kernelInfo = "unknown".equals(server) ? "" : info.kernelInfo();
        if (!kernelInfo.isEmpty()) {
            var kernelLabel = source.isMacOS() ? "VM     " : "Host   ";
            lines.add(Line.styled(kernelLabel + kernelInfo,
                    Style.EMPTY.fg(theme.textDim()).bg(modal.bg())));
        }
        lines.addAll(List.of(
                Line.styled("", Style.EMPTY),
                Line.styled("Copyright 2026 Sanne Grinovero",
                        Style.EMPTY.fg(modal.fg()).bg(modal.bg())),
                Line.styled("Licensed under the Apache License 2.0",
                        Style.EMPTY.fg(theme.textDim()).bg(modal.bg())),
                Line.styled("github.com/Sanne/incus-spawn",
                        Style.EMPTY.underlined().fg(modal.accent()).bg(modal.bg()))
                        .hyperlink("https://github.com/Sanne/incus-spawn"),
                Line.styled("", Style.EMPTY),
                Line.styled("Isolated Linux instances for coding agents.",
                        Style.EMPTY.fg(modal.fg()).bg(modal.bg())),
                Line.styled("Each instance is a branch of a template, made in a moment.", Style.EMPTY.fg(modal.fg()).bg(modal.bg())),
                Line.styled("It shares the template's storage and keeps only its changes.", Style.EMPTY.fg(modal.fg()).bg(modal.bg())),
                Line.styled("", Style.EMPTY),
                Line.styled("Keyboard shortcuts:", Style.EMPTY.fg(modal.fg()).bg(modal.bg())),
                Line.styled("", Style.EMPTY),
                shortcutRow("Enter", "Default instance action", null, null),
                shortcutRow("?", "AI Help — ask a question", null, null),
                shortcutRow("Tab", "Switch panels", "⇧Tab", "Reverse"),
                shortcutRow("←/→", "Switch view", "h/l", "Same"),
                shortcutRow("F1/1", "This dialog", null, null),
                shortcutRow("F2/2", "Shell into instance", "⇧F2/Alt+2", "Join its task"),
                shortcutRow("n", "Second shell that does not mirror F2's", null, null),
                shortcutRow("F3/3", "View details", null, null),
                shortcutRow("F4/4", "Branch", null, null),
                shortcutRow("F5/5", "Build menu", null, null),
                shortcutRow("Space", "Mark for F5/F7/F8", "Esc", "Clear marks"),
                shortcutRow("F6/6", "Edit name and purpose", null, null),
                shortcutRow("F7/7", "Stop instance", "⇧F7/Alt+7", "Restart"),
                shortcutRow("F8/8", "Destroy", "⇧F8/Alt+8", "Destroy all"),
                shortcutRow("Del", "Destroy", "⇧Del", "Destroy all"),
                shortcutRow("F9/9", "Tool actions", null, null),
                shortcutRow("F10/0", "Quit", null, null),
                shortcutRow("a", "Credential accounts", null, null),
                shortcutRow("p", "Edit the purpose", "o", "Overview"),
                shortcutRow("p", "On the Work tab: show or hide the preview", null, null),
                shortcutRow("J/K", "On the Work tab: scroll the preview", null, null),
                shortcutRow("C", "Clean pool storage", null, null),
                shortcutRow("r", "Refresh", null, null),
                shortcutRow(WarningsModal.KEY, "Warnings", null, null),
                shortcutRow(WorkshopModal.KEY, "Review what workshops proposed", null, null),
                shortcutRow("n", "New template that builds on the selected one", null, null),
                shortcutRow(Tui.WORKSHOP_KEY, "Workshop: improve the selected template", null, null),
                shortcutRow(Tui.NEW_WORKSHOP_KEY, "Workshop: write a new template", null, null),
                shortcutRow("/", "Search / filter", null, null),
                shortcutRow("g/Home", "Jump to top", "G/End", "Jump to bottom"),
                Line.styled("", Style.EMPTY),
                Line.styled("No F-keys? Use the number row instead:", Style.EMPTY.fg(modal.fg()).bg(modal.bg())),
                text("  1–9, 0          stand in for F1–F9, F10  (so 2 = F2, 0 = F10)"),
                text("  Alt+1–9, Alt+0  stand in for ⇧F1–⇧F10    (so Alt+7 = ⇧F7)")));
        if (source.isMacOS()) {
            lines.add(Line.styled("", Style.EMPTY));
            lines.add(Line.styled("macOS shortcuts:", Style.EMPTY.fg(modal.fg()).bg(modal.bg())));
            lines.add(shortcutRow("Fn+←/→", "Home / End", "Fn+↑/↓", "PgUp / PgDn"));
            lines.add(text("Alt is the Option key, once your terminal is set to send it:"));
            lines.add(text("  Terminal.app  Settings > Profiles > Keyboard >"));
            lines.add(text("                \"Use Option as Meta key\""));
            lines.add(text("  iTerm2        Settings > Profiles > Keys > General >"));
            lines.add(text("                Left Option key: Esc+"));
            lines.add(text("  Ghostty       macos-option-as-alt = true in the config"));
        }
        cachedLines = lines;
        return lines;
    }

    private Line text(String text) {
        return Line.styled(text, Style.EMPTY.fg(theme.textDim()).bg(modal.bg()));
    }

    private Line shortcutRow(String key, String desc, String shiftKey, String shiftDesc) {
        var spans = new ArrayList<Span>();
        var keyStr = key != null ? key : "";
        var descStr = desc != null ? desc : "";
        spans.add(Span.styled(String.format("  %-8s", keyStr), Style.EMPTY.bold().fg(modal.accent()).bg(modal.bg())));
        spans.add(Span.styled(String.format("%-26s", descStr), Style.EMPTY.fg(modal.fg()).bg(modal.bg())));
        if (shiftKey != null) {
            spans.add(Span.styled(String.format("%-13s", shiftKey), Style.EMPTY.bold().fg(modal.accent()).bg(modal.bg())));
            spans.add(Span.styled(shiftDesc, Style.EMPTY.fg(modal.fg()).bg(modal.bg())));
        }
        return Line.from(spans);
    }
}
