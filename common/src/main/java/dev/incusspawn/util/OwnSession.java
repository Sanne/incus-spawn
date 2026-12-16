package dev.incusspawn.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Starts a command as the leader of a new session, under the pid the caller gets: out of the
 * starting command's process group and off its terminal, so a hangup or a Ctrl+C there does not
 * reach it (design/macos-and-vms.md "The macOS VM outlives whatever started it", #971, #1425).
 * <p>
 * Java cannot call {@code setsid}. Linux has the {@code setsid} command, which execs the command in
 * its own place when it is not a process group leader, as a child of the JVM never is. macOS ships
 * none, so perl calls {@code setsid} and then execs the command. Without either the command is left
 * as it is, and runs in the caller's session as it used to.
 */
public final class OwnSession {

    private static final List<Path> SETSID = List.of(Path.of("/usr/bin/setsid"), Path.of("/bin/setsid"));
    private static final Path PERL = Path.of("/usr/bin/perl");
    private static final List<String> PERL_ENV = List.of("PERL5OPT", "PERL5LIB", "PERLLIB");
    /** Where {@link #apply} holds the user's perl settings while the one-liner starts. */
    private static final String HELD = "ISX_HELD_";
    private static final long TERM_MILLIS = 2_000;
    /** How long {@link #stop(List)} waits after the SIGTERM before the SIGKILL. */
    static final Duration TERM = Duration.ofMillis(TERM_MILLIS);
    private static final long REAP_MILLIS = 5_000;
    /** The longest {@link #stop} waits, past which it returns with what is left still running. */
    static final Duration STOP_BOUND = Duration.ofMillis(TERM_MILLIS + REAP_MILLIS);

    /** What {@link #start} started and is still running: stopped when isx exits. */
    private static final Set<Process> RUNNING = ConcurrentHashMap.newKeySet();
    private static final AtomicBoolean STOP_ON_EXIT = new AtomicBoolean();
    private static final AtomicBoolean EXITING = new AtomicBoolean();

    private OwnSession() {}

    /** Whether {@link #command} can start a session here. */
    public static boolean available() {
        return !wrapper().isEmpty();
    }

    /** The command that runs {@code cmd} as the leader of a new session, or {@code cmd} when nothing can. */
    public static List<String> command(List<String> cmd) {
        return prefixed(wrapper(), cmd);
    }

    /** macOS's way, apart so that Linux tests run it too. */
    static List<String> viaPerl(List<String> cmd) {
        return prefixed(perl(), cmd);
    }

    /**
     * Makes {@code builder} start its command through {@link #command}. The user's perl settings are
     * for their scripts, and can stop the one-liner from loading: the perl wrapper runs without them,
     * and gives them back to the command it execs (a Git credential helper in perl may need them).
     */
    public static ProcessBuilder apply(ProcessBuilder builder) {
        return apply(builder, wrapper());
    }

    /** macOS's way, apart so that Linux tests run it too. */
    static ProcessBuilder applyViaPerl(ProcessBuilder builder) {
        return apply(builder, perl());
    }

    private static ProcessBuilder apply(ProcessBuilder builder, List<String> wrapper) {
        builder.command(prefixed(wrapper, builder.command()));
        if (wrapper.equals(perl())) {
            var env = builder.environment();
            for (var name : PERL_ENV) {
                env.remove(HELD + name);
                var value = env.remove(name);
                if (value != null) env.put(HELD + name, value);
            }
        }
        return builder;
    }

    private static List<String> prefixed(List<String> wrapper, List<String> cmd) {
        var wrapped = new ArrayList<>(wrapper);
        wrapped.addAll(cmd);
        return wrapped;
    }

    /**
     * Starts {@code builder}'s command through {@link #apply}, for a host process isx waits on: out of
     * the terminal's process group, the Ctrl+C that ends isx no longer stops it, so isx stops it, and
     * whatever it started, when it exits first (#1425).
     */
    public static Process start(ProcessBuilder builder) throws IOException {
        var process = apply(builder).start();
        if (!STOP_ON_EXIT.get()) {
            synchronized (STOP_ON_EXIT) {
                if (!STOP_ON_EXIT.get()) {
                    try {
                        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().unstarted(OwnSession::stopOnExit));
                    } catch (IllegalStateException exiting) {
                        EXITING.set(true); // the hooks are already running and take no more
                    }
                    STOP_ON_EXIT.set(true);
                }
            }
        }
        RUNNING.add(process);
        process.onExit().thenRun(() -> RUNNING.remove(process));
        // Started while the hook stops the others, by a thread that outlived their failure: it would outlive isx.
        if (EXITING.get()) {
            stop(List.of(process));
            throw new IOException("isx is exiting");
        }
        return process;
    }

    /** Leaves {@code process}, which {@link #start} started, running when isx exits: it was detached to outlive isx. */
    static void release(Process process) {
        RUNNING.remove(process);
    }

    private static void stopOnExit() {
        EXITING.set(true);
        stopRunning();
    }

    /**
     * Stops everything {@link #start} started that is still running, in one bounded pass: a process
     * that even SIGKILL cannot end (D state on a hung mount) must not hold isx's exit. One started
     * after {@link #EXITING} is set stops itself in {@link #start}.
     */
    static void stopRunning() {
        stop(List.copyOf(RUNNING));
    }

    /**
     * Stops {@code processes} and every process they started, then waits (bounded) until they are
     * gone: a SIGTERM first, so each can clean up (Git removes its temporary packs and locks), then a
     * SIGKILL for whatever is left. Waits through interrupts and says whether one came; the caller
     * restores the flag once its own cleanup is done.
     */
    public static boolean stop(List<Process> processes) {
        return stop(processes, TERM);
    }

    /**
     * {@link #stop(List)}, with {@code grace} after the SIGTERM rather than the usual two seconds,
     * for a process whose own shutdown takes longer and must not be cut short.
     */
    public static boolean stop(List<Process> processes, Duration grace) {
        return tree(processes.stream().map(Process::toHandle).toList()).terminate().finish(grace);
    }

    /**
     * {@code roots} and every process they started, listed now: while a root still runs its
     * children are its descendants, and once it exits they are not, so a stop that waits for a
     * root to exit lists the tree before it signals anything.
     */
    public static Tree tree(List<ProcessHandle> roots) {
        var members = new ArrayList<ProcessHandle>();
        for (var root : roots) {
            members.addAll(root.descendants().toList());
            members.add(root);
        }
        return new Tree(members);
    }

    /** A process tree listed by {@link #tree}, stopped in two steps: the SIGTERM, then the wait and the SIGKILL. */
    public static final class Tree {
        private final List<ProcessHandle> members;

        private Tree(List<ProcessHandle> members) {
            this.members = members;
        }

        /** Sends SIGTERM to every member still running. */
        public Tree terminate() {
            members.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroy);
            return this;
        }

        /**
         * Waits up to {@code grace} for the members to exit, then sends SIGKILL to what is left and to
         * what a member started meanwhile, and waits for them, bounded. Says whether an interrupt came.
         */
        public boolean finish(Duration grace) {
            boolean interrupted = awaitExit(members, grace.toMillis());
            // What a member started during the SIGTERM grace, a shell's next command, is listed now, while it is still in the tree
            for (var member : List.copyOf(members)) {
                if (!member.isAlive()) continue;
                member.descendants().filter(h -> !members.contains(h)).forEach(members::add);
            }
            // Even after an interrupt: a helper that ignores SIGTERM must not survive.
            members.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
            return awaitExit(members, REAP_MILLIS) | interrupted;
        }
    }

    private static boolean awaitExit(List<ProcessHandle> tree, long millis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        boolean interrupted = false;
        for (var handle : tree) {
            while (true) {
                try {
                    handle.onExit().get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (Exception gone) {
                    break;
                }
            }
        }
        return interrupted;
    }

    /** setsid where there is one, else perl, else nothing; looked up per call, never at image build. */
    private static List<String> wrapper() {
        for (var setsid : SETSID) {
            // No "--": an old busybox setsid would exec it. No command here starts with a dash.
            if (Files.isExecutable(setsid)) return List.of(setsid.toString());
        }
        return Files.isExecutable(PERL) ? perl() : List.of();
    }

    private static List<String> perl() {
        return List.of(PERL.toString(), "-MPOSIX=setsid", "-e",
                "for (qw(" + String.join(" ", PERL_ENV) + ")) { my $held = delete $ENV{'" + HELD + "' . $_};"
                        + " $ENV{$_} = $held if defined $held }"
                        + " setsid(); exec { $ARGV[0] } @ARGV or die qq(exec $ARGV[0]: $!\\n)", "--");
    }
}
