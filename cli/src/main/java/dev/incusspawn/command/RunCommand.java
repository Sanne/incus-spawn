package dev.incusspawn.command;

import dev.incusspawn.Platform;
import dev.incusspawn.RuntimeServices;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Terminfo;
import dev.incusspawn.lifecycle.ZmxSocketForward;
import dev.incusspawn.tool.ActionContext;
import dev.incusspawn.tool.ActionResolver;
import dev.incusspawn.tool.ActionResult;
import dev.incusspawn.tool.ShellMenu;
import dev.incusspawn.tool.ToolAction;
import dev.incusspawn.tool.YamlToolAction;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.TerminalText;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Argument;
import org.aesh.command.option.Option;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;

@CommandDefinition(
        name = "run",
        description = "Run the default action or a specific action on an instance",
        generateHelp = true
)
public class RunCommand extends BaseCommand {

    // Covers Platform.ACTIVATE_AT's last attempt, which starts a few seconds after the URL opened.
    private static final Duration MAC_APP_WAIT = Duration.ofSeconds(5);

    @Argument(completer = Completers.Instance.class, description = "Name of the instance", required = true)
    String name;

    @Option(name = "action", hasValue = true, description = "Action to run, as tool-name or tool-name:action-id (default: the template's default action, or a shell when it does not have one)")
    String action;

    @Override
    protected CommandResult doExecute() throws Exception {
        var incus = RuntimeServices.incus();

        // Begun here so it runs beside the preparation: the shell waits for the host's answer
        Terminfo.fromHost(System.getenv("TERM"));
        var prepared = InstancePrep.prepareShellWithMetadata(incus, name);
        if (prepared == null) {
            return CommandResult.valueOf(1);
        }
        try {
            return run(incus, prepared);
        } finally {
            prepared.integrations().finish(BuildOutput.bound());
        }
    }

    /** The action, or a shell when there is none to run, in the prepared instance. */
    CommandResult run(IncusClient incus, InstancePrep.Prepared prepared) {
        var box = InstanceName.of(name);
        var parent = prepared.templateName();

        var resolver = prepared.resolver(incus);

        // Reuse the post-prep read for the tools, the default action's stamp, the action's context
        // and the shell (#1159).
        var instance = prepared.instance();
        var installedTools = resolver.collectInstalledTools(instance, parent);
        var repos = resolver.collectRepos(instance, parent);
        var allActions = resolver.resolveActionsForInstance(name, parent, installedTools, repos);

        // Find the action to execute
        ToolAction toolAction;
        if (action == null || action.isBlank()) {
            // Execute default action
            var ref = resolver.defaultActionRef(instance, parent);
            var noDefault = noDefaultAction(name, ref, allActions);
            if (noDefault != null) {
                // Fall back to shell; a broken reference is a warning
                if (ref == null) BuildOutput.step(format("%s, opening a shell", line(noDefault)));
                else BuildOutput.warn(format("%s.", line(noDefault)), "Opening a shell instead.");
                var prep = prepared.shellPrep();
                var through = ZmxSocketForward.interactiveShell(incus, box, "agentuser", prep,
                        resolver.shellMenu(name, instance, parent, prep.workdir(), installedTools, repos));
                ShellFarewell.say(box, through);
                return CommandResult.SUCCESS;
            }
            toolAction = ActionResolver.findActionByRef(ref, allActions).orElseThrow();
            BuildOutput.step(format("Running default action: %s", line(toolAction.label())));
        } else {
            // Execute named action
            var namedAction = ActionResolver.findActionByRef(action, allActions);
            if (namedAction.isEmpty()) {
                var available = new ArrayList<TerminalText>();
                var actionsByTool = new LinkedHashMap<String, List<ToolAction>>();
                for (var a : allActions) {
                    actionsByTool.computeIfAbsent(a.toolName(), k -> new ArrayList<>()).add(a);
                }

                for (var entry : actionsByTool.entrySet()) {
                    var toolName = entry.getKey();
                    var actions = entry.getValue();
                    if (actions.size() == 1 && actions.get(0).id().isEmpty()) {
                        available.add(format("%s - %s", line(toolName), line(actions.get(0).label())));
                    } else {
                        for (var a : actions) {
                            var ref = a.id().map(id -> toolName + ":" + id).orElse(toolName);
                            available.add(format("%s - %s", line(ref), line(a.label())));
                        }
                    }
                }
                BuildOutput.error(format(available.isEmpty() ? "action '%s' not found for instance '%s'."
                                : "action '%s' not found for instance '%s'. Available actions:",
                        line(action), box), available.toArray(TerminalText[]::new));
                return CommandResult.valueOf(1);
            }
            toolAction = namedAction.get();
            BuildOutput.step(format("Running action: %s", line(toolAction.label())));
        }

        var context = resolver.buildActionContext(name, instance, parent, installedTools, repos);

        // Execute the action
        var cmd = toolAction.shellCommand(context);
        if (cmd.isPresent()) {
            // Action wants to run a shell command
            BuildOutput.step(format("Connecting to %s", box));
            var prep = prepared.shellPrep();
            var shellCmd = cmd.get();
            var updatedPrep = new IncusClient.ShellPrep(
                    prep.workdir(), shellCmd, prep.autoAttachTmux(), prep.autoAttachZmx(),
                    prep.subnetDiagnostic(), prep.terminfoHandled(), prep.templateName(),
                    dev.incusspawn.incus.ShellSession.DEFAULT, prep.instanceId());
            var menu = ShellMenu.of(allActions, prep.workdir(), context);
            var through = ZmxSocketForward.interactiveShell(incus, box, "agentuser", updatedPrep, menu);
            ShellFarewell.say(box, through);
            return CommandResult.SUCCESS;
        }

        // Action executes directly (e.g., opens URL, copies to clipboard) on the host, where it may
        // need what the integrations register, such as the instance's machine in herdr
        prepared.integrations().finish(BuildOutput.bound());
        // It may ask only a terminal
        var prompts = Prompts.terminal();
        var result = executeAction(toolAction, context, prompts);
        var succeeded = report(result);

        // For YAML actions with auto_return: false, wait for keypress (only in interactive terminals)
        if (toolAction instanceof YamlToolAction yamlAction && !yamlAction.shouldAutoReturn()) {
            if (prompts != null) prompts.ask("Press Enter to continue...");
        }
        // A URL action may still be bringing its app forward on macOS, and isx exiting would end that.
        Platform.awaitMacAppsToFront(MAC_APP_WAIT);

        return succeeded ? CommandResult.SUCCESS : CommandResult.valueOf(1);
    }

    /** For a terminal in isx run or handed back by the TUI; the shell menu can never ask. */
    public static ActionResult executeAction(ToolAction action, ActionContext context, Prompts prompts) {
        if (action instanceof YamlToolAction yaml && prompts != null) {
            return yaml.execute(context, prompts::ask, distro -> SetupCommand.configure(prompts, distro));
        }
        return action.execute(context, prompts == null ? null : prompts::ask);
    }

    /**
     * What an action that ran directly did: a step, or why it failed as an error. Returns whether it
     * succeeded. A success may quote the action's own text (a copy-to-clipboard action without a
     * clipboard shows it), which a tool's YAML chooses, so nothing in it may drive the terminal
     * ({@link TerminalText#plain}); its tabs and line breaks stay, since it is there to be copied,
     * and nothing in such a text is redacted ({@link TerminalText#toCopy}).
     */
    public static boolean report(ActionResult result) {
        var message = result.message();
        if (result.success()) {
            if (message != null && !message.isBlank()) BuildOutput.step(result.toCopy() ? TerminalText.toCopy(message) : TerminalText.plain(message));
        }
        else if (message == null || message.isBlank()) BuildOutput.error("the action failed.");
        else BuildOutput.error(TerminalText.lines(message));
        return result.success();
    }

    /**
     * Why {@code isx run} opens a shell instead of the default action {@code ref}, or null when
     * {@code ref} resolves among {@code actions}: none configured, or what is wrong with it (#1444).
     */
    static String noDefaultAction(String name, String ref, List<ToolAction> actions) {
        return ref == null ? "No default action configured for " + name
                : ActionResolver.unresolvedReason(ref, actions);
    }
}
