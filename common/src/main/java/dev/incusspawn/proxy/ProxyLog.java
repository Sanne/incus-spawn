package dev.incusspawn.proxy;

import dev.incusspawn.Environment;
import dev.incusspawn.config.SecretRedactor;

import java.io.IOException;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** The proxy's log lines. A credential shape in one is redacted before it is written (#3163). */
public final class ProxyLog {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.ROOT);
    private static final int ASYNC_QUEUE_CAPACITY = 4096;
    private static final int ASYNC_DRAIN_BATCH = 256;

    private static volatile Boolean debugOverride;
    private static volatile boolean stderrSuppressed;
    private static volatile AsyncWriter asyncWriter;

    private ProxyLog() {}

    /**
     * Routes lifecycle log writes through a bounded background writer so logging from the proxy's
     * Vert.x event loop never blocks on filesystem I/O. Short-lived CLI commands leave this off so
     * their lifecycle entries land on disk before exit.
     */
    public static synchronized void enableAsyncFileWrites() {
        if (asyncWriter == null) {
            asyncWriter = new AsyncWriter(ASYNC_QUEUE_CAPACITY, true);
            // The writer is a daemon thread: an exit through System.exit, which no caller's
            // finally sees, still gets what is queued onto disk
            Runtime.getRuntime().addShutdownHook(new Thread(ProxyLog::flushAsyncFileWrites, "isx-proxy-log-flush"));
        }
    }

    /** Waits briefly for queued async log writes to reach disk (for proxy shutdown and tests). */
    public static void flushAsyncFileWrites() {
        var writer = asyncWriter;
        if (writer != null) writer.flush();
    }

    /** Stops async file writes after flushing; for tests that isolate async mode. */
    static synchronized void disableAsyncFileWrites() {
        var writer = asyncWriter;
        asyncWriter = null;
        if (writer != null) writer.close();
    }

    /**
     * Suppress stderr output while the TUI owns the terminal.  File logging continues
     * unconditionally so the lifecycle log stays complete.
     *
     * @return the previous setting, for a caller that puts it back
     */
    public static boolean setSuppressStderr(boolean suppress) {
        var previous = stderrSuppressed;
        stderrSuppressed = suppress;
        return previous;
    }

    public static boolean isDebugEnabled() {
        var v = debugOverride;
        return v != null ? v : Boolean.getBoolean("isx.proxy.debug");
    }

    public static void setDebugEnabled(boolean enabled) {
        debugOverride = enabled;
    }

    public static void debug(String message) {
        if (!isDebugEnabled()) return;
        logToFile("DEBUG", message);
    }

    /**
     * A line for stderr alone, never the lifecycle log: what a person watching the proxy may want,
     * such as a request's debug line, which a lifecycle log of starts and reloads does not keep.
     */
    public static void trace(String message) {
        if (stderrSuppressed) return;
        // No level of its own: such a line names its kind, as "[debug] ..." does
        System.err.println(now() + " " + SecretRedactor.scrubOwnText(message));
    }

    /**
     * {@link #trace}, then {@code failure}'s stack trace, on stderr alone: a request that failed
     * unexpectedly, whose trace a person reading the console wants and the lifecycle log does not.
     */
    public static void trace(String message, Throwable failure) {
        if (stderrSuppressed) return;
        trace(message);
        printStackTrace(failure);
    }

    /**
     * Lines the daemon shows as they are, on stdout: its help, its version and the banner it
     * starts with, which the console tee ({@link #teeConsoleTo}) keeps in the proxy log. The
     * proxy's one way to stdout (#1703), as {@link #trace} and the levels are to stderr.
     */
    public static void stdout(String... lines) {
        // Silent while the TUI draws, as stderr is
        if (stderrSuppressed) return;
        for (var line : lines) System.out.println(line);
    }

    /** A field of the start banner on {@link #stdout}: {@code "  Version:       0.4.0 (abc)"}, its label laid out here. */
    public static void field(String label, Object value) {
        stdout("  " + String.format("%-14s", label + ":") + " " + value);
    }

    /** An option of the help on {@link #stdout}: {@code "  --port <port>         Port the proxy serves instances on"}. */
    public static void option(String flag, String description) {
        stdout("  " + String.format("%-21s", flag) + " " + description);
    }

    /**
     * From here on, everything the daemon writes to stdout and stderr also goes to {@code
     * logFile}: its whole console, which {@code isx proxy logs} follows. Warns, and goes on,
     * when the file cannot be opened.
     */
    public static void teeConsoleTo(Path logFile) {
        try {
            Files.createDirectories(logFile.getParent());
            OutputStream fileOut = new FileOutputStream(logFile.toFile(), true);
            var writer = asyncWriter;
            if (writer != null) {
                fileOut = writer.asyncOutputStream(fileOut);
            }
            System.setOut(new PrintStream(new TeeOutputStream(System.out, fileOut), true));
            System.setErr(new PrintStream(new TeeOutputStream(System.err, fileOut), true));
        } catch (IOException e) {
            warn("Could not open log file " + logFile + ": " + e.getMessage());
        }
    }

    /** Writes every byte to the console and to a file. */
    public static final class TeeOutputStream extends OutputStream {
        private final OutputStream console;
        private final OutputStream file;

        public TeeOutputStream(OutputStream console, OutputStream file) {
            this.console = console;
            this.file = file;
        }

        @Override
        public void write(int b) throws IOException {
            console.write(b);
            file.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            console.write(b, off, len);
            file.write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            console.flush();
            file.flush();
        }

        @Override
        public void close() throws IOException {
            file.close();
        }
    }

    public static void info(String message) {
        log("INFO", message);
    }

    /** {@link #warn}, with lines of advice under it, each its own log line. */
    public static void warn(String message, String... details) {
        log("WARN", message, details);
    }

    /** {@link #error}, with lines of advice under it, each its own log line. */
    public static void error(String message, String... details) {
        log("ERROR", message, details);
    }

    public static void warn(String message) {
        log("WARN", message);
    }

    public static void error(String message) {
        log("ERROR", message);
    }

    /** {@link #error}, then {@code failure}'s stack trace on stderr, which the lifecycle log does not keep. */
    public static void error(String message, Throwable failure) {
        error(message);
        if (!stderrSuppressed) printStackTrace(failure);
    }

    /** The trace quotes the failure's message, and each cause's. */
    private static void printStackTrace(Throwable failure) {
        var trace = new StringWriter();
        failure.printStackTrace(new PrintWriter(trace, true));
        System.err.print(SecretRedactor.scrubOwnText(trace.toString()));
    }

    private static void log(String level, String message) {
        var line = now() + " [" + level + "] " + SecretRedactor.scrubOwnText(message);
        if (!stderrSuppressed) System.err.println(line);
        writeToFile(line);
    }

    /** {@link #log}, then each detail as a line of its own at the same level. */
    private static void log(String level, String message, String... details) {
        log(level, message);
        for (var detail : details) log(level, detail);
    }

    private static void logToFile(String level, String message) {
        writeToFile(now() + " [" + level + "] " + SecretRedactor.scrubOwnText(message));
    }

    private static String now() {
        return LocalDateTime.now().format(FMT);
    }

    private static void writeToFile(String line) {
        var writer = asyncWriter;
        if (writer != null) {
            writer.enqueueLifecycle(Environment.proxyLifecycleLogFile(), line);
            return;
        }
        writeSync(Environment.proxyLifecycleLogFile(), line + System.lineSeparator());
    }

    private static void writeSync(Path path, String text) {
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, text,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {}
    }

    /**
     * Single background writer for both the lifecycle log and the console tee file: callers enqueue
     * without blocking on disk I/O, and bursts are coalesced into one write per drained batch.
     * What a full queue refuses is lost, and counted until a notice saying so is written to the
     * file it was meant for: the lifecycle log for its lines, proxy.log for the console's.
     */
    static final class AsyncWriter {
        /** A file the console is copied to, with the writes to it the queue refused. */
        private static final class Tee {
            final OutputStream stream;
            final AtomicInteger dropped = new AtomicInteger();

            Tee(OutputStream stream) {
                this.stream = stream;
            }
        }

        private record LifecycleLine(Path path, String line) {}
        private record FileChunk(Tee tee, byte[] bytes) {}
        private record CloseStream(Tee tee) {}

        private static final Object STOP = new Object();

        private final ArrayBlockingQueue<Object> queue;
        // The slots console output leaves free, for lifecycle lines: a burst of console output
        // under --debug must not push out a warning that `isx proxy start` shows
        private final int keptForLines;
        // Lifecycle lines the queue refused, and the file the last of them was for; the path is
        // set before the count, so a writer that sees a count sees a path
        private final AtomicInteger droppedLines = new AtomicInteger();
        private volatile Path droppedLinesPath;
        private final List<Tee> tees = new CopyOnWriteArrayList<>();
        private final Thread thread;

        /** {@code start} false leaves the queue to {@link #drainOnce}, for tests. */
        AsyncWriter(int capacity, boolean start) {
            queue = new ArrayBlockingQueue<>(capacity);
            keptForLines = capacity / 4;
            thread = new Thread(this::run, "isx-proxy-log");
            thread.setDaemon(true);
            if (start) thread.start();
        }

        void enqueueLifecycle(Path path, String line) {
            if (!queue.offer(new LifecycleLine(path, line))) {
                droppedLinesPath = path;
                droppedLines.incrementAndGet();
            }
        }

        OutputStream asyncOutputStream(OutputStream underlying) {
            var tee = new Tee(underlying);
            tees.add(tee);
            return new OutputStream() {
                @Override
                public void write(int b) {
                    enqueueChunk(tee, new byte[]{(byte) b});
                }

                @Override
                public void write(byte[] b, int off, int len) {
                    if (len <= 0) return;
                    var copy = new byte[len];
                    System.arraycopy(b, off, copy, 0, len);
                    enqueueChunk(tee, copy);
                }

                @Override
                public void close() {
                    if (!queue.offer(new CloseStream(tee))) {
                        tees.remove(tee);
                        try { underlying.close(); } catch (IOException ignored) {}
                    }
                }
            };
        }

        private void enqueueChunk(Tee tee, byte[] bytes) {
            // Racy by a slot or two when writers meet, which only moves where the line is drawn
            if (queue.remainingCapacity() <= keptForLines || !queue.offer(new FileChunk(tee, bytes))) {
                tee.dropped.incrementAndGet();
            }
        }

        void flush() {
            var latch = new CountDownLatch(1);
            try {
                if (queue.offer(latch, 500, TimeUnit.MILLISECONDS)) {
                    latch.await(2, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        void close() {
            flush();
            queue.offer(STOP);
            try {
                thread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private void run() {
            var batch = new ArrayList<Object>(ASYNC_DRAIN_BATCH);
            var pending = new Pending();
            while (true) {
                try {
                    batch.clear();
                    batch.add(queue.take());
                } catch (InterruptedException e) {
                    return;
                }
                try {
                    if (write(batch, pending)) return;
                } catch (RuntimeException e) {
                    // One bad batch must not end the thread: every later line would wait in a
                    // queue nobody drains, and each flush would wait out its timeout
                    pending.lines.setLength(0);
                    pending.path = null;
                    pending.written.clear();
                    // The batch's flushes and stop are still owed: a waiter would otherwise wait
                    // out its timeout, and close() would leave the thread running
                    var stop = false;
                    for (var item : batch) {
                        if (item instanceof CountDownLatch latch) latch.countDown();
                        else if (item == STOP) stop = true;
                    }
                    if (stop) return;
                }
            }
        }

        /** Writes what is queued now, as the writer thread does with each batch; for tests. */
        void drainOnce() {
            var batch = new ArrayList<Object>(ASYNC_DRAIN_BATCH);
            write(batch, new Pending());
        }

        /** Writes {@code batch} and what the queue holds after it; true once told to stop. */
        private boolean write(List<Object> batch, Pending pending) {
            queue.drainTo(batch, ASYNC_DRAIN_BATCH - batch.size());
            boolean stop = false;
            for (var item : batch) {
                if (item instanceof LifecycleLine ll) {
                    pending.add(ll);
                } else if (item instanceof FileChunk fc) {
                    try {
                        fc.tee().stream.write(fc.bytes());
                        pending.written.add(fc.tee());
                    } catch (IOException ignored) {}
                } else if (item instanceof CloseStream cs) {
                    tees.remove(cs.tee());
                    pending.written.remove(cs.tee());
                    try { cs.tee().stream.close(); } catch (IOException ignored) {}
                } else if (item instanceof CountDownLatch latch) {
                    settle(pending);
                    latch.countDown();
                } else if (item == STOP) {
                    stop = true;
                }
            }
            settle(pending);
            return stop;
        }

        /** Lifecycle lines gathered for one write, and the tee files written since the last flush. */
        private static final class Pending {
            final StringBuilder lines = new StringBuilder(1024);
            Path path;
            final java.util.Set<Tee> written = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

            void add(LifecycleLine ll) {
                if (path != null && !path.equals(ll.path())) writeLines();
                path = ll.path();
                lines.append(ll.line()).append(System.lineSeparator());
            }

            void writeLines() {
                if (path != null && !lines.isEmpty()) writeSync(path, lines.toString());
                lines.setLength(0);
                path = null;
            }
        }

        /** Writes what is gathered, then a notice of anything lost, and flushes the tee files. */
        private void settle(Pending pending) {
            pending.writeLines();
            // Read before the path, which enqueueLifecycle sets first; taken off only once written
            int lost = droppedLines.get();
            if (lost > 0 && writeOk(droppedLinesPath, notice(lost, "log lines"))) {
                droppedLines.addAndGet(-lost);
            }
            for (var tee : tees) {
                int chunks = tee.dropped.get();
                if (chunks <= 0) continue;
                try {
                    tee.stream.write(notice(chunks, "writes of console output")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    tee.dropped.addAndGet(-chunks);
                    pending.written.add(tee);
                } catch (IOException ignored) {}
            }
            for (var tee : pending.written) {
                try { tee.stream.flush(); } catch (IOException ignored) {}
            }
            pending.written.clear();
        }

        private static String notice(int lost, String what) {
            return now() + " [WARN] Dropped " + lost + " " + what
                    + " while the log writer's queue was full" + System.lineSeparator();
        }

        private static boolean writeOk(Path path, String text) {
            if (path == null) return false;
            try {
                Files.createDirectories(path.getParent());
                Files.writeString(path, text, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                return true;
            } catch (IOException e) {
                return false;
            }
        }
    }
}
