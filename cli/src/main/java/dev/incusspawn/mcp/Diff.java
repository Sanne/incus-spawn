package dev.incusspawn.mcp;

import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqObject;

import java.nio.charset.StandardCharsets;

/**
 * What {@link TaskScripts#diff} printed, as {@code get_diff}'s structure and the text the model
 * reads, which is rendered from that structure: per repository, each file's lines added and
 * removed and a total, then the patch.
 */
record Diff(String text, JqObject structured) {

    private static final String TOO_LARGE = "(too large: ";

    /** Starts the line that ends a stat cut short, then the count of files left out ({@link TaskScripts#STAT_MAX_BYTES}). */
    static final String STAT_TRUNCATED = "(stat truncated: ";

    static Diff parse(String out, boolean statOnly) {
        var repos = JqArray.arrayBuilder();
        var node = JqObject.builder(2);
        if (!out.startsWith("## ") && !out.startsWith("---\n") && !out.startsWith(STAT_TRUNCATED)) {
            // No repository recorded: the script says so in a sentence.
            return new Diff(out.strip(), node.put("repos", repos.build()).build());
        }
        var text = new StringBuilder(out.length());
        int pos = 0;
        int lastShortstat = -1; // where the last repository's total ends in the text
        while (out.startsWith("## ", pos)) {
            var eol = out.indexOf('\n', pos);
            if (eol < 0) eol = out.length();
            var repo = JqObject.builder(2);
            var name = out.substring(pos + 3, eol);
            repo.put("repo", name);
            var files = JqArray.arrayBuilder();
            text.append("## ").append(name).append('\n');
            pos = eol + 1;
            long added = 0, deleted = 0;
            int count = 0;
            while (pos < out.length() && out.charAt(pos) != '\n') {
                var end = out.indexOf('\0', pos);
                if (end < 0) end = out.length();
                var fields = out.substring(pos, end).split("\t", 3);
                pos = end + 1;
                if (fields.length < 3) continue;
                var file = JqObject.builder(3);
                file.put("path", fields[2]);
                var a = count(fields[0]);
                var d = count(fields[1]);
                if (a == null) file.put("added", JqNull.NULL); else file.put("added", (long) a);
                if (d == null) file.put("deleted", JqNull.NULL); else file.put("deleted", (long) d);
                added += a == null ? 0 : a;
                deleted += d == null ? 0 : d;
                count++;
                text.append(fields[0]).append('\t').append(fields[1]).append('\t').append(quoted(fields[2])).append('\n');
                files.add(file.build());
            }
            pos++; // the empty line that ends the repository
            if (count > 0) {
                text.append(shortstat(count, added, deleted));
                lastShortstat = text.length();
                text.append('\n');
            } else {
                lastShortstat = -1;
            }
            repo.put("files", files.build());
            repos.add(repo.build());
        }
        if (out.startsWith(STAT_TRUNCATED, pos)) {
            var eol = out.indexOf('\n', pos);
            if (eol < 0) eol = out.length();
            var line = out.substring(pos, eol);
            text.append(line).append('\n');
            pos = eol + 1;
            node.put("stat_truncated", true);
            // Only the last repository listed can have been cut short: its total is of what is listed.
            if (lastShortstat >= 0) text.insert(lastShortstat, " (of the files listed)");
            try {
                node.put("files_left_out", Long.parseLong(line.substring(STAT_TRUNCATED.length(), line.indexOf(' ', STAT_TRUNCATED.length()))));
            } catch (RuntimeException e) {
                // the count is for the reader; without it the stat is still cut short
            }
        } else {
            node.put("stat_truncated", false);
        }
        text.append("---\n");
        if (out.startsWith("---\n", pos)) pos += 4;
        if (!statOnly) {
            var rest = pos < out.length() ? out.substring(pos) : "";
            if (rest.startsWith(TOO_LARGE)) {
                node.put("too_large", true);
                var close = rest.indexOf(' ', TOO_LARGE.length());
                try {
                    node.put("patch_bytes", Long.parseLong(rest.substring(TOO_LARGE.length(), close)));
                } catch (RuntimeException e) {
                    // the size is for the reader; without it the patch is still too large
                }
            } else {
                node.put("too_large", false);
                node.put("patch", rest);
                node.put("patch_bytes", rest.getBytes(StandardCharsets.UTF_8).length);
            }
            text.append(rest);
        }
        node.put("repos", repos.build());
        return new Diff(text.toString(), node.build());
    }

    /**
     * A path as the text shows it: as is, unless it holds a control character, which could forge a
     * {@code ## <repo>} or record line; then C-quoted, as {@code git} quotes it. The structure keeps
     * the path verbatim.
     */
    static String quoted(String path) {
        if (path.chars().noneMatch(Diff::control)) return path;
        var sb = new StringBuilder(path.length() + 8).append('"');
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            switch (c) {
                case '\u0007' -> sb.append("\\a");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\u000b' -> sb.append("\\v");
                case '\n' -> sb.append("\\n");
                case '\t' -> sb.append("\\t");
                case '\r' -> sb.append("\\r");
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                default -> {
                    if (control(c)) sb.append(String.format("\\%03o", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.append('"').toString();
    }

    private static boolean control(int c) {
        return c < 0x20 || c == 0x7f;
    }

    /** What {@code git diff --shortstat} says: a count that is zero is left out, unless both are. */
    static String shortstat(int files, long added, long deleted) {
        var sb = new StringBuilder(" ").append(files).append(files == 1 ? " file changed" : " files changed");
        if (added > 0 || deleted == 0) sb.append(", ").append(added).append(added == 1 ? " insertion(+)" : " insertions(+)");
        if (deleted > 0 || added == 0) sb.append(", ").append(deleted).append(deleted == 1 ? " deletion(-)" : " deletions(-)");
        return sb.toString();
    }

    /** A line count, or null for {@code -}, which git prints for a binary file. */
    private static Integer count(String field) {
        try {
            return Integer.valueOf(field);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
