package dev.incusspawn.proxy;

import dev.incusspawn.Environment;
import dev.incusspawn.util.RollingLog;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.SequencedSet;

/**
 * Reads the proxy's event log (#2241) back into what each instance did: its model calls and
 * tokens, when it was first and last active, the branches it pushed and the pull requests it
 * opened.
 *
 * <p>The proxy writes the log ({@code EventLog} in the proxy module) and never reads it; this is
 * the reader the overview uses, on demand only. Lines are matched to an instance by its
 * incarnation, the listing's {@code created_at} (#1063), which survives a rename and differs for
 * a name branched again. A line the proxy wrote without one is matched by name alone.
 *
 * <p>The oldest file's lines are folded into a {@code .sums} aggregate before it is replaced
 * ({@code EventLogFold}, #2429), which is read first, so the totals outlive the per-call lines.
 *
 * <p>The log is bounded by size, so what it says starts at its oldest line ({@link Log#since}),
 * and lines the proxy lost under load are counted ({@link Log#droppedLines}). A line that does not
 * parse, such as one a full disk tore, is skipped and counted.
 */
public final class EventLogReader {

    /** The most branches and pull requests kept per instance, the newest, so a guest that pushes without end cannot grow the overview. */
    public static final int MAX_KEPT = 50;

    private EventLogReader() {}

    /** A pull request an instance opened. */
    public record PullRequest(String repo, long number) {

        /** GitHub's shape of {@code owner/name}; the guest's text must match it before isx asks about it or links to it. */
        private static final java.util.regex.Pattern SHAPE =
                java.util.regex.Pattern.compile("[A-Za-z0-9-]{1,39}/(?!\\.\\.?$)[A-Za-z0-9._-]{1,100}");

        /** Whether it names a repository and a number of GitHub's shape. */
        public boolean githubShaped() {
            return SHAPE.matcher(repo).matches() && number > 0 && number <= Integer.MAX_VALUE;
        }

        /** Its page on GitHub, or null when it is not of GitHub's shape, so no other text becomes a link. */
        public String url() {
            return githubShaped() ? "https://github.com/" + repo + "/pull/" + number : null;
        }

        @Override
        public String toString() {
            return repo + "#" + number;
        }
    }

    /** A branch an instance pushed and did not delete afterwards. */
    public record Branch(String repo, String name) {
        @Override
        public String toString() {
            return repo + ":" + name;
        }
    }

    /**
     * What one instance did, as the log saw it. {@code first} and {@code last} are null when it has
     * no line. The branches are those its pushes updated and no later push deleted, oldest first.
     */
    public record Effort(long modelCalls, long inputTokens, long outputTokens, long cacheReadTokens,
                         long cacheCreationTokens, Instant first, Instant last,
                         List<Branch> branches, List<PullRequest> pullRequests) {
        public static final Effort NONE = new Effort(0, 0, 0, 0, 0, null, null, List.of(), List.of());

        /** Every token the model calls counted, cached ones included. */
        public long tokens() {
            return inputTokens + outputTokens + cacheReadTokens + cacheCreationTokens;
        }

        /** Whether the log holds anything of it. */
        public boolean any() {
            return first != null;
        }
    }

    /**
     * What an instance was, from the {@code instance} line the proxy wrote when it first saw the
     * incarnation (#2427); the newest line wins, so a purpose set later replaces the first. Each
     * text is empty when the instance had none, and is the guest-reachable stamp's text: untrusted,
     * to be shown through {@code OutputFormat.oneLine}. {@code at} is the newest line's time.
     */
    public record Described(Instant at, String template, String purpose, String session) {}

    /**
     * The whole log, read once. {@code since} is the time of its oldest readable line, null when
     * there is none; {@code files} says whether any file was there at all.
     */
    public record Log(Map<String, Effort> byIncarnation, Map<String, Effort> byName, Instant since,
                      long droppedLines, long unreadableLines, boolean files,
                      Map<String, Described> describedByIncarnation, Map<String, Described> describedByName,
                      TaskRuns taskRuns) {
        public static final Log EMPTY = new Log(Map.of(), Map.of(), null, 0, 0, false, Map.of(), Map.of(), TaskRuns.EMPTY);

        /** The runs of {@code isx mcp} tasks in the instance of this name and incarnation, with the calls booked to each (#2428). */
        public TaskRuns.Booked runs(String name, String incarnation) {
            return taskRuns.of(name, incarnation);
        }

        /**
         * What the instance of this name and incarnation was, or null when the log has no line for
         * it, as with a log an older proxy wrote or one that rolled past it. The incarnation's line
         * is never replaced by another of the same name; the name's own is only for a line written without one.
         */
        public Described described(String name, String incarnation) {
            var byCreation = incarnation == null || incarnation.isEmpty() ? null : describedByIncarnation.get(incarnation);
            return byCreation != null ? byCreation : describedByName.get(name);
        }

        /** What the instance of this name and incarnation ({@code created_at}) did. */
        public Effort of(String name, String incarnation) {
            Effort byCreation = incarnation == null || incarnation.isEmpty() ? null : byIncarnation.get(incarnation);
            Effort unnamed = byName.get(name);
            if (byCreation == null) return unnamed == null ? Effort.NONE : unnamed;
            return unnamed == null ? byCreation : merge(byCreation, unnamed);
        }
    }

    /** The log at its place on the host. */
    public static Log read() {
        return read(Environment.proxyEventLogFile());
    }

    /** The log whose current file is {@code file}: its older files first, {@code .4} to {@code .1}, then it. */
    public static Log read(Path file) {
        var reading = new Reading();
        readFiles(file, reading, null);
        return reading.done();
    }

    /**
     * Reads every file of the log into {@code reading}, oldest first. With {@code consumed}, the
     * current file's lines are read only up to its last newline, and {@code consumed[0]} takes how
     * many bytes that was; it is -1 when the current file could not be read whole that far.
     */
    private static void readFiles(Path file, Reading reading, long[] consumed) {
        // Every file is opened before any is read: a rollover renames them, and an open file keeps
        // its lines, so one during the read neither skips a file nor reads one twice
        var opened = new java.util.ArrayList<InputStream>();
        InputStream current = null;
        InputStream sums = null;
        try {
            for (int i = KEPT; i >= 0; i--) {
                var path = i == 0 ? file : RollingLog.older(file, i);
                try {
                    var in = Files.newInputStream(path);
                    if (i == 0) current = in;
                    else opened.add(in);
                } catch (NoSuchFileException absent) {
                    // Not kept yet
                } catch (IOException e) {
                    reading.unreadable++;
                    if (i == 0 && consumed != null) consumed[0] = -1;
                }
            }
            try {
                sums = Files.newInputStream(EventLogFold.sumsOf(file));
            } catch (NoSuchFileException absent) {
                // Nothing folded yet
            } catch (IOException e) {
                reading.unreadable++;
            }
            // The sums are opened after the log files: a fold between the opens then lists a file twice
            // (the documented window), never neither
            if (sums != null) reading.file(sums); // oldest history first
            for (var in : opened) reading.file(in);
            if (current != null) {
                if (consumed == null) {
                    reading.file(current);
                } else {
                    long ended = reading.endedLines(current);
                    if (consumed[0] >= 0) consumed[0] = ended;
                }
            }
        } finally {
            if (sums != null) opened.add(sums);
            if (current != null) opened.add(current);
            for (var in : opened) {
                try {
                    in.close();
                } catch (IOException ignored) {
                    // read already
                }
            }
        }
    }

    /**
     * The log read again and again by one reader, as the TUI's Work tab does (#2625): a read parses
     * only the lines the current file gained since the last one. That holds while the older files
     * and the sums are the same files, unchanged, and the current file is the same file, grown.
     * Anything else (a rollover, a fold, a truncation, a file system without file keys, a read that
     * failed) makes it read the whole log again, as {@link #read(Path)} does. Since a new file can
     * get a deleted one's inode, and so its file key, the last line read must also still be where
     * it was.
     *
     * <p>A last line not yet ended by its newline is left for the next read, since the proxy may
     * still be writing it; {@link #read(Path)} counts such a line as unreadable.
     */
    public static final class Incremental {
        private final Path file;
        /** What was read so far, or null when the next read must be whole. */
        private Reading reading;
        private List<Stamp> older;
        private Object currentKey;
        private Stamp currentStamp;
        private long offset;
        private Log lastLog;

        public Incremental(Path file) {
            this.file = file;
        }

        /** The log as it is now. */
        public synchronized Log read() {
            if (reading != null) {
                var before = older(file);
                var current = stamp(file);
                if (before != null && before.equals(older) && current != null && currentKey.equals(current.key())) {
                    // Nothing changed since the last read: reuse the cached snapshot without opening the file.
                    if (lastLog != null && current.equals(currentStamp) && current.size() == offset) {
                        return lastLog;
                    }
                    if (current.size() >= offset) {
                        long added = append();
                        if (added >= 0 && before.equals(older(file))) {
                            var after = stamp(file);
                            currentStamp = after != null && currentKey.equals(after.key()) ? after : null;
                            if (added > 0 || lastLog == null) {
                                lastLog = reading.done();
                            }
                            return lastLog;
                        }
                    }
                }
            }
            return whole();
        }

        /**
         * Reads the current file's new ended lines into {@link #reading}; returns bytes consumed
         * (>= 0), or -1 when it is not the file read before or could not be read.
         */
        private long append() {
            try (var channel = Files.newByteChannel(file)) {
                // The path may have been renamed and replaced since its stamp was taken
                var opened = stamp(file);
                if (opened == null || !currentKey.equals(opened.key())) return -1;
                // A file key can be reused: a file deleted and made again may get its inode back, so the
                // last line read must still end where the next read starts
                var tail = reading.lastEnded;
                var found = java.nio.ByteBuffer.allocate(tail.length);
                channel.position(offset - tail.length);
                while (found.hasRemaining() && channel.read(found) > 0) {
                    // read on
                }
                if (found.hasRemaining() || !java.util.Arrays.equals(found.array(), tail)) return -1;
                channel.position(offset);
                long ended = reading.endedLines(java.nio.channels.Channels.newInputStream(channel));
                if (ended < 0) return -1;
                offset += ended;
                return ended;
            } catch (IOException | RuntimeException e) {
                return -1;
            }
        }

        private Log whole() {
            reading = null;
            currentStamp = null;
            lastLog = null;
            var before = older(file);
            var current = stamp(file);
            var fresh = new Reading();
            var consumed = new long[1];
            readFiles(file, fresh, consumed);
            var after = older(file);
            var currentAfter = stamp(file);
            var result = fresh.done();
            // Kept for the next read only when no file moved under this one
            if (before != null && before.equals(after) && current != null && current.key() != null
                    && currentAfter != null && current.key().equals(currentAfter.key()) && consumed[0] >= 0) {
                reading = fresh;
                older = before;
                currentKey = current.key();
                currentStamp = currentAfter;
                offset = consumed[0];
                lastLog = result;
            }
            return result;
        }

        /** A file as a read saw it: its identity, size and modification time; absent when all are null. */
        private record Stamp(Object key, long size, java.nio.file.attribute.FileTime modified) {
            static final Stamp ABSENT = new Stamp(null, -1, null);
        }

        /** The file's stamp, {@link Stamp#ABSENT} when there is none, or null when it has no file key or cannot be read. */
        private static Stamp stamp(Path path) {
            try {
                var attributes = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class);
                if (attributes.fileKey() == null) return null;
                return new Stamp(attributes.fileKey(), attributes.size(), attributes.lastModifiedTime());
            } catch (NoSuchFileException absent) {
                return Stamp.ABSENT;
            } catch (IOException | RuntimeException e) {
                return null;
            }
        }

        /** The stamps of the sums and the older files, or null when one cannot be told apart from another. */
        private static List<Stamp> older(Path file) {
            var stamps = new java.util.ArrayList<Stamp>();
            for (int i = KEPT; i >= 1; i--) stamps.add(stamp(RollingLog.older(file, i)));
            stamps.add(stamp(EventLogFold.sumsOf(file)));
            return stamps.contains(null) ? null : stamps;
        }
    }

    /** The older files the proxy keeps beside the current one: {@code EventLog} rolls by this. */
    public static final int KEPT = 4;

    private static final class Tally {
        long calls, input, output, cacheRead, cacheCreation;
        Instant first, last;
        final SequencedSet<Branch> branches = new LinkedHashSet<>();
        final SequencedSet<PullRequest> pulls = new LinkedHashSet<>();

        void seen(Instant at) {
            if (first == null || at.isBefore(first)) first = at;
            if (last == null || at.isAfter(last)) last = at;
        }

        Effort effort() {
            return new Effort(calls, input, output, cacheRead, cacheCreation, first, last,
                    List.copyOf(branches), List.copyOf(pulls));
        }
    }

    private static final class Reading {
        final Map<String, Tally> byIncarnation = new LinkedHashMap<>();
        final Map<String, Tally> byName = new HashMap<>();
        final Map<String, Described> describedByIncarnation = new HashMap<>();
        final Map<String, Described> describedByName = new HashMap<>();
        final TaskRuns.Reading runs = new TaskRuns.Reading();
        Instant since;
        long dropped, unreadable;
        boolean files;

        void file(InputStream stream) {
            // Bytes that are not UTF-8, as a write a full disk cut short leaves, spoil their line alone
            var decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE);
            try (BufferedReader in = new BufferedReader(new InputStreamReader(stream, decoder))) {
                files = true;
                String line;
                while ((line = in.readLine()) != null) {
                    if (!line.isBlank()) line(line);
                }
            } catch (IOException | RuntimeException e) {
                // An unreadable file: what came before in it still counts
                unreadable++;
            }
        }

        /** The bytes of the last line {@link #endedLines} read, its newline included, or none yet. */
        byte[] lastEnded = new byte[0];

        /**
         * Reads the lines of {@code stream} that end with a newline, and returns how many bytes
         * they took, or -1 when the stream failed before its end. A last line without one is left.
         */
        long endedLines(InputStream stream) {
            files = true;
            var line = new java.io.ByteArrayOutputStream();
            // The last ended line, kept by swapping buffers rather than copying every line
            var previous = new java.io.ByteArrayOutputStream();
            boolean anyEnded = false;
            var buffer = new byte[1 << 16];
            long ended = 0, position = 0;
            try (stream) {
                int n;
                while ((n = stream.read(buffer)) > 0) {
                    int start = 0;
                    for (int i = 0; i < n; i++) {
                        if (buffer[i] != '\n') continue;
                        line.write(buffer, start, i - start);
                        // Bytes that are not UTF-8 spoil their line alone, as in file()
                        var text = line.toString(StandardCharsets.UTF_8);
                        line.write('\n');
                        var swap = previous;
                        previous = line;
                        line = swap;
                        line.reset();
                        anyEnded = true;
                        if (!text.isBlank()) line(text);
                        start = i + 1;
                        ended = position + start;
                    }
                    line.write(buffer, start, n - start);
                    position += n;
                }
                if (anyEnded) lastEnded = previous.toByteArray();
                return ended;
            } catch (IOException | RuntimeException e) {
                unreadable++;
                return -1;
            }
        }

        void line(String text) {
            JqValue line;
            Instant at;
            try {
                line = JqValues.parseStrict(text);
                at = time(line.pathText("t", ""));
            } catch (RuntimeException torn) {
                unreadable++;
                return;
            }
            var kind = line.pathText("kind", "");
            // A day's dropped count is stamped at the day's midnight, before any real event
            if (!kind.equals("dropped_sum") && (since == null || at.isBefore(since))) since = at;
            if (kind.equals("dropped")) {
                dropped += line.path("lines").asLong(0);
                return;
            }
            if (kind.equals("dropped_sum")) {
                dropped += line.path("lines").asLong(0);
                return;
            }
            var name = line.pathText("instance", "");
            if (name.isEmpty()) return;
            // A task run is no effort of its own: it books the calls it encloses (#2428)
            if (kind.equals("task")) {
                runs.task(line, at, name, line.pathText("incarnation", ""));
                return;
            }
            if (!kind.equals("model") && !kind.equals("model_sum") && !kind.equals("github") && !kind.equals("instance")) return; // a kind of a later isx
            var incarnation = line.pathText("incarnation", "");
            // An instance line describes; it gives no instance an effort it did not make
            if (kind.equals("instance")) {
                var d = new Described(at, line.pathText("template", ""), line.pathText("purpose", ""),
                        line.pathText("session", ""));
                var kept = (incarnation.isEmpty() ? describedByName : describedByIncarnation)
                        .get(incarnation.isEmpty() ? name : incarnation);
                if (kept == null || !at.isBefore(kept.at())) {
                    (incarnation.isEmpty() ? describedByName : describedByIncarnation)
                            .put(incarnation.isEmpty() ? name : incarnation, d);
                }
                return;
            }
            var tally = (incarnation.isEmpty() ? byName : byIncarnation)
                    .computeIfAbsent(incarnation.isEmpty() ? name : incarnation, k -> new Tally());
            switch (kind) {
                case "model" -> {
                    tally.seen(at);
                    tally.calls++;
                    long input = line.path("input_tokens").asLong(0);
                    long output = line.path("output_tokens").asLong(0);
                    long cacheRead = line.path("cache_read_input_tokens").asLong(0);
                    long cacheCreation = line.path("cache_creation_input_tokens").asLong(0);
                    tally.input += input;
                    tally.output += output;
                    tally.cacheRead += cacheRead;
                    tally.cacheCreation += cacheCreation;
                    runs.call(name, incarnation, at, input, output, cacheRead, cacheCreation);
                }
                case "github" -> {
                    tally.seen(at);
                    var repo = line.pathText("repo", "");
                    switch (line.pathText("op", "")) {
                        case "push" -> {
                            for (var ref : strings(line.path("refs"))) {
                                var branch = new Branch(repo, branchName(ref));
                                tally.branches.remove(branch);
                                tally.branches.add(branch);
                                if (tally.branches.size() > MAX_KEPT) tally.branches.removeFirst();
                            }
                            for (var ref : strings(line.path("deleted_refs"))) {
                                tally.branches.remove(new Branch(repo, branchName(ref)));
                            }
                        }
                        case "pull_request" -> {
                            tally.pulls.add(new PullRequest(repo, line.path("number").asLong(0)));
                            if (tally.pulls.size() > MAX_KEPT) tally.pulls.removeFirst();
                        }
                        default -> { }
                    }
                }
                case "model_sum" -> {
                    // A day's sums of a folded file (#2429); first and last are when the calls were
                    Instant first, last;
                    try {
                        first = time(line.pathText("first", ""));
                        last = time(line.pathText("last", ""));
                    } catch (RuntimeException noTimes) {
                        first = at;
                        last = at;
                    }
                    tally.seen(first);
                    tally.seen(last);
                    long calls = line.path("calls").asLong(0);
                    long input = line.path("input_tokens").asLong(0);
                    long output = line.path("output_tokens").asLong(0);
                    long cacheRead = line.path("cache_read_input_tokens").asLong(0);
                    long cacheCreation = line.path("cache_creation_input_tokens").asLong(0);
                    runs.daySum(name, incarnation, first, last, calls, input, output, cacheRead, cacheCreation);
                    tally.calls += calls;
                    tally.input += input;
                    tally.output += output;
                    tally.cacheRead += cacheRead;
                    tally.cacheCreation += cacheCreation;
                }
                default -> { }
            }
        }

        Log done() {
            var incarnations = new LinkedHashMap<String, Effort>();
            byIncarnation.forEach((k, t) -> incarnations.put(k, t.effort()));
            var names = new HashMap<String, Effort>();
            byName.forEach((k, t) -> names.put(k, t.effort()));
            return new Log(Map.copyOf(incarnations), Map.copyOf(names), since, dropped, unreadable, files,
                    Map.copyOf(describedByIncarnation), Map.copyOf(describedByName), runs.done());
        }
    }

    /**
     * {@link Instant#parse} of a line's time, which is a third of what reading a line costs when
     * the general parser reads it (docs/dev/PERFORMANCE-NOTES.md "Reading the event log"). The
     * shape {@code Instant.toString} writes, {@code 2026-12-01T09:30:00Z} with up to nine digits
     * of a second's fraction, is read here; any other text, and any field out of its usual range,
     * is left to {@code Instant.parse}, so what is accepted and what it means stay its own.
     */
    static Instant time(String text) {
        int length = text.length();
        if (length < 20 || length > 30 || length == 21 || text.charAt(4) != '-' || text.charAt(7) != '-'
                || text.charAt(10) != 'T' || text.charAt(13) != ':' || text.charAt(16) != ':'
                || text.charAt(length - 1) != 'Z' || (length > 20 && text.charAt(19) != '.')) {
            return Instant.parse(text);
        }
        int year = digits(text, 0, 4), month = digits(text, 5, 7), day = digits(text, 8, 10);
        int hour = digits(text, 11, 13), minute = digits(text, 14, 16), second = digits(text, 17, 19);
        int nanos = length == 20 ? 0 : digits(text, 20, length - 1);
        if ((year | month | day | hour | minute | second | nanos) < 0 || hour > 23 || minute > 59 || second > 59) {
            return Instant.parse(text);
        }
        long epochDay;
        try {
            epochDay = java.time.LocalDate.of(year, month, day).toEpochDay();
        } catch (java.time.DateTimeException noSuchDay) {
            return Instant.parse(text);
        }
        for (int i = length - 21; i < 9; i++) nanos *= 10;
        return Instant.ofEpochSecond(epochDay * 86_400L + hour * 3600 + minute * 60 + second, nanos);
    }

    /** The decimal number at {@code [from, to)} of {@code text}, or -1 when a character there is not an ASCII digit. */
    private static int digits(String text, int from, int to) {
        int value = 0;
        for (int i = from; i < to; i++) {
            int digit = text.charAt(i) - '0';
            if (digit < 0 || digit > 9) return -1;
            value = value * 10 + digit;
        }
        return value;
    }

    /** A branch's name, {@code refs/heads/} left out; a tag or another ref keeps its full name. */
    static String branchName(String ref) {
        return ref.startsWith("refs/heads/") ? ref.substring("refs/heads/".length()) : ref;
    }

    private static List<String> strings(JqValue array) {
        if (!array.isArray()) return List.of();
        return array.asList().stream().filter(JqValue::isString).map(JqValue::asText).toList();
    }

    private static Instant earlier(Instant a, Instant b) {
        return a == null ? b : b == null || a.isBefore(b) ? a : b;
    }

    private static Instant later(Instant a, Instant b) {
        return a == null ? b : b == null || a.isAfter(b) ? a : b;
    }

    private static Effort merge(Effort a, Effort b) {
        var branches = new LinkedHashSet<>(a.branches());
        branches.addAll(b.branches());
        var pulls = new LinkedHashSet<>(a.pullRequests());
        pulls.addAll(b.pullRequests());
        return new Effort(a.modelCalls() + b.modelCalls(), a.inputTokens() + b.inputTokens(),
                a.outputTokens() + b.outputTokens(), a.cacheReadTokens() + b.cacheReadTokens(),
                a.cacheCreationTokens() + b.cacheCreationTokens(),
                earlier(a.first(), b.first()), later(a.last(), b.last()),
                newest(branches), newest(pulls));
    }

    private static <T> List<T> newest(SequencedSet<T> all) {
        return all.stream().skip(Math.max(0, all.size() - MAX_KEPT)).toList();
    }
}
