package dev.incusspawn.config;

/**
 * Reads a {@code config.yaml} or {@code mcp.yaml} that an isx with jjq 0.2.4 saved (#3242).
 *
 * <p>That jjq wrote a string without quotes when its only {@code ": "} stood inside quotes or
 * brackets ({@code name: Ann "QA: Lead" Smith}), and read it back. YAML ends a key there, and jjq
 * reads it so since 0.3.1: it refuses the file, or reads a list item as a mapping. Each such key,
 * value or item is put in quotes before the file is parsed, so it means what it meant when it was
 * saved; the next save writes the quotes to the file.
 *
 * <p>Only for the files isx saves. A template or tool with such a line is refused, as every other
 * YAML parser refuses it (#3286).
 */
final class SavedYaml {

    private final String yaml;
    private final Skipped skipped = new Skipped();
    private Plain open;
    private StringBuilder out;
    private int copied;

    private SavedYaml(String yaml) {
        this.yaml = yaml;
    }

    /** {@code yaml} with those strings quoted, on the lines they were on; {@code yaml} itself when it has none. */
    static String requote(String yaml) {
        return new SavedYaml(yaml).requote();
    }

    private String requote() {
        for (int start = 0; start < yaml.length(); ) {
            int end = yaml.indexOf('\n', start);
            if (end < 0) end = yaml.length();
            line(yaml.substring(start, end), start);
            start = end + 1;
        }
        close();
        return out == null ? yaml : out.append(yaml, copied, yaml.length()).toString();
    }

    private void line(String line, int offset) {
        if (open != null && goesOn(line, offset)) return;
        close();
        if (skipped.holds(line)) return;

        int at = contentStart(line, 0);
        int dash = -1;
        while (isDash(line, at)) {
            dash = at;
            at = contentStart(line, at + 1);
        }
        int comment = commentStart(line, at);
        int end = contentEnd(line, at, comment);
        if (at == end) { // blank, a comment, or an item whose value is on a line below
            if (dash >= 0) skipped.after("", dash, false);
            return;
        }

        if (dash < 0 && isMark(line, at, '?')) { // "? key", its value on a line below after ": "
            at = contentStart(line, at + 1);
            var key = line.substring(Math.min(at, end), end);
            if (plain(key) && colon(key, 0, key.length()) < 0 && holdsKeyEnd(key)) quote(key, offset + at, offset + end);
            return;
        }

        int colon = colon(line, at, end);
        if (colon < 0 && dash < 0) { // a value below its key, or a line YAML refuses anyway
            if (skipped.awaited) value(line, at, end, comment, offset, skipped.column, at - 1, true);
            return;
        }
        if (colon < 0) {
            value(line, at, end, comment, offset, dash, dash, false);
            return;
        }
        int keyEnd = contentEnd(line, at, colon);
        var key = line.substring(at, keyEnd);
        // A bracket the quotes hid hides the key's end now
        boolean endHidden = !key.isEmpty() && colon(key + ":", 0, key.length() + 1, null) != key.length();
        if (plain(key) && (endHidden || colon(key, 0, key.length()) < 0 && holdsKeyEnd(key))) {
            quote(key, offset + at, offset + keyEnd);
        }
        value(line, contentStart(line, colon + 1), end, comment, offset, at, dash >= 0 ? dash : at, false);
    }

    /**
     * Notes the value at {@code at} of the key or item at {@code column}, on its line or {@code below}
     * it; the lines it goes on over start right of {@code left}.
     */
    private void value(String line, int at, int end, int comment, int offset, int column, int left, boolean below) {
        while (at < end && (line.charAt(at) == '&' || line.charAt(at) == '!')) { // "&anchor value"
            while (at < end && !isBlank(line.charAt(at))) at++;
            at = contentStart(line, at);
        }
        var value = at < end ? line.substring(at, end) : "";
        boolean block = startsBlock(value, below);
        skipped.after(value, column, block);
        if (block || !plain(value) || colon(value, 0, value.length(), new Quotes()) >= 0) return;
        open = new Plain(value, offset + at, offset + line.length(), left, below || isDash(line, column));
        if (comment < line.length()) close(); // nothing goes on after a comment
    }

    /** Whether {@code line} goes on the open value, as jjq 0.2.4 joined them; a blank line may. */
    private boolean goesOn(String line, int offset) {
        int at = contentStart(line, 0);
        int comment = commentStart(line, at);
        int end = contentEnd(line, at, comment);
        if (at == end) {
            open.blank = true;
            return comment == line.length();
        }
        if (at <= open.column) return false;
        if (isDash(line, at) ? !open.item : colon(line, at, end) >= 0) return false;
        open.add(line.substring(at, end), offset + line.length());
        if (comment < line.length()) close();
        return true;
    }

    private void close() {
        if (open != null && open.hides && !open.endsKey()) quote(open.text.toString(), open.start, open.end);
        open = null;
    }

    /**
     * Writes {@code text} in quotes in place of the file's text from {@code start} to {@code end}.
     * A value over several lines goes on its first, since jjq 0.3.1 misreads some quoted ones that
     * do not; blank lines keep the lines after it where they were, for messages that name one.
     */
    private void quote(String text, int start, int end) {
        if (out == null) out = new StringBuilder(yaml.length() + 16);
        out.append(yaml, copied, start).append('"')
                .append(text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")).append('"')
                .repeat("\n", (int) yaml.substring(start, end).chars().filter(c -> c == '\n').count());
        copied = end;
    }

    /** A value without quotes, which may go on over the next lines. */
    private static final class Plain {
        /** What jjq 0.2.4 read: its lines joined by a space, or by a line break where one is blank. */
        private final StringBuilder text;
        private final int start;
        private int end;
        /** What goes on starts right of it. */
        private final int column;
        /** Whether it is a list item or below its key, where a deeper {@code "- "} is text of the value. */
        private final boolean item;
        /** Whether it holds what ends a key in YAML, and did not for jjq 0.2.4. */
        private boolean hides;
        /** Whether its first line alone holds a key, unless a later line closes the quote it leaves open. */
        private final boolean firstEndsKey;
        private boolean blank;

        Plain(String text, int start, int end, int column, boolean item) {
            this.text = new StringBuilder(text);
            this.start = start;
            this.end = end;
            this.column = column;
            this.item = item;
            hides = holdsKeyEnd(text);
            firstEndsKey = colon(text, 0, text.length()) >= 0;
        }

        /** Whether jjq 0.2.4 found a key in it too: an apostrophe on its first line was never closed. */
        boolean endsKey() {
            return firstEndsKey && colon(text.toString(), 0, text.length()) >= 0;
        }

        void add(String line, int end) {
            text.append(blank ? '\n' : ' ').append(line);
            blank = false;
            this.end = end;
            hides |= holdsKeyEnd(line);
        }
    }

    /**
     * Whether a block scalar starts here. Below its key, jjq 0.2.4 read text such as {@code >= 2} as a
     * plain value; on the key's line it refused it.
     */
    private static boolean startsBlock(String value, boolean below) {
        if (value.isEmpty() || value.charAt(0) != '|' && value.charAt(0) != '>') return false;
        return !below || value.chars().skip(1).allMatch(c -> c == '+' || c == '-' || c >= '0' && c <= '9');
    }

    private static boolean isDash(String line, int at) {
        return isMark(line, at, '-');
    }

    private static boolean isMark(String line, int at, char mark) {
        return at >= 0 && at < line.length() && line.charAt(at) == mark
                && (at + 1 == line.length() || isBlank(line.charAt(at + 1)));
    }

    private static boolean holdsKeyEnd(String scalar) {
        for (int i = scalar.indexOf(':'); i >= 0; i = scalar.indexOf(':', i + 1)) {
            if (endsKey(scalar, i, scalar.length())) return true;
        }
        return false;
    }

    /** Whether jjq 0.2.4 read it as plain text: {@code `}, {@code @}, {@code %} and {@code ?} started such text too. */
    private static boolean plain(String scalar) {
        return !scalar.isEmpty() && "'\"[{&*!".indexOf(scalar.charAt(0)) < 0;
    }

    /** A YAML blank, or the {@code \r} of a CRLF file; any other space, such as U+3000, is text. */
    private static boolean isBlank(char c) {
        return c == ' ' || c == '\t' || c == '\r';
    }

    private static int contentStart(String line, int at) {
        while (at < line.length() && isBlank(line.charAt(at))) at++;
        return at;
    }

    private static int contentEnd(String line, int at, int end) {
        while (end > at && isBlank(line.charAt(end - 1))) end--;
        return end;
    }

    private static boolean endsKey(String s, int colon, int end) {
        return colon + 1 >= end || isBlank(s.charAt(colon + 1));
    }

    /**
     * The colon that ended the key for jjq 0.2.4: the first one outside quotes and brackets, or,
     * when a quote is left open, outside brackets alone. -1 for none.
     */
    private static int colon(String s, int from, int end) {
        var quotes = new Quotes();
        int found = colon(s, from, end, quotes);
        return found < 0 && quotes.open() ? colon(s, from, end, null) : found;
    }

    private static int colon(String s, int from, int end, Quotes quotes) {
        int depth = 0;
        for (int i = from; i < end; i++) {
            char c = s.charAt(i);
            if (quotes != null && quotes.takes(c)) continue;
            if (c == '[' || c == '{') depth++;
            else if ((c == ']' || c == '}') && depth > 0) depth--;
            else if (c == ':' && depth == 0 && endsKey(s, i, end)) return i;
        }
        return -1;
    }

    /** Where the line's comment starts, or its end; a {@code #} inside quotes started none. */
    private static int commentStart(String line, int from) {
        var quotes = new Quotes();
        for (int i = from; i < line.length(); i++) {
            char c = line.charAt(i);
            if (!quotes.takes(c) && c == '#' && (i == from || isBlank(line.charAt(i - 1)))) return i;
        }
        return line.length();
    }

    /** Which quotes are open, as jjq 0.2.4 followed them through any text. */
    private static final class Quotes {
        private char quote;
        private boolean escaped;

        /** Whether {@code c} is a quote or stands inside quotes. */
        boolean takes(char c) {
            if (escaped) {
                escaped = false;
            } else if (quote == '"' && c == '\\') {
                escaped = true;
            } else if (quote == 0 && (c == '\'' || c == '"')) {
                quote = c;
            } else if (c == quote) {
                quote = 0;
            } else {
                return quote != 0;
            }
            return true;
        }

        boolean open() {
            return quote != 0;
        }
    }

    /**
     * The lines of a value that is never put in quotes here: a block scalar, a quoted string or a list or
     * mapping in brackets. What looks like a key in one is text, or is not isx's to change.
     */
    private static final class Skipped {
        private int blockIndent = -1;
        /** Where the last key or item starts, and whether its value is still to come, on a line below. */
        private int column;
        private boolean awaited = true;
        private Quotes quotes;
        private int depth;

        /** Whether {@code line} belongs to such a value. */
        boolean holds(String line) {
            if (quotes != null) {
                follow(line);
                return true;
            }
            if (blockIndent < 0) return false;
            int indent = contentStart(line, 0);
            if (indent >= contentEnd(line, 0, line.length()) || indent > blockIndent) return true;
            blockIndent = -1;
            return false;
        }

        /** Notes a value that goes on after its line; a block scalar's lines start right of {@code column}. */
        void after(String value, int column, boolean block) {
            this.column = column;
            awaited = value.isEmpty();
            if (awaited) return;
            if (block) {
                blockIndent = column;
            } else if ("'\"[{".indexOf(value.charAt(0)) >= 0) {
                quotes = new Quotes();
                depth = 0;
                follow(value);
            }
        }

        private void follow(String text) {
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (quotes.takes(c)) continue;
                if (c == '[' || c == '{') depth++;
                else if (c == ']' || c == '}') depth--;
            }
            if (!quotes.open() && depth <= 0) quotes = null;
        }
    }
}
