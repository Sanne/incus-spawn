package dev.incusspawn.util;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * What a command's report is laid out with: the {@code table} format of a query command, and any
 * other answer that is a list of things rather than a sequence of steps ({@link BuildOutput} is
 * for those). Every such command builds its lines here, so the rules of design/terminal.md
 * "Reports" hold in one place and a change to them reaches every command.
 *
 * <p>Nothing here prints by itself: a {@link Table} gives its lines, or prints them to the
 * stream the command hands it, which is {@link BuildOutput#results()}.
 */
public final class Report {

    private Report() {}

    /** The width a report is laid out for where there is no terminal to ask (a pipe, a pager, a log). */
    public static final int FALLBACK_WIDTH = 100;

    /** A report this narrow fits every terminal, so its width is never asked for. */
    static final int ALWAYS_FITS = 80;

    /** The least of a last column worth keeping: narrower than this, a line wraps instead of being cut. */
    private static final int LEAST_CUT = 12;

    /** What a piece of a report is, which decides its colour and weight. The names are the TUI's roles. */
    public enum Tone {
        /** What is read first: the terminal's own foreground. */
        TEXT(""),
        /** The one thing a line is about. */
        STRONG(BuildOutput.BOLD),
        /** A header, a label, a count, an explanation. */
        QUIET(BuildOutput.DIM),
        /** Running, done, enough. */
        GOOD(BuildOutput.GREEN),
        /** Something to look at. */
        CAUTION(BuildOutput.YELLOW),
        /** A failure. */
        BAD(BuildOutput.RED);

        private final String style;

        Tone(String style) {
            this.style = style;
        }
    }

    /** A table cell with a tone. A cell given as anything else is {@link Tone#TEXT}. */
    public record Cell(String text, Tone tone) {}

    public static Cell cell(Object text, Tone tone) {
        return new Cell(String.valueOf(text), tone);
    }

    /** {@code text} in {@code tone} on an ANSI terminal, unchanged elsewhere, so nothing is said by colour alone. */
    public static String styled(Tone tone, String text) {
        return tone == Tone.TEXT || text.isEmpty() ? text : BuildOutput.styled(tone.style, text);
    }

    /**
     * A table's header row: a band a little apart from the terminal's background, on an ANSI
     * terminal. It sets the text's colour with the background's, so a wrong guess of the theme
     * gives a band that is louder than meant and still read. The Linux console has no grey ramp,
     * so there the header is bold.
     */
    static String band(String text, boolean dark) {
        if ("linux".equals(System.getenv("TERM"))) return styled(Tone.STRONG, text);
        return BuildOutput.styled(dark ? BuildOutput.BAND_ON_DARK : BuildOutput.BAND_ON_LIGHT, text);
    }

    /** Asks the terminal whether its background is dark; null when it does not say. Set by the CLI, which has aesh. */
    private static volatile Supplier<Boolean> themeProbe = () -> null;
    /** What {@link #themeProbe} answered, asked once a process: {@code Optional.empty()} is "did not say". */
    private static volatile java.util.Optional<Boolean> probed;

    /** The probe {@link #darkTerminal} asks the terminal with. {@code common} has no terminal library, so its user gives one. */
    public static void themeProbe(Supplier<Boolean> probe) {
        themeProbe = probe;
        probed = null;
    }

    /**
     * Whether the terminal's background is dark. {@code ISX_THEME} decides when set, as for the
     * TUI. Otherwise the terminal is asked, once a process and only when a header is drawn on an
     * ANSI terminal; one that does not answer is read from {@code COLORFGBG}, and taken for dark
     * when that is not set either.
     */
    static boolean darkTerminal() {
        var isxTheme = System.getenv("ISX_THEME");
        if (isxTheme == null || isxTheme.isBlank()) {
            var answer = probed;
            if (answer == null) {
                Boolean dark = null;
                try {
                    dark = themeProbe.get();
                } catch (RuntimeException ignored) {
                    // A terminal that cannot be asked is one that did not say
                }
                probed = answer = java.util.Optional.ofNullable(dark);
            }
            if (answer.isPresent()) return answer.get();
        }
        return darkTerminal(isxTheme, System.getenv("COLORFGBG"));
    }

    static boolean darkTerminal(String isxTheme, String colorFgBg) {
        if (isxTheme != null && !isxTheme.isBlank()) return !"light".equalsIgnoreCase(isxTheme.strip());
        if (colorFgBg != null) {
            var background = colorFgBg.substring(colorFgBg.lastIndexOf(';') + 1).strip();
            // The ANSI colours 7 and 9 to 15 are the light ones
            if (background.equals("7") || background.length() == 2 && background.charAt(0) == '1') return false;
            if (background.equals("9")) return false;
        }
        return true;
    }

    /** The title of a block of a report, such as one credential's accounts. */
    public static String heading(String text) {
        return styled(Tone.STRONG, OutputFormat.oneLine(text));
    }

    /** {@code 1 instance}, {@code 30 instances}: a count with its noun, for a list too long to be worth naming. */
    public static String count(long n, String noun) {
        return count(n, noun, noun + "s");
    }

    public static String count(long n, String singular, String plural) {
        return n + " " + (n == 1 ? singular : plural);
    }

    /** Whether the report is read on a terminal, whose width then bounds it. */
    public static boolean onTerminal() {
        return TerminalProgress.isTerminal();
    }

    /** The terminal's columns, or {@link #FALLBACK_WIDTH} where there is none. Asking costs a process, so ask once. */
    public static int width() {
        return onTerminal() ? TerminalProgress.terminalWidth() : FALLBACK_WIDTH;
    }

    /** {@link #width()}, asked at most once and only if needed: for a report of several tables. */
    public static IntSupplier widthOnce() {
        var known = new int[1];
        return () -> known[0] != 0 ? known[0] : (known[0] = width());
    }

    /**
     * {@code items} as a comma-separated list after {@code label}, broken between items to fit
     * {@code width}. Every line starts at {@code indent}, and the lines after the first continue
     * under the first item, so the label stands out.
     */
    public static List<String> wrap(String label, Collection<String> items, int indent, int width) {
        return wrap(label, items, Tone.TEXT, indent, width);
    }

    /**
     * {@link #wrap(String, Collection, int, int)} with {@code itemTone} on the items themselves,
     * keeping {@code label} in {@link Tone#QUIET}.
     */
    public static List<String> wrap(String label, Collection<String> items, Tone itemTone, int indent, int width) {
        var lead = label.isEmpty() ? "" : label + " ";
        var first = " ".repeat(indent) + styled(Tone.QUIET, lead);
        var hang = " ".repeat(indent + length(lead));
        var lines = new ArrayList<String>();
        var line = new StringBuilder();
        int start = indent + length(lead);
        int col = start;
        var it = items.iterator();
        while (it.hasNext()) {
            var item = OutputFormat.oneLine(it.next());
            var chunk = it.hasNext() ? item + "," : item;
            if (col > start && col + 1 + length(chunk) > width) {
                lines.add((lines.isEmpty() ? first : hang) + styled(itemTone, line.toString()));
                line.setLength(0);
                col = start;
            }
            if (col > start) {
                line.append(' ');
                col++;
            }
            line.append(chunk);
            col += length(chunk);
        }
        if (!line.isEmpty() || lines.isEmpty()) {
            lines.add((lines.isEmpty() ? first : hang) + styled(itemTone, line.toString()));
        }
        return lines;
    }

    /**
     * A table with these column headers, written in upper case. Every table carries at least one
     * header so every listing command shares the banded header rule of design/terminal.md "Reports".
     */
    public static Table table(String firstHeader, String... moreHeaders) {
        var headers = new String[1 + moreHeaders.length];
        headers[0] = firstHeader;
        System.arraycopy(moreHeaders, 0, headers, 1, moreHeaders.length);
        for (var header : headers) {
            if (header == null || header.isBlank()) {
                throw new IllegalArgumentException("Table header must not be blank");
            }
        }
        return new Table(headers);
    }

    /** Key-value fields or aligned label-value rows, such as status reports and single-item details. */
    public static Fields fields() {
        return new Fields();
    }

    /** The columns {@code text} takes on a terminal, counting each code point as one. */
    static int length(String text) {
        return text.codePointCount(0, text.length());
    }

    private static Cell toCell(Object value) {
        var c = value instanceof Cell cell ? cell : new Cell(value == null ? "" : value.toString(), Tone.TEXT);
        return new Cell(OutputFormat.oneLine(c.text()), c.tone());
    }

    private static List<String> wrapProse(String text, int maxWidth) {
        var safe = OutputFormat.oneLine(text).strip();
        if (safe.isEmpty()) return List.of("");
        if (length(safe) <= maxWidth || maxWidth < LEAST_CUT) return List.of(safe);
        var out = new ArrayList<String>();
        var line = new StringBuilder();
        int col = 0;
        for (var word : safe.split(" ")) {
            if (word.isEmpty()) continue;
            int w = length(word);
            if (col > 0 && col + 1 + w > maxWidth) {
                out.add(line.toString());
                line.setLength(0);
                col = 0;
            }
            if (col > 0) {
                line.append(' ');
                col++;
            }
            line.append(word);
            col += w;
        }
        if (!line.isEmpty()) out.add(line.toString());
        return out;
    }

    private static String cut(String text, int width) {
        if (length(text) <= width) return text;
        return text.substring(0, text.offsetByCodePoints(0, Math.max(0, width - 1))) + "…";
    }

    /**
     * Rows under headers, each column as wide as its widest cell. The rules it holds: the header
     * is a {@link Report#band} and no rule is drawn under it, columns are two spaces apart, the last column is not
     * padded, every cell is one line that cannot drive the terminal ({@link OutputFormat#oneLine}),
     * and on a terminal the last column is cut to its width.
     */
    public static final class Table {
        private final String[] headers;
        private final List<Line> lines = new ArrayList<>();
        private final Set<Integer> right = new HashSet<>();
        private final Set<Integer> optional = new HashSet<>();
        private int indent;
        private final int columns;
        private int detailColumn = 1;

        /** A row of cells, or the lines of detail under the row before it. */
        private record Line(Cell[] cells, String label, List<String> items, Tone tone) {}

        private Table(String[] headers) {
            this.headers = headers;
            this.columns = headers.length;
        }

        /** Spaces before every line, for a table under a {@link Report#heading}. */
        public Table indent(int spaces) {
            this.indent = spaces;
            return this;
        }

        /** These columns hold numbers, so their cells and headers end at the same column. */
        public Table right(String... headerNames) {
            for (var name : headerNames) right.add(column(name));
            return this;
        }

        /** These columns are left out when no row has a value in them (an empty cell or {@code -}). */
        public Table optional(String... headerNames) {
            for (var name : headerNames) optional.add(column(name));
            return this;
        }

        private int column(String header) {
            int i = Arrays.asList(headers).indexOf(header);
            if (i < 0) throw new IllegalArgumentException("No column " + header);
            return i;
        }

        /** A row: a {@link Cell}, or anything else as plain text; {@code null} is an empty cell. */
        public Table row(Object... cells) {
            if (cells.length > headers.length) {
                throw new IllegalArgumentException("Row has " + cells.length + " cells for " + headers.length + " headers");
            }
            var row = new Cell[cells.length];
            for (int i = 0; i < cells.length; i++) row[i] = toCell(cells[i]);
            lines.add(new Line(row, null, null, Tone.TEXT));
            return this;
        }

        /**
         * A list that belongs to the row above, such as the instances pinned to an account: after
         * {@code label}, wrapped to the report's width, under the column {@link #detailUnder} names.
         * When {@link #detailUnder} is the last column and the row above left it empty, the first
         * detail begins inline on that row instead of floating below empty space.
         */
        public Table detail(String label, Collection<String> items) {
            return detail(Tone.TEXT, label, items);
        }

        /** {@link #detail(String, Collection)} with {@code tone} on the items. */
        public Table detail(Tone tone, String label, Collection<String> items) {
            lines.add(new Line(null, label, List.copyOf(items), tone));
            return this;
        }

        /** A single detail line under the row above, in {@code tone}. */
        public Table detail(Tone tone, String text) {
            return detail(tone, "", List.of(text));
        }

        /** The column a {@link #detail} list starts under, named by its header. */
        public Table detailUnder(String header) {
            this.detailColumn = column(header);
            return this;
        }

        public boolean isEmpty() {
            return lines.isEmpty();
        }

        /** The table for a report read where {@link Report#width()} says. */
        public List<String> lines() {
            return lines(Report::width, onTerminal());
        }

        /**
         * The table's lines. {@code width} is asked only when a line is longer than every terminal
         * is wide. A detail list is wrapped to it, and with {@code cut} a row's last column is cut
         * to it; without, a row is as long as its cells, for a pipe that greps it.
         */
        public List<String> lines(IntSupplier width, boolean cut) {
            boolean hasDetails = lines.stream().anyMatch(l -> l.cells() == null);
            var shown = new ArrayList<Integer>();
            for (int c = 0; c < columns; c++) {
                // Keep a column with detail lines attached even when every row left its cell empty
                boolean keep = !optional.contains(c) || hasValue(c) || (hasDetails && c == detailColumn);
                if (keep) shown.add(c);
            }
            var widths = new int[columns];
            for (int c : shown) widths[c] = length(headers[c]);
            for (var line : lines) {
                if (line.cells() == null) continue;
                for (int c : shown) {
                    if (c < line.cells().length) widths[c] = Math.max(widths[c], length(line.cells()[c].text()));
                }
            }
            int detailIndent = indent;
            for (int c : shown) {
                if (c < detailColumn) detailIndent += widths[c] + 2;
            }

            int natural = 0;
            for (var line : lines) {
                natural = Math.max(natural, line.cells() != null
                        ? rowLength(line.cells(), shown, widths)
                        : detailIndent + (line.label().isEmpty() ? 0 : length(line.label()) + 1)
                                + String.join(", ", line.items()).length());
            }
            int limit = natural <= ALWAYS_FITS ? natural : Math.max(width.getAsInt(), 40);

            boolean inlineCapable = !shown.isEmpty() && detailColumn == shown.getLast();
            var body = new ArrayList<String>();
            int maxBodyWidth = 0;
            for (int i = 0; i < lines.size(); i++) {
                var line = lines.get(i);
                if (line.cells() != null) {
                    boolean inlineNext = inlineCapable && i + 1 < lines.size()
                            && lines.get(i + 1).cells() == null
                            && isEmptyCell(line.cells(), detailColumn);
                    if (inlineNext) {
                        var next = lines.get(++i);
                        var prefix = renderPrefix(line.cells(), shown, widths, detailColumn);
                        var wrapped = wrap(next.label(), next.items(), next.tone(), detailIndent, limit);
                        var combined = prefix + wrapped.getFirst().substring(detailIndent);
                        body.add(combined);
                        maxBodyWidth = Math.max(maxBodyWidth, length(BuildOutput.stripAnsi(combined)));
                        for (int j = 1; j < wrapped.size(); j++) {
                            body.add(wrapped.get(j));
                            maxBodyWidth = Math.max(maxBodyWidth, length(BuildOutput.stripAnsi(wrapped.get(j))));
                        }
                    } else {
                        var rendered = render(line.cells(), shown, widths, cut ? limit : Integer.MAX_VALUE);
                        body.add(rendered);
                        maxBodyWidth = Math.max(maxBodyWidth, length(BuildOutput.stripAnsi(rendered)));
                    }
                } else {
                    for (var wrapped : wrap(line.label(), line.items(), line.tone(), detailIndent, limit)) {
                        body.add(wrapped);
                        maxBodyWidth = Math.max(maxBodyWidth, length(BuildOutput.stripAnsi(wrapped)));
                    }
                }
            }

            var out = new ArrayList<String>(body.size() + 1);
            var header = new Cell[headers.length];
            for (int c = 0; c < headers.length; c++) header[c] = new Cell(headers[c], Tone.TEXT);
            var text = render(header, shown, widths, Integer.MAX_VALUE);
            // The band ends where the widest row does, or where the terminal does if that is sooner
            int end = !BuildOutput.ansi() ? length(text) : Math.max(length(text), cut ? Math.min(maxBodyWidth, limit) : maxBodyWidth);
            out.add(" ".repeat(indent) + band(text.substring(indent) + " ".repeat(end - length(text)),
                    BuildOutput.ansi() && darkTerminal()));
            out.addAll(body);
            return out;
        }

        /** Prints {@link #lines()} to {@code out}, a command's {@link BuildOutput#results()}. */
        public void print(PrintStream out) {
            lines().forEach(out::println);
        }

        private boolean hasValue(int column) {
            return lines.stream().anyMatch(l -> l.cells() != null && column < l.cells().length
                    && !l.cells()[column].text().isEmpty() && !l.cells()[column].text().equals("-"));
        }

        private static boolean isEmptyCell(Cell[] cells, int column) {
            return column >= cells.length || cells[column].text().isEmpty();
        }

        private int rowLength(Cell[] cells, List<Integer> shown, int[] widths) {
            int last = lastFilled(cells, shown);
            int length = indent;
            for (int c : shown) {
                if (c > last) break;
                boolean padded = c != last || right.contains(c);
                length += (c == shown.getFirst() ? 0 : 2) + (padded ? widths[c] : length(cells[c].text()));
            }
            return length;
        }

        private static int lastFilled(Cell[] cells, List<Integer> shown) {
            int last = -1;
            for (int c : shown) {
                if (c < cells.length && !cells[c].text().isEmpty()) last = c;
            }
            return last;
        }

        /** Renders every shown column before {@code stopColumn}, padded so the next text starts at {@code stopColumn}. */
        private String renderPrefix(Cell[] cells, List<Integer> shown, int[] widths, int stopColumn) {
            var line = new StringBuilder(" ".repeat(indent));
            for (int c : shown) {
                if (c >= stopColumn) break;
                var cell = c < cells.length ? cells[c] : new Cell("", Tone.TEXT);
                var text = cell.text();
                var pad = " ".repeat(Math.max(0, widths[c] - length(text)));
                if (right.contains(c)) line.append(pad).append(styled(cell.tone(), text));
                else line.append(styled(cell.tone(), text)).append(pad);
                line.append("  ");
            }
            return line.toString();
        }

        private String render(Cell[] cells, List<Integer> shown, int[] widths, int limit) {
            int last = lastFilled(cells, shown);
            var line = new StringBuilder(" ".repeat(indent));
            int col = indent;
            for (int c : shown) {
                if (c > last) break;
                if (c != shown.getFirst()) {
                    line.append("  ");
                    col += 2;
                }
                var cell = c < cells.length ? cells[c] : new Cell("", Tone.TEXT);
                var text = cell.text();
                int room = limit - col;
                if (c == last && length(text) > room && room >= LEAST_CUT) text = cut(text, room);
                var pad = " ".repeat(Math.max(0, widths[c] - length(text)));
                if (right.contains(c)) line.append(pad).append(styled(cell.tone(), text));
                else if (c == last) line.append(styled(cell.tone(), text));
                else line.append(styled(cell.tone(), text)).append(pad);
                col += Math.max(widths[c], length(text));
            }
            return line.toString();
        }
    }

    /**
     * Aligned label-value pairs for single-item reports, status blocks and summaries: labels are
     * fitted to the widest one so callers never hardcode {@code %-17s} or {@code %-50s}, every
     * value passes through {@link OutputFormat#oneLine}, and notes wrap under the value column on
     * a terminal.
     */
    public static final class Fields {
        private enum Kind { FIELD, ENTRY, FLAG, FLAG_DETAIL, NOTE, BLANK }

        private record Item(Kind kind, String label, Cell value, Cell suffix, Tone tone) {}

        private final List<Item> items = new ArrayList<>();
        private int indent;
        private boolean rightValue;

        private Fields() {}

        /** Spaces before every line, e.g. 2 under a heading or state line. */
        public Fields indent(int spaces) {
            this.indent = spaces;
            return this;
        }

        /** Right-align the value column (for sizes and counts). */
        public Fields rightValue() {
            this.rightValue = true;
            return this;
        }

        /** A colon-terminated field ({@code Version:  1.2.3}). */
        public Fields field(String label, Object value) {
            items.add(new Item(Kind.FIELD, OutputFormat.oneLine(label) + ":", toCell(value), null, Tone.TEXT));
            return this;
        }

        /** An aligned label and value without a colon ({@code claude  work -- Vertex AI}). */
        public Fields entry(String label, Object value) {
            return entry(label, value, null);
        }

        /** An aligned label, value and trailing note ({@code /path  12.3 MB  (4 files)}). */
        public Fields entry(String label, Object value, Object suffix) {
            items.add(new Item(Kind.ENTRY, OutputFormat.oneLine(label), toCell(value),
                    suffix == null ? null : toCell(suffix), Tone.TEXT));
            return this;
        }

        /** A highlighted callout line ({@code >>> ...}) at the field indent. */
        public Fields flag(Tone tone, String text) {
            items.add(new Item(Kind.FLAG, "", new Cell(OutputFormat.oneLine(text), tone), null, tone));
            return this;
        }

        /** A detail line under a {@link #flag}, aligned past its {@code >>> } prefix. */
        public Fields flagDetail(String text) {
            items.add(new Item(Kind.FLAG_DETAIL, "", new Cell(OutputFormat.oneLine(text), Tone.TEXT), null, Tone.TEXT));
            return this;
        }

        /** Explanatory text aligned under the value column, wrapped to the terminal's width. */
        public Fields note(String text) {
            return note(Tone.TEXT, text);
        }

        /** {@link #note(String)} in {@code tone}. */
        public Fields note(Tone tone, String text) {
            items.add(new Item(Kind.NOTE, "", new Cell(OutputFormat.oneLine(text), tone), null, tone));
            return this;
        }

        /** A blank line separating blocks of fields. */
        public Fields blank() {
            items.add(new Item(Kind.BLANK, "", new Cell("", Tone.TEXT), null, Tone.TEXT));
            return this;
        }

        public boolean isEmpty() {
            return items.isEmpty();
        }

        /** The rendered lines for the current terminal (or unwrapped off one). */
        public List<String> lines() {
            return lines(Report::width, onTerminal());
        }

        /**
         * The rendered lines. With {@code wrap}, {@link #note} lines wrap to {@code width} under
         * the value column; without, each stays on one line for pipes and grepping.
         */
        public List<String> lines(IntSupplier width, boolean wrap) {
            int labelWidth = 0;
            int valueWidth = 0;
            boolean hasEntry = false;
            boolean hasSuffix = false;
            for (var item : items) {
                if (item.kind() == Kind.FIELD || item.kind() == Kind.ENTRY) {
                    labelWidth = Math.max(labelWidth, length(item.label()));
                    valueWidth = Math.max(valueWidth, length(item.value().text()));
                    if (item.kind() == Kind.ENTRY) hasEntry = true;
                    if (item.suffix() != null && !item.suffix().text().isEmpty()) hasSuffix = true;
                }
            }
            int gap = hasEntry ? 2 : 1;
            int valueIndent = indent + labelWidth + gap;
            int limit = Integer.MAX_VALUE;
            if (wrap) {
                int natural = 0;
                for (var item : items) {
                    if (item.kind() == Kind.NOTE) natural = Math.max(natural, valueIndent + length(item.value().text()));
                }
                if (natural > ALWAYS_FITS) limit = Math.max(width.getAsInt(), 40);
            }

            var lead = " ".repeat(indent);
            var out = new ArrayList<String>(items.size());
            for (var item : items) {
                switch (item.kind()) {
                    case FIELD, ENTRY -> {
                        var valueText = item.value().text();
                        var suffixText = item.suffix() == null ? "" : item.suffix().text();
                        var line = new StringBuilder(lead).append(item.label());
                        if (!valueText.isEmpty() || !suffixText.isEmpty()) {
                            line.append(" ".repeat(labelWidth - length(item.label()) + gap));
                            var valuePad = " ".repeat(Math.max(0, valueWidth - length(valueText)));
                            if (rightValue) line.append(valuePad).append(styled(item.value().tone(), valueText));
                            else if (!hasSuffix || suffixText.isEmpty()) line.append(styled(item.value().tone(), valueText));
                            else line.append(styled(item.value().tone(), valueText)).append(valuePad);
                            if (!suffixText.isEmpty()) {
                                line.append("  ").append(styled(item.suffix().tone(), suffixText));
                            }
                        }
                        out.add(line.toString());
                    }
                    case FLAG -> {
                        var style = item.tone() == Tone.TEXT ? BuildOutput.BOLD : BuildOutput.BOLD + item.tone().style;
                        out.add(lead + BuildOutput.styled(style, ">>> " + item.value().text()));
                    }
                    case FLAG_DETAIL -> out.add(" ".repeat(indent + 4) + item.value().text());
                    case NOTE -> {
                        var noteLead = " ".repeat(valueIndent);
                        int room = limit == Integer.MAX_VALUE ? Integer.MAX_VALUE : limit - valueIndent;
                        for (var part : wrapProse(item.value().text(), room)) {
                            out.add(noteLead + styled(item.tone(), part));
                        }
                    }
                    case BLANK -> out.add("");
                }
            }
            return out;
        }

        /** Prints {@link #lines()} to {@code out}, a command's {@link BuildOutput#results()}. */
        public void print(PrintStream out) {
            lines().forEach(out::println);
        }
    }
}
