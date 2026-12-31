package dev.incusspawn.command;

import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.Environment;
import dev.incusspawn.Platform;
import dev.incusspawn.RuntimeServices;
import dev.incusspawn.command.InstanceListing.InstanceInfo;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.mcp.McpStanding;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.Report;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.vm.VmManager;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Option;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static dev.incusspawn.command.InstanceListing.collectEntries;

@CommandDefinition(
        name = "list",
        description = "List all isx instances",
        generateHelp = true
)
public class ListCommand extends BaseCommand {

    // Output for scripts (#1036): see OutputFormat for what plain and json promise.
    @Option(name = "format", completer = Completers.Format.class, description = "Output format: table (default), plain or json")
    String format;

    @Option(name = "plain", hasValue = false, description = "Same as --format=plain")
    boolean plain;

    @Option(shortName = 'q', name = "quiet", hasValue = false, description = "Print instance names only, one per line")
    boolean quiet;

    @Option(name = "status", completer = Completers.Status.class, description = "Only instances in this state: running or stopped")
    String status;

    /** On macOS, starts a stopped VM so Incus can answer (#1393); on Linux, nothing to do. */
    java.util.function.BooleanSupplier incusHost = ListCommand::startStoppedVm;

    /** When {@code isx vm reset} last wiped the data disk, or null (macOS only). */
    java.util.function.Supplier<java.time.LocalDate> dataDiskResetOn =
            Platform.isMacOS() ? VmManager::dataDiskResetOn : () -> null;

    @Override
    protected CommandResult doExecute() throws Exception {
        checkOptions();
        if (!incusHostReady()) return CommandResult.FAILURE;
        try {
            // Anything listed means the disk has been used since a reset: the reset no longer explains an empty list.
            if (printListing(RuntimeServices.incus(), BuildOutput.results(), java.time.ZoneId.systemDefault())
                    && Platform.isMacOS()) {
                VmManager.forgetDataDiskReset();
            }
        } catch (IncusException e) {
            BuildOutput.error(TerminalText.lines(failure(e)));
            return CommandResult.FAILURE;
        }
        return CommandResult.SUCCESS;
    }

    /**
     * A stopped VM cannot list anything, so it is started, except for {@code --quiet}: shell
     * completion runs that on every TAB, and a TAB must never boot a VM. The boot's progress goes
     * to stderr, so stdout holds only the listing a script reads.
     */
    boolean incusHostReady() throws Exception {
        return quiet || withStdoutOnStderr(incusHost::getAsBoolean);
    }

    /**
     * Starts a set-up VM that is stopped. A VM never set up (no data disk) is left alone: that
     * would download the appliance and first-boot it, which is 'isx init''s job, not a listing's.
     */
    static boolean startStoppedVm() {
        if (!Platform.isMacOS() || VmManager.isRunning() || !Files.exists(Environment.vmDataImage())) return true;
        return VmManager.ensureRunning();
    }

    private void checkOptions() {
        OutputFormat.resolve(format, plain);
        if (quiet && (plain || format != null)) {
            throw new IllegalArgumentException("--quiet prints names only; it cannot be combined with --format or --plain");
        }
        statusFilter(status);
    }

    /**
     * {@code isx list} outside the TUI: one instance listing from Incus, in the format asked for.
     * Templates are told apart by the type every build stamps on them, never by a name prefix,
     * so this needs no definitions; Incus instances isx did not create are not listed.
     *
     * @return whether Incus holds any instance isx created, listed or filtered out
     */
    boolean printListing(IncusClient incus, java.io.PrintStream out, java.time.ZoneId zone) {
        checkOptions();
        var outputFormat = OutputFormat.resolve(format, plain);
        var wanted = statusFilter(status);

        // recursion=1: at recursion=2 Incus gathers the network and disk state of every running
        // instance, and all this needs of that is the address isx itself assigned and stamped.
        var all = collectEntries(incus.listJsonConfig());
        var instances = all.stream()
                .filter(i -> !Metadata.TYPE_BASE.equals(i.type()))
                .filter(i -> hasStatus(i, wanted))
                .toList();
        if (quiet) {
            instances.forEach(i -> out.println(i.name()));
            return !all.isEmpty();
        }
        instances = instances.stream().map(i -> withLiveAddressIfUnstamped(incus, i)).toList();
        switch (outputFormat) {
            case PLAIN, JSON -> outputFormat.print(out, listingRecords(instances, zone));
            case TABLE -> {
                if (all.isEmpty()) {
                    var resetOn = dataDiskResetOn.get();
                    if (resetOn != null) {
                        out.println("The VM's data disk was reset on " + resetOn + "; it holds no instances or templates.");
                        out.println("Recreate your templates with: isx build --all");
                    } else {
                        out.println("No isx instances or templates found.");
                        out.println("Run 'isx build tpl-minimal' to create your first template.");
                    }
                } else {
                    printTable(instances, out);
                }
            }
        }
        return !all.isEmpty();
    }

    /**
     * The instance with the address it holds, when it has no address stamp ({@link IncusClient#ipv4Of}).
     * One that does not answer is listed without an address: the rest of the listing is already read.
     */
    private static InstanceInfo withLiveAddressIfUnstamped(IncusClient incus, InstanceInfo instance) {
        try {
            return instance.withIpv4(incus.ipv4Of(instance.name(), instance.metadata()));
        } catch (IncusException e) {
            // Aside: a plain warning ends with a blank line on stdout, an empty record to a script
            BuildOutput.warnAside(TerminalText.format("The list shows no address for %s, since Incus did not say which one it has: %s",
                    TerminalText.line(instance.name()), TerminalText.lines(failure(e))));
            return instance;
        }
    }

    static String statusFilter(String status) {
        if (status == null) return null;
        var value = status.strip().toLowerCase(java.util.Locale.ROOT);
        if (!value.equals("running") && !value.equals("stopped")) {
            throw new IllegalArgumentException("unknown status '" + status + "': expected running or stopped");
        }
        return value;
    }

    /** Whether {@code --status} keeps the instance; a null {@code wanted} keeps every one. */
    static boolean hasStatus(InstanceInfo instance, String wanted) {
        return wanted == null || wanted.equalsIgnoreCase(instance.status())
                || wanted.equals("running") && instance.running();
    }

    /** The fields of {@code isx list --format=plain|json}, in order: add to the end, never rename. */
    private static List<Map<String, Object>> listingRecords(List<InstanceInfo> instances, java.time.ZoneId zone) {
        var records = new ArrayList<Map<String, Object>>();
        // Read once, and only when some instance installs rex: one small host file, no Incus request
        var bridge = instances.stream().anyMatch(i -> dev.incusspawn.config.BuildSource.installs(i.buildSourceJson(), "rex"))
                ? dev.incusspawn.tailscale.RexBridgeState.read() : java.util.Optional.<dev.incusspawn.tailscale.RexBridgeState>empty();
        for (var i : instances) {
            var record = new java.util.LinkedHashMap<String, Object>();
            record.put("name", i.name());
            record.put("status", i.status().toLowerCase(java.util.Locale.ROOT));
            record.put("ipv4", i.ipv4().isEmpty() ? null : i.ipv4());
            record.put("parent", i.parent().isEmpty() ? null : i.parent());
            record.put("runtime", i.runtime());
            record.put("created", Metadata.createdIso(i.created(), zone));
            // #1053: which instances an isx mcp session made, how they stand, and what for.
            record.put("mcp_state", i.mcp() == null ? null : i.mcp().state().label());
            record.put("mcp_purpose", i.mcp() == null ? null : i.mcp().purpose());
            // #1657: the base image release it runs, which a rebuild from a newer one would change.
            record.put("base_image", BaseImageAge.tag(i.metadata()));
            // #1720: the external tool that controls it, and that tool's handle for it.
            record.put("owner", i.owner());
            record.put("owner_id", i.ownerId());
            // #1812: whether it may drive isx over MCP; what it may control needs definitions, which isx list loads none of
            record.put("mcp_client", i.mcpCaller());
            // #2239: what a person wrote it is for
            record.put("purpose", i.purpose());
            // #3337: the isx workshop session it serves
            record.put("workshop_session", i.workshopSession());
            // #3394: where the host owner's other devices reach its Rex over Tailscale
            record.put("rex_tailscale_url", i.metadata() == null ? null
                    : dev.incusspawn.lifecycle.RexIntegration.tailscaleUrl(i.metadata().path("config"), bridge).orElse(null));
            // #3895: the session that holds it, or held it last, and that session's client; never its grant
            record.put("mcp_holder", i.mcp() == null || i.mcp().holder() == null ? null : i.mcp().holder().label());
            record.put("mcp_holder_client", i.mcp() == null ? null : i.mcp().client());
            records.add(record);
        }
        return records;
    }

    public static void printTable(List<InstanceInfo> items, java.io.PrintStream out) {
        // OWNER (#1720) only for someone whose instances have one, an isx mcp session or another
        // tool, and PURPOSE (#2239) only when an instance has one
        var table = Report.table("NAME", "STATUS", "IP", "PARENT", "RUNTIME", "AGE", "OWNER", "PURPOSE")
                .optional("OWNER", "PURPOSE");
        for (var entry : items) {
            var age = entry.created().isEmpty() ? "-" : Metadata.ageDescription(entry.created());
            var parent = entry.parent().isEmpty() ? "-" : entry.parent();
            var ip = entry.ipv4().isEmpty() ? "-" : entry.ipv4();
            table.row(entry.name(), statusCell(entry.status()), ip, parent, entry.runtime(), age, ownerCell(entry),
                    purposeCell(entry));
        }
        table.print(out);
    }

    /** A status in its tone: a running instance is the one the eye should find, a stopped one is quiet. */
    public static Report.Cell statusCell(String status) {
        var tone = InstanceInfo.isRunning(status) ? Report.Tone.GOOD
                : "stopped".equalsIgnoreCase(status) ? Report.Tone.QUIET : Report.Tone.CAUTION;
        return Report.cell(status, tone);
    }

    /** The most of a purpose the table shows, so one long stamp does not push the rest off the line. */
    static final int PURPOSE_CELL_MAX = 60;

    /** The most of an MCP client's name the table shows: the client chooses it. */
    static final int CLIENT_CELL_MAX = 30;

    /**
     * What the instance is for, in one line and cut to {@link #PURPOSE_CELL_MAX}: what a person
     * wrote, else what the agent that made it said. The full texts are two fields in plain and json.
     */
    public static String purposeCell(InstanceInfo entry) {
        var purpose = entry.purpose() != null ? entry.purpose() : entry.mcp() == null ? null : entry.mcp().purpose();
        return purpose == null ? "-" : cut(purpose, PURPOSE_CELL_MAX);
    }

    /** {@code value} in one line of at most {@code max} characters. */
    private static String cut(String value, int max) {
        var text = OutputFormat.oneLine(value);
        return text.codePointCount(0, text.length()) <= max ? text : text.substring(0, text.offsetByCodePoints(0, max - 1)) + "…";
    }

    /**
     * Who has the instance: for an isx mcp instance its holder and how it stands
     * ({@code isx-coordinator-1 (held)}), {@code workshop} for an {@code isx workshop} instance, or the
     * external tool's name ({@code orca}). A stamp is shown through {@link OutputFormat#oneLine}: isx
     * refuses control characters in it, but a stamp can be set by hand, escape sequence and all.
     */
    public static String ownerCell(InstanceInfo entry) {
        var mcp = entry.mcp();
        if (mcp != null) {
            var holder = holderText(mcp);
            return switch (mcp.state()) {
                case HELD -> (holder == null ? "unknown" : holder) + " (held)";
                // Only a readable stamp makes an orphan (Orphans.orphaned), so it names somebody
                case ORPHANED -> "nobody (was " + holder + ")";
                case KEPT -> "you" + (holder == null ? " (kept)" : " (kept by " + holder + ")");
            };
        }
        if (entry.workshopSession() != null) return WORKSHOP_OWNER;
        return entry.owner() == null ? "-" : OutputFormat.oneLine(entry.owner());
    }

    /**
     * Who holds an isx mcp instance, or held it last, as a person reads it; null when its stamp names
     * nobody. A coordinator instance is its name. A session on this computer is its MCP client and
     * where that runs, since an agent of the same name may run in an instance too (Sanne on #3895).
     * The pid is the {@code isx mcp} process's, so it is labelled as that, and it is shown only while
     * that process holds the instance: afterwards it names nothing, or another process.
     */
    public static String holderText(McpStanding mcp) {
        if (mcp.holder() == null) return null;
        if (mcp.holder().instance() != null) return mcp.holder().instance();
        var held = mcp.state() == McpStanding.State.HELD;
        var here = " on " + Platform.thisComputer();
        if (mcp.client() == null) return held ? mcp.holder().label() + here : "isx mcp" + here;
        return cut(mcp.client(), CLIENT_CELL_MAX) + here + (held ? ", " + mcp.holder().label() : "");
    }

    /** What the OWNER column says of an {@code isx workshop} instance (#3337). */
    static final String WORKSHOP_OWNER = "workshop";
}
