package dev.incusspawn.command;

import dev.incusspawn.RuntimeServices;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.OutputSchema;
import dev.incusspawn.util.Report;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Argument;
import org.aesh.command.option.Option;

import java.util.List;
import java.util.function.Supplier;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;

/**
 * {@code isx agent [<agent>]} (#2409): show or set the coding agent the person prefers, which
 * the example template is written for once init offers it (#2412). The preference limits nothing:
 * a template installs whichever agent it names, and changing it changes no template.
 */
@CommandDefinition(
        name = "agent",
        description = "Show or set your preferred coding agent",
        generateHelp = true
)
public class AgentCommand extends BaseCommand {

    @Argument(description = "The agent to prefer, by its tool's name, or 'none' to unset it")
    String agent;

    @Option(name = "format", completer = Completers.Format.class,
            description = "The output format of the list: table (default), plain or json")
    String format;

    @Option(name = "fields", completer = Fields.class, description = Completers.Fields.HELP)
    String fields;

    /** One agent of the list; {@code found} is what the probe found on this host, empty when nothing shows it. */
    record Row(ToolSetup agent, String preferred, List<HostAgentProbe.HostAgent> found) {
        boolean isPreferred() {
            return agent.name().equals(preferred);
        }
    }

    static final OutputSchema<Row> SCHEMA = OutputSchema.<Row>builder()
            .field("agent", r -> r.agent().name())
            .field("title", r -> ExampleTemplate.title(r.agent())).hidden()
            .field("preferred", Row::isPreferred, r -> r.isPreferred() ? Report.cell("yes", Report.Tone.STRONG) : "").optional()
            .field("on_host", r -> r.found().stream().filter(f -> f.agent().equals(r.agent().name())).findFirst()
                    .map(HostAgentProbe.HostAgent::summary).orElse("not found"))
            .build();

    /** What {@code --fields} completes. */
    public static class Fields extends Completers.Fields {
        @Override
        OutputSchema<?> schema() {
            return SCHEMA;
        }
    }

    @Override
    protected CommandResult doExecute() {
        return CommandResult.valueOf(run(RuntimeServices.toolSetups(), HostAgentProbe::probe));
    }

    /** The coding agents isx supports, in the order isx lists its tools. */
    static List<ToolSetup> agents(List<ToolSetup> tools) {
        return tools.stream().filter(ToolSetup::codingAgent).toList();
    }

    /** {@code probe} reads the agents' files on this host, so it runs only for a list that shows them. */
    int run(List<ToolSetup> tools, Supplier<List<HostAgentProbe.HostAgent>> probe) {
        var agents = agents(tools);
        var names = agents.stream().map(ToolSetup::name).toList();
        if (agent != null) {
            if (format != null) throw new IllegalArgumentException("--format is for the list; setting the agent prints nothing on stdout");
            if (fields != null) throw new IllegalArgumentException("--fields is for the list; setting the agent prints nothing on stdout");
            var config = SpawnConfig.loadToChange("set the agent again");
            if (agent.equals("none")) {
                config.setPreferredAgent(null);
                config.save();
                BuildOutput.step("No preferred agent");
                return 0;
            }
            if (!names.contains(agent)) {
                BuildOutput.error(format("no coding agent named '%s'.", line(agent)),
                        format("Agents: %s, or none.", line(String.join(", ", names))));
                return 1;
            }
            config.setPreferredAgent(agent);
            config.save();
            BuildOutput.step(format("Preferred agent: %s", line(agent)));
            BuildOutput.note("It changes no template: a template installs the agent its tools: list names.");
            return 0;
        }
        var outputFormat = OutputFormat.parse(format);
        var selection = SCHEMA.select(outputFormat, fields);
        var preferred = SpawnConfig.load().getPreferredAgent();
        if (preferred != null && !names.contains(preferred)) {
            BuildOutput.warnAside(format("preferred-agent in config.yaml names '%s', which is not a coding agent isx supports."
                    + " Set one with 'isx agent <agent>', or remove it with 'isx agent none'.", line(preferred)));
        }
        var found = selection.includes("on_host") ? probe.get() : List.<HostAgentProbe.HostAgent>of();
        var out = BuildOutput.results();
        selection.print(out, agents.stream().map(a -> new Row(a, preferred, found)).toList());
        if (outputFormat == OutputFormat.TABLE && preferred == null) {
            out.println();
            out.println(Report.styled(Report.Tone.QUIET, "No preferred agent set. Set one with: isx agent <agent>"));
        }
        return 0;
    }
}
