package dev.incusspawn.incus;

import dev.incusspawn.util.Subprocess;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * The terminfo entry a guest is given for a terminal type its image does not ship, read from the
 * host once per process, and the instances this process saw holding it (#3381).
 *
 * <p>The host's {@code infocmp -x} runs once per term in the background, so a branch starts it
 * beside the copy and only the setup script, built after the start, waits for it. In the TUI every
 * later branch and shell takes the same answer. Only an answer is kept: the entry, or infocmp
 * saying the host has none. A read that timed out or failed otherwise is read again by the next
 * caller, so one slow fork does not leave the rest of the session without the entry.
 *
 * <p>Both maps start empty in a native image and are filled only at run time.
 */
public final class Terminfo {

    /** What the host's {@code infocmp -x} said about a term. */
    public sealed interface HostAnswer {
        /** The terminfo source a guest's {@code tic} compiles, or null when there is none to give. */
        default String source() {
            return null;
        }
    }

    /** The host has the entry, as {@code infocmp -x} printed it. */
    public record Entry(String source) implements HostAnswer {}

    /** {@code infocmp} exited non-zero: the host has no entry for the term, so no guest can be given one. */
    public record NoEntry() implements HostAnswer {}

    /** The read timed out, printed too much or could not run: nothing is known, and it is read again. */
    public record Unread() implements HostAnswer {}

    private static final CompletableFuture<HostAnswer> STOCK = CompletableFuture.completedFuture(new NoEntry());

    /** The host's answer per term, only while it is being read or once it is an answer. */
    private static final ConcurrentHashMap<String, CompletableFuture<HostAnswer>> HOST = new ConcurrentHashMap<>();

    /** Instance ({@code volatile.uuid}) and term pairs whose guest holds the entry, or needs none from the host. */
    private static final Set<String> HELD = ConcurrentHashMap.newKeySet();

    /** How long {@code infocmp} may take: it reads one small file. */
    private static final java.time.Duration READ_LIMIT = java.time.Duration.ofSeconds(5);
    /** The most of its output kept: an entry is a few KiB. */
    private static final int READ_OUTPUT = 64 * 1024;
    /** The most of its stderr kept, which is never read. */
    private static final int READ_ERRORS = 4 * 1024;

    private Terminfo() {}

    /**
     * The host's description of {@code term}, the source a guest's {@code tic} compiles: started on
     * first call, then the same answer. Completes with null when there is none to give, a stock
     * term included, and at once for one.
     */
    public static CompletableFuture<String> fromHost(String term) {
        return answer(term).thenApply(HostAnswer::source);
    }

    /** What the host said about {@code term}: started on first call, then the same answer. */
    static CompletableFuture<HostAnswer> answer(String term) {
        return answer(term, Terminfo::readHost);
    }

    /** {@link #answer(String)}, reading a term with {@code read}. */
    static CompletableFuture<HostAnswer> answer(String term, Function<String, HostAnswer> read) {
        if (term == null || term.isEmpty() || InteractiveShell.isStockTerm(term)) return STOCK;
        var reading = HOST.computeIfAbsent(term, t -> CompletableFuture.supplyAsync(() -> read.apply(t),
                        task -> Thread.ofVirtual().name("isx-host-terminfo").start(task))
                .exceptionally(failed -> new Unread()));
        // Not an answer: the next caller reads again. Registered once the read is in the map, so a
        // read that ended before it was put there is still taken out
        reading.thenAccept(got -> {
            if (got instanceof Unread) HOST.remove(term, reading);
        });
        return reading;
    }

    /**
     * The host's {@code infocmp -x term}, its stdout alone: a warning it prints on stderr is not
     * terminfo source, and the guest's {@code tic} would read it as such.
     */
    private static HostAnswer readHost(String term) {
        var outcome = Subprocess.command(List.of("infocmp", "-x", term)).timeout(READ_LIMIT).noInput()
                .capture(READ_OUTPUT, READ_ERRORS).run();
        if (!(outcome instanceof Subprocess.Outcome.Exited exited)) return new Unread();
        if (exited.code() != 0) return new NoEntry();
        if (exited.out().stdoutBytes() > READ_OUTPUT) return new Unread();
        var source = exited.out().stdout().forParsing().strip();
        return source.isEmpty() ? new Unread() : new Entry(source);
    }

    /**
     * Whether this process already saw the instance {@code instanceId} hold the entry for
     * {@code term}, or found the host has none to give it. An instance made again under the same
     * name has another id, so it is checked again.
     */
    static boolean known(String instanceId, String term) {
        return instanceId != null && !instanceId.isEmpty() && HELD.contains(key(instanceId, term));
    }

    /** Remembers that the instance {@code instanceId} needs nothing more for {@code term}. */
    static void remember(String instanceId, String term) {
        if (instanceId != null && !instanceId.isEmpty()) HELD.add(key(instanceId, term));
    }

    private static String key(String instanceId, String term) {
        return instanceId + '\n' + term;
    }
}
