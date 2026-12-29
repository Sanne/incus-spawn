package dev.incusspawn.mcp;

import dev.incusspawn.config.Printed;
import dev.incusspawn.incus.ExecScript;
import dev.incusspawn.incus.ExecTimeLimitException;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.config.McpConfig;
import dev.incusspawn.util.Report;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The session's background tasks: commands started with {@code exec(background)} and agents
 * started with {@code delegate}. The task's files and systemd unit in the instance are its state;
 * this registry only remembers which tasks are this session's and where they run.
 *
 * <p>Callers check ownership once at the tool boundary ({@link #require}, or
 * {@code McpSession.requireOwned} for an instance) and pass what they checked in.
 */
final class Tasks {
    private static final Pattern TASK_ID = Pattern.compile("[a-z0-9-]+");

    static final String COMMAND = "command";
    static final String AGENT = "agent";
    static final int STATUS_TAIL = 64 * 1024;
    static final int RESULT_TAIL = 256 * 1024;

    /**
     * What a task's runs use: its {@code model} and its {@code effort}, each null when the
     * coordinator chose none. For Claude and opencode, an effort not chosen is the template's,
     * filled in by {@link #withDefaultEffort} ({@code McpTools.forAgent}), and {@code task_status}
     * reports it as the task's. A later turn keeps what it does not choose again.
     */
    record Profile(String model, String effort) {
        static final Profile NONE = new Profile(null, null);

        Profile(String model) {
            this(model, null);
        }

        Profile with(Profile override) {
            if (override == null) return this;
            return new Profile(override.model != null ? override.model : model,
                    override.effort != null ? override.effort : effort);
        }

        /** This, with {@code fallback} as its effort when it has none. */
        Profile withDefaultEffort(String fallback) {
            return effort != null || fallback == null ? this : new Profile(model, fallback);
        }
    }

    /**
     * A task. {@code cwd} is where every run of it works: Claude Code keeps its sessions per
     * directory, so a resumed agent must start where the first run did. {@code launching} marks
     * a run whose slot is reserved but whose launch has not returned: it counts as running, and
     * the state probe (which cannot see it yet) must not say otherwise. {@code state} is its
     * state as this session last saw it, in {@link OutputSchemas#TASK_STATES}'s words.
     * {@code key} is the idempotency key it was started under, null for none.
     * {@code adopted} marks a task {@link #adopt} read from inside an instance: its key was written
     * by the guest, so it matches only in that instance (see {@link #keyed}). The constructors
     * without it make a task this session started, which is not adopted.
     */
    record Task(String id, String instance, String kind, String cwd, Profile profile, int runs, String state,
                boolean launching, String key, DelegateAgent agent, boolean adopted) {
        Task(String id, String instance, String kind, String cwd, Profile profile, int runs, String state,
             boolean launching, String key, DelegateAgent agent) {
            this(id, instance, kind, cwd, profile, runs, state, launching, key, agent, false);
        }
        Task(String id, String instance, String kind, String cwd, Profile profile, int runs, String state,
             boolean launching, String key) {
            this(id, instance, kind, cwd, profile, runs, state, launching, key,
                    AGENT.equals(kind) ? DelegateAgent.CLAUDE : null, false);
        }
        Task launchingRun(int n) { return new Task(id, instance, kind, cwd, profile, n, TaskWatcher.RUNNING, true, key, agent, adopted); }
        Task launched() { return new Task(id, instance, kind, cwd, profile, runs, TaskWatcher.RUNNING, false, key, agent, adopted); }
        /** With {@code read} applied, unless a later run than it is of was reserved or launched since. */
        Task withReading(Reading read) { return isStale(read.run()) ? this : withState(read.state()); }
        /** Whether what was read of {@code run} says nothing about the task as it is now. */
        boolean isStale(int run) { return launching || run < runs; }
        private Task withState(String s) { return new Task(id, instance, kind, cwd, profile, runs, s, false, key, agent, adopted); }
        Task withProfile(Profile p) { return new Task(id, instance, kind, cwd, p, runs, state, launching, key, agent, adopted); }
        boolean running() { return TaskWatcher.RUNNING.equals(state); }
        boolean busy() { return running() || launching; }
    }

    /** The state an exec read of a task, and the run it read it of. */
    private record Reading(int run, String state) {}

    /**
     * What the event log's start line of a run says besides the task (#2428): the caller's
     * {@code activity} for this run alone, and the instance's incarnation ({@code created_at})
     * from the read the tool already made; either null when not known.
     */
    record RunNote(String activity, String incarnation) {
        static final RunNote NONE = new RunNote(null, null);
    }

    /** A task, with its instance's config as read when checking that this session owns it. */
    record Owned(Task task, Map<String, String> metadata) {}

    /**
     * One look at a task. {@code state} is {@code running}, {@code finished}, {@code attached}
     * (finished, and a person is now in its conversation: {@code attachedPid} is their Claude
     * Code), {@code lost} (its unit is gone without recording an exit: the instance restarted,
     * or it was killed), or {@code unknown} when systemd could not be asked. A person can also
     * join while a run is still going; the state stays {@code running}, with the pid set.
     * {@code startedAt} and {@code lastActivity} are when the current run started and last
     * wrote output, by the instance's clock; null when it has not. With a pid,
     * {@code attachedTty} says whether that agent has a controlling terminal, and
     * {@code attachedLastInputAt} when that terminal last had input (null without one): facts for
     * the caller to weigh, which never change the state. {@code output} and {@code stderr} are
     * what the task printed: raw only where a coordinator reads them, scrubbed in isx's own messages.
     */
    record Status(String state, int run, Integer exit, long outputBytes,
                  long stderrBytes, Printed output, Printed stderr, Long attachedPid,
                  Instant startedAt, Instant lastActivity, String sessionId, boolean sessionGone,
                  boolean attachedTty, Instant attachedLastInputAt) {
        boolean running() {
            return "running".equals(state);
        }
    }

    /** A session id as a task may record it: anything else is not resumed, and never reaches a shell. */
    static final java.util.regex.Pattern SESSION_ID = java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");

    private final McpSession session;
    private final InstanceBackend backend;
    private final Supplier<McpConfig> config;
    private final Map<String, Task> tasks = new LinkedHashMap<>();
    /** Instances whose task read is under way or failed last ({@link #unread}). */
    private final java.util.Set<String> unread = ConcurrentHashMap.newKeySet();
    private final AtomicLong counter = new AtomicLong();
    // Task ids outlive the session that made them (an adopting session takes the tasks over),
    // so they must not collide with a later session's: a counter alone, or a pid, would.
    private final String tag = McpSession.randomSuffix(4);
    /** How long counting other sessions' tasks waits for an instance before counting it as none. */
    Duration elsewhereTimeout = Duration.ofSeconds(10);
    /** How long an instance that did not answer in time is not asked again (counting as none). */
    Duration elsewhereCooldown = Duration.ofMinutes(10);
    /** What the two above are measured on: a test moves it instead of waiting (#3788). */
    java.util.function.LongSupplier elsewhereClock = System::nanoTime;
    /**
     * Probes of other sessions' instances not yet over, by instance: never more than one each, so
     * the reservations that arrive while a silent instance is first waited for share its probe
     * rather than each starting another {@code su -} in it. Package-private for tests.
     */
    final Map<String, CompletableFuture<Long>> probing = new ConcurrentHashMap<>();
    /** Instances that did not answer in time, with when ({@link #elsewhereClock}) to ask again. */
    private final Map<String, Long> quietUntil = new ConcurrentHashMap<>();

    private final TaskWatcher watcher = new TaskWatcher(this::watchRound, this::untilWatchedEnds);
    /** The watcher's wait under way, null for none, and what {@link #watchedChanged()} says to it. */
    private volatile TaskWait watching;
    private final Semaphore watchedChanged = new Semaphore(0);
    /** The runs' start and end lines in the event log. */
    private final TaskRunLog runLog = new TaskRunLog();
    /** Instances whose last watch exec failed: polled again only by the next slow round. */
    private final java.util.Set<String> unanswered = java.util.concurrent.ConcurrentHashMap.newKeySet();

    Tasks(McpSession session, InstanceBackend backend, Supplier<McpConfig> config) {
        this.session = session;
        this.backend = backend;
        this.config = config;
    }

    /** What tells a client that opted in when a task changes state. */
    TaskWatcher watcher() {
        return watcher;
    }

    List<Task> all() {
        // Outside the lock: forgetting may ask Incus why, and tell a watching client.
        forgetUnheld();
        synchronized (this) {
            return List.copyOf(tasks.values());
        }
    }

    /** {@link #all()}, after asking each instance with a task believed running which have finished. */
    List<Task> allRefreshed() {
        refreshStates();
        return all();
    }

    /**
     * Forget the tasks of instances this session no longer holds -- another session adopted
     * them, or they are gone -- so they neither count against the limit nor get watched.
     */
    private void forgetUnheld() {
        java.util.Set<String> instances;
        synchronized (this) {
            instances = tasks.values().stream().map(Task::instance)
                    .collect(Collectors.toCollection(java.util.HashSet::new));
        }
        instances.addAll(unread);
        instances.forEach(this::forgetIfUnheld);
    }

    /** This session's task, after checking the session still owns its instance and it is running. */
    Owned require(String id) {
        var task = lookup(id);
        return new Owned(task, session.requireRunning(task.instance()));
    }

    /**
     * {@link #require} for several tasks, for a caller that copes with a stopped instance itself
     * (waiting reads it as unknown): ownership is checked once per distinct instance.
     */
    List<Task> requireHeld(List<String> ids) {
        var resolved = new java.util.ArrayList<Task>(ids.size());
        var checked = new java.util.HashSet<String>();
        for (var id : ids) {
            var task = lookup(id);
            if (checked.add(task.instance())) session.requireOwned(task.instance());
            resolved.add(task);
        }
        return resolved;
    }

    private Task lookup(String id) {
        Task task;
        synchronized (this) {
            task = tasks.get(id);
        }
        if (task == null) {
            throw new ToolError(ToolError.Code.NOT_FOUND, "this session has no task '" + id + "'. Tasks are listed by list_instances; "
                    + "a task of an instance another session held becomes yours with adopt_instance.");
        }
        return task;
    }

    /**
     * Start a background command in {@code instance}, which the caller checked is owned, under
     * idempotency key {@code key} (null for none), which the caller looked for with {@link #keyed}.
     */
    Task startCommand(String instance, String cwd, Map<String, String> env, String command, String key) {
        return startCommand(instance, cwd, env, command, key, RunNote.NONE);
    }

    /** {@link #startCommand}, with what the event log's start line says of the run. */
    Task startCommand(String instance, String cwd, Map<String, String> env, String command, String key, RunNote note) {
        var task = reserve(null, null, new Task(nextId(), instance, COMMAND, cwd, Profile.NONE, 1, TaskWatcher.RUNNING, true, key), true);
        return launch(task, null, null, t -> TaskScripts.commandRun(t.id(), cwd, env, command), "", note);
    }

    /**
     * This session's task started under idempotency key {@code key} in {@code instance}, which
     * a call repeating that start gets back instead of a second task; null if there is none.
     * Refused when the key started a task of the other kind, or in another instance: a repeat
     * names what the first call named, and is never redirected. Refused too while the first call
     * is still launching it: call again once it has returned. A key is matched only among this
     * session's tasks, those it started and those {@link #adopt} read from an instance it holds.
     * A null {@code instance} is one not made yet: any task this session started under the key
     * is refused. An adopted task's key was written by its guest, so it matches only in its own
     * instance and is never refused elsewhere or for a null {@code instance}: a guest cannot
     * block a key in another instance, and a {@code delegate} replaying a key that only an
     * adopted task holds makes a new instance.
     */
    Task keyed(String instance, String kind, String key) {
        // Not a task of an instance another session has taken since: that key is not this session's.
        forgetUnheld();
        synchronized (this) {
            var t = keyedLocked(instance, kind, key);
            if (t != null && t.launching() && t.runs() == 1) throw McpSession.stillUnderWay(key);
            return t;
        }
    }

    /** {@link #keyed}'s match, without the launching check. Holds the lock. */
    private Task keyedLocked(String instance, String kind, String key) {
        // A task in this instance answers first, whatever order the tasks were recorded in:
        // otherwise this session's task elsewhere and an adopted one here would win by turns.
        for (var t : tasks.values()) {
            if (!key.equals(t.key()) || !t.instance().equals(instance)) continue;
            if (!t.kind().equals(kind)) throw keyElsewhere(key, t);
            return t;
        }
        for (var t : tasks.values()) {
            // Keys read from inside an adopted guest are untrusted and only match within that instance.
            if (key.equals(t.key()) && !t.adopted()) throw keyElsewhere(key, t);
        }
        return null;
    }

    private static ToolError keyElsewhere(String key, Task t) {
        return new ToolError(ToolError.Code.INVALID_ARGUMENT, "idempotency_key '" + key + "' started task " + t.id()
                + ", " + (AGENT.equals(t.kind()) ? "an agent" : "a command") + " in " + t.instance()
                + "; a call repeating it must name the same instance and kind of task. Use a new key for a new task.");
    }

    /** Whether a task of {@code instance} was started under {@code key}: its instance is in use for it. */
    synchronized boolean startedUnder(String instance, String key) {
        return tasks.values().stream().anyMatch(t -> key.equals(t.key()) && t.instance().equals(instance));
    }

    /**
     * Start a delegated agent in {@code instance}, which the caller checked is owned, under
     * {@code profile}. Without {@code refresh}, the caller has just asked the instances
     * ({@link #checkCapacityForNewAgent}), so this session's are asked again only if the states as
     * last known would refuse: a refresh only ever frees slots. Other sessions' tasks are always
     * counted anew: they may have started more while the caller branched an instance. {@code key}
     * is its idempotency key (null for none), which the caller looked for with {@link #keyed}.
     */
    Task delegate(String instance, String cwd, String instruction, Profile profile,
                  boolean refresh, Runnable check, String key) {
        return delegate(instance, cwd, instruction, profile, refresh, check, key, DelegateAgent.CLAUDE);
    }

    Task delegate(String instance, String cwd, String instruction, Profile profile,
                  boolean refresh, Runnable check, String key, DelegateAgent agent) {
        return delegate(instance, cwd, instruction, profile, refresh, check, key, agent, RunNote.NONE);
    }

    /** {@link #delegate}, with what the event log's start line says of the run. */
    Task delegate(String instance, String cwd, String instruction, Profile profile,
                  boolean refresh, Runnable check, String key, DelegateAgent agent, RunNote note) {
        var task = reserve(null, null, new Task(nextId(), instance, AGENT, cwd, profile, 1, TaskWatcher.RUNNING, true, key, agent), refresh);
        return launch(task, null, check, Tasks::agentRun, instruction, note);
    }

    /**
     * Continue a finished agent task's conversation with a new message, where it started, under
     * its profile with {@code override} applied. {@code check} runs once the run's slot is
     * reserved, and refuses it by throwing.
     * Refused while a person is in that conversation: two writers would race on one session.
     * Checked when sent, so a person joining in the seconds after is not seen.
     */
    Task sendMessage(Task task, String message, Profile override, Runnable check) {
        return sendMessage(task, message, override, check, RunNote.NONE);
    }

    /** {@link #sendMessage}, with what the event log's start line says of the run. */
    Task sendMessage(Task task, String message, Profile override, Runnable check, RunNote note) {
        if (!AGENT.equals(task.kind())) throw new ToolError(ToolError.Code.INVALID_ARGUMENT, "task " + task.id() + " is a command, not a delegated agent.");
        task.agent().requireKnown();
        var current = status(task, 0);
        var attached = current.attachedPid();
        if (task.agent().recoversSession() && !current.running() && current.sessionId() == null) {
            // Codex's runner takes a sandbox before the model, opencode's and agy's only the model
            var empty = task.agent() == DelegateAgent.CODEX ? " '' ''" : " ''";
            var what = switch (task.agent()) {
                case CODEX -> "thread";
                case ANTIGRAVITY -> "conversation";
                default -> "session";
            };
            try {
                var recovered = run(task.instance(), "node -e " + ExecScript.quote(WorkerRunners.of(task.agent())) + " \""
                        + TaskScripts.dir(task.id()) + "\" recover" + empty, null).forParsing().strip();
                if (!SESSION_ID.matcher(recovered).matches())
                    throw new ToolError(ToolError.Code.WRONG_STATE, "the recovered " + what + " ID is not valid");
                attached = status(task, 0).attachedPid();
            } catch (ToolError e) {
                // No answer says nothing about the session: it may well be there
                if (timedOut(e)) throw e;
                throw new ToolError(ToolError.Code.WRONG_STATE, "task " + task.id()
                        + " has no recoverable " + task.agent().label + " " + what + " ID; start a new delegated task. " + e.getMessage());
            }
        }
        if (task.agent() == DelegateAgent.CLAUDE && !current.running() && current.sessionId() == null) {
            // The run would only refuse it: launching gains nothing.
            throw new ToolError(ToolError.Code.WRONG_STATE, "task " + task.id() + ": " + TaskScripts.NO_CLAUDE_SESSION
                    + "; start a new delegated task.");
        }
        if (task.agent() == DelegateAgent.CLAUDE && !current.running() && current.sessionGone()) {
            throw new ToolError(ToolError.Code.WRONG_STATE, "task " + task.id() + ": " + TaskScripts.CLAUDE_SESSION_GONE
                    + "; start a new delegated task.");
        }
        if (task.agent() == DelegateAgent.ANTIGRAVITY && !current.running() && current.sessionGone()) {
            // The runner would only refuse it: launching gains nothing.
            throw new ToolError(ToolError.Code.WRONG_STATE, "task " + task.id() + ": " + TaskScripts.ANTIGRAVITY_CONVERSATION_GONE
                    + "; start a new delegated task.");
        }
        if (task.agent() == DelegateAgent.PI && !current.running() && current.sessionId() == null) {
            // Pi's runner publishes the ID only once Pi opened the session; resuming one it never
            // opened would create it, with none of this conversation.
            throw new ToolError(ToolError.Code.WRONG_STATE, "task " + task.id()
                    + " never opened its Pi session, so there is no conversation to continue; start a new delegated task.");
        }
        if (task.agent() == DelegateAgent.PI && !current.running()) {
            // Pi would write the message into a new session under the same ID before the runner stops it.
            var why = run(task.instance(), TaskScripts.piSessionStatus(task.id()), null);
            if (!why.forParsing().strip().equals("ok")) throw new ToolError(ToolError.Code.WRONG_STATE, "task " + task.id() + " cannot continue: "
                    + (why.isBlank() ? "its Pi session could not be checked" : why) + "; start a new delegated task.");
        }
        if (attached != null) {
            throw new ToolError(ToolError.Code.WRONG_STATE, "a person is in task " + task.id() + "'s conversation (agent, pid " + attached
                    + ", in " + task.instance() + "). Messages would race with theirs: wait until task_status "
                    + "no longer says attached, ask the user, or reclaim_task it.");
        }
        var reserved = reserve(task.id(), override, null, true);
        return launch(reserved, task, check, Tasks::agentRun, message, note);
    }

    /**
     * Take a delegated task's conversation back from the person's agent that holds it
     * ({@link Reclaim}), recording {@code who} in the task's directory; with {@code expected}, only
     * if that pid is the holder. Nobody holding it is no error: there is nothing to do. Whether it
     * was refused (the holder does not exit on SIGHUP, or a run of the task is going, which is not a
     * person's) is the caller's to raise ({@link Reclaim#requireFree}), once it recorded what was done;
     * so is reading the status after it, which may fail where the reclaim did not.
     */
    Reclaim reclaim(Task task, String who, Long expected) {
        if (!AGENT.equals(task.kind())) throw new ToolError(ToolError.Code.INVALID_ARGUMENT, "task " + task.id() + " is a command, not a delegated agent.");
        task.agent().requireKnown();
        String out;
        try {
            out = run(task.instance(), Reclaim.script(task.id(), task.agent(), who, expected, Reclaim.WAIT_SECONDS), null,
                    RECLAIM_LIMIT).forParsing();
        } catch (RuntimeException e) {
            // The exec failed part way (a ToolError, or Incus's own failure): SIGHUP may have been sent,
            // so this is unreadable, for the caller to record.
            return new Reclaim(Reclaim.Outcome.UNREADABLE, null);
        }
        return Reclaim.parse(out);
    }

    /** The run script of the task's current run. */
    private static String agentRun(Task t) {
        return TaskScripts.agentRun(t.id(), t.runs(), t.cwd(), t.profile(), t.agent());
    }

    /**
     * The most runs {@link #adopt} accepts from a guest's listing: the count is the guest's word,
     * and a larger one would let {@code launchingRun(runs + 1)} overflow.
     */
    static final int MAX_ADOPTED_RUNS = 999_999;

    /**
     * Take over the tasks recorded in an instance this session just adopted, so their ids work
     * here as they did in the session that started them. Returns their ids. The instance is
     * {@link #unread} from the start of the read until one succeeds.
     */
    List<String> adopt(String instance) {
        markUnread(instance);
        var adopted = new java.util.ArrayList<String>();
        var identities = new HashMap<String, DelegateAgent>();
        var listing = run(instance, TaskScripts.list(), null).forParsing().split("\n");
        for (var line : listing) {
            if (!line.startsWith("identity ")) continue;
            var p = line.split(" ", 3);
            if (p.length >= 2) identities.put(p[1], p.length == 3 ? recordedAgent(p[2]) : DelegateAgent.UNKNOWN);
        }
        for (var line : listing) {
            var parts = line.strip().split(" ", 8);
            if (parts.length < 4 || !TASK_ID.matcher(parts[0]).matches()) continue;
            var kind = parts[1];
            if (!AGENT.equals(kind) && !COMMAND.equals(kind)) continue;
            int runs;
            try {
                runs = Integer.parseInt(parts[2]);
            } catch (NumberFormatException e) {
                continue;
            }
            if (runs < 1 || runs > MAX_ADOPTED_RUNS) {
                McpLog.log("ignoring adopted task " + parts[0] + " in " + instance + ": run count " + runs + " out of range");
                continue;
            }
            var cwd = parts.length > 7 && !parts[7].isBlank() ? parts[7] : IncusInstanceBackend.AGENT_HOME;
            var agent = AGENT.equals(kind) ? identities.getOrDefault(parts[0], DelegateAgent.CLAUDE) : null;
            var profile = parts.length > 5 ? recordedProfile(parts[4], parts[5], agent) : Profile.NONE;
            // Written in the guest: a key only if it reads as one, and matched only in this instance.
            var key = parts.length > 6 && parts[6].startsWith("=") ? McpSession.keyOf(parts[6].substring(1)) : null;
            // An exit recorded is finished (attached, if a person is in it, is read by task_status).
            var state = "running".equals(parts[3]) ? TaskWatcher.RUNNING : "finished";
            var task = new Task(parts[0], instance, kind, cwd, profile, runs, state, false, key, agent, true);
            synchronized (this) {
                var existing = tasks.putIfAbsent(task.id(), task);
                if (existing == null) {
                    // Once reported released, a task this session takes back is reported again.
                    watcher.revive(task.id());
                } else if (!existing.instance().equals(instance)) {
                    McpLog.log("ignoring adopted task id " + task.id() + " in " + instance
                            + ": already tracked for " + existing.instance());
                    continue;
                }
            }
            // A run still going is this session's to see end, though another wrote its start
            runLog.seen(task, runs, state, null);
            adopted.add(task.id());
        }
        // A run recorded as unfinished may have died with a restart: ask systemd.
        refreshStates(instance::equals);
        unread.remove(instance);
        watchedChanged();
        return adopted;
    }

    /**
     * Whether {@code instance}'s tasks are not known here: a read of them is under way or failed
     * last. A keyed call reads them before it looks up its task ({@code McpTools.readUnreadTasks}),
     * or a repeated delegate or background exec that cannot find its task would start a second one.
     */
    boolean unread(String instance) {
        return unread.contains(instance);
    }

    /**
     * Mark {@code instance} {@link #unread} before a read of its tasks that starts later. Under the
     * lock {@link #forgetIfUnheld} decides under, so one that found it unheld cannot drop the mark
     * a caller makes once it holds the instance.
     */
    synchronized void markUnread(String instance) {
        unread.add(instance);
    }

    /**
     * The agent an instance recorded for a task in its {@code identity} file ({@code 1 <agent>});
     * none means a task from before Codex, so Claude. Read from inside the instance, so any other
     * shape is {@link DelegateAgent#UNKNOWN}, never guessed.
     */
    static DelegateAgent recordedAgent(String identity) {
        if (identity == null) return DelegateAgent.CLAUDE;
        return identity.startsWith("1 ") ? DelegateAgent.parse(identity.substring(2).strip()) : DelegateAgent.UNKNOWN;
    }

    /**
     * The profile an instance recorded for a task ({@code -} for a model or an effort never
     * chosen). Read from inside the instance, so only what a coordinator could have chosen for
     * {@code agent} is taken: anything else is dropped, never passed to the next run.
     */
    static Profile recordedProfile(String model, String effort, DelegateAgent agent) {
        return new Profile(McpConfig.isModelName(model) ? model : null,
                agent != null && agent.efforts().contains(effort) ? effort : null);
    }

    /**
     * Refuse now what {@link #reserve} would refuse, without reserving: for a caller about to
     * create an instance for a new agent task, which should not be made only to be turned away.
     */
    void checkCapacityForNewAgent() {
        var elsewhere = busyElsewhere();
        refreshStates();
        var max = config.get().maxConcurrentTasks();
        synchronized (this) {
            checkLimit(elsewhere, max);
        }
    }

    Status status(Task task) {
        return status(task, AGENT.equals(task.kind()) ? RESULT_TAIL : STATUS_TAIL);
    }

    /** {@link #status(Task)} with this much of the end of the output. */
    Status status(Task task, int tailBytes) {
        var status = parse(run(task.instance(), TaskScripts.status(task.id(), tailBytes), null).forParsing());
        // No run yet, as its first launch had not returned: it says nothing about that launch.
        if (status.run() == 0 && task.launching()) return status;
        if (!task.launching() && neverStarted(status.state(), status.run(), task.runs())) {
            // What was read is the turn before: its result must not pass for this one's
            status = new Status(TaskWatcher.LOST, task.runs(), null, 0, 0, Printed.of(""),
                    Printed.of("turn " + task.runs() + " never started: its launch did not finish in time"),
                    status.attachedPid(), null, null, status.sessionId(), status.sessionGone(),
                    status.attachedTty(), status.attachedLastInputAt());
        }
        // A task whose directory is gone reads as run 0.
        var run = status.run() > 0 ? status.run() : task.runs();
        // "unknown" says nothing about the task: keep what we last knew rather than free its slot.
        if (!"unknown".equals(status.state())) markStates(Map.of(task.id(), new Reading(run, status.state())));
        runLog.seen(task, run, status.state(), status.exit());
        watcher.observe(task.id(), task.instance(), run, status.state(), status.exit());
        return status;
    }

    /**
     * Whether the guest, at {@code run} in {@code state}, never started {@code expected}, a later
     * run already launched when it was asked. A person may have joined since: that run ended too.
     */
    private static boolean neverStarted(String state, long run, int expected) {
        return run > 0 && run < expected
                && (TaskWatcher.ATTACHABLE.contains(state) || state.equals(TaskWatcher.LOST));
    }

    /**
     * Wait until the task is no longer running or {@code seconds} have passed ({@link TaskWait}),
     * then read its full status once. An instance that cannot be asked fails the call; one that
     * does not answer in time is asked again until the wait is over, and then fails it too.
     */
    Status await(Task task, int seconds, ToolContext ctx) throws InterruptedException {
        var wait = waitFor(List.of(task), seconds * 1000L, (instance, e) -> {
            // An unknown state may still be running: keep waiting rather than return early.
            if (timedOut(e)) return TaskWait.UNKNOWN;
            throw e;
        });
        ctx.onCancel(wait::cancel);
        var states = wait.await(() -> ctx.progress("task " + task.id()
                + (wait.answered(task.instance()) ? " still running" : ": " + task.instance() + " is not answering")));
        if (!wait.answered(task.instance()) && !ctx.cancelled()) {
            throw new ToolError(ToolError.Code.UNAVAILABLE, task.instance() + " did not answer in time, so isx does not know whether task "
                    + task.id() + " still runs; ask again.");
        }
        try {
            return status(task);
        } catch (RuntimeException e) {
            if (TaskWait.DONE.equals(states.get(task.id()))) recordEnds(task.instance(), List.of(task));
            throw e;
        }
    }

    /**
     * Record that these tasks of one instance ended, as a wait saw, when the status read that
     * records it failed: destroying the instance next would otherwise log their runs as lost. It
     * needs no login shell, which may be what hung the status read.
     */
    void recordEnds(String instance, List<Task> ended) {
        try {
            probe(instance, ended.stream().map(Task::id).toList());
        } catch (RuntimeException e) {
            // The caller reports the read that failed first; the tasks stay as they were last seen.
        }
    }

    /**
     * Wait until at least one of {@code watched} is no longer running, or {@code seconds} have
     * passed ({@link TaskWait}). Returns each task's last state ({@code running}, {@code done} or
     * {@code unknown}), in the order given.
     */
    Map<String, String> awaitAny(List<Task> watched, int seconds, ToolContext ctx) throws InterruptedException {
        var wait = waitFor(watched, seconds * 1000L, (instance, e) -> {
            // Gone: its tasks are over. Merely unreachable: nothing is known.
            if (!isGone(instance)) return TaskWait.UNKNOWN;
            forgetInstance(instance);
            return TaskWait.DONE;
        });
        ctx.onCancel(wait::cancel);
        var states = wait.await(() -> ctx.progress(Report.count(watched.size(), "task") + " still running"));
        var ordered = new LinkedHashMap<String, String>();
        watched.forEach(t -> ordered.put(t.id(), states.get(t.id())));
        return ordered;
    }

    /**
     * How many execs may block in this session's instances at once, over all its waits and the
     * watcher: each holds an exec's connections to Incus for as long as it blocks, and on macOS those
     * come out of the ones the VM's launcher allows every isx process and the person's shells
     * together (design/macos-and-vms.md "The launcher's machine"). Past it, instances are polled.
     */
    static final int MAX_BLOCKED_EXECS = 8;
    private final TaskWait.Slots blocking = new TaskWait.Slots(MAX_BLOCKED_EXECS);
    /**
     * How long a wait's exec may take beyond the time it blocks. A guest that does not answer (a
     * paused instance, say) does not see its stdin end either: without a limit its exec would keep
     * its slot and its connections for good.
     */
    static final Duration WAIT_EXEC_SLACK = Duration.ofSeconds(30);

    private TaskWait waitFor(List<Task> watched, long millis, BiFunction<String, RuntimeException, String> failed) {
        var byInstance = watched.stream().collect(Collectors.groupingBy(Task::instance,
                LinkedHashMap::new, Collectors.mapping(Task::id, Collectors.toList())));
        return new TaskWait(new TaskWait.Guest() {
            @Override
            public void untilOneEnds(String instance, List<String> ids, int seconds, TaskWait.Hold hold,
                                     Consumer<Map<String, String>> reading) {
                var exit = backend.probeHeld(instance, TaskScripts.untilOneEnds(ids, seconds), hold,
                        new ReadingLines(ids, hold, reading), WAIT_EXEC_SLACK.plusSeconds(seconds));
                if (exit != 0) {
                    throw new ToolError(ToolError.Code.UNAVAILABLE, "isx could not wait for the tasks in " + instance + " (exit " + exit + ")");
                }
            }

            @Override
            public Map<String, String> states(String instance, List<String> ids) {
                return waitStates(ids, read(instance, TaskScripts.states(ids)).lines().toList());
            }

            @Override
            public String failed(String instance, RuntimeException e) {
                return failed.apply(instance, e);
            }
        }, byInstance, blocking, millis);
    }

    /** What {@link TaskScripts#states} printed, for a wait; a task it did not name is over. */
    private static Map<String, String> waitStates(List<String> ids, List<String> lines) {
        var states = new HashMap<String, String>();
        ids.forEach(id -> states.put(id, TaskWait.DONE));
        for (var line : lines) {
            var parts = line.strip().split(" ");
            if (parts.length != 2 && parts.length != 3 || !states.containsKey(parts[0])) continue;
            states.put(parts[0], switch (parts[1]) {
                case "finished", TaskWatcher.LOST -> TaskWait.DONE;
                case TaskWatcher.RUNNING -> TaskWatcher.RUNNING;
                default -> TaskWait.UNKNOWN;
            });
        }
        return states;
    }

    /**
     * The output of {@link TaskScripts#untilOneEnds}, handed over a reading at a time while the
     * exec still runs. At its last line {@code hold} is released: the exec would otherwise wait
     * for a stdin nobody ends.
     */
    private static final class ReadingLines extends java.io.OutputStream {
        private final List<String> ids;
        private final TaskWait.Hold hold;
        private final Consumer<Map<String, String>> reading;
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();
        /** The newest lines: whatever a guest prints before a reading's last ones must not hide those, nor fill the heap. */
        private final java.util.ArrayDeque<String> lines = new java.util.ArrayDeque<>();

        ReadingLines(List<String> ids, TaskWait.Hold hold, Consumer<Map<String, String>> reading) {
            this.ids = ids;
            this.hold = hold;
            this.reading = reading;
        }

        @Override
        public void write(int b) {
            if (b != '\n') {
                // No line of the script's is near this long.
                if (line.size() < 1024) line.write(b);
                return;
            }
            var text = line.toString(StandardCharsets.UTF_8);
            line.reset();
            switch (text) {
                case TaskScripts.READ -> {
                    reading.accept(waitStates(ids, List.copyOf(lines)));
                    lines.clear();
                }
                case TaskScripts.END -> hold.release();
                default -> {
                    if (lines.size() == 1024 + ids.size()) lines.removeFirst();
                    lines.add(text);
                }
            }
        }
    }

    /**
     * Wait until a task the watcher last reported running ends, or {@code millis} have passed;
     * whether there is something to report, a task never reported included. An instance that cannot
     * be asked is left to the next slow round.
     */
    boolean untilWatchedEnds(long millis) throws InterruptedException {
        var deadline = System.nanoTime() + millis * 1_000_000L;
        while (true) {
            watchedChanged.drainPermits();
            var watched = toWatch(false).values().stream().flatMap(List::stream).toList();
            if (watched.stream().anyMatch(t -> watcher.lastState(t.id()) == null)) return true;
            var left = Math.max(0, (deadline - System.nanoTime()) / 1_000_000L);
            if (left == 0) return false;
            if (watched.isEmpty()) {
                watchedChanged.tryAcquire(left, TimeUnit.MILLISECONDS);
                continue;
            }
            var wait = waitFor(watched, left, (instance, e) -> {
                if (isGone(instance)) forgetInstance(instance);
                else unanswered.add(instance);
                return null;
            });
            watching = wait;
            if (watchedChanged.availablePermits() > 0) wait.end();
            try {
                if (wait.await(() -> { }).containsValue(TaskWait.DONE)) return true;
            } finally {
                watching = null;
            }
        }
    }

    /** A task was launched or adopted: a wait of the watcher's under way starts again with it. */
    private void watchedChanged() {
        if (!watcher.enabled()) return;
        watchedChanged.release();
        var wait = watching;
        if (wait != null) wait.end();
    }

    /** The tasks of {@code instance} still running, after asking the instance which have finished. */
    List<Task> busyIn(String instance) {
        refreshStates(instance::equals);
        synchronized (this) {
            return tasks.values().stream().filter(t -> t.busy() && t.instance().equals(instance)).toList();
        }
    }

    void cancel(Task task) {
        cancel(task.instance(), List.of(task));
    }

    /**
     * Cancel several tasks of one instance in one exec. For a watching client the same exec then
     * says how they ended: {@code stop_instance} stops the instance right after, and a stopped
     * instance cannot be asked.
     */
    void cancel(String instance, List<Task> list) {
        if (list.isEmpty()) return;
        var ids = list.stream().map(Task::id).toList();
        var watching = watcher.enabled();
        var out = run(instance, TaskScripts.cancelAll(ids, watching ? TaskScripts.watchBody(ids) : ""), null, CANCEL_LIMIT);
        markStates(list.stream().collect(Collectors.toMap(Task::id,
                t -> new Reading(t.runs(), t.running() ? "unknown" : t.state()))));
        if (watching) observeWatch(instance, list, out.forParsing());
    }

    /**
     * Their instance was stopped after a {@link #cancel} that did not finish in time: they ended
     * with it, and nothing read how.
     */
    void endedUnread(List<Task> list) {
        markStates(list.stream().collect(Collectors.toMap(Task::id, t -> new Reading(t.runs(), "unknown"))));
    }

    Printed diff(Task task, String path, int maxBytes, boolean statOnly) {
        return run(task.instance(), TaskScripts.diff(task.id(), path, maxBytes, statOnly), null, DIFF_LIMIT);
    }

    /**
     * Reserve a task slot before launching: a new task ({@code fresh}), or the next run of task
     * {@code continuing}. Refuses beyond {@code max-concurrent-tasks} in {@code mcp.yaml}, a second agent in one
     * working tree, or a run of a task still running. The check and the reservation happen under
     * one lock, so concurrent calls see each other's reservations; asking the instances which
     * tasks have finished happens before it, outside the lock. Another session's runs are seen
     * only once launched, and this session's count of them is as old as its probe: between one
     * session's count and another's launch, both may take the last slot, as two may both take the
     * last instance. The cap is a net against runaway creation, not a budget.
     */
    private Task reserve(String continuing, Profile override, Task fresh, boolean refresh) {
        var elsewhere = busyElsewhere();
        if (!refresh) {
            try {
                return reserveNow(continuing, override, fresh, elsewhere);
            } catch (ToolError refused) {
                // Tasks may have finished since the caller asked: ask again before refusing.
            }
        }
        refreshStates();
        return reserveNow(continuing, override, fresh, elsewhere);
    }

    /**
     * {@link #reserve} against the states as last known, with what is busy in other sessions. A
     * continued task's next run takes on {@code override}, so whoever reads the task meanwhile
     * sees the profile it starts with.
     */
    private Task reserveNow(String continuing, Profile override, Task fresh, Map<String, Long> elsewhere) {
        var max = config.get().maxConcurrentTasks();
        synchronized (this) {
            if (continuing != null) {
                var task = tasks.get(continuing);
                // Forgotten by the refresh above: its instance went away or another session took it.
                if (task == null) {
                    throw new ToolError(ToolError.Code.NOT_HELD, "task " + continuing + " is no longer this session's: its instance "
                            + "is gone or another session adopted it.");
                }
                if (task.busy()) {
                    throw new ToolError(ToolError.Code.WRONG_STATE, "task " + continuing + " is still running; wait for it (task_status "
                            + "with wait_seconds) or cancel_task it first.");
                }
                checkLimit(elsewhere, max);
                var next = task.launchingRun(task.runs() + 1).withProfile(task.profile().with(override));
                tasks.put(continuing, next);
                return next;
            }
            // Not there when the caller looked (keyed): a call with the same key started it since.
            if (fresh.key() != null && keyedLocked(fresh.instance(), fresh.kind(), fresh.key()) != null) {
                throw McpSession.stillUnderWay(fresh.key());
            }
            if (AGENT.equals(fresh.kind())) {
                for (var t : tasks.values()) {
                    if (t.busy() && AGENT.equals(t.kind()) && t.instance().equals(fresh.instance())) {
                        throw new ToolError(ToolError.Code.WRONG_STATE, "task " + t.id() + " is already an agent working in "
                                + fresh.instance() + "; two would clash in one working tree. Delegate "
                                + "with template instead of instance to get a fresh one.");
                    }
                }
            }
            checkLimit(elsewhere, max);
            tasks.put(fresh.id(), fresh);
            return fresh;
        }
    }

    /**
     * Refuse a new run when as many as {@code max} ({@code max-concurrent-tasks} in {@code mcp.yaml})
     * are busy, counting what is busy in this user's other sessions and orphans. Holds the lock.
     */
    private void checkLimit(Map<String, Long> elsewhere, int max) {
        var mine = tasks.values().stream().filter(Task::busy).count();
        var others = elsewhere.values().stream().mapToLong(Long::longValue).sum();
        var busy = mine + others;
        if (busy >= max) {
            throw new ToolError(ToolError.Code.LIMIT, Report.count(busy, "task") + (busy == 1 ? " is" : " are") + " running (" + mine + " in this session, " + others
                    + " in other sessions or orphaned instances" + (others > 0 ? ": " + elsewhere.entrySet().stream()
                    .map(e -> e.getKey() + " " + e.getValue()).collect(Collectors.joining(", ")) : "")
                    + "), the most max-concurrent-tasks in mcp.yaml allows (" + max + "). Wait for one to finish, or "
                    + "cancel_task one of this session's" + (others > 0 ? "; list_instances shows the other "
                    + "sessions' instances and the orphans, which adopt_instance takes over" : "") + ".");
        }
    }

    /**
     * The tasks still running in this host user's instances that another session holds or that
     * are orphaned ({@link McpSession#taskInstancesElsewhere}): the cap is per user, like
     * {@code max-instances} in {@code mcp.yaml}, since the machine runs them all whichever process holds them.
     * One listing, then one exec per such instance, in parallel; none when there are none.
     * {@code unknown} counts as running, as this session keeps an unknown task's slot; each task
     * id once.
     *
     * <p>An instance that cannot be asked counts nothing, so one broken instance cannot block
     * every later task: {@code max-instances} in {@code mcp.yaml} still bounds it. Nor can one that never answers
     * (a login profile that hangs) hold up every task start, or pile up execs: its probe is bounded
     * ({@link InstanceBackend#probe}: no login shell, killed at {@link #elsewhereTimeout}), there is never more
     * than one per instance, and once it has not answered in time the instance counts as none
     * without being asked for {@link #elsewhereCooldown}, as does one that answered but took more
     * than half the timeout. A quiet instance counts none: what it said once may be long over, and
     * a stale count must not block the user's starts for nothing.
     */
    private Map<String, Long> busyElsewhere() {
        var now = elsewhereClock.getAsLong();
        // A cooldown over is forgotten, so the map holds only instances quiet now.
        quietUntil.values().removeIf(until -> until - now <= 0);
        var listed = session.taskInstancesElsewhere();
        // One that left the listing (stopped, gone) is asked afresh if it comes back.
        quietUntil.keySet().retainAll(listed);
        var probes = new LinkedHashMap<String, CompletableFuture<Long>>();
        for (var name : listed) {
            if (!quietUntil.containsKey(name)) probes.put(name, probeElsewhere(name));
        }
        // From now, not from before the listing: each probe gets all of its time.
        var deadline = elsewhereClock.getAsLong() + elsewhereTimeout.toNanos();
        var counts = new LinkedHashMap<String, Long>();
        for (var probe : probes.entrySet()) {
            try {
                var count = probe.getValue().get(Math.max(0, deadline - elsewhereClock.getAsLong()), TimeUnit.NANOSECONDS);
                if (count > 0) counts.put(probe.getKey(), count);
            } catch (TimeoutException e) {
                var answer = probe.getValue().isDone() && !probe.getValue().isCompletedExceptionally()
                        ? probe.getValue().join() : null;
                if (answer != null) {
                    // It answered just as the wait ran out: use the answer (the probe has marked it quiet).
                    if (answer > 0) counts.put(probe.getKey(), answer);
                } else {
                    quietUntil.put(probe.getKey(), elsewhereClock.getAsLong() + elsewhereCooldown.toNanos());
                }
            } catch (ExecutionException e) {
                // Could not be asked: counts as none.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ToolError(ToolError.Code.UNAVAILABLE, "interrupted while counting this user's running tasks");
            }
        }
        return counts;
    }

    /** The probe of {@code name} under way, or a new one: never two at once for one instance. */
    CompletableFuture<Long> probeElsewhere(String name) {
        var started = new CompletableFuture<Long>();
        var probe = probing.putIfAbsent(name, started);
        if (probe != null) return probe;
        Thread.ofVirtual().start(() -> {
            Long count = null;
            Throwable failure = null;
            try {
                var out = new ByteArrayOutputStream();
                var began = elsewhereClock.getAsLong();
                var queuedBefore = IncusClient.probeQueueNanos();
                var exit = backend.probe(name, TaskScripts.busy(), out, elsewhereTimeout);
                // The time this probe waited for its turn behind other instances' probes (#2527)
                // says nothing about this instance, so it is not counted towards slow.
                var queued = IncusClient.probeQueueNanos() - queuedBefore;
                if (exit != 0) throw new ToolError(ToolError.Code.UNAVAILABLE, "exit " + exit);
                count = (long) TaskScripts.taskIds(out.toString(StandardCharsets.UTF_8).lines()).size();
                // An instance that answers, but slowly -- after the caller gave up, or close to it --
                // would cost every task start nearly the whole wait: it is treated as one that did
                // not answer, and not asked while it cools down.
                if (elsewhereClock.getAsLong() - began - queued > elsewhereTimeout.toNanos() / 2) {
                    quietUntil.put(name, elsewhereClock.getAsLong() + elsewhereCooldown.toNanos());
                }
            } catch (RuntimeException | Error e) {
                failure = e;
            } finally {
                // Gone before anyone hears the answer: a caller it wakes may start the next count
                // at once, and must not be handed this one, already over (#1223).
                probing.remove(name, started);
            }
            if (failure != null) started.completeExceptionally(failure);
            else started.complete(count);
        });
        return started;
    }

    /** Ask each instance, once, which of the tasks believed running still are. */
    private void refreshStates() {
        refreshStates(instance -> true);
    }

    /** {@link #refreshStates()}, asking only the instances {@code which} accepts. */
    private void refreshStates(java.util.function.Predicate<String> which) {
        forgetUnheld();
        List<Task> believedRunning;
        synchronized (this) {
            believedRunning = tasks.values().stream()
                    .filter(t -> t.running() && !t.launching() && which.test(t.instance())).toList();
        }
        var byInstance = believedRunning.stream()
                .collect(Collectors.groupingBy(Task::instance, LinkedHashMap::new, Collectors.toList()));
        forEachInstance(byInstance, (instance, list) -> {
            // Adopted by another session (or gone): its tasks are no longer this session's.
            if (session.hold(instance) != McpSession.Hold.HELD) {
                forgetIfUnheld(instance);
                return;
            }
            try {
                probe(instance, list.stream().map(Task::id).toList());
            } catch (RuntimeException e) {
                // An instance that is gone takes its tasks with it; one we merely cannot reach
                // right now keeps them as they were, so their slots stay counted.
                if (isGone(instance)) forgetInstance(instance);
            }
        });
    }

    /** Whether Incus says the instance no longer exists; not when Incus cannot be asked. */
    private boolean isGone(String instance) {
        try {
            return backend.metadata(instance) == null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Forget the tasks of an instance that no longer exists. */
    void forgetInstance(String instance) {
        List<Task> cut;
        synchronized (this) {
            cut = forgetLocked(instance, TaskWatcher.LOST);
        }
        logLost(cut);
    }

    /** Runs gone with their instance ended, unseen, by now: written outside the lock. */
    private void logLost(List<Task> cut) {
        cut.forEach(t -> runLog.seen(t, t.runs(), TaskWatcher.LOST, null));
    }

    /**
     * Forget the tasks of an instance the session has let go of, for the reason it recorded
     * then. Decided under the lock {@link #adopt} takes, so an adoption completing meanwhile
     * keeps its tasks rather than having them forgotten and tombstoned behind it.
     */
    private void forgetIfUnheld(String instance) {
        List<Task> cut;
        synchronized (this) {
            var why = session.whyNotHeld(instance);
            if (why == McpSession.Hold.HELD) return;
            cut = forgetLocked(instance, why == McpSession.Hold.GONE ? TaskWatcher.LOST : TaskWatcher.RELEASED);
        }
        logLost(cut);
    }

    /** Holds the lock: the watcher hears of it before an adoption can bring the tasks back. */
    private List<Task> forgetLocked(String instance, String reason) {
        unread.remove(instance);
        var cut = new java.util.ArrayList<Task>();
        tasks.values().removeIf(t -> {
            if (!t.instance().equals(instance)) return false;
            // Gone with its instance, its run ended by now; one another session took is still going
            if (TaskWatcher.RELEASED.equals(reason)) runLog.released(t);
            else if (t.busy()) cut.add(t);
            watcher.forget(t.id(), instance, reason);
            return true;
        });
        return cut;
    }

    /**
     * One round of the watcher's polling: every task it last reported running, or never
     * reported (adopted, or cancelled since), one exec per instance. A slow round also looks at
     * finished agents, whose conversation a person may have joined or left, and first asks
     * whether the session still holds each instance with tasks: another session may have adopted it.
     * An instance that could not be asked (stopped, say) is left alone until the next slow round,
     * rather than costing a failed exec every two seconds.
     */
    void watchRound(boolean slow) {
        if (slow) unanswered.clear();
        forgetUnheld();
        List<Task> current;
        synchronized (this) {
            current = List.copyOf(tasks.values());
        }
        if (slow) {
            var held = new LinkedHashMap<String, String>();
            current.forEach(t -> held.put(t.instance(), t.instance()));
            forEachInstance(held, (instance, unused) -> {
                if (session.hold(instance) != McpSession.Hold.HELD) forgetIfUnheld(instance);
            });
            // Checked in parallel, an instance the session let go of meanwhile (destroyed, say) may have
            // passed its own check first: the registry says so now, at no request.
            forgetUnheld();
        }
        forEachInstance(toWatch(slow), (instance, watched) -> {
            try {
                watch(instance, watched);
            } catch (RuntimeException e) {
                // As for any probe: gone takes its tasks with it, unreachable changes nothing.
                if (isGone(instance)) forgetInstance(instance);
                else unanswered.add(instance);
            }
        });
    }

    /** The tasks a round asks about, by instance: those of {@link #watchRound}. */
    private Map<String, List<Task>> toWatch(boolean slow) {
        List<Task> current;
        synchronized (this) {
            current = List.copyOf(tasks.values());
        }
        return current.stream()
                .filter(t -> !t.launching() && session.holds(t.instance()) && !unanswered.contains(t.instance()))
                .filter(t -> {
                    var state = watcher.lastState(t.id());
                    return state == null || state.equals(TaskWatcher.RUNNING)
                            || (slow && AGENT.equals(t.kind()) && TaskWatcher.ATTACHABLE.contains(state));
                })
                .collect(Collectors.groupingBy(Task::instance, LinkedHashMap::new, Collectors.toList()));
    }

    /**
     * How many instances one fan-out asks at once: a session holding many would otherwise send an
     * exec to each every two seconds, and on macOS those share the VM's guest connections with
     * the person's own shells.
     */
    static final int MAX_CONCURRENT_PROBES = 8;

    /**
     * Run {@code action} once per instance, concurrently on virtual threads when several instances
     * are polled, at most {@link #MAX_CONCURRENT_PROBES} at a time. What an action threw is thrown
     * here once all have ended, as with one instance, the others' added as suppressed.
     */
    static <T> void forEachInstance(Map<String, T> byInstance,
                                    java.util.function.BiConsumer<String, T> action) {
        forEachInstance(byInstance, new java.util.concurrent.Semaphore(MAX_CONCURRENT_PROBES), action);
    }

    /** As above, on the caller's {@code slots}, whose queue shows a test which instances wait for their turn. */
    static <T> void forEachInstance(Map<String, T> byInstance, java.util.concurrent.Semaphore slots,
                                    java.util.function.BiConsumer<String, T> action) {
        if (byInstance.isEmpty()) return;
        if (byInstance.size() == 1) {
            var only = byInstance.entrySet().iterator().next();
            action.accept(only.getKey(), only.getValue());
            return;
        }
        var runs = new java.util.ArrayList<java.util.concurrent.Future<?>>(byInstance.size());
        try (var exec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (var entry : byInstance.entrySet()) {
                var instance = entry.getKey();
                var value = entry.getValue();
                runs.add(exec.submit(() -> {
                    try {
                        slots.acquire();
                    } catch (InterruptedException e) {
                        // The caller was interrupted (close() passes it on to the caller): skip, as a cancel would.
                        Thread.currentThread().interrupt();
                        return;
                    }
                    try {
                        action.accept(instance, value);
                    } finally {
                        slots.release();
                    }
                }));
            }
        }
        RuntimeException failure = null;
        for (var run : runs) {
            if (run.state() != java.util.concurrent.Future.State.FAILED) continue;
            var thrown = run.exceptionNow();
            if (thrown instanceof Error error) throw error;
            var e = thrown instanceof RuntimeException r ? r : new IllegalStateException(thrown);
            if (failure == null) failure = e;
            else if (e != failure) failure.addSuppressed(e);
        }
        if (failure != null) throw failure;
    }

    /** One task as {@link TaskScripts#watch} saw it; {@code session} and {@code cwd} for a finished agent. */
    private static final class Seen {
        int run;
        String state;
        Integer exit;
        String session;
        String cwd;
    }

    /**
     * Ask one instance how these tasks are, and report what changed. A reading of an earlier run
     * than the session now knows of (a run launched while the exec was out) is stale, and dropped;
     * one of an earlier run than was launched before the exec says that run never started.
     */
    private void watch(String instance, List<Task> watched) {
        var ids = watched.stream().map(Task::id).toList();
        observeWatch(instance, watched, read(instance, TaskScripts.watch(ids)));
    }

    /** Report what {@link TaskScripts#watch} said about these tasks, given as they were before it was asked. */
    private void observeWatch(String instance, List<Task> asked, String output) {
        var before = asked.stream().collect(Collectors.toMap(Task::id, t -> t, (a, b) -> a));
        var seen = new LinkedHashMap<String, Seen>();
        var presence = new java.util.ArrayList<String>();
        for (var line : output.split("\n")) {
            if (line.startsWith("presence ")) {
                presence.add(line.substring("presence ".length()));
                continue;
            }
            var parts = line.split(" ", 3);
            if (parts.length < 3 || !before.containsKey(parts[1])) continue;
            var task = seen.computeIfAbsent(parts[1], k -> new Seen());
            switch (parts[0]) {
                case "task" -> {
                    var f = parts[2].split(" ");
                    task.run = (int) parseLong(f[0]);
                    task.state = f.length > 1 ? f[1] : "unknown";
                    if (f.length > 2) task.exit = parseExit(f[2]);
                }
                case "sid" -> task.session = parts[2].strip();
                case "cwd" -> task.cwd = parts[2].strip();
                default -> { }
            }
        }
        var who = Presence.parse(presence);
        var known = new HashMap<String, Reading>();
        seen.forEach((id, task) -> {
            int runs;
            DelegateAgent agent;
            Task current;
            synchronized (this) {
                var now = tasks.get(id);
                if (task.state == null || now == null) return;
                var then = before.get(id);
                if (!then.launching() && then.runs() == now.runs() && neverStarted(task.state, task.run, then.runs())) {
                    // How the turn before ended is not how this one did
                    task.run = then.runs();
                    task.state = TaskWatcher.LOST;
                    task.exit = null;
                }
                if (task.run > 0 && task.run < now.runs()) return;
                runs = now.runs();
                agent = now.agent();
                current = now;
            }
            // No run at all (its directory is gone): reported under the run the session knows.
            if (task.run == 0) task.run = runs;
            var state = task.state.equals("finished") && task.session != null
                    && who.holderOf(agent, task.session, task.cwd) != null ? "attached" : task.state;
            if (!state.equals("unknown")) known.put(id, new Reading(task.run, state));
            runLog.seen(current, task.run, state, task.exit);
            watcher.observe(id, instance, task.run, state, task.exit);
        });
        markStates(known);
    }

    /**
     * Launch a reserved run, once {@code check} (if any) passed. On any failure -- the check's
     * and building its run script included, which refuses what an agent sent (a bad
     * environment name) -- the reservation is undone: a fresh task is
     * forgotten, a continued one goes back to how it was. Otherwise the slot would stay counted
     * for good, as nothing ever re-probes a launching task.
     * Except when the launch ran past its limit: the run may have started, so the task is kept as
     * launched, its slot counted until a read says how it is, and the call fails naming it.
     */
    private Task launch(Task reserved, Task previous, Runnable check,
                        java.util.function.Function<Task, String> runScript, String stdin, RunNote note) {
        ToolError unanswered = null;
        try {
            if (check != null) check.run();
            var launch = TaskScripts.launch(reserved.id(), reserved.runs(), reserved.kind(),
                    runScript.apply(reserved), reserved.key(), reserved.agent());
            // The run's start is now, before the exec: a model call it makes meanwhile is inside it
            runLog.launching(reserved);
            try {
                run(reserved.instance(), launch, stdin, LAUNCH_LIMIT);
            } catch (ToolError e) {
                if (!timedOut(e)) throw e;
                unanswered = e;
            }
        } catch (RuntimeException e) {
            runLog.notLaunched(reserved);
            synchronized (this) {
                if (previous == null) tasks.remove(reserved.id());
                else tasks.put(previous.id(), previous);
            }
            throw e;
        }
        Task launched;
        synchronized (this) {
            launched = reserved.launched();
            tasks.put(launched.id(), launched);
        }
        runLog.started(launched, note.activity(), note.incarnation());
        if (unanswered != null) {
            watcher.expect(launched.id(), launched.runs());
            watchedChanged();
            throw new ToolError(ToolError.Code.UNAVAILABLE, "isx does not know whether task " + launched.id() + " in " + launched.instance()
                    + (launched.runs() > 1 ? " started turn " + launched.runs() : " started") + ": " + unanswered.getMessage()
                    + " Check it with task_status before starting it again.", unanswered.getCause());
        }
        watcher.observe(launched.id(), launched.instance(), launched.runs(), TaskWatcher.RUNNING, null);
        watchedChanged();
        return launched;
    }

    /**
     * {@code running}, {@code done} or {@code unknown} for each of these tasks in one instance,
     * from one cheap exec. Records what it learned (finished or lost), except for {@code unknown}.
     * Throws when the instance cannot be asked, {@link ExecTimeLimitException} when it did not
     * answer in time: the tasks then stay as they were last seen.
     */
    private Map<String, String> probe(String instance, List<String> ids) {
        var result = new HashMap<String, String>();
        var known = new HashMap<String, Reading>();
        var ended = new java.util.ArrayList<Map.Entry<Task, String>>();
        // A run launched while the exec is out is not what it read: each task's run is the one before it
        var runsBefore = new HashMap<String, Integer>();
        synchronized (this) {
            for (var id : ids) {
                var t = tasks.get(id);
                if (t != null && !t.launching()) runsBefore.put(id, t.runs());
            }
        }
        for (var line : read(instance, TaskScripts.states(ids)).split("\n")) {
            var parts = line.strip().split(" ");
            if (parts.length != 2 && parts.length != 3) continue;
            // As parse() does: anything else the guest wrote says nothing about the task.
            var state = List.of("running", "finished", "lost").contains(parts[1]) ? parts[1] : "unknown";
            var run = runsBefore.get(parts[0]);
            // The guest is still at an earlier run: this one's launch ran past its limit and started nothing
            if (run != null && parts.length == 3 && neverStarted(state, parseLong(parts[2]), run)) state = TaskWatcher.LOST;
            result.put(parts[0], state.equals("finished") || state.equals(TaskWatcher.LOST) ? "done" : state);
            // Without a run, the task was launching: the probe could not see that run yet
            if (run != null && !state.equals("unknown")) known.put(parts[0], new Reading(run, state));
        }
        synchronized (this) {
            // The probe does not look for a person, so it did not see one leave: finished keeps an attached.
            known.entrySet().removeIf(e -> e.getValue().state().equals("finished") && tasks.containsKey(e.getKey())
                    && tasks.get(e.getKey()).state().equals("attached"));
            known.forEach((id, read) -> {
                var t = tasks.get(id);
                if (t != null && !t.isStale(read.run())) ended.add(Map.entry(t, read.state()));
            });
            markStates(known);
        }
        // Outside the lock: a slow disk holds up no other task call
        ended.forEach(e -> runLog.seen(e.getKey(), e.getKey().runs(), e.getValue(), null));
        return result;
    }

    /**
     * Record what was read of these tasks. A run reserved or launched while the exec was out is
     * not what it read: marked with it, the new run's slot would be free while it works (#3633).
     */
    private synchronized void markStates(Map<String, Reading> readings) {
        readings.forEach((id, read) -> tasks.computeIfPresent(id, (k, t) -> t.withReading(read)));
    }

    private String nextId() {
        return "t" + counter.incrementAndGet() + "-" + tag;
    }

    static final int MAX_CONTROL_OUT = 8 * 1024 * 1024;
    private static final int MAX_CONTROL_ERR = 64 * 1024;

    /**
     * How long an instance has to say how its tasks are. One that does not answer holds up what
     * the session asks of its others for this long, not for good (#3621).
     */
    static final Duration READ_LIMIT = Duration.ofSeconds(10);
    /** How long a control script may take that only reads a few files, its login shell included. */
    static final Duration CONTROL_LIMIT = Duration.ofSeconds(30);
    /** For a script that changes something: longer, since after a timeout nobody knows whether it did. */
    static final Duration LAUNCH_LIMIT = Duration.ofSeconds(65);
    /** Past the 90 s systemd gives a unit to stop, and the sweep after it. */
    static final Duration CANCEL_LIMIT = Duration.ofMinutes(3);
    /** Past the two waits of {@link Reclaim#script}: for the holder's exit, and for its lock. */
    static final Duration RECLAIM_LIMIT = Duration.ofSeconds(2 * Reclaim.WAIT_SECONDS + 30);
    /** Past the guest's own limit, which says more about why. */
    static final Duration DIFF_LIMIT = Duration.ofSeconds(TaskScripts.DIFF_LIMIT_SECONDS + 30);

    /** Whether {@code e} says a script of isx's ran past its limit, so what it did is not known. */
    static boolean timedOut(Throwable e) {
        return e instanceof ExecTimeLimitException || e.getCause() instanceof ExecTimeLimitException;
    }

    /**
     * {@link InstanceBackend#execWithin} for one of isx's own scripts: past {@code limit} it
     * throws a {@link ToolError} for the agent, which {@link #timedOut} tells from other failures.
     */
    static int execControl(InstanceBackend backend, String instance, String script, InputStream stdin,
                           java.io.OutputStream out, java.io.OutputStream err, Duration limit) {
        try {
            return backend.execWithin(instance, script, stdin, out, err, limit);
        } catch (ExecTimeLimitException e) {
            throw new ToolError(ToolError.Code.UNAVAILABLE, "isx's script in " + instance + " did not finish within " + limit.toSeconds()
                    + " s: the instance may be overloaded, or agentuser's login profile may hang.", e);
        }
    }

    /**
     * What a script that asks how tasks are printed, within {@link #READ_LIMIT}. Without a login
     * shell, so a profile that hangs, which a delegate can write, does not hide the tasks' states.
     */
    private String read(String instance, String script) {
        var out = new ByteArrayOutputStream();
        var exit = backend.probe(instance, script, out, READ_LIMIT);
        if (exit != 0) {
            throw new ToolError(ToolError.Code.UNAVAILABLE, "isx could not read the tasks in " + instance + " (exit " + exit + ")");
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    /** {@link #run(String, String, String, Duration)} within {@link #CONTROL_LIMIT}. */
    Printed run(String instance, String script, String stdin) {
        return run(instance, script, stdin, CONTROL_LIMIT);
    }

    /** Run a control script in the instance and return its stdout; stdin null for none. */
    Printed run(String instance, String script, String stdin, Duration limit) {
        // Grows with what the script prints, as most print a few lines: a preallocated ring of
        // MAX_CONTROL_OUT would cost that much per call, and keeping only a tail would hand the
        // parsers output whose head (headers, stat records) is gone.
        var out = new CappedOutput(MAX_CONTROL_OUT);
        var err = new dev.incusspawn.util.TailBuffer(MAX_CONTROL_ERR);
        InputStream in = stdin == null ? null : new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8));
        var exit = execControl(backend, instance, script, in, out, err, limit);
        if (exit != 0) {
            throw new ToolError(ToolError.Code.UNAVAILABLE, "isx could not run its task control script in " + instance + " (exit " + exit
                    + "): " + err.text(exit));
        }
        if (out.overflowed) {
            throw new ToolError(ToolError.Code.UNAVAILABLE, "isx's task control script in " + instance
                    + " printed more than " + MAX_CONTROL_OUT + " bytes, so its output was not read");
        }
        return Printed.of(out.toString(StandardCharsets.UTF_8));
    }

    /** Collects up to {@code limit} bytes; past that it drops what it held and keeps nothing more. */
    private static final class CappedOutput extends ByteArrayOutputStream {
        private final int limit;
        private boolean overflowed;

        CappedOutput(int limit) {
            this.limit = limit;
        }

        @Override
        public synchronized void write(int b) {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) {
            if (overflowed) return;
            if ((long) count + len > limit) {
                overflowed = true;
                buf = new byte[0];
                count = 0;
                return;
            }
            super.write(b, off, len);
        }
    }

    static Status parse(String out) {
        var header = new LinkedHashMap<String, String>();
        var presence = new java.util.ArrayList<String>();
        var lines = out.split("\n", -1);
        int i = 0;
        for (; i < lines.length && !lines[i].equals("---"); i++) {
            var eq = lines[i].indexOf('=');
            if (eq <= 0) continue;
            var key = lines[i].substring(0, eq);
            if (key.equals("presence")) presence.add(lines[i].substring(eq + 1));
            else header.put(key, lines[i].substring(eq + 1));
        }
        if ("missing".equals(header.get("state"))) {
            return new Status("lost", 0, null, 0, 0, Printed.of(""), Printed.of(""), null, null, null, null, false, false, null);
        }
        var rest = i < lines.length ? String.join("\n", List.of(lines).subList(i + 1, lines.length)) : "";
        var marker = header.get("stderr_marker");
        var needle = marker == null || marker.isEmpty() ? null : "\n" + marker + "\n";
        var split = needle == null ? -1 : rest.lastIndexOf(needle);
        var output = split >= 0 ? rest.substring(0, split) : rest;
        var stderr = split >= 0 ? rest.substring(split + needle.length()) : "";
        // Decided in the guest (TaskScripts.RUN_STATE); anything else says nothing about the task.
        var state = header.getOrDefault("state", "unknown");
        if (!List.of("running", "finished", "lost").contains(state)) state = "unknown";
        Integer exit = parseExit(header.get("exit"));
        // Still printing, gone, or killed by a signal, as a cancel does: its last lines may be cut
        boolean unfinished = !state.equals("finished") || exit != null && exit > 128;
        // An agent's is quoted alone, its CLI's stderr and then its runner's: each may have lost its start
        var runnerMarker = header.get("runner_marker");
        var runner = runnerMarker == null ? -1 : stderr.lastIndexOf("\n" + runnerMarker + "\n");
        var why = runner < 0 ? printed(stderr, header.get("stderr_cut"), unfinished)
                : Printed.of((printed(stderr.substring(0, runner), header.get("stderr_cut"), unfinished) + "\n"
                        + printed(stderr.substring(runner + runnerMarker.length() + 2), header.get("runner_cut"), unfinished)).strip());
        var agent = AGENT.equals(header.get("kind"));
        var who = Presence.parse(presence);
        var attached = agent ? who.holderOf(recordedAgent(header.get("identity")), header.get("session_id"), header.get("cwd")) : null;
        if (attached != null && state.equals("finished")) state = "attached";
        // An agent's is JSON that isx parses, its outcome last; a command's is shown.
        // Marked before its last line feed goes: without that, a whole last line reads as an unfinished one
        var shown = printed(output, header.get("stdout_cut"), unfinished && !agent);
        if (output.endsWith("\n")) shown = shown.withoutLastLine();
        long outputBytes = parseLong(header.getOrDefault(agent ? "events_bytes" : "stdout_bytes", "0"));
        return new Status(state, (int) parseLong(header.getOrDefault("run", "0")), exit,
                outputBytes, parseLong(header.getOrDefault("stderr_bytes", "0")),
                shown,
                why, attached,
                epochSeconds(header.get("started")), epochSeconds(header.get("activity")),
                SESSION_ID.matcher(header.getOrDefault("session_id", "")).matches() ? header.get("session_id") : null,
                "1".equals(header.get("session_gone")),
                attached != null && who.onTerminal(attached), attached == null ? null : who.lastInput(attached));
    }

    /** {@code cut} is "1" when the status script dropped the start of the text; {@code unfinished} when more may have followed it. */
    private static Printed printed(String text, String cut, boolean unfinished) {
        var printed = "1".equals(cut) ? Printed.endOf(text) : Printed.of(text);
        return unfinished ? printed.unfinished() : printed;
    }

    /** A time the guest reported in seconds since the epoch; null if it reported none. */
    private static Instant epochSeconds(String value) {
        var seconds = value == null ? 0 : parseLong(value);
        return seconds > 0 ? Instant.ofEpochSecond(seconds) : null;
    }

    private static Integer parseExit(String s) {
        if (s == null) return null;
        try {
            return Integer.valueOf(s.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s.strip());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
