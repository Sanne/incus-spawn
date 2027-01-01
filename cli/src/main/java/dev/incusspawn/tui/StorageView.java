package dev.incusspawn.tui;

import dev.incusspawn.tui.StorageModel.Breakdown;
import dev.incusspawn.tui.StorageModel.RowKind;
import dev.incusspawn.tui.StorageModel.StorageRow;
import dev.tamboui.layout.Constraint;
import dev.tamboui.layout.Layout;
import dev.tamboui.layout.Rect;
import dev.tamboui.style.Style;
import dev.tamboui.terminal.Frame;
import dev.tamboui.text.CharWidth;
import dev.tamboui.text.Line;
import dev.tamboui.text.Span;
import dev.tamboui.widgets.block.Block;
import dev.tamboui.widgets.block.BorderType;
import dev.tamboui.widgets.block.Borders;
import dev.tamboui.widgets.paragraph.Paragraph;
import dev.tamboui.widgets.scrollbar.Scrollbar;
import dev.tamboui.widgets.scrollbar.ScrollbarOrientation;
import dev.tamboui.widgets.scrollbar.ScrollbarState;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import static dev.incusspawn.tui.UsageFormat.diskCell;
import static dev.incusspawn.tui.UsageFormat.gibShort;

/**
 * The TUI's Storage tab: renders the copy-on-write lineage tree (templates, instances, failed
 * builds, orphaned subvolumes and ghost parents), pool-level caches/images/reserve/overhead, and
 * host caches ({@code ~/.cache/incus-spawn/}) in a single scrollable view sized with
 * {@link ColumnFit}.
 */
final class StorageView {

    private static final int CURSOR_WIDTH = 2;

    private Breakdown breakdown = Breakdown.EMPTY;
    private int selectedIndex = -1;
    private int scrollOffset = 0;

    Breakdown breakdown() {
        return breakdown;
    }

    /**
     * Publish a freshly scanned breakdown. The cursor stays on its row, or when that is gone moves to
     * the nearest one still listed, below it first, as in the instance table.
     */
    void update(Breakdown next) {
        var before = breakdown.rows();
        int at = selectedIndex;
        breakdown = next != null ? next : Breakdown.EMPTY;
        var indexById = new HashMap<String, Integer>();
        for (int i = 0; i < breakdown.rows().size(); i++) {
            if (breakdown.rows().get(i).selectable()) indexById.put(breakdown.rows().get(i).id(), i);
        }
        Integer match = null;
        if (at >= 0) {
            for (int i = at; i < before.size() && match == null; i++) match = indexById.get(before.get(i).id());
            for (int i = at - 1; i >= 0 && match == null; i--) match = indexById.get(before.get(i).id());
        }
        selectedIndex = match != null ? match : firstSelectable();
    }

    StorageRow selectedRow() {
        var rows = breakdown.rows();
        if (selectedIndex < 0 || selectedIndex >= rows.size()) return null;
        var row = rows.get(selectedIndex);
        return row.selectable() ? row : null;
    }

    void move(int delta) {
        var rows = breakdown.rows();
        if (rows.isEmpty()) return;
        int cur = selectedIndex;
        if (cur < 0) {
            selectedIndex = delta >= 0 ? firstSelectable() : lastSelectable();
            return;
        }
        int step = delta >= 0 ? 1 : -1;
        int remaining = Math.abs(delta);
        int candidate = cur;
        int lastGood = cur;
        while (remaining > 0) {
            candidate += step;
            if (candidate < 0 || candidate >= rows.size()) break;
            if (rows.get(candidate).selectable()) {
                lastGood = candidate;
                remaining--;
            }
        }
        selectedIndex = lastGood;
    }

    void selectFirst() {
        selectedIndex = firstSelectable();
    }

    void selectLast() {
        selectedIndex = lastSelectable();
    }

    private int firstSelectable() {
        var rows = breakdown.rows();
        for (int i = 0; i < rows.size(); i++) if (rows.get(i).selectable()) return i;
        return -1;
    }

    private int lastSelectable() {
        var rows = breakdown.rows();
        for (int i = rows.size() - 1; i >= 0; i--) if (rows.get(i).selectable()) return i;
        return -1;
    }

    /** Render the Storage panel into {@code area}. */
    void render(Frame frame, Rect area, TuiTheme theme, Motion motion, boolean scanning) {
        if (area.width() <= 0 || area.height() <= 0) return;

        var title = panelTitle(scanning, motion);
        var block = Block.builder()
                .borders(java.util.EnumSet.of(Borders.TOP)).borderType(BorderType.PLAIN)
                .borderStyle(Style.EMPTY.fg(theme.panelBorderUnfocused()))
                .padding(dev.tamboui.layout.Padding.horizontal(1)).build();
        frame.renderWidget(block, area);
        frame.buffer().setLine(area.left(), area.top(), Line.from(
                Span.styled(title, Style.EMPTY.bold().fg(theme.accent()))), area.width());
        if (scanning) {
            int spinX = area.left() + 1;
            if (spinX < area.right()) {
                var cell = frame.buffer().get(spinX, area.top());
                frame.buffer().set(spinX, area.top(), cell.style(Style.EMPTY.fg(theme.statusWarning())));
            }
        }

        var inner = block.inner(area);
        if (inner.width() <= CURSOR_WIDTH || inner.height() < 2) return;

        var rows = breakdown.rows();
        if (rows.isEmpty()) {
            var msg = scanning ? "Scanning storage pool and host caches…" : "No storage data yet — press r to scan.";
            frame.renderWidget(Paragraph.from(Line.styled("  " + msg, Style.EMPTY.fg(theme.textDim()))), inner);
            return;
        }

        int visibleRows = Math.max(1, inner.height() - 1);
        boolean needsScroll = rows.size() > visibleRows;
        Rect contentArea;
        Rect scrollArea = null;
        if (needsScroll) {
            var parts = Layout.horizontal().constraints(Constraint.fill(), Constraint.length(1)).split(inner);
            contentArea = parts.get(0);
            scrollArea = parts.get(1);
        } else {
            contentArea = inner;
        }

        int tableWidth = Math.max(1, contentArea.width() - CURSOR_WIDTH - 1);
        var cols = columns(rows);
        int[] widths = ColumnFit.widths(cols, tableWidth);

        // Column header row
        var headerArea = new Rect(contentArea.left(), contentArea.top(), contentArea.width(), 1);
        renderHeaderRow(frame, headerArea, widths, theme);

        // Keep selected row inside viewport
        if (selectedIndex >= 0) {
            // The cursor cannot reach the notes above the first row and below the last: they come into view with it
            int top = selectedIndex == firstSelectable() ? 0 : selectedIndex;
            int bottom = selectedIndex == lastSelectable() ? rows.size() - 1 : selectedIndex;
            if (bottom >= scrollOffset + visibleRows) scrollOffset = bottom - visibleRows + 1;
            if (top < scrollOffset) scrollOffset = top;
            // In a panel too short for both, the cursor's own row wins
            if (selectedIndex < scrollOffset) scrollOffset = selectedIndex;
            if (selectedIndex >= scrollOffset + visibleRows) scrollOffset = selectedIndex - visibleRows + 1;
        }
        int maxOffset = Math.max(0, rows.size() - visibleRows);
        scrollOffset = Math.max(0, Math.min(scrollOffset, maxOffset));

        // Data rows
        for (int i = 0; i < visibleRows; i++) {
            int rowIdx = scrollOffset + i;
            if (rowIdx >= rows.size()) break;
            var rowArea = new Rect(contentArea.left(), contentArea.top() + 1 + i, contentArea.width(), 1);
            var row = rows.get(rowIdx);
            boolean selected = rowIdx == selectedIndex && row.selectable();
            if (row.kind() == RowKind.SECTION) {
                renderSectionDivider(frame, rowArea, row.name(), theme);
            } else {
                renderDataRow(frame, rowArea, row, widths, selected, theme);
            }
        }

        if (needsScroll && scrollArea != null) {
            var barArea = new Rect(scrollArea.left(), scrollArea.top() + 1, 1, visibleRows);
            var state = new ScrollbarState(rows.size()).viewportContentLength(visibleRows).position(scrollOffset);
            frame.renderStatefulWidget(Scrollbar.builder()
                    .orientation(ScrollbarOrientation.VERTICAL_RIGHT)
                    .thumbStyle(Style.EMPTY.fg(theme.textDim()))
                    .trackStyle(Style.EMPTY.fg(theme.panelBorderUnfocused()))
                    .build(), barArea, state);
        }
    }

    private String panelTitle(boolean scanning, Motion motion) {
        var prefix = scanning ? " " + motion.spinner() + " " : " ";
        var pool = breakdown.poolName();
        var base = pool != null ? "Storage pool (" + pool + ")" : "Storage";
        var usage = breakdown.poolUsage();
        if (scanning) return prefix + base + "  scanning… ";
        if (usage != null && usage.totalBytes() > 0) {
            return prefix + base + "  " + gibShort(usage.usedBytes()) + " / " + gibShort(usage.totalBytes())
                    + " (" + usage.percent() + "%) ";
        }
        return prefix + base + " ";
    }

    private static List<ColumnFit.Column> columns(List<StorageRow> rows) {
        int itemNat = 4;
        int diskNat = 4;
        int noteNat = 4;
        for (var r : rows) {
            if (r.kind() == RowKind.SECTION) continue;
            itemNat = Math.max(itemNat, CharWidth.of(r.itemText()));
            diskNat = Math.max(diskNat, CharWidth.of(r.formattedSize()));
            noteNat = Math.max(noteNat, CharWidth.of(r.note()));
        }
        return List.of(
                new ColumnFit.Column("ITEM", 18, itemNat, 2, false),
                new ColumnFit.Column("DISK", 6, diskNat, 0, false),
                new ColumnFit.Column("NOTE", 10, noteNat, 1, true));
    }

    private static void renderHeaderRow(Frame frame, Rect area, int[] widths, TuiTheme theme) {
        var style = Style.EMPTY.fg(theme.textFaint());
        var item = padRight(truncate("ITEM", widths[0]), widths[0]);
        var disk = padLeft(truncate("DISK", widths[1]), widths[1]);
        var note = truncate("NOTE", widths[2]);
        var line = Line.from(
                Span.styled("  ", style),
                Span.styled(item, style),
                Span.styled(" ", style),
                Span.styled(disk, style),
                Span.styled("  ", style),
                Span.styled(note, style));
        frame.renderWidget(Paragraph.from(line), area);
    }

    private static void renderSectionDivider(Frame frame, Rect area, String title, TuiTheme theme) {
        int ruleLeft = Math.min(2, area.width());
        var label = truncate(" " + title + " ", Math.max(0, area.width() - ruleLeft));
        int ruleRight = Math.max(0, area.width() - ruleLeft - CharWidth.of(label));
        var ruleStyle = Style.EMPTY.fg(theme.panelBorderUnfocused());
        var line = Line.from(
                Span.styled("─".repeat(ruleLeft), ruleStyle),
                Span.styled(label, Style.EMPTY.fg(theme.textDim())),
                Span.styled("─".repeat(ruleRight), ruleStyle));
        frame.renderWidget(Paragraph.from(line), area);
    }

    private static void renderDataRow(Frame frame, Rect area, StorageRow row, int[] widths,
                                      boolean selected, TuiTheme theme) {
        var bg = selected ? theme.highlightBg() : dev.tamboui.style.Color.RESET;
        if (selected) frame.buffer().setStyle(area, Style.EMPTY.bg(bg));

        var spans = new ArrayList<Span>();
        spans.add(selected
                ? Span.styled(Glyphs.CURSOR + " ", Style.EMPTY.bold().fg(theme.accent()).bg(bg))
                : Span.styled("  ", Style.EMPTY.bg(bg)));

        // Column 0: tree prefix + glyph + name (truncated to widths[0], padded to widths[0])
        appendItemSpans(spans, row, widths[0], selected, bg, theme);
        spans.add(Span.styled(" ", Style.EMPTY.bg(bg)));

        // Column 1: right-aligned DISK size
        var sizeStr = padLeft(truncate(row.formattedSize(), widths[1]), widths[1]);
        var sizeFg = sizeColor(row, selected, theme);
        spans.add(Span.styled(sizeStr, sizeFg != null
                ? Style.EMPTY.fg(sizeFg).bg(bg)
                : Style.EMPTY.bg(bg)));
        spans.add(Span.styled("  ", Style.EMPTY.bg(bg)));

        // Column 2: NOTE
        var noteStr = truncate(row.note(), widths[2]);
        var noteStyle = row.warn()
                ? Style.EMPTY.fg(theme.statusWarning()).bg(bg)
                : Style.EMPTY.fg(theme.textDim()).bg(bg);
        spans.add(Span.styled(noteStr, noteStyle));

        frame.renderWidget(Paragraph.from(Line.from(spans)), area);
    }

    private static void appendItemSpans(List<Span> spans, StorageRow row, int maxWidth,
                                        boolean selected, dev.tamboui.style.Color bg, TuiTheme theme) {
        int remaining = maxWidth;
        var tree = row.treePrefix();
        if (!tree.isEmpty()) {
            var cut = truncate(tree, remaining);
            spans.add(Span.styled(cut, Style.EMPTY.fg(theme.panelBorderUnfocused()).bg(bg)));
            remaining -= CharWidth.of(cut);
        }
        if (!row.glyph().isEmpty() && remaining > 0) {
            var g = row.glyph() + (remaining > 1 ? " " : "");
            var cut = truncate(g, remaining);
            var glyphStyle = glyphStyle(row, bg, theme);
            spans.add(Span.styled(cut, glyphStyle));
            remaining -= CharWidth.of(cut);
        }
        if (remaining > 0) {
            var cut = truncate(row.name(), remaining);
            var nameStyle = nameStyle(row, selected, bg, theme);
            spans.add(Span.styled(cut, nameStyle));
            remaining -= CharWidth.of(cut);
        }
        if (remaining > 0) {
            spans.add(Span.styled(" ".repeat(remaining), Style.EMPTY.bg(bg)));
        }
    }

    private static Style glyphStyle(StorageRow row, dev.tamboui.style.Color bg, TuiTheme theme) {
        return switch (row.kind()) {
            case INSTANCE -> Style.EMPTY.fg(row.running() ? theme.statusRunning() : theme.textDim()).bg(bg);
            case GHOST, ORPHAN, PENDING_CLEANUP -> Style.EMPTY.fg(theme.statusWarning()).bg(bg);
            case FAILED_BUILD -> Style.EMPTY.fg(theme.statusFailure()).bg(bg);
            default -> Style.EMPTY.fg(theme.textDim()).bg(bg);
        };
    }

    private static Style nameStyle(StorageRow row, boolean selected, dev.tamboui.style.Color bg, TuiTheme theme) {
        var base = switch (row.kind()) {
            case GHOST, RESERVE, OVERHEAD, SNAPSHOTS, OTHER_INSTANCE, EMPTY_NOTE ->
                    Style.EMPTY.fg(theme.textDim()).bg(bg);
            case ORPHAN, FAILED_BUILD -> Style.EMPTY.fg(theme.statusWarning()).bg(bg);
            default -> selected ? Style.EMPTY.fg(theme.highlightFg()).bg(bg) : Style.EMPTY.bg(bg);
        };
        return selected ? base.bold() : base;
    }

    private static dev.tamboui.style.Color sizeColor(StorageRow row, boolean selected, TuiTheme theme) {
        if (row.diskBytes() < 0) return theme.textFaint();
        if (row.kind() == RowKind.GHOST || row.kind() == RowKind.ORPHAN || row.kind() == RowKind.FAILED_BUILD) {
            return theme.statusWarning();
        }
        if (row.kind() == RowKind.RESERVE || row.kind() == RowKind.OVERHEAD || row.kind() == RowKind.OTHER_INSTANCE) {
            return theme.textDim();
        }
        return selected ? theme.highlightFg() : null;
    }

    /** Whether {@code row} can be cleaned or destroyed from the Storage tab with F8. */
    static boolean isActionableDestroy(StorageRow row) {
        if (row == null) return false;
        return switch (row.kind()) {
            case TEMPLATE, INSTANCE, FAILED_BUILD -> row.targetName() != null;
            case GHOST -> !row.destroyNames().isEmpty();
            case UNUSED_IMAGES, BASE_IMAGES, DNF_CACHE -> true;
            case HOST_CACHE_ROOT, HOST_CACHE_DIR -> row.cachePath() != null;
            default -> false;
        };
    }

    /** Whether {@code row} is a cleanable cache/image bucket (cleaned via F8 or Enter). */
    static boolean isCleanableBucket(StorageRow row) {
        if (row == null) return false;
        return switch (row.kind()) {
            case UNUSED_IMAGES, BASE_IMAGES, DNF_CACHE -> true;
            case HOST_CACHE_ROOT, HOST_CACHE_DIR -> row.cachePath() != null;
            default -> false;
        };
    }

    /** Why F8 destroys nothing on a ghost: what would still hold it. */
    static String keptByText(StorageRow row) {
        return "Kept by " + row.keptBy() + ": destroying instances here would not free it";
    }

    /** Context line describing the selected Storage row and the key that acts on it. */
    Line buildContextLine(TuiTheme theme) {
        var row = selectedRow();
        var bg = theme.contextBg();
        if (row == null) {
            return Line.styled(" Press r to refresh storage breakdown, or c for Pool cleanup",
                    Style.EMPTY.fg(theme.contextSecondaryFg()).bg(bg));
        }
        var spans = new ArrayList<Span>();
        spans.add(Span.styled(" " + row.name(), Style.EMPTY.bold().fg(theme.contextPrimaryFg()).bg(bg)));
        switch (row.kind()) {
            case GHOST -> {
                if (!row.destroyNames().isEmpty()) {
                    int n = row.destroyNames().size();
                    spans.add(Span.styled("  F8", Style.EMPTY.bold().fg(theme.contextAccentFg()).bg(bg)));
                    var reclaim = row.totalReclaimBytes() > 0 ? " (" + diskCell(row.totalReclaimBytes()) + ")" : "";
                    spans.add(Span.styled(" Destroy " + n + (n == 1 ? " instance" : " instances") + reclaim,
                            Style.EMPTY.fg(theme.contextSecondaryFg()).bg(bg)));
                } else {
                    spans.add(Span.styled("  " + keptByText(row), Style.EMPTY.fg(theme.contextSecondaryFg()).bg(bg)));
                }
            }
            case ORPHAN -> spans.add(Span.styled("  Not in Incus — run 'isx doctor' to remove",
                    Style.EMPTY.fg(theme.statusWarning()).bg(bg)));
            case UNUSED_IMAGES, BASE_IMAGES, DNF_CACHE, HOST_CACHE_ROOT, HOST_CACHE_DIR -> {
                if (row.cachePath() != null || row.kind() != RowKind.HOST_CACHE_DIR) {
                    spans.add(Span.styled("  F8", Style.EMPTY.bold().fg(theme.contextAccentFg()).bg(bg)));
                    spans.add(Span.styled(" Clean", Style.EMPTY.fg(theme.contextSecondaryFg()).bg(bg)));
                } else {
                    spans.add(Span.styled("  Clean from ~/.cache/incus-spawn",
                            Style.EMPTY.fg(theme.contextSecondaryFg()).bg(bg)));
                }
            }
            default -> {
                if (!row.note().isEmpty()) {
                    spans.add(Span.styled("  " + row.note(), Style.EMPTY.fg(theme.contextSecondaryFg()).bg(bg)));
                }
            }
        }
        spans.add(Span.styled("  c", Style.EMPTY.bold().fg(theme.contextAccentFg()).bg(bg)));
        spans.add(Span.styled(" Pool cleanup", Style.EMPTY.fg(theme.contextSecondaryFg()).bg(bg)));
        return Line.from(spans);
    }

    private static String truncate(String text, int maxWidth) {
        if (text == null || maxWidth <= 0) return "";
        if (CharWidth.of(text) <= maxWidth) return text;
        if (maxWidth == 1) return ColumnFit.ELLIPSIS;
        var sb = new StringBuilder();
        int width = 0;
        int limit = maxWidth - 1;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            int w = CharWidth.of(cp);
            if (width + w > limit) break;
            sb.appendCodePoint(cp);
            width += w;
            i += Character.charCount(cp);
        }
        return sb + ColumnFit.ELLIPSIS;
    }

    private static String padRight(String s, int width) {
        int pad = width - CharWidth.of(s);
        return pad > 0 ? s + " ".repeat(pad) : s;
    }

    private static String padLeft(String s, int width) {
        int pad = width - CharWidth.of(s);
        return pad > 0 ? " ".repeat(pad) + s : s;
    }
}
