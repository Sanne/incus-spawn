package dev.incusspawn.command;

import dev.incusspawn.RuntimeServices;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.incus.NoTerminalForShellException;
import dev.incusspawn.incus.ShellSession;
import dev.incusspawn.incus.Terminfo;
import dev.incusspawn.lifecycle.ZmxSocketForward;
import dev.incusspawn.mcp.TaskJoin;
import dev.incusspawn.tool.ActionResolver;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Argument;
import org.aesh.command.option.Option;

import java.time.Instant;
import java.util.List;
import java.util.function.Function;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.literal;

@CommandDefinition(
        name = "shell",
        description = "Open a shell in an instance, starting it if it is stopped",
        generateHelp = true
)
public class ShellCommand extends BaseCommand {

    @Argument(index = "0", completer = Completers.Instance.class, description = "Name of the instance", required = true)
    String name;

    @Option(name = "task", hasValue = false,
            description = "Join a delegated task's agent conversation instead of opening a shell")
    boolean task;

    @Option(name = "take", hasValue = false,
            description = "With --task: if a person's agent holds the conversation, end it (SIGHUP) and join instead; asks first")
    boolean take;

    @Option(name = "session",
            description = "Enter this zmx or tmux session, created if missing, instead of the instance's default one")
    String session;

    @Option(name = "no-attach", hasValue = false,
            description = "Open a plain login shell outside any zmx or tmux session")
    boolean noAttach;

    @Argument(index = "1", paramLabel = "task-id", required = false,
            description = "With --task: which task (from task_status.join_command, or the list --task prints)")
    String taskId;

    @Override
    protected CommandResult doExecute() throws Exception {
        if (taskId != null && !task) {
            BuildOutput.error(literal("a task id needs --task."), format("isx shell %s --task %s", line(name), line(taskId)));
            return CommandResult.valueOf(1);
        }
        if (take && !task) {
            BuildOutput.error(literal("--take takes a task's conversation back, so it needs --task."),
                    format("isx shell %s --task --take", line(name)));
            return CommandResult.valueOf(1);
        }
        var shellSession = shellSession(session, noAttach, task, BuildOutput.bound());
        if (shellSession == null) return CommandResult.valueOf(1);
        // Refuse before starting the instance: without a terminal there is no shell to open.
        if (!IncusClient.hasTerminal()) throw new NoTerminalForShellException(name);
        var incus = RuntimeServices.incus();

        // Begun here so it runs beside the preparation: the shell waits for the host's answer
        Terminfo.fromHost(System.getenv("TERM"));
        var prepared = InstancePrep.prepareShellWithMetadata(incus, name);
        if (prepared == null) {
            return CommandResult.valueOf(1);
        }
        try {
            return shell(incus, prepared, shellSession);
        } finally {
            // After the shell, which does not wait for herdr, hc or Rex (#3376): what they said
            // is printed once the person is back, and none of their host commands is cut off
            prepared.integrations().finish(BuildOutput.bound());
        }
    }

    /** The shell, or the task's conversation, in the prepared instance. */
    private CommandResult shell(IncusClient incus, InstancePrep.Prepared prepared, ShellSession shellSession) {
        // Resolved before the shell is prepared: a refusal needs none of it.
        var joined = task ? toJoin(incus) : null;
        if (task && joined == null) return CommandResult.valueOf(1);
        // Names this join, so a refusal in the guest can be told from the conversation ending.
        var nonce = joined != null ? TaskJoin.nonce() : null;
        var command = joined != null ? joined.guestCommand(nonce) : null;
        var resolver = new ActionResolver(incus, RuntimeServices.toolDefLoader(),
                RuntimeServices.toolSetups(), ImageDef.loadAll(w -> {}));
        // The shell's config and the status bar's menu from the one read the preparation made
        var shell = prepared.shell(resolver, name);
        var config = shell.config();
        var prep = shell.prep();
        if (command != null) {
            prep = prep.withCommandOnly(command);
        } else {
            prep = prep.withSession(shellSession);
            if (config.containsKey(Metadata.MCP_OWNER)) {
                // Only an isx mcp instance can hold a delegated task: one guest read, for it alone.
                var hint = hint(incus);
                if (hint != null) BuildOutput.step(line(hint));
            }
        }

        var box = InstanceName.of(name);
        BuildOutput.step(format("Connecting to %s", box));
        var through = ZmxSocketForward.interactiveShell(incus, box, "agentuser", prep, shell.menu());
        // Not after a task's conversation, whose end the guest reports itself, unless the person
        // left it through the menu: that cuts the guest off before it can say anything
        if (joined == null) ShellFarewell.say(box, through);
        else if (through != null) ShellFarewell.sayTask(box, joined.id(), through);
        // The guest said why on the terminal already; its exit status does not reach the host.
        if (joined != null && TaskJoin.refusedInGuest(incus, name, joined.id(), nonce)) return CommandResult.valueOf(1);
        return CommandResult.SUCCESS;
    }

    /**
     * The session {@code --session} and {@code --no-attach} ask for (#2059), or null after saying
     * why they cannot be had: checked before anything reaches Incus.
     */
    static ShellSession shellSession(String session, boolean noAttach, boolean task, Output out) {
        if (session != null && noAttach) {
            out.error("--session and --no-attach ask for opposite shells; give one of them.");
            return null;
        }
        if (task && (session != null || noAttach)) {
            out.error("--task joins the task's conversation, outside any session; it takes no --session or --no-attach.");
            return null;
        }
        if (noAttach) return ShellSession.NONE;
        if (session == null) return ShellSession.DEFAULT;
        if (!ShellSession.isValidName(session)) {
            out.error(format("'%s' is not a session name.", line(session)),
                    literal("A session name is 1 to 32 letters, digits, '-' or '_', and does not start with '-'."));
            return null;
        }
        return ShellSession.named(session);
    }

    /** The task {@code --task} names, or null after saying why there is none to join. */
    private TaskJoin.Entry toJoin(IncusClient incus) {
        var box = InstanceName.of(name);
        List<TaskJoin.Entry> entries;
        try {
            entries = TaskJoin.read(incus, name);
        } catch (RuntimeException e) {
            BuildOutput.error(TerminalText.lines(failure(e)));
            return null;
        }
        var outcome = TaskJoin.resolve(entries, taskId);
        if (take && outcome instanceof TaskJoin.Outcome.Busy busy && busy.entry().takeable()) {
            var prompts = Prompts.terminal();
            if (prompts == null) throw new NoTerminalForShellException(name);
            return take(busy.entry(), box, Instant.now(), prompts, entry -> TaskJoin.take(incus, name, entry), BuildOutput.bound())
                    ? busy.entry() : null;
        }
        if (outcome instanceof TaskJoin.Outcome.Join join) {
            BuildOutput.step(format("Joining %s (%s) in %s.", line(join.entry().id()), line(join.entry().agent()), box));
            return join.entry();
        }
        var recent = outcome instanceof TaskJoin.Outcome.Busy busy && busy.entry().running()
                ? recent(incus, busy.entry()) : List.<String>of();
        explain(outcome, box, Instant.now(), recent, BuildOutput.bound());
        return null;
    }

    /**
     * {@code --take}: shows who holds {@code entry}'s conversation and asks before ending their
     * agent with {@code reclaim} (null once the conversation is free, else why not). True to join.
     */
    static boolean take(TaskJoin.Entry entry, InstanceName name, Instant now, Prompts prompts,
                        Function<TaskJoin.Entry, String> reclaim, Output out) {
        out.step(format("A person's agent holds %s's conversation in %s: %s.",
                line(entry.id()), name, line(TaskJoin.holder(entry, now))));
        if (!askYesNo(prompts, "End it with SIGHUP and join " + line(entry.id()).text() + "? Whatever they typed and did not send is lost.", false)) {
            out.step("Did not end it.");
            return false;
        }
        var why = reclaim.apply(entry);
        if (why != null) {
            out.error(TerminalText.lines(why));
            return false;
        }
        out.step(format("Took %s's conversation back; joining it (%s) in %s.", line(entry.id()), line(entry.agent()), name));
        return true;
    }

    /**
     * Why {@code outcome} joins nothing, and what to run instead, as an error: each task with the
     * command that joins it, or what a busy one did {@code recent}ly.
     */
    static void explain(TaskJoin.Outcome outcome, InstanceName name, Instant now, List<String> recent, Output out) {
        if (outcome instanceof TaskJoin.Outcome.Several several) {
            out.error(format("%s delegated tasks in %s; join one:", TerminalText.number(several.entries().size()), name),
                    several.entries().stream()
                            .map(entry -> format("%s: %s", line(TaskJoin.describe(entry, now)), line(TaskJoin.hostCommand(name.value(), entry.id()))))
                            .toArray(TerminalText[]::new));
            return;
        }
        var why = TaskJoin.refusal(outcome, name.value());
        if (why == null) return;
        out.error(recent.isEmpty() ? TerminalText.lines(why) : format("%s Lately it:", TerminalText.lines(why)),
                TerminalText.each(recent.toArray(String[]::new)));
    }

    /** What a busy task did lately, or nothing when the guest cannot say: never in the way of why it is busy. */
    private List<String> recent(IncusClient incus, TaskJoin.Entry entry) {
        try {
            return TaskJoin.recent(incus, name, entry, 5);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** The one hint line for a plain shell, or null: never a reason not to open it. */
    private String hint(IncusClient incus) {
        try {
            return TaskJoin.hint(name, TaskJoin.read(incus, name));
        } catch (RuntimeException e) {
            return null;
        }
    }

}
