package dev.incusspawn.command;

import dev.incusspawn.config.Jjq;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.mcp.McpStanding;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.util.ArrayList;
import java.util.List;

/**
 * The instance listing as isx reads it from Incus: one {@link InstanceInfo} per instance isx made,
 * and the {@link TemplateInfo} rows the TUI shows for templates. Shared by {@code isx list}, the
 * TUI, and the commands that ask which templates are built.
 */
public final class InstanceListing {

    private InstanceListing() {}

    /** Whether {@code parent} is the "no template parent" sentinel (null, empty, or "-"). */
    public static boolean isRootParent(String parent) {
        return parent == null || parent.isEmpty() || "-".equals(parent);
    }

    /**
     * The built templates in an instance listing (recursion=1 is enough: only config is read),
     * told apart by the {@code base} type every build stamps, as {@code isx list} does. A
     * template mid-rebuild (its temporary {@code -rebuilding} copy) is not one.
     */
    static List<TemplateStaleness.Built> builtTemplates(io.hyperfoil.tools.jjq.value.JqValue listing) {
        return collectEntries(listing).stream()
                .filter(i -> Metadata.TYPE_BASE.equals(i.type()))
                .filter(i -> !i.name().endsWith(BuildCommand.REBUILDING_SUFFIX))
                .map(i -> new TemplateStaleness.Built(i.name(), i.created(), i.buildVersion(), i.definitionSha(), i.machineType()))
                .toList();
    }

    public static java.time.LocalDateTime parseTimestamp(String ts) {
        try {
            if (ts.contains("T")) {
                return java.time.LocalDateTime.parse(ts, java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME);
            }
            return java.time.LocalDate.parse(ts, java.time.format.DateTimeFormatter.ISO_LOCAL_DATE).atStartOfDay();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The isx-managed instances in an instance listing, templates included. A listing that cannot
     * be read is an error, never an empty list: a script would take that for "no instances".
     */
    public static List<InstanceInfo> collectEntries(String listingJson) {
        final io.hyperfoil.tools.jjq.value.JqValue nodes;
        try {
            nodes = io.hyperfoil.tools.jjq.value.JqValues.parseStrict(listingJson);
        } catch (RuntimeException e) {
            var detail = Jjq.brief(e);
            throw Jjq.tracedAs(e, new IncusException("Cannot read the instance listing from Incus: " + detail));
        }
        return collectEntries(nodes);
    }

    public static List<InstanceInfo> collectEntries(io.hyperfoil.tools.jjq.value.JqValue nodes) {
        if (!nodes.isArray()) {
            throw new IncusException("Cannot read the instance listing from Incus: expected a JSON array");
        }
        // Whether a coordinator instance still holds its workers is read from this listing.
        var callerGrants = McpStanding.callerGrants(nodes);
        var entryList = new ArrayList<InstanceInfo>();
        for (var node : nodes.asList()) {
            var config = node.getField("config");
                // Include any instance that has incus-spawn metadata
                var parent = configVal(config, Metadata.PARENT, "");
                var created = configVal(config, Metadata.CREATED, "");
                var type = configVal(config, Metadata.TYPE, "");
                // Only show instances managed by incus-spawn (have any metadata)
                if (type.isEmpty() && parent.isEmpty() && created.isEmpty()) continue;
                // Never for a template: its stamp is its build time, which staleness compares
                if (Metadata.TYPE_CLONE.equals(type)) created = Metadata.createdOr(created, node.pathText("created_at", ""));

                var expandedDevices = node.getField("expanded_devices");
                var rootSize = expandedDevices.getField("root").pathText("size", "");

                // The stamp first: a guest's live state also lists its own bridges, docker0 before eth0
                var ipv4 = configVal(config, Metadata.STATIC_IP, "");
                if (ipv4.isEmpty()) {
                    var live = IncusClient.extractIpv4(node.getField("state").getField("network"));
                    if (live != null) ipv4 = live;
                }

                var diskUsage = sumDiskUsage(node.getField("state").getField("disk"));

                long referencedBytes = -1;
                var referencedStr = configVal(config, Metadata.DISK_REFERENCED, "");
                if (!referencedStr.isEmpty()) {
                    try { referencedBytes = Long.parseLong(referencedStr); }
                    catch (NumberFormatException ignored) {}
                }

                entryList.add(new InstanceInfo(
                        node.pathText("name", ""),
                        node.pathText("status", ""),
                        configVal(config, Metadata.PROJECT, "-"),
                        configVal(config, Metadata.PROFILE, "-"),
                        created,
                        node.pathText("type", ""),
                        parent,
                        configVal(config, "limits.cpu", ""),
                        configVal(config, "limits.memory", ""),
                        rootSize,
                        ipv4,
                        configVal(config, Metadata.NETWORK_MODE, ""),
                        node.pathText("architecture", ""),
                        configVal(config, Metadata.BUILD_VERSION, ""),
                        configVal(config, Metadata.DEFINITION_SHA, ""),
                        type,
                        configVal(config, Metadata.BUILD_SOURCE, ""),
                        configVal(config, Metadata.PENDING_OP, ""),
                        configVal(config, Metadata.DEFAULT_ACTION, ""),
                        diskUsage, referencedBytes,
                        configVal(config, Metadata.INSTANCE_MODE, ""),
                        config instanceof io.hyperfoil.tools.jjq.value.JqObject configObj
                            && configObj.keys().contains(Metadata.KVM_ENABLED),
                        McpStanding.fromListing(node, callerGrants),
                        Metadata.isMcpCaller(node), node));
            }
            return entryList;
    }

    private static String configVal(io.hyperfoil.tools.jjq.value.JqValue config, String key, String defaultValue) {
        var val = config.pathText(key, "");
        return val.isEmpty() ? defaultValue : val;
    }

    /**
     * Sum the {@code usage} bytes across every disk device in an instance's
     * {@code state.disk} node (from the recursion=2 listing). Returns -1 when no
     * usage is reported — btrfs/zfs/lvm pools report per-volume usage, but a
     * {@code dir} pool does not, and stopped instances may report nothing. A -1
     * renders as "-" rather than a misleading zero.
     */
    public static long sumDiskUsage(io.hyperfoil.tools.jjq.value.JqValue diskNode) {
        if (!(diskNode instanceof io.hyperfoil.tools.jjq.value.JqObject disks) || disks.size() == 0) return -1;
        long total = 0;
        boolean any = false;
        for (var entry : disks.entries()) {
            var usage = Jjq.longOr(entry.getValue().getField("usage"), -1);
            if (usage >= 0) {
                total += usage;
                any = true;
            }
        }
        return any ? total : -1;
    }

    // Package-private so canUseReferencedModel(...) can be unit-tested with hand-built rows.
    public record TemplateInfo(String name, String description,
                                String buildStatus, String runtime, String buildVersion,
                                String definitionSha, String pendingOp, String parent, long diskUsage,
                                long referencedBytes, String instanceMode, String incusCreated, String rootPool,
                                long exclusiveBytes) {
        public static final String NOT_BUILT = "not built";

        /** A row as the listing gives it, whose {@code diskUsage} is what Incus says only it holds: {@code exclusiveBytes} keeps that when {@link #withDiskUsage} replaces the weight. */
        public TemplateInfo(String name, String description, String buildStatus, String runtime, String buildVersion,
                            String definitionSha, String pendingOp, String parent, long diskUsage,
                            long referencedBytes, String instanceMode, String incusCreated, String rootPool) {
            this(name, description, buildStatus, runtime, buildVersion, definitionSha, pendingOp, parent, diskUsage,
                    referencedBytes, instanceMode, incusCreated, rootPool, diskUsage);
        }

        /** A row for which neither {@code incusCreated}, when Incus made its instance, nor {@code rootPool}, the pool of its root disk, is known. */
        public TemplateInfo(String name, String description, String buildStatus, String runtime, String buildVersion,
                            String definitionSha, String pendingOp, String parent, long diskUsage,
                            long referencedBytes, String instanceMode) {
            this(name, description, buildStatus, runtime, buildVersion, definitionSha, pendingOp, parent, diskUsage,
                    referencedBytes, instanceMode, "", "");
        }

        /** Whether this template has been built (has a subvolume/stamp), vs. definition-only. */
        public boolean isBuilt() {
            return !NOT_BUILT.equals(buildStatus);
        }

        /** Whether this is a definitional root (no template parent) — where the base weight lands. */
        public boolean isRoot() {
            return isRootParent(parent);
        }

        /** Copy with a substituted disk weight — used by the two disk-attribution models. */
        public TemplateInfo withDiskUsage(long newDiskUsage) {
            return new TemplateInfo(name, description, buildStatus, runtime, buildVersion,
                    definitionSha, pendingOp, parent, newDiskUsage, referencedBytes, instanceMode, incusCreated, rootPool, exclusiveBytes);
        }

        /** Copy with a substituted referenced size — used to backfill a missing stamp live. */
        public TemplateInfo withReferencedBytes(long newReferencedBytes) {
            return new TemplateInfo(name, description, buildStatus, runtime, buildVersion,
                    definitionSha, pendingOp, parent, diskUsage, newReferencedBytes, instanceMode, incusCreated, rootPool, exclusiveBytes);
        }
    }

    public record InstanceInfo(String name, String status,
                                String project, String profile, String created,
                                String runtime, String parent,
                                String limitsCpu, String limitsMemory, String rootSize,
                                String ipv4, String networkMode, String architecture,
                                String buildVersion, String definitionSha,
                                String type, String buildSourceJson, String pendingOp,
                                String defaultAction, long diskUsage, long referencedBytes,
                                String instanceMode, boolean kvmEnabled,
                                McpStanding mcp, boolean mcpCaller, JqValue metadata) {
        public MachineType machineType() { return MachineType.fromIncus(runtime); }

        /** Copy with an address read apart from the listing. */
        InstanceInfo withIpv4(String newIpv4) {
            return new InstanceInfo(name, status, project, profile, created, runtime, parent, limitsCpu, limitsMemory,
                    rootSize, newIpv4, networkMode, architecture, buildVersion, definitionSha, type, buildSourceJson,
                    pendingOp, defaultAction, diskUsage, referencedBytes, instanceMode, kvmEnabled, mcp, mcpCaller,
                    metadata);
        }

        /** Whether its guest runs: Ready is a running guest that said so over /dev/incus. */
        boolean running() { return isRunning(status); }

        static boolean isRunning(String status) {
            return "Running".equalsIgnoreCase(status) || "Ready".equalsIgnoreCase(status);
        }

        /** The external tool that controls it ({@code isx branch --owner}, #1720), or null. */
        public String owner() { return stamp(Metadata.OWNER); }

        /** That tool's own handle for it ({@code --owner-id}), or null. */
        public String ownerId() { return stamp(Metadata.OWNER_ID); }

        /**
         * The {@code isx workshop} session it serves ({@link Metadata#WORKSHOP_SESSION}, #3337), or
         * null: the proxy's {@code /workshop} route admits only an instance with a well-formed one.
         */
        public String workshopSession() {
            var value = stamp(Metadata.WORKSHOP_SESSION);
            return Metadata.isWorkshopSession(value) ? value : null;
        }

        /**
         * When Incus made this instance, in the form of {@link #created}, or empty. An update of a
         * template puts a copy in its place and keeps {@code created}, its build time, so only this
         * says that it was replaced.
         */
        public String incusCreated() {
            return metadata == null ? "" : Metadata.createdOr("", metadata.pathText("created_at", ""));
        }

        /** The storage pool its root disk is on, or empty when the listing does not say. */
        public String rootPool() {
            var pool = metadata == null ? null : IncusClient.rootDiskPoolFromDevices(metadata.getField("expanded_devices"));
            return pool == null ? "" : pool;
        }

        /** What a person wrote it is for ({@code isx purpose}, #2239), or null. */
        public String purpose() { return stamp(Metadata.PURPOSE); }

        private String stamp(String key) {
            if (metadata == null) return null;
            var value = metadata.path("config").pathText(key, "");
            return value.isEmpty() ? null : value;
        }
    }
}
