package dev.incusspawn.proxy;

import dev.incusspawn.util.HostFile;
import dev.incusspawn.Environment;
import dev.incusspawn.util.RollingLog;
import io.hyperfoil.tools.jjq.value.JqObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The proxy's event log (#2241): one JSON line per notable request, appended to a file on the host
 * so that what an instance did outlives a proxy restart and the in-memory counts of {@link ApiActivity}.
 *
 * <p>A line holds the time, the instance's name and incarnation ({@code created_at}, #1063), the
 * domain and, for a model call, the model, the status and the tokens. It holds no request or
 * response content. The log is a record of observations: nothing reads it back to decide routing
 * (#935).
 *
 * <p>Writing costs the request path one queue offer. A single platform thread drains the queue and
 * does the file work; when the queue is full a line is dropped and counted, and the next line
 * written says how many were. Retention is by size alone: the file rolls over at
 * {@link #MAX_FILE_BYTES} and keeps {@link #KEPT} older files, so the log never holds more than
 * about {@code (KEPT + 1) * MAX_FILE_BYTES} of lines. The oldest file is first folded, on the writer
 * thread, into daily sums beside the log ({@link EventLogFold}, #2429): lines queued meanwhile wait.
 */
final class EventLog implements AutoCloseable {

    static final long MAX_FILE_BYTES = 16L * 1024 * 1024;
    static final int KEPT = EventLogReader.KEPT;
    static final int QUEUE = 4096;
    /** Folds that fail in a row before the oldest file is dropped unfolded. */
    static final int MAX_FOLD_FAILURES = 3;

    private static final java.nio.file.attribute.FileAttribute<java.util.Set<java.nio.file.attribute.PosixFilePermission>> DIR_PERMS =
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
    private static final java.nio.file.attribute.FileAttribute<java.util.Set<java.nio.file.attribute.PosixFilePermission>> FILE_PERMS =
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
    private static final int DRAIN_BATCH = 64;

    private sealed interface Event permits ModelCall, Push, PullRequest, Instance {}

    /** What a model call from an instance did. */
    record ModelCall(Instant at, String instance, String incarnation, String domain, String model,
                     int status, long durationMillis, long input, long output, long cacheRead, long cacheCreation)
            implements Event {}

    /** A push GitHub accepted: the branches its commands name (#2241). */
    record Push(Instant at, String instance, String incarnation, String repo, int status, long durationMillis,
                java.util.List<String> refs, java.util.List<String> deleted)
            implements Event {}

    /** A pull request GitHub answered a create for. */
    record PullRequest(Instant at, String instance, String incarnation, String repo, long number, int status,
                       long durationMillis)
            implements Event {}

    /** An incarnation first seen, or whose purpose changed: what it is, for a report that outlives it (#2427). */
    record Instance(Instant at, String instance, String incarnation, String template, String purpose, String session)
            implements Event {}

    private final Path file;
    private final long maxFileBytes;
    private final BlockingQueue<Event> queue = new ArrayBlockingQueue<>(QUEUE);
    /** Lines offered and not yet written or dropped. */
    private final AtomicInteger pending = new AtomicInteger();
    private final AtomicLong dropped = new AtomicLong();
    private final Thread writer;
    private volatile boolean closed;
    /** The file's size, or -1 until read (again): only the writer thread. */
    private long size = -1;
    private boolean torn;
    /** Rollovers in a row whose fold failed: only the writer thread. */
    private int foldFailures;

    EventLog(Path file) {
        this(file, MAX_FILE_BYTES);
    }

    EventLog(Path file, long maxFileBytes) {
        this.file = file;
        this.maxFileBytes = maxFileBytes;
        this.writer = new Thread(this::drain, "isx-event-log");
        writer.setDaemon(true);
        writer.start();
    }

    /** The log at its place on the host. */
    static EventLog atDefaultPlace() {
        return new EventLog(Environment.proxyEventLogFile());
    }

    /** Queues a model call; never blocks, and never throws. */
    void modelCall(ModelCall c) {
        offer(c);
    }

    /** Whether the event was queued; a full queue drops it and counts it. */
    private boolean offer(Event event) {
        pending.incrementAndGet();
        if (closed || !queue.offer(event)) {
            pending.decrementAndGet();
            dropped.incrementAndGet();
            return false;
        }
        return true;
    }

    /** Queues an instance line; never blocks, and never throws. A later line for the same incarnation replaces it. Whether it was queued. */
    boolean instance(Instance i) {
        return offer(i);
    }

    /** Queues a push; never blocks, and never throws. */
    void push(Push p) {
        offer(p);
    }

    /** Queues a pull request opened; never blocks, and never throws. */
    void pullRequest(PullRequest p) {
        offer(p);
    }

    private static String serialize(Event event) {
        return switch (event) {
            case ModelCall c -> JqObject.builder(12)
                    .put("t", c.at().toString())
                    .put("kind", "model")
                    .put("instance", c.instance())
                    .put("incarnation", c.incarnation() == null ? "" : c.incarnation())
                    .put("domain", c.domain() == null ? "" : c.domain())
                    .put("model", c.model() == null ? "" : c.model())
                    .put("status", c.status())
                    .put("ms", c.durationMillis())
                    .put("input_tokens", c.input())
                    .put("output_tokens", c.output())
                    .put("cache_read_input_tokens", c.cacheRead())
                    .put("cache_creation_input_tokens", c.cacheCreation())
                    .build().toJsonString();
            case Instance i -> JqObject.builder(8)
                    .put("t", i.at().toString())
                    .put("kind", "instance")
                    .put("instance", i.instance())
                    .put("incarnation", i.incarnation() == null ? "" : i.incarnation())
                    .put("template", i.template())
                    .put("purpose", i.purpose())
                    .put("session", i.session())
                    .build().toJsonString();
            case Push p -> {
                var refs = io.hyperfoil.tools.jjq.value.JqArray.arrayBuilder();
                for (var r : p.refs()) refs.add(r);
                var deleted = io.hyperfoil.tools.jjq.value.JqArray.arrayBuilder();
                for (var r : p.deleted()) deleted.add(r);
                yield JqObject.builder(9)
                        .put("t", p.at().toString())
                        .put("kind", "github")
                        .put("op", "push")
                        .put("instance", p.instance())
                        .put("incarnation", p.incarnation() == null ? "" : p.incarnation())
                        .put("repo", p.repo())
                        .put("status", p.status())
                        .put("ms", p.durationMillis())
                        .put("refs", refs.build())
                        .put("deleted_refs", deleted.build())
                        .build().toJsonString();
            }
            case PullRequest p -> JqObject.builder(9)
                    .put("t", p.at().toString())
                    .put("kind", "github")
                    .put("op", "pull_request")
                    .put("instance", p.instance())
                    .put("incarnation", p.incarnation() == null ? "" : p.incarnation())
                    .put("repo", p.repo())
                    .put("number", p.number())
                    .put("status", p.status())
                    .put("ms", p.durationMillis())
                    .build().toJsonString();
        };
    }

    /** Waits until everything queued so far is written; for tests and a clean stop. */
    void flush() throws InterruptedException {
        var deadline = System.nanoTime() + 5_000_000_000L;
        while (pending.get() > 0 && System.nanoTime() < deadline) Thread.sleep(2);
    }

    /**
     * Takes no more lines and lets the writer write those queued until {@code deadlineNanos} (a
     * {@link System#nanoTime()}), the clean stop's. The writer is interrupted while it waits for a line,
     * and in the middle of one only once the deadline has passed.
     */
    void closeBy(long deadlineNanos) throws InterruptedException {
        closed = true;
        while (writer.isAlive()) {
            // Nothing pending: the writer waits in take(), never inside a write
            if (pending.get() == 0 || System.nanoTime() - deadlineNanos >= 0) {
                writer.interrupt();
                writer.join(100);
                return;
            }
            writer.join(2);
        }
    }

    @Override
    public void close() {
        closed = true;
        writer.interrupt();
    }

    private void drain() {
        var batch = new java.util.ArrayList<Event>(DRAIN_BATCH);
        var chunk = new java.io.ByteArrayOutputStream(4096);
        // Once closed, what is still queued is written before the writer ends
        while (!closed || !queue.isEmpty()) {
            try {
                var first = queue.take();
                batch.clear();
                batch.add(first);
                queue.drainTo(batch, DRAIN_BATCH - 1);
                var lost = dropped.getAndSet(0);
                if (lost > 0) {
                    // Not written: the count goes back, to be reported with the next line
                    var dropLine = JqObject.builder(3).put("t", Instant.now().toString()).put("kind", "dropped")
                            .put("lines", lost).build().toJsonString();
                    if (!appendChunk((dropLine + "\n").getBytes(StandardCharsets.UTF_8))) {
                        dropped.addAndGet(lost);
                    }
                }
                try {
                    writeBatch(batch, chunk);
                } finally {
                    pending.addAndGet(-batch.size());
                }
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void writeBatch(java.util.List<Event> batch, java.io.ByteArrayOutputStream chunk) {
        chunk.reset();
        int inChunk = 0;
        long knownSize = size;
        for (var event : batch) {
            byte[] lineBytes;
            try {
                lineBytes = (serialize(event) + "\n").getBytes(StandardCharsets.UTF_8);
            } catch (RuntimeException e) {
                // One event that cannot be written costs its line, never the log
                dropped.incrementAndGet();
                continue;
            }
            long projected = (knownSize < 0 ? 0 : knownSize) + chunk.size() + lineBytes.length;
            if (inChunk > 0 && projected > maxFileBytes) {
                if (!appendChunk(chunk.toByteArray())) dropped.addAndGet(inChunk);
                chunk.reset();
                inChunk = 0;
                knownSize = size;
            }
            chunk.write(lineBytes, 0, lineBytes.length);
            inChunk++;
            if (knownSize < 0 || (knownSize + chunk.size() > maxFileBytes && inChunk == 1)) {
                if (!appendChunk(chunk.toByteArray())) dropped.addAndGet(inChunk);
                chunk.reset();
                inChunk = 0;
                knownSize = size;
            }
        }
        if (inChunk > 0 && !appendChunk(chunk.toByteArray())) {
            dropped.addAndGet(inChunk);
        }
    }

    /** Whether the chunk was written; a failure leaves the log to try again with the next line. */
    private boolean appendChunk(byte[] payload) {
        try {
            // After a failed write the file may end in a partial line: this one starts on its own
            byte[] bytes;
            if (torn) {
                bytes = new byte[payload.length + 1];
                bytes[0] = '\n';
                System.arraycopy(payload, 0, bytes, 1, payload.length);
            } else {
                bytes = payload;
            }
            if (size < 0) size = Files.exists(file) ? Files.size(file) : 0;
            // Removed while the proxy runs: made again, rather than losing every later line
            if (!Files.isDirectory(file.getParent())) Files.createDirectories(file.getParent(), DIR_PERMS);
            if (size > 0 && size + bytes.length > maxFileBytes) {
                try {
                    roll();
                } catch (IOException | RuntimeException e) {
                    // The file just grows until a rollover works: not retried on every line
                }
            }
            if (!Files.exists(file)) {
                try {
                    Files.createFile(file, FILE_PERMS);
                } catch (java.nio.file.FileAlreadyExistsException raced) {
                    // created meanwhile: appended to below
                }
                size = 0;
            }
            Files.write(file, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            size += bytes.length;
            torn = false;
            return true;
        } catch (IOException | RuntimeException e) {
            // A full disk or a removed directory loses lines, never the request that made them
            torn = true;
            size = -1;
            return false;
        }
    }

    private void roll() throws IOException {
        // A rollover that fails is not retried on every line: the file just grows until the next one
        size = 0;
        // The oldest file is folded into the aggregate before it goes (#2429); one that cannot be folded
        // stays and the file grows until the next rollover, but only MAX_FOLD_FAILURES times in a row:
        // then it is deleted unfolded and its lines are counted as dropped, so the log stays bounded.
        // A rollover retried after it failed halfway moves only the files below its gap, and keeps the oldest
        RollingLog.shift(file, KEPT, oldest -> {
            try {
                EventLogFold.fold(file, oldest, Instant.now());
                foldFailures = 0;
            } catch (IOException | RuntimeException e) {
                if (++foldFailures < MAX_FOLD_FAILURES) throw e instanceof IOException io ? io : new IOException(e);
                // Gone before anything moves: one that survived a failed move would be folded next time, counted twice.
                // Counted only once it is gone, so a delete that fails does not count the same lines again later
                long lost = lines(oldest);
                HostFile.delete(oldest).under(file.getParent()).ifPresent();
                foldFailures = 0;
                dropped.addAndGet(lost);
            }
        });
    }

    /** The lines of a file, best effort: the count of what a failed fold lost. */
    private static long lines(Path f) {
        try (var in = Files.lines(f, StandardCharsets.ISO_8859_1)) {
            return in.count();
        } catch (IOException | RuntimeException e) {
            return 1;
        }
    }
}
