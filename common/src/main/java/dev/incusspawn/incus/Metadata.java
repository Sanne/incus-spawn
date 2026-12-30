package dev.incusspawn.incus;

import io.hyperfoil.tools.jjq.value.JqValue;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Constants and helpers for incus-spawn metadata stored on containers.
 */
public final class Metadata {

    public static final String PREFIX = "user.incus-spawn.";
    public static final String TYPE = PREFIX + "type";
    public static final String PROJECT = PREFIX + "project";
    public static final String CREATED = PREFIX + "created";
    public static final String PARENT = PREFIX + "parent";
    public static final String PROFILE = PREFIX + "profile";

    /**
     * The leaf template of an instance, from its full config: {@link #PROFILE}, else {@link #PARENT}
     * (which names a clone when the instance was branched from one). Null when neither is set.
     */
    public static String templateOf(Map<String, String> config) {
        return templateOf(config.getOrDefault(PROFILE, ""), config.getOrDefault(PARENT, ""));
    }

    /** As {@link #templateOf(Map)}, from an instance's {@code config} as an Incus listing gives it. */
    public static String templateOf(JqValue config) {
        if (config == null) return null;
        return templateOf(config.pathText(PROFILE, ""), config.pathText(PARENT, ""));
    }

    private static String templateOf(String profile, String parent) {
        var template = profile.isBlank() ? parent : profile;
        return template.isBlank() ? null : template;
    }
    public static final String NETWORK_MODE = PREFIX + "network-mode";
    /**
     * The devices airgap masked with {@code type: none}, comma-separated ({@code ","} when it
     * masked none), so a branch with network lifts those masks and no {@code type: none} the
     * template set itself. Absent on an instance airgapped before it existed, which masked NICs
     * only (#1507).
     */
    public static final String AIRGAP_MASKED = PREFIX + "airgap-masked";
    public static final String PROXY_GATEWAY = PREFIX + "proxy-gateway";
    public static final String BUILD_VERSION = PREFIX + "build-version";
    public static final String BUILD_SHA = PREFIX + "build-sha";
    public static final String CA_FINGERPRINT = PREFIX + "ca-fingerprint";
    /** Guest destinations mapped to the canonical host repositories explicitly exported by the build. */
    public static final String HOST_REPOSITORIES = PREFIX + "host-repositories";
    public static final String HOST_RESOURCES = PREFIX + "host-resources";
    public static final String DEFINITION_SHA = PREFIX + "definition-sha";
    /**
     * The memory the template's tools are expected to need ({@code MemoryNeed.stamp()}, #2355),
     * written by every build and absent when no tool declares any. Every copy keeps it, so a
     * branch of a branch is warned as the template's is.
     */
    public static final String MEMORY_NEED = PREFIX + "memory-need";
    public static final String BUILD_SOURCE = PREFIX + "build-source";
    public static final String GUI_ENABLED = PREFIX + "gui-enabled";
    public static final String INSTANCE_MODE = PREFIX + "instance-mode";
    public static final String KVM_ENABLED = PREFIX + "kvm-enabled";
    public static final String WORKDIR = PREFIX + "workdir";
    public static final String SHELL_COMMAND = PREFIX + "shell-command";
    public static final String DEFAULT_ACTION = PREFIX + "default-action";
    public static final String PENDING_OP = PREFIX + "pending-op";

    /** The operation another isx process has under way on an instance, from its config; "" for none. */
    public static String pendingOp(java.util.Map<String, String> config) {
        return config.getOrDefault(PENDING_OP, "");
    }
    public static final String STATIC_IP = PREFIX + "static-ip";
    /** Marks an instance whose SSH was set up explicitly, besides one built with the sshd tool. */
    public static final String SSH_SETUP = PREFIX + "ssh-setup";
    public static final String STATIC_GATEWAY = PREFIX + "static-gateway";
    /**
     * Set on a VM whose address was reassigned while its {@code .network} file could not be
     * pushed (that needs the running agent); cleared once it is. Until then the guest would come
     * up on the old address, which the NIC's IP filtering drops. Also set on a VM branched with
     * {@code --no-start}, which has not had its file yet and would otherwise stay on DHCP.
     */
    public static final String NETWORK_PUSH_PENDING = PREFIX + "network-push-pending";
    /**
     * SHA-256 of the secret the instance was given at its last start by isx; see
     * {@code InstanceSecret}. Never the secret itself: the guest can read its own {@code user.*}
     * keys through {@code /dev/incus}.
     */
    public static final String INSTANCE_SECRET_SHA256 = PREFIX + "instance-secret-sha256";
    /** Public random identity of this instance's credential grant; new on copy or explicit reset. */
    public static final String INSTANCE_PROOF_ID = PREFIX + "instance-proof-id";
    /** Namespace proof verifiers, derived from the stable credential seed; never usable tokens. */
    public static final String INSTANCE_PROOF_SHA256 = PREFIX + "instance-proof-sha256";
    /**
     * The {@code last_used_at} of the container boot {@link #INSTANCE_SECRET_SHA256} was made for.
     * Incus sets it on every start, a reboot isx did not do included, which empties the guest's
     * {@code /run} and the secret with it: a running container whose value differs needs a new
     * one (#1024). VMs are not stamped, since QEMU can reboot one in place without a new start.
     */
    public static final String INSTANCE_SECRET_BOOT = PREFIX + "instance-secret-boot";
    /**
     * The ChatGPT session an instance's proofs were derived for, as {@code <account>:<session id>}
     * (#1332). The proxy serves the instance only while that is still the account's current session,
     * so a sign-in again invalidates every proof made for the previous one.
     */
    public static final String CHATGPT_SESSION = PREFIX + "chatgpt-session";
    /**
     * SHA-256 verifiers of the instance's ChatGPT access and refresh proofs; see
     * {@code ChatGptProof}. Never the proofs: the guest can read these keys through
     * {@code /dev/incus}. Set with the secret they derive from, by the same write; a copy
     * inherits them, so whatever gives a copy its own secret must replace or clear them too.
     */
    public static final String CHATGPT_ACCESS_PROOF_SHA256 = PREFIX + "chatgpt-access-proof-sha256";
    /** @see #CHATGPT_ACCESS_PROOF_SHA256 */
    public static final String CHATGPT_REFRESH_PROOF_SHA256 = PREFIX + "chatgpt-refresh-proof-sha256";
    /**
     * The {@link #INSTANCE_SECRET_SHA256} the ChatGPT verifiers were made with. The verifiers count
     * only while it is still the instance's own, so a copy, which gets a secret of its own, never
     * inherits its source's ChatGPT access with them.
     */
    public static final String CHATGPT_PROOF_SECRET_SHA256 = PREFIX + "chatgpt-proof-secret-sha256";
    /**
     * Every ChatGPT session stamp, for what clears them: a copy, which gets a secret of its own,
     * and a start that serves no ChatGPT session. An empty value unsets.
     */
    public static final List<String> CHATGPT_KEYS = List.of(CHATGPT_SESSION, CHATGPT_ACCESS_PROOF_SHA256,
            CHATGPT_REFRESH_PROOF_SHA256, CHATGPT_PROOF_SECRET_SHA256);
    /**
     * The {@link IncusClient#pid} of the boot isx last restarted a VM into because its agent did
     * not answer. Unresponsive again on that same boot, the VM is reported rather than restarted
     * a second time (#843).
     */
    public static final String AGENT_RESTART_BOOT = PREFIX + "agent-restart-boot";
    /**
     * The source of the {@code --inbox} device isx removed before a start because its host
     * directory was gone; the first start that finds the directory back mounts it again (#1139).
     */
    public static final String INBOX_SOURCE = PREFIX + "inbox-source";
    /**
     * Set when isx removed or never added the {@code zmx-sockets} device because the instance's zmx
     * directory was not the user's alone; the first start that finds it so adds the device again (#1821).
     */
    public static final String ZMX_WITHHELD = PREFIX + "zmx-withheld";
    /**
     * Set on a template once untrusted code ran in it, by a build or an update that did not mount
     * the shared DNF cache for that reason (#3744). Every copy keeps it, as it keeps what that code
     * left behind, so a later update or a build on top does not mount the cache either; see
     * {@code DnfCacheDevice.allowedFor}.
     */
    public static final String DNF_CACHE_WITHHELD = PREFIX + "dnf-cache-withheld";
    /** Prefix of the per-namespace credential account selection; see {@link #accountKey}. */
    public static final String ACCOUNT_PREFIX = PREFIX + "account.";
    /** Prefix of who chose each namespace's pinned account; see {@link #accountOriginKey}. */
    public static final String ACCOUNT_ORIGIN_PREFIX = PREFIX + "account-origin.";
    /** Prefix of what the build derived from each namespace's account; see {@link #accountIdentityKey}. */
    public static final String ACCOUNT_IDENTITY_PREFIX = PREFIX + "account-identity.";
    /**
     * The {@link #accountIdentityKey} value of a namespace whose tool is in the image and could
     * have derived an identity, but had no account to derive it from -- gh installed while no
     * GitHub token was configured, so its {@code .gitconfig} has no {@code [user]}. Differs from
     * every identity a configured account bakes, so once one is configured the instance's next
     * use reconciles it like any other changed account, and a child's build re-derives it. Not
     * blank, because Incus drops an empty value and an absent stamp cannot tell this apart from
     * an image without the tool (or one built before stamps existed) without asking the guest.
     * Written only for tools that {@link dev.incusspawn.tool.ToolSetup#canRebakeForAccount can
     * re-derive}: for any other, a stamp the account does not match refuses the account.
     */
    public static final String ACCOUNT_IDENTITY_NONE = "<none>";
    /**
     * Set on every template this isx builds: its {@link #accountIdentityKey} stamps for tools that
     * can re-derive were decided by asking the guest
     * ({@link dev.incusspawn.tool.ToolSetup#lacksBakedIdentity}), so they can be trusted. A copy
     * carries it to every branch. Absent, the instance comes from a template an older isx built,
     * whose stamp was taken from config.yaml and can claim an identity its {@code .gitconfig}
     * never got -- or that has no stamp at all for a gh it installed without a token. The first
     * reconcile with an account configured checks such an instance once and then sets this.
     */
    public static final String ACCOUNT_IDENTITY_VERIFIED = PREFIX + "account-identity-verified";
    // Referenced (rfer) bytes of a built template's btrfs subvolume, stamped once at build time.
    // Templates are immutable and rfer is stable, so this cached value stays correct; the TUI uses
    // it to show each template as a delta from its parent (see BtrfsUsage / Tui). Not part
    // of contentFingerprint(), so stamping it never triggers a rebuild.
    public static final String DISK_REFERENCED = PREFIX + "disk-referenced";

    /**
     * The external tool that controls this instance's lifecycle ({@code isx branch --owner}, #1720):
     * an orchestrator such as Orca that creates an instance per task and deletes it when done. A
     * name, never a credential. Like every ownership key ({@link #isOwnershipKey}), no copy carries it.
     */
    public static final String OWNER = PREFIX + "owner";
    /** The owner's own handle for the instance ({@code --owner-id}), such as an Orca runtime id. */
    public static final String OWNER_ID = PREFIX + "owner-id";
    /** What an {@link #OWNER} looks like: a short lowercase name, as a {@code drivers:} key. */
    public static final java.util.regex.Pattern OWNER_NAME = java.util.regex.Pattern.compile("[a-z0-9][a-z0-9-]{0,31}");
    /** What an {@link #OWNER_ID} looks like: an opaque handle, with nothing a shell or a terminal reads. */
    public static final java.util.regex.Pattern OWNER_HANDLE = java.util.regex.Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    /** Reserved: {@code isx mcp}'s own instances are told apart by its stamps, and no tool may pass for it. */
    public static final String OWNER_MCP = "mcp";

    /**
     * Why {@code owner} cannot name an external owner, or null when it can: the one rule for
     * {@code isx branch --owner}, {@code isx destroy --owner} and a {@code drivers:} key.
     */
    public static String ownerNameProblem(String owner) {
        if (owner == null || !OWNER_NAME.matcher(owner).matches()) {
            return "an owner is a lowercase name of letters, digits and '-', at most 32 long";
        }
        return OWNER_MCP.equals(owner) ? "the owner name mcp is reserved for instances isx mcp makes" : null;
    }

    /**
     * Why {@code --owner}/{@code --owner-id} cannot be used, or null when they can (neither given
     * included): {@code isx branch} stamps them and {@code isx destroy} checks them.
     */
    public static String ownerProblem(String owner, String ownerId) {
        if (owner == null) return ownerId == null ? null : "--owner-id needs --owner.";
        var nameProblem = ownerNameProblem(owner);
        if (nameProblem != null) return "--owner: " + nameProblem + ".";
        if (ownerId != null && !OWNER_HANDLE.matcher(ownerId).matches()) {
            return "--owner-id must be 1 to 128 of letters, digits and . _ : -";
        }
        return null;
    }

    /**
     * MCP ownership (see {@code isx mcp}). An instance belongs to the host user in
     * {@link #MCP_OWNER}, and is held by one session at a time: {@link #MCP_SESSION} is
     * {@code <pid>-<processStartMillis>} of the {@code isx mcp} process holding it, which tells
     * whether the holder is still alive. Any session of the same user may adopt it once its
     * holder is gone. The rest are for display.
     */
    public static final String MCP_PREFIX = PREFIX + "mcp-";
    public static final String MCP_SESSION = MCP_PREFIX + "session";
    public static final String MCP_OWNER = MCP_PREFIX + "owner";
    /** Free text the agent gave at creation, e.g. {@code #870 implement}. */
    public static final String MCP_PURPOSE = MCP_PREFIX + "purpose";
    /**
     * When the instance lost its session (an ISO-8601 instant): stamped when the session ends,
     * or by the first later session to notice it died. Orphans are destroyed only once
     * {@code orphan-grace-hours} in {@code mcp.yaml} have passed since; adoption clears it.
     */
    public static final String MCP_ORPHANED = MCP_PREFIX + "orphaned";
    /**
     * When the orphan sweep stopped the instance because nothing in it moved
     * ({@code <time> <session>}, as {@link #MCP_ORPHANED}): only an instance stamped so gets the
     * longer {@code dormant-grace-hours} in {@code mcp.yaml} before it is destroyed. Adoption clears it (#1028).
     */
    public static final String MCP_DORMANT = MCP_PREFIX + "dormant";
    /**
     * The orphan sweep's last sample of the instance's CPU time: {@code <time> <cpu-nanos>
     * <quiet-since>}, where {@code quiet-since} is when it last saw the CPU busy. How a later
     * sweep tells a delegate that still works from one that hung (#1028).
     */
    public static final String MCP_CPU_SAMPLE = MCP_PREFIX + "cpu-sample";
    public static final String MCP_CLIENT = MCP_PREFIX + "client";
    public static final String MCP_CLIENT_PID = MCP_PREFIX + "client-pid";
    public static final String MCP_CWD = MCP_PREFIX + "cwd";
    /** Set by {@code keep_instance}: the instance now belongs to the user and outlives the session. */
    public static final String MCP_KEPT = MCP_PREFIX + "kept";
    /**
     * Set by {@code isx branch --mcp-client}, and only there: this instance may call
     * {@code isx mcp} over the network, through the proxy at {@link
     * dev.incusspawn.proxy.ProxyConfig#MCP_DOMAIN} (#915). The value is a random grant id
     * ({@link #newMcpCallerGrant}), part of the coordinator's session id: a coordinator destroyed
     * and recreated under the same name is another grant, so never the holder of the old one's
     * workers. Not a secret -- the guest can read it; who calls is checked by address and secret. An
     * {@code mcp-} key, so no copy ever carries it ({@code configureBranch}), and the MCP
     * create path refuses it: an agent cannot make another coordinator.
     */
    public static final String MCP_CALLER = MCP_PREFIX + "caller";
    /**
     * The {@code idempotency_key} the create that made the instance was given: a later create
     * with the same key returns this instance instead of making another. Written by the copy
     * request itself; like every {@code mcp-} key, never carried by a copy, not even before the
     * copy is configured ({@code BranchFlow} unsets the source's in the copy request).
     */
    public static final String MCP_IDEMPOTENCY_KEY = MCP_PREFIX + "idempotency-key";
    /**
     * The delegate agent ({@code claude}, {@code codex}, {@code pi} or {@code opencode}) {@code delegate} made the instance
     * for: a repeat under the same {@link #MCP_IDEMPOTENCY_KEY} with another agent is refused,
     * and one naming none gets this one. An {@code mcp-} key, so never carried by a copy.
     */
    public static final String MCP_DELEGATE_AGENT = MCP_PREFIX + "delegate-agent";

    public static final String TYPE_BASE = "base";
    public static final String TYPE_PROJECT = "project";
    public static final String TYPE_CLONE = "clone";
    public static final String TYPE_FAILED_BUILD = "failed-build";
    /**
     * Set on a build container by the very request that copies or creates it, and removed only by
     * {@code BuildCommand.trustBuilt}, after the swap of a build that succeeded and inside the swap's
     * lock ({@code tagTemplateMetadata} leaves it): until then what runs in it is not what any
     * template says, yet a copy carries its parent's {@link #PROFILE} and {@link #BUILD_SOURCE}. So
     * whatever stops a build (a failure, a kill, a lost host, a promotion that fails half-way) leaves
     * it set: fail closed. {@code isx project} builds keep it, as do branches of a source this
     * rule calls untrusted by stamp or type, which get it in their copy request too.
     * Unlike a grant, every copy keeps it (a branch of a failed build is no less what that build
     * left), and an instance carrying it is admitted by no host route (#936). The value says why.
     */
    public static final String UNTRUSTED_LINEAGE = PREFIX + "untrusted-lineage";
    /** {@link #UNTRUSTED_LINEAGE}'s value on a build container while its build runs. */
    public static final String UNTRUSTED_BUILDING = "building";

    /**
     * The name a build, an update or a project create gave the instance it works in, written by the
     * request that makes it, and changed to the new name when a failed build is kept under another
     * (#3224). Only an instance whose name is this stamp's is one isx may delete or replace as that
     * work's: a person's instance merely named {@code <template>-rebuilding} or
     * {@code <template>-failed-build} carries none, since no copy inherits it
     * ({@link #isOwnershipKey}). A template keeps it after its swap, which renames it away from it.
     */
    public static final String BUILD_NAME = PREFIX + "build-name";

    /**
     * Whether the instance named {@code name}, with this config, is one a build, an update or a
     * project create made under that name ({@link #BUILD_NAME}). One an isx from before the stamp
     * made counts too, and so does a failed build whose promotion stopped part way: a failed build
     * by its {@code failed-build} type and the template it names as parent, or untyped by the
     * {@code building} lineage it kept, the temporary copy by its {@link #UNTRUSTED_LINEAGE}. Neither is ever a branch, which
     * is typed a clone from its copy request on, and the callers ask only of those two names.
     */
    public static boolean madeByBuild(String name, Function<String, String> config) {
        var stamped = Objects.requireNonNullElse(config.apply(BUILD_NAME), "");
        if (stamped.equals(name)) return true;
        var type = Objects.requireNonNullElse(config.apply(TYPE), "");
        // Kept under its template's name: before the stamp, or by a promotion stopped between its
        // rename and the stamp's write, which still names the build's temporary name
        if (TYPE_FAILED_BUILD.equals(type)
                && name.equals(Objects.requireNonNullElse(config.apply(PARENT), "") + "-" + TYPE_FAILED_BUILD)) {
            return true;
        }
        if (!stamped.isEmpty() || TYPE_CLONE.equals(type) || TYPE_FAILED_BUILD.equals(type)) return false;
        var lineage = Objects.requireNonNullElse(config.apply(UNTRUSTED_LINEAGE), "");
        // An older isx renamed a failed build before typing it, a write that could fail: one left
        // so still carries the lineage its build container had from its first request
        if (name.endsWith("-" + TYPE_FAILED_BUILD)) return UNTRUSTED_BUILDING.equals(lineage);
        return !lineage.isBlank();
    }

    /**
     * Why an instance with this config is nobody's template (#936), "" when nothing says so: the
     * {@link #UNTRUSTED_LINEAGE} stamp, or a {@code failed-build} type (promoted before the stamp
     * existed). What a branch's copy request stamps, so that a signal added here reaches new
     * branches; the registry asks it of every ancestor too, with {@link #untrustedByName}.
     */
    public static String untrustedReason(Function<String, String> config) {
        var stamped = Objects.requireNonNullElse(config.apply(UNTRUSTED_LINEAGE), "").strip();
        if (!stamped.isEmpty()) return stamped;
        if (TYPE_FAILED_BUILD.equals(config.apply(TYPE))) return TYPE_FAILED_BUILD;
        return "";
    }

    /**
     * Why an instance may be nobody's template by name alone: a parent named {@code *-failed-build},
     * which a branch made before the stamp existed has when the failed build it came from is gone.
     * Only the registry asks it, never a copy request, which would make it permanent: a template a
     * user named so on purpose costs only its own branches' routes, and only while it is named so.
     */
    public static String untrustedByName(Function<String, String> config) {
        return Objects.requireNonNullElse(config.apply(PARENT), "").endsWith("-" + TYPE_FAILED_BUILD)
                ? "branched from an instance named *-" + TYPE_FAILED_BUILD : "";
    }

    public static final String OP_STARTING = "starting";
    public static final String OP_STOPPING = "stopping";
    public static final String OP_RESTARTING = "restarting";
    public static final String OP_DELETING = "deleting";

    /**
     * What an operation mark ({@code OP_*}) does to an instance, as "is being ..." words it, or null for
     * a mark no {@code OP_*} names; the TUI and {@code isx mcp} refuse a busy instance in these words.
     */
    public static String opDone(String op) {
        return switch (op) {
            case OP_STARTING -> "started";
            case OP_STOPPING -> "stopped";
            case OP_RESTARTING -> "restarted";
            case OP_DELETING -> "destroyed";
            default -> null;
        };
    }

    private Metadata() {}

    /** Whether an instance's config grants it {@link #MCP_CALLER}: a well-formed grant id does. */
    public static boolean isMcpCaller(Map<String, String> config) {
        return isMcpCallerGrant(config == null ? null : config.get(MCP_CALLER));
    }

    /** Whether {@code instance}, as Incus returns it, holds the {@link #MCP_CALLER} grant. */
    public static boolean isMcpCaller(io.hyperfoil.tools.jjq.value.JqValue instance) {
        return instance != null && isMcpCallerGrant(instance.path("config").pathText(MCP_CALLER, null));
    }

    /**
     * Whether {@code value} is a grant id {@link #newMcpCallerGrant} could have made. The one
     * definition the proxy and {@code isx mcp} both judge a stamp by: a value one accepts and the
     * other refuses would pass the proxy and then end the session unexplained.
     */
    public static boolean isMcpCallerGrant(String value) {
        return value != null && MCP_CALLER_GRANT.matcher(value).matches();
    }

    /** What a {@link #MCP_CALLER} grant id looks like. */
    public static final java.util.regex.Pattern MCP_CALLER_GRANT = java.util.regex.Pattern.compile("[0-9a-f]{32}");

    /** A new {@link #MCP_CALLER} grant id: 128 random bits, hex. */
    public static String newMcpCallerGrant() {
        // A SecureRandom per call: a static one would be seeded at native-image build time.
        var bytes = new byte[16];
        new java.security.SecureRandom().nextBytes(bytes);
        return java.util.HexFormat.of().formatHex(bytes);
    }

    /**
     * Set by the host when it branches an {@code isx workshop} instance, and only there (#3337):
     * this instance may call the workshop server at {@code https://mcp.isx.internal/workshop}
     * ({@code isx mcp --workshop}), never the coordinator's {@code /mcp}. The value is the workshop
     * session's id ({@link #newWorkshopSession}), 128 random bits, which names its staging
     * directory on the host. Not a secret -- the guest can read it; who calls is checked by address
     * and secret, as for {@link #MCP_CALLER}. An ownership key ({@link #isOwnershipKey}), so no copy
     * carries it, and the MCP create path refuses it.
     */
    public static final String WORKSHOP_SESSION = PREFIX + "workshop-session";

    /** Whether {@code value} is a workshop session id {@link #newWorkshopSession} could have made. */
    public static boolean isWorkshopSession(String value) {
        return value != null && MCP_CALLER_GRANT.matcher(value).matches();
    }

    /** Whether {@code instance}, as Incus returns it, holds a {@link #WORKSHOP_SESSION} stamp. */
    public static boolean isWorkshopInstance(io.hyperfoil.tools.jjq.value.JqValue instance) {
        return instance != null && isWorkshopSession(instance.path("config").pathText(WORKSHOP_SESSION, null));
    }

    /** A new {@link #WORKSHOP_SESSION} id: 128 random bits, hex, the same shape as a grant. */
    public static String newWorkshopSession() {
        return newMcpCallerGrant();
    }

    public static boolean isMcpKey(String key) {
        return key.startsWith(MCP_PREFIX);
    }

    /**
     * Whether {@code key} says who controls the instance: {@code isx mcp}'s stamps and an external
     * owner's ({@link #OWNER}), the build's that works in it ({@link #BUILD_NAME}), and the workshop
     * session's ({@link #WORKSHOP_SESSION}). A copy
     * belongs to whoever made the copy, so it never inherits one.
     */
    public static boolean isOwnershipKey(String key) {
        return isMcpKey(key) || key.equals(OWNER) || key.equals(OWNER_ID) || key.equals(PURPOSE) || key.equals(BUILD_NAME)
                || key.equals(WORKSHOP_SESSION);
    }

    /**
     * What a person wrote an instance is for ({@code isx branch --purpose}, {@code isx purpose}, #2239).
     * Free text, shown wherever instances are listed, and an instance-only concern: no template
     * gives one, and no copy inherits it (an {@link #isOwnershipKey ownership key}). Apart from
     * {@link #MCP_PURPOSE}, which an {@code isx mcp} session writes, so no guest-driven coordinator
     * rewrites it. Untrusted when read: a stamp can be set by hand, so it is shown through
     * {@link dev.incusspawn.util.OutputFormat#oneLine}.
     */
    public static final String PURPOSE = PREFIX + "purpose";

    /** The longest purpose, in characters. */
    public static final int PURPOSE_MAX = 200;

    /** Why {@code text} cannot be a purpose, or null when it can: not blank, one line, at most {@link #PURPOSE_MAX}. */
    public static String purposeProblem(String text) {
        if (text == null || text.isBlank()) return "a purpose is not blank";
        var stripped = text.strip();
        if (stripped.codePoints().anyMatch(dev.incusspawn.util.OutputFormat::isControl)) return "a purpose is one line of text, with no control characters";
        if (stripped.codePointCount(0, stripped.length()) > PURPOSE_MAX) return "a purpose is at most " + PURPOSE_MAX + " characters";
        return null;
    }

    /**
     * Key holding which named credential account this instance uses for a config
     * namespace ({@code claude}, {@code github}, ... -- the {@code config-namespace}
     * a tool declares). The value is an account <em>name</em>, never a credential:
     * secrets stay on the host, which is the whole point of the proxy.
     */
    public static String accountKey(String namespace) {
        return ACCOUNT_PREFIX + namespace;
    }

    /**
     * Key holding what the build derived from this namespace's account -- Claude's auth mode,
     * GitHub's identity. A later re-point compares against it and either asks the tool to
     * bring the instance in line or refuses the swap, rather than half-applying it.
     *
     * <p>Absent for namespaces whose credential is pure header substitution, where nothing in
     * the image depends on which account is in use and every account is interchangeable.
     *
     * @see dev.incusspawn.tool.ToolSetup#bakedAccountIdentity
     */
    public static String accountIdentityKey(String namespace) {
        return ACCOUNT_IDENTITY_PREFIX + namespace;
    }

    /**
     * Key recording who chose the account pinned under {@link #accountKey} -- a template's
     * {@code accounts:}, or an explicit choice for an instance -- so it can be reported as a
     * fact rather than guessed from whether the pin happens to match the template.
     *
     * @see dev.incusspawn.config.AccountOrigin
     */
    public static String accountOriginKey(String namespace) {
        return ACCOUNT_ORIGIN_PREFIX + namespace;
    }

    public static String getType(IncusClient incus, String name) {
        try {
            return incus.configGet(name, TYPE);
        } catch (Exception e) {
            return "";
        }
    }

    public static String now() {
        return LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }

    /**
     * The {@link #CREATED} stamp {@code stamp}, or when it is empty, as on a branch cut off before
     * it was configured, Incus's own {@code created_at} for the instance in the same form as
     * {@link #now()}. Empty when neither tells.
     */
    public static String createdOr(String stamp, String incusCreatedAt) {
        if (!stamp.isEmpty()) return stamp;
        try {
            return java.time.OffsetDateTime.parse(incusCreatedAt).atZoneSameInstant(java.time.ZoneId.systemDefault())
                    .toLocalDateTime().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        } catch (java.time.format.DateTimeParseException e) {
            return "";
        }
    }

    /**
     * A {@link #now()} stamp, which is local time, as ISO-8601 with the offset that makes it an
     * instant, to the second: what machine-readable output shows. A legacy date-only stamp (isx
     * before time-of-day stamps) is an ISO-8601 date, {@code 2026-09-01}, since it never recorded
     * a time to put an offset on. An empty stamp or one that does not parse is {@code null}.
     */
    public static String createdIso(String created, java.time.ZoneId zone) {
        if (created.isEmpty()) return null;
        try {
            if (!created.contains("T")) {
                LocalDate.parse(created, DateTimeFormatter.ISO_LOCAL_DATE);
                return created;
            }
            return LocalDateTime.parse(created, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                    .truncatedTo(ChronoUnit.SECONDS).atZone(zone)
                    .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    public static String ageDescription(String created) {
        return ageDescription(created, LocalDateTime.now());
    }

    /**
     * How long ago {@code created} was, relative to {@code now}. Elapsed-time wording ("3h ago")
     * rather than a wall-clock time ("today 21:20"), so the text stays true for as long as a
     * long-lived view keeps re-rendering it, and only changes at minute granularity -- see
     * {@link #ageRefreshKey}. A legacy date-only stamp has no time of day, so it is described in
     * calendar days rather than implying an hour it never recorded.
     */
    public static String ageDescription(String created, LocalDateTime now) {
        // Count whole minutes between the two stamps' minutes, ignoring seconds, so the text
        // changes exactly when the refresh key does -- not at whatever second the stamp carried.
        now = ageRefreshKey(now);
        try {
            if (!created.contains("T")) {
                var date = LocalDate.parse(created, DateTimeFormatter.ISO_LOCAL_DATE);
                var days = ChronoUnit.DAYS.between(date, now.toLocalDate());
                if (days <= 0) return "today";
                if (days == 1) return "yesterday";
                return coarseAge(days);
            }
            var createdTime = ageRefreshKey(LocalDateTime.parse(created, DateTimeFormatter.ISO_LOCAL_DATE_TIME));
            var minutes = ChronoUnit.MINUTES.between(createdTime, now);
            if (minutes < 1) return "just now"; // includes a stamp slightly ahead of this clock
            if (minutes < 60) return minutes + " min ago";
            if (minutes < 24 * 60) return (minutes / 60) + "h ago";
            return coarseAge(minutes / (24 * 60));
        } catch (Exception e) {
            return "unknown";
        }
    }

    /**
     * The instant granularity of {@link #ageDescription}: its output for any timestamp can only
     * change when this value does, so a view re-renders ages when the key moves on and not
     * otherwise.
     */
    public static LocalDateTime ageRefreshKey(LocalDateTime now) {
        return now.truncatedTo(ChronoUnit.MINUTES);
    }

    private static String coarseAge(long days) {
        if (days < 7) return plural(days, "day");
        if (days < 30) return plural(days / 7, "week");
        return plural(days / 30, "month");
    }

    private static String plural(long n, String unit) {
        return n + " " + unit + (n == 1 ? "" : "s") + " ago";
    }
}
